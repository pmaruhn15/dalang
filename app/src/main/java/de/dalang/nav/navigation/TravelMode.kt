package de.dalang.nav.navigation

/**
 * ÖPNV im Umschalter anbieten (Schalter zum Abschalten, falls der Modus in einem Release nicht mit soll).
 *
 * So hängt der ÖPNV-Modus in der App:
 * - Zustand: `MainViewModel.travelMode` (StateFlow) == [TravelMode.TRANSIT]; das Ziel steht dann in
 *   `navigationState.destination`/`destinationName`, `route` ist null und `isRecalculating` false. Alles Weitere
 *   (Suche, Auswahl, Begleitung) hält `MainViewModel.transit` (transit/TransitController, eigener StateFlow):
 *   `MainViewModel.requestRoute` öffnet ihn im Zweig TRANSIT, jeder andere Modus und `clearRoute` schließen ihn.
 * - Oberfläche: `MainActivity` zeigt `TransitPanel` (ui/transit) neben `NavigationPanel`/`RouteLoadingPanel`, oben mit
 *   demselben `ModeSwitcher` (`viewModel::setTravelMode` — Wechsel zurück berechnet Auto/Rad/Fuß für dasselbe Ziel).
 *   Die Karte bekommt die Verbindung (`MapViewComposable(transitItinerary = …)`) und auf Fußwegen die Fußroute.
 */
const val TRANSIT_ENABLED = true

/** Verkehrsmittel der Routenauswahl, Reihenfolge = Umschalter. [key] steht im Fahrtenschreiber (meta.mode). */
enum class TravelMode(val label: String, val key: String) {
    CAR("Auto", "car"),
    BIKE("Rad", "bike"),
    TRANSIT("ÖPNV", "transit"),
    WALK("Zu Fuß", "walk");

    /** Führungs-Parameter; ÖPNV führt nicht über RouteProgress (Fußwege dort: [Guidance.WALK]). */
    val guidance: Guidance
        get() = when (this) {
            BIKE -> Guidance.BIKE
            WALK -> Guidance.WALK
            CAR, TRANSIT -> Guidance.CAR
        }

    companion object {
        /** Im Umschalter angebotene Modi. */
        val selectable: List<TravelMode> get() = entries.filter { it != TRANSIT || TRANSIT_ENABLED }
    }
}

/** Rad-Profil (Einstellungen). Dienst und Parameter je Profil: RouteRepository.modeRouters. */
enum class BikeProfile(val label: String) {
    BALANCED("Ausgewogen"),
    FASTEST("Schnellste");

    companion object {
        fun restore(stored: String?): BikeProfile = entries.firstOrNull { it.name == stored } ?: BALANCED
    }
}

/** Was ein Tipp auf den Umschalter auslöst ([modeSwitchAction]). */
enum class ModeSwitch {
    /** Gleicher Modus, nicht angeboten oder während der Navigation: nichts. */
    IGNORE,
    /** Kein Ziel gewählt: nur merken. */
    STORE,
    /** Ziel gewählt (Vorschau, Ladeanzeige, Warten auf GPS/Netz): merken und für dasselbe Ziel neu berechnen. */
    RECALCULATE
}

fun modeSwitchAction(current: TravelMode, requested: TravelMode, isNavigating: Boolean, hasDestination: Boolean): ModeSwitch = when {
    requested == current || requested !in TravelMode.selectable || isNavigating -> ModeSwitch.IGNORE
    hasDestination -> ModeSwitch.RECALCULATE
    else -> ModeSwitch.STORE
}

/** Rad-Profil in den Einstellungen umgestellt: neu berechnen, wenn gerade eine Rad-Route gewählt/berechnet wird. */
fun bikeProfileChangeRecalculates(mode: TravelMode, isNavigating: Boolean, hasDestination: Boolean): Boolean =
    mode == TravelMode.BIKE && !isNavigating && hasDestination

/** Was die Ladeanzeige zeigt, solange ein Ziel gewählt und noch keine Route da ist. */
enum class RouteLoading(val text: String) {
    CALCULATING("Route wird berechnet…"),
    WAITING_FOR_GPS("Warte auf GPS…"),
    NO_CONNECTION("Keine Verbindung – neuer Versuch…");

    companion object {
        /** [hasFreshFix]: frischer Start-Fix da; [lastAttemptFailed]: der letzte Abruf brachte keine Route. */
        fun of(hasFreshFix: Boolean, lastAttemptFailed: Boolean): RouteLoading = when {
            !hasFreshFix -> WAITING_FOR_GPS
            lastAttemptFailed -> NO_CONNECTION
            else -> CALCULATING
        }
    }
}

/**
 * Pause bis zur nächsten Neuberechnung nach [failures] gescheiterten in Folge (0 = keine). Auto wie bisher immer 5 s
 * ab Beginn des Versuchs. Rad/Fuß: 5 / 15 / 30 s ab dem Scheitern — ohne Netz fragte die Führung sonst pausenlos
 * zwei Dienste an (jeder Versuch bis 17 s).
 */
fun recalcCooldownMs(failures: Int, mode: TravelMode): Long = when {
    mode == TravelMode.CAR || failures <= 1 -> 5_000L
    failures == 2 -> 15_000L
    else -> 30_000L
}

/**
 * Sicherheitsnetz gegen den falschen Modus (im Auto mit Fuß-/Rad-Führung unterwegs): meldet genau einmal, sobald das
 * GPS-Tempo [holdMs] lang ununterbrochen über [limitMs] lag. Kein automatisches Umschalten.
 */
class ImplausibleSpeedWatch(private val limitMs: Double, private val holdMs: Long = 20_000L) {
    private var sinceMs = -1L
    private var reported = false

    /** @return true beim ersten Fix, an dem die Bedingung erfüllt ist; Fixes ohne Tempo ([speedMs] null) zählen nicht. */
    fun update(speedMs: Float?, nowMs: Long): Boolean {
        if (reported || speedMs == null) return false
        if (speedMs <= limitMs) { sinceMs = -1L; return false }
        if (sinceMs < 0) sinceMs = nowMs
        reported = nowMs - sinceMs >= holdMs
        return reported
    }
}

/**
 * Ab Android 13 ist die Benachrichtigung von Navigation und ÖPNV-Begleitung ohne Laufzeit-Berechtigung unsichtbar (der
 * Vordergrunddienst läuft trotzdem). Gefragt wird beim ersten Start einer Führung, einmal — eine Ablehnung gilt; danach
 * führt nur noch der Hinweis im Menü in die System-Einstellungen.
 */
fun askNotificationPermission(sdk: Int, granted: Boolean, askedBefore: Boolean): Boolean = sdk >= 33 && !granted && !askedBefore

/** Was die Zurück-Taste tut ([backAction]); SYSTEM = nicht abfangen. */
enum class BackAction { CLOSE_DRAWER, TO_BACKGROUND, CANCEL_LOADING, CLOSE_TRANSIT_DETAIL, CLEAR_ROUTE, CLOSE_SEARCH, SYSTEM }

/**
 * Zurück-Taste, von innen nach außen:
 * - Das Menü (Drawer) liegt über allem und schließt zuerst — Material3 1.2 fängt Zurück dort nicht selbst ab, sonst
 *   löschte Zurück bei offenem Menü die Vorschau oder schickte die App in den Hintergrund.
 * - [guiding] mit offener Suche (Zwischenziel suchen): erst die Suche schließen.
 * - [guiding] (Navigation oder ÖPNV-Begleitung): App in den Hintergrund, die Führung läuft weiter. Ab Android 12 macht
 *   das System das bei der Start-Activity selbst, auf Android 10/11 (minSdk 29) beendet es sie.
 * - Ladeanzeige abbrechen; im ÖPNV zuerst die Zeitleiste schließen (zurück zur Liste), dann die Vorschau; dann die Suche.
 */
fun backAction(
    guiding: Boolean, loadingRoute: Boolean, transitDetail: Boolean, preview: Boolean, searchOpen: Boolean, drawerOpen: Boolean = false
): BackAction = when {
    drawerOpen -> BackAction.CLOSE_DRAWER
    guiding -> if (searchOpen) BackAction.CLOSE_SEARCH else BackAction.TO_BACKGROUND
    loadingRoute -> BackAction.CANCEL_LOADING
    transitDetail -> BackAction.CLOSE_TRANSIT_DETAIL
    preview -> BackAction.CLEAR_ROUTE
    searchOpen -> BackAction.CLOSE_SEARCH
    else -> BackAction.SYSTEM
}

/**
 * Führung je Verkehrsmittel. Auto = die erprobten Werte (unverändert). Rad und Fuß sind daraus abgeleitet.
 *
 * Annahmen: Gehen 1,4 m/s (5 km/h), Radfahren in der Stadt 4–7 m/s (15–25 km/h). Lagefehler am
 * Handy ~5 m unter freiem Himmel, zwischen Häusern 10–20 m. GPS-Kurs kommt aus der Doppler-Geschwindigkeit: Fehler
 * ≈ atan(σv / v), mit σv ≈ 0,5 m/s also ~10° bei 3 m/s (die im Auto kalibrierte Schwelle), aber ~20° bei 1,4 m/s —
 * dazu pendelt das Handy beim Gehen. Geprüft sind die Werte gegen synthetische Spuren mit diesem
 * Fehlermodell.
 */
class Guidance(
    val progress: ProgressParams,
    /** Voransage-Schwellen in m, größte zuerst; null = nach Straßentyp ([announceDistancesM], Auto). */
    val announceM: List<Int>?,
    /** Ankunft am Zielpunkt neben dem Weg: so nah (Luftlinie) UND höchstens [arrivalMaxRemainingM] Restroute. */
    val arrivalRadiusDestM: Double,
    val arrivalMaxRemainingM: Double,
    /** Manöver, die enger aufeinander folgen, werden zu einem zusammengelegt ([simplifySteps]); 0 = nie. */
    val mergeStepsBelowM: Double,
    /** Manöver, die enger aufeinander folgen, werden zusammen angesagt ([chainedManeuvers]); 0 = nie. */
    val chainStepsBelowM: Double,
    /**
     * Tempo (m/s), das in diesem Modus klar unplausibel ist ([ImplausibleSpeedWatch]); null = keine Prüfung.
     * Fuß 25 km/h (Sprinten hält niemand 20 s durch), Rad 60 km/h (auch bergab kaum 20 s am Stück).
     */
    val implausibleSpeedMs: Double? = null,
) {
    companion object {
        val CAR = Guidance(
            ProgressParams(), announceM = null, arrivalRadiusDestM = 50.0, arrivalMaxRemainingM = 100.0,
            mergeStepsBelowM = 0.0, chainStepsBelowM = 0.0
        )

        /**
         * Rad.
         * - Voransagen 100/30 m: das Auto-Schema gibt in der Stadt (200/50 m bei 50 km/h) ~14 s und ~4 s Vorlauf; bei
         *   25 km/h (6,9 m/s) sind das 100 m und 28 m. Bei 15 km/h werden daraus 24 s / 7 s.
         * - Seitenabstand 45 m statt 60: Radweg auf der anderen Seite einer breiten Straße (bis ~30 m) plus GPS-Fehler
         *   bleibt Treffer, die Parallelstraße (Blockraster ≥ 60 m) nicht.
         * - Kursfilter wie im Auto ab 3 m/s (Fahrtempo liegt darüber); damit bleibt auch die Falschfahrt-Erkennung an:
         *   wer die Route in Gegenrichtung fährt, hört "Bitte wenden" und bekommt nach 25 s eine neue Route.
         *   Im Schritttempo (Anfahren, Schieben) gibt es wie im Auto keinen Kurs.
         * - "Unterwegs" vor dem ersten Match ab 2 m/s (Schieben aus dem Hof zählt nicht), Radien dazu skaliert mit dem
         *   Seitenabstand.
         * - Ankunft 20 m vor dem Routenende (Auto 30 m: dort wird gebremst und geparkt) bzw. 30 m am Zielpunkt bei
         *   ≤ 60 m Restroute.
         * - Manöver < 15 m auseinander (unter 3 s und unter dem GPS-Fehler) werden zusammengelegt; bis 50 m (9 s bei
         *   20 km/h, weniger als zwei Ansagen brauchen) zusammen angesagt — so bleibt "rechts, dann links" an einer
         *   versetzten Querung hörbar.
         */
        val BIKE = Guidance(
            ProgressParams(
                maxLateralM = 45.0, minHeadingSpeedMs = RouteProgress.MIN_HEADING_SPEED_MS, minMovingSpeedMs = 2.0,
                offRouteMisses = RouteProgress.OFF_ROUTE_MISSES, arrivalRemainingM = 20.0,
                preMatchStartRadiusM = 100.0, preMatchDriveM = 60.0, startFarM = 150.0, stepsByDistance = true,
                ignoreInaccurateMisses = true
            ),
            announceM = listOf(100, 30), arrivalRadiusDestM = 30.0, arrivalMaxRemainingM = 60.0,
            mergeStepsBelowM = 15.0, chainStepsBelowM = 50.0, implausibleSpeedMs = 60 / 3.6
        )

        /**
         * Zu Fuß.
         * - Kein GPS-Kurs (s. o.: ~20° Fehler und mehr). Ersatz ist die Bewegungsrichtung über 15 m, nur beim
         *   Geradeauslaufen (2 × 15 m in einer Richtung): damit greifen Kursfilter und Falschfahrt-Erkennung — wer falsch
         *   herum losläuft, hört nach ~25 s / 35 m "Bitte wenden". Um Ecken und im Stand gibt es keinen Kurs.
         *   Blickrichtung auf der Karte kommt vom Kompass (MapView).
         * - Seitenabstand 35 m: Gehweg neben der Wegachse (bis ~15 m an breiten Straßen) + 20 m GPS-Fehler. Off-Route
         *   erst nach 5 Fixes in Folge (5 s = 7 m Weg): nichts eilt, und einzelne Ausreißer zwischen Häusern lösen
         *   keine Neuberechnung aus.
         * - Voransagen 40/12 m = 29 s / 9 s. Enger ist bei 5–10 m GPS-Fehler nicht ansagbar; die letzte heißt "Gleich …".
         * - Ankunft 15 m vor dem Routenende bzw. 20 m am Zielpunkt bei ≤ 30 m Restroute (der Hauseingang liegt selten
         *   weiter vom Weg weg; mehr wäre "Ziel erreicht" eine halbe Minute zu früh).
         * - "Unterwegs" ab 0,7 m/s (im Stand meldet der Empfänger noch ein kleines Resttempo).
         * - Ungenaue Fixes (> 50 m, GPS-Lücke) sind bei Rad und Fuß kein Fehltreffer: es gibt keine Koppelnavigation, die
         *   sie überbrückt.
         * - Manöver < 15 m auseinander (unter dem GPS-Fehler, nicht einzeln führbar) werden zusammengelegt; bis 30 m
         *   zusammen angesagt (um Ecken liegt die Position 10–20 m daneben, eine eigene Ansage käme oft zu spät).
         */
        val WALK = Guidance(
            ProgressParams(
                maxLateralM = 35.0, minHeadingSpeedMs = Double.POSITIVE_INFINITY, minMovingSpeedMs = 0.7,
                offRouteMisses = 5, arrivalRemainingM = 15.0,
                preMatchStartRadiusM = 80.0, preMatchDriveM = 50.0, startFarM = 120.0, stepsByDistance = true,
                ignoreInaccurateMisses = true, movementCourseBaseM = 15.0
            ),
            announceM = listOf(40, 12), arrivalRadiusDestM = 20.0, arrivalMaxRemainingM = 30.0,
            mergeStepsBelowM = 15.0, chainStepsBelowM = 30.0, implausibleSpeedMs = 25 / 3.6
        )
    }
}
