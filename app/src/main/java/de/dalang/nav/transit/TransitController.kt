package de.dalang.nav.transit

import de.dalang.nav.navigation.Guidance
import de.dalang.nav.navigation.LatLng
import de.dalang.nav.navigation.Route
import de.dalang.nav.navigation.RouteProgress
import de.dalang.nav.navigation.WalkReroute
import de.dalang.nav.navigation.beelineRoute
import de.dalang.nav.navigation.dueAnnouncement
import de.dalang.nav.navigation.followsRoute
import de.dalang.nav.navigation.hasArrived
import de.dalang.nav.navigation.isRelevantManeuver
import de.dalang.nav.navigation.startsAlong
import de.dalang.nav.navigation.toGermanInstruction
import de.dalang.nav.ui.transit.companionTexts
import de.dalang.nav.util.CrashLogger
import de.dalang.nav.util.TripFormat
import de.dalang.nav.util.TripRecorder
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.min

enum class TransitPaging { EARLIER, LATER }

/** Falsche Fahrt oder am Ausstieg sitzen geblieben: der Plan ab dem Ausstieg gilt nicht mehr — neu ab hier und jetzt, ein Tipp gilt sofort. */
private val TransitReplanReason?.fromHere: Boolean get() =
    this == TransitReplanReason.WRONG_TRIP || this == TransitReplanReason.MISSED_ALIGHT || this == TransitReplanReason.LEFT_EARLY

/**
 * Gehen, stehen oder fahren? Aus dem GPS-Tempo der Fixes eines Fußabschnitts der Begleitung ([reset] bei jedem
 * Phasen-/Abschnittswechsel).
 *
 * Gehtempo ist [MIN_MS] bis [MAX_MS]. Darunter ist langsames Gehen vom Tempo-Rauschen eines stehenden Empfängers nicht
 * mehr zu trennen; die Grenze liegt bewusst tief, weil man mit Gepäck, Kinderwagen oder im Gedränge nur halb so schnell
 * geht wie üblich (um 1,4 m/s) und das Tempo des Empfängers bei solchen Werten eher zu niedrig ausfällt. Nach oben reicht
 * das Fenster über zügiges Gehen (2 m/s) und den Lauf zum Anschluss (3–4 m/s) hinaus; schneller ist auf Dauer nur ein
 * Fahrzeug (4,5 m/s sind 16 km/h).
 *
 * [riding] = das Tempo lag [VEHICLE_S] lang ununterbrochen über Gehtempo: man sitzt (noch) im Fahrzeug, der Ausstieg war
 * ein Irrtum. Das bleibt so, auch wenn das Fahrzeug hält (Stand sagt nichts über Gehen), und endet erst nach
 * [RESUME_S] Gehtempo am Stück. Einzelne schnelle Fixes (Sprint, Ausreißer) schalten nichts um. Fixes ohne
 * Tempoangabe zählen als Gehen.
 *
 * [settled] = der letzte schnelle Fix liegt [SETTLE_S] zurück: ein bremsendes Fahrzeug durchläuft das Gehtempo-Fenster
 * auf dem Weg zum Stand (bei üblicher Betriebsbremsung um 1 m/s² in rund 5 s) — so lange keine Abbiege-Ansagen.
 */
// ponytail: ein Fahrzeug, das [RESUME_S] lang im Schritttempo rollt (Stau), gilt als Gehen. Den Ausstieg selbst bewertet
// die Begleitlogik ([TransitAlight]: vorläufig/bestätigt/zurückgenommen); das Tempo hier ist das Netz darunter.
internal class WalkPace {
    companion object {
        const val MIN_MS = 0.4f
        const val MAX_MS = 4.5f
        const val VEHICLE_S = 5L
        const val RESUME_S = 10L
        const val SETTLE_S = 5L

        /** Schneller als Gehen und Laufen. */
        fun isFast(speedMs: Float?): Boolean = speedMs != null && speedMs > MAX_MS
        /** In Bewegung im Gehtempo (nicht im Stand); ohne Tempoangabe: ja. */
        fun isWalking(speedMs: Float?): Boolean = speedMs == null || speedMs in MIN_MS..MAX_MS
    }

    private var fastSince: Instant? = null
    private var walkingSince: Instant? = null
    private var lastFast: Instant? = null

    /** Anhaltendes Fahrtempo: die Fußführung ruht. */
    var riding = false
        private set

    fun settled(now: Instant): Boolean = lastFast.let { it == null || now.epochSecond - it.epochSecond >= SETTLE_S }

    /**
     * Seit dem letzten [reset] einmal [RESUME_S] am Stück gegangen und seither kein Fahrtempo: man ist zu Fuß unterwegs —
     * auch wenn man gerade steht (Ampel, Blick aufs Handy). Ein vorläufig erkannter Ausstieg gilt damit für die
     * Fußführung als gesichert, ohne auf die Bestätigung der Begleitlogik zu warten: die kommt bei Stehenden spät oder nie.
     */
    var walked = false
        private set

    fun update(speedMs: Float?, now: Instant) {
        if (isFast(speedMs)) {
            lastFast = now
            walkingSince = null
            walked = false
            val since = fastSince ?: now.also { fastSince = it }
            if (now.epochSecond - since.epochSecond >= VEHICLE_S) riding = true
            return
        }
        fastSince = null
        if (!isWalking(speedMs)) { walkingSince = null; return }
        val since = walkingSince ?: now.also { walkingSince = it }
        if (now.epochSecond - since.epochSecond >= RESUME_S) { riding = false; walked = true }
    }

    fun reset() {
        fastSince = null
        walkingSince = null
        lastFast = null
        riding = false
        walked = false
    }
}

/**
 * Die Begleitung ist von einem späteren Abschnitt in eine Fahrt zurückgekehrt (der Ausstieg wurde zurückgenommen): die
 * Begleitlogik meldet es ([TransitAlight.REVERTED]) — oder Phase und Abschnitt zeigen es gegenüber dem Takt davor
 * ([previous]).
 */
internal fun rideResumed(previous: Pair<TransitPhase, Int>?, g: TransitGuidance): Boolean = g.alight == TransitAlight.REVERTED ||
    previous != null && g.phase == TransitPhase.RIDE && previous.first != TransitPhase.RIDE && g.legIndex < previous.second

/** Abbiege-Führung auf einem Fußweg der Begleitung (Fußroute des Fuß-Modus). */
@Immutable
data class WalkGuide(
    val route: Route,
    /** Nächstes Abbiegen als Text; null = keins mehr bis zur Haltestelle/zum Ziel (oder noch nicht auf der Route). */
    val instruction: String?,
    val distanceToNextM: Double,
    /** Rest bis zum Ende des Fußwegs: entlang der Fußroute, bei [beeline] die Luftlinie ab der aktuellen Position. */
    val remainingM: Double,
    /**
     * Keine Fußroute, nur die Richtung zum Ziel: [route] ist die Luftlinie. So lange die Neuberechnung nur Wege zurück
     * gegen die Gehrichtung liefert ([WalkReroute]). Panel und Benachrichtigung sagen das dazu, die Karte zeichnet sie
     * gestrichelt und lässt den Fußweg der Auskunft stehen.
     */
    val beeline: Boolean = false
)

/** Vorschlag nach verpasstem/ausgefallenem Anschluss (oder auf Wunsch): übernommen wird erst per Tipp. */
@Immutable
data class TransitReplan(
    val loading: Boolean = false,
    val options: List<TransitItinerary> = emptyList(),
    val error: String? = null,
    /** Übernommen, gilt ab dem Ausstieg aus der laufenden Fahrt. */
    val pending: TransitItinerary? = null,
    /**
     * Angetippter Vorschlag (Index in [options]): er wird nach [TransitController.REPLAN_UNDO_S] übernommen, ein zweiter
     * Tipp nimmt die Wahl zurück.
     */
    val accepting: Int? = null
)

/**
 * Ankunft am Ziel für die Zusammenfassung im Panel ([de.dalang.nav.ui.transit.arrivalSummary]).
 * @param startedAt „Begleitung starten“: ab da zählt „unterwegs“ — Weg zur Haltestelle und Warten gehören zur Reisezeit
 *   von Tür zu Tür; die geplante Abfahrt der Verbindung ließe sie weg.
 * @param plannedArrival Ankunft der beim Start gewählten Verbindung (die „Ankunft“ des Panels beim Start), auch nach Neuplanung
 * @param byGps false = ohne GPS nur nach Fahrplan angenommen: [at] ist dann das Ende der Verbindung laut Fahrplan
 */
@Immutable
data class TransitArrival(val at: Instant, val startedAt: Instant, val plannedArrival: Instant, val byGps: Boolean)

@Immutable
data class TransitUiState(
    val destination: LatLng? = null,
    val destinationName: String? = null,
    // --- Vorschau ---
    val time: TransitTime = TransitTime.Now,
    val itineraries: List<TransitItinerary> = emptyList(),
    val selectedIndex: Int = 0,
    val loading: Boolean = false,
    val paging: TransitPaging? = null,
    val canEarlier: Boolean = false,
    val canLater: Boolean = false,
    val waitingForGps: Boolean = false,
    /** Gesucht wurde ab der letzten bekannten Position, weil kein frischer Fix kam (U-Bahn-Station, Gebäude). */
    val approximateOrigin: Boolean = false,
    /** Zeitleiste der gewählten Verbindung offen (statt der Liste); „Zurück“ schließt sie zuerst. */
    val detail: Boolean = false,
    val error: String? = null,
    /** Anbieter, deren Echtzeit in die gezeigten Verbindungen eingeflossen ist („Echtzeit: MVG“). */
    val realtimeSources: List<String> = emptyList(),
    /** Die Anbieter haben für die Liste nicht rechtzeitig geantwortet: Hinweis statt stiller Liste ohne Echtzeit. */
    val realtimeUnavailable: Boolean = false,
    // --- Begleitung ---
    val active: TransitItinerary? = null,
    val guidance: TransitGuidance? = null,
    val walk: WalkGuide? = null,
    val replan: TransitReplan? = null,
    /** Am Ziel: Daten der Zusammenfassung. Sie bleibt mit [active] stehen, bis das Panel geschlossen wird. */
    val arrival: TransitArrival? = null,
    /** Am Ziel und die Begleitung ist beendet (Dienst, Wake-Lock, Standort, Fahrtenschreiber frei) — nur die Ankunftsanzeige steht noch. */
    val finished: Boolean = false
) {
    /** ÖPNV-Modus mit Ziel: Vorschau oder Begleitung. */
    val open: Boolean get() = destination != null
    /** Begleitung läuft (nicht mehr, sobald am Ziel alles freigegeben ist: [finished]). */
    val companion: Boolean get() = active != null && !finished
    val selected: TransitItinerary? get() = itineraries.getOrNull(selectedIndex)
    /**
     * Bildschirm anlassen wie bei der Navigation, solange die App sichtbar ist. Am Ziel nicht mehr: die
     * Ankunftsanzeige bleibt stehen, bis jemand sie schließt — das Display soll dabei normal ausgehen dürfen.
     */
    val keepScreenOn: Boolean get() = companion && guidance?.phase != TransitPhase.ARRIVED
    /** Verbindung für die Karte. */
    val shown: TransitItinerary? get() = active ?: selected
}

/** Was die Begleitung außerhalb auslöst (Android: Sprachausgabe, Benachrichtigung, Dienst, Fahrtenschreiber). */
interface TransitEffects {
    fun speak(text: String, urgent: Boolean)
    fun notify(title: String, text: String)
    /** Ereignis für den Fahrtenschreiber. */
    fun record(type: String, text: String?, data: Map<String, Any?>)
    /** Begleitung beginnt: Vordergrund-Dienst und Fahrtenschreiber starten (vor dem ersten Ereignis). */
    fun companionStarted(destination: LatLng, destinationName: String?)
    /** Begleitung zu Ende (Ziel, Abbruch, Moduswechsel): Dienst und Fahrtenschreiber stoppen, Ziel verwerfen. */
    fun companionEnded(reason: String)
}

/**
 * Zustand und Ablauf des ÖPNV-Modus: Suche mit Blättern und Zeitwahl, Auswahl, Begleitung ([TransitProgress]) mit
 * Live-Auffrischung, Echtzeit-Overlay, Fußweg-Führung und Neuplanung. Ohne Android-Typen; das ViewModel besitzt die
 * Klasse und stößt sie an: [open]/[close] (Ziel im Modus ÖPNV), [onFix] je GPS-Fix, [tick] im 1-s-Takt während der
 * Begleitung. Alle Aufrufe auf einem Thread (Main).
 *
 * @param walkRouter Fußrouten von A nach B, beste zuerst (RouteRepository.getWalkRoutes); der Kurs ist die stabile
 *   Gehrichtung bei einer Neuberechnung, sonst null. null = keine Route
 * @param origin frischer Standort für die Suche (wie beim Auto `routingOrigin`); null = noch kein GPS
 * @param lastKnown letzte bekannte Position, auch alt — Start der Suche, wenn [awaitGpsTimeout] ohne frischen Fix abläuft
 */
@Stable
class TransitController(
    private val scope: CoroutineScope,
    private val repo: TransitRepository,
    private val overlay: RealtimeOverlay,
    private val walkRouter: suspend (LatLng, LatLng, Float?) -> List<Route>?,
    private val origin: () -> LatLng?,
    private val fx: TransitEffects,
    private val clock: () -> Instant = Instant::now,
    private val lastKnown: () -> LatLng? = { null },
    private val awaitGpsTimeout: suspend () -> Unit = { delay(GPS_WAIT_MS) },
    /** Zeitlimit je Overlay-Aufruf: danach geht es ohne Echtzeit weiter (Liste) bzw. mit dem bisherigen Stand (Begleitung). */
    private val overlayTimeoutMs: Long = OVERLAY_TIMEOUT_MS
) {
    companion object {
        /**
         * So lange wartet die Suche auf einen frischen Fix, dann nimmt sie die letzte bekannte Position (in der
         * U-Bahn-Station kommt keiner). Die Vorschau kennzeichnet den ungefähren Start, und der erste frische Fix
         * bestätigt oder ersetzt ihn. Gilt genauso für die Routenvorschau der anderen Verkehrsmittel.
         */
        const val GPS_WAIT_MS = 10_000L
        /** Kommt danach doch ein frischer Fix und liegt weiter weg als das: neu suchen. */
        const val APPROX_RESEARCH_M = 300.0
        /** Kürzere Fußwege (Bahnsteigwechsel, Haltestelle vor der Tür) ohne Abbiege-Führung. */
        const val WALK_GUIDE_MIN_M = 100.0
        /**
         * Abstand zwischen Fußrouten-Anfragen nach Verlassen der Route; nach einer Anfrage ohne Route [WALK_FAIL_RETRY_S],
         * auf der Luftlinie [WalkReroute.BEELINE_RETRY_MS].
         */
        const val WALK_RETRY_S = 15L
        const val WALK_FAIL_RETRY_S = 60L
        /** „Neue Route“ bzw. „Bitte umkehren“ höchstens so oft. */
        const val WALK_NEW_ROUTE_SAY_S = 60L
        /**
         * Neuplanung nach einem Fehler (kein Netz im Tunnel, Dienst gestört) von selbst wiederholen: nach 60 s, dann mit
         * verdoppeltem Abstand (2, 4, 8 min) bis höchstens [REPLAN_RETRY_MAX_S]. „Keine Verbindung gefunden“ wird nicht
         * von selbst wiederholt — nur per Tipp auf „Erneut suchen“.
         */
        const val REPLAN_RETRY_S = 60L
        const val REPLAN_RETRY_MAX_S = 15 * 60L
        /**
         * Äußeres Sicherheitsnetz über dem Overlay, das sich selbst begrenzt ([RealtimeOverlay.REQUEST_TIMEOUT_MS] je
         * Anfrage, dann der nächste Anbieter) und dabei Teilergebnisse liefert. Ein regulärer Lauf darf länger dauern als
         * eine Anfrage (Probe ≤ 3 s + Wellen à 3 Anfragen ≤ 3 s + ggf. nächster Anbieter) — darum deutlich darüber.
         */
        const val OVERLAY_TIMEOUT_MS = 10_000L
        /**
         * Auffrischung, wenn `refresh-itinerary` die Verbindung nicht (mehr) liefert: der Rückfall auf die Suche kostet
         * `/plan`-Kontingent (im Minutentakt bis 60/h) — darum höchstens alle [SEARCH_FALLBACK_MIN_S], und nach
         * [MAX_SEARCH_FALLBACK_FAILURES] erfolglosen Rückfällen nur noch das Overlay.
         */
        const val SEARCH_FALLBACK_MIN_S = 5 * 60L
        /**
         * Anbieter widersprechen sich teils von Runde zu Runde: ein Ausfall gilt erst als zurückgenommen, wenn ihn so viele
         * Auffrischungen in Folge nicht mehr melden. Kehrt derselbe Grund binnen [REPLAN_REPEAT_S] nach der Entwarnung
         * wieder, kommt der alte Vorschlag zurück — ohne neue Suche und ohne neue Ansage.
         */
        const val UNCANCEL_ROUNDS = 2
        const val REPLAN_REPEAT_S = 5 * 60L
        const val MAX_SEARCH_FALLBACK_FAILURES = 2
        /** Zugteile: Soll-Abfahrt und -Ankunft höchstens so weit auseinander ([mergeTwins]). */
        const val TWIN_MAX_S = 60L

        /**
         * Zugteile derselben Fahrt zusammenfassen. Manche S-Bahnen fahren stadteinwärts als zwei gekuppelte Züge
         * (zwei Linienäste) mit zwei Trip-IDs und identischem Fahrplan; weichen deren Echtzeit-Angaben um
         * eine Minute ab, liefert die Auskunft beide als eigene Verbindung (dieselbe Abfahrt stünde zweimal in der Liste,
         * mit leicht verschiedener Verspätung). Gleich = jede Fahrt mit gleicher Linie, gleichem Ein- und Ausstieg und Soll-Abfahrt und
         * -Ankunft höchstens [TWIN_MAX_S] auseinander — Verstärkerzüge fahren Minuten versetzt und bleiben eigene Karten.
         * Behalten wird die nicht ausfallende, dann die mit echter Prognose, dann die frühere.
         */
        fun mergeTwins(list: List<TransitItinerary>): List<TransitItinerary> {
            fun twins(a: TransitItinerary, b: TransitItinerary): Boolean {
                val x = a.transitLegs
                val y = b.transitLegs
                return x.isNotEmpty() && x.size == y.size && x.indices.all { i ->
                    x[i].line?.name == y[i].line?.name && x[i].from.name == y[i].from.name && x[i].to.name == y[i].to.name &&
                        abs(x[i].scheduledStartTime.epochSecond - y[i].scheduledStartTime.epochSecond) <= TWIN_MAX_S &&
                        abs(x[i].scheduledEndTime.epochSecond - y[i].scheduledEndTime.epochSecond) <= TWIN_MAX_S
                }
            }
            val groups = ArrayList<MutableList<TransitItinerary>>()
            for (it in list) groups.firstOrNull { g -> twins(g[0], it) }?.add(it) ?: groups.add(mutableListOf(it))
            return groups.map { g ->
                g.minWith(compareBy<TransitItinerary> { it.isCancelled }.thenByDescending { it.hasRealtime }.thenBy { it.startTime }.thenBy { it.endTime })
            }
        }
        const val REPLAN_OPTIONS = 3
        /**
         * So lange nach „Ziel erreicht“ laufen Dienst, Standort und Fahrtenschreiber weiter (die letzten Meter gehören in
         * die Aufzeichnung). Danach gibt [finish] alles frei — die
         * Ankunftsanzeige bleibt stehen, bis jemand sie schließt.
         */
        const val ARRIVED_LINGER_S = 60L
        /** Umstieg bei Neuplanung aus der laufenden Fahrt: so viel nach der erwarteten Ankunft am Ausstieg. */
        const val REPLAN_ALIGHT_BUFFER_S = 60L
        /**
         * Bedenkzeit nach dem Tipp auf einen Vorschlag: erst danach wird er übernommen ([acceptReplan]). Der Bildschirm
         * bleibt während der Begleitung an — in der Tasche tippt es sich von selbst. Die Wahl wird angesagt; die Zeit
         * reicht, das Handy herauszuholen und noch einmal zu tippen, und ist kurz genug, dass niemand darauf wartet
         * (bis dahin läuft die bisherige Begleitung weiter).
         */
        const val REPLAN_UNDO_S = 8L
        /**
         * Suche „ab hier“ nach dem Aussteigen an anderer Stelle: spätestens so lange nach dem Verlassen der Fahrt, auch
         * wenn der Ausstieg vorläufig bleibt. Die Begleitlogik bestätigt ihn nur, wenn man weggeht — wer an der
         * Haltestelle stehen bleibt und auf die neue Verbindung wartet, bekäme sonst nie Vorschläge ab seinem Ort.
         * Ein Halt, der nur für einen Ausstieg gehalten wird, ist bis dahin längst zurückgenommen.
         */
        const val REPLAN_AFOOT_WAIT_S = TransitProgress.ALIGHT_CONFIRM_S

        /** Nächster Zeitpunkt [hour]:[minute] Ortszeit; knapp vergangene Zeiten (5 min) gelten noch für heute. */
        fun nextOccurrence(hour: Int, minute: Int, now: Instant, zone: ZoneId = DEFAULT_ZONE): Instant {
            val t = now.atZone(zone).withHour(hour).withMinute(minute).withSecond(0).withNano(0)
            return (if (t.toInstant().isBefore(now.minusSeconds(300))) t.plusDays(1) else t).toInstant()
        }

        /**
         * Log-Zeile eines Overlay-Aufrufs: je Anbieter „erkannt“ und was davon übernommen wurde (Prognose, Ausfall, Gleis,
         * Meldung), dazu die Anbieter, deren Daten in die Anzeige einfließen. Die frühere Zeile zählte nur
         * geänderte Fahrten und ließ offen, ob ein Anbieter die Fahrt nicht kannte oder nur keine Prognose hatte.
         */
        internal fun overlayLog(r: RealtimeOverlay.Result?, timeoutMs: Long): String = when {
            r == null -> "Zeitlimit $timeoutMs ms"
            r.stats.isEmpty() -> "kein Anbieter gefragt, keine Fahrt erkannt"
            else -> "${r.summary()}; in der Anzeige: ${r.sources.joinToString().ifEmpty { "nichts (laut Fahrplan)" }}"
        }

        /** „9:22–9:33 Tram 1 › Bus 2“ für Log und Fahrtenschreiber. */
        fun summary(it: TransitItinerary): String =
            "${it.startTime.localTime()}–${it.endTime.localTime()} " + it.transitLegs.joinToString(" › ") { l -> l.lineLabel }
    }

    private val _state = MutableStateFlow(TransitUiState())
    val state: StateFlow<TransitUiState> = _state.asStateFlow()

    // Vorschau: Seiten der Suche und die Verbindungen ohne Overlay (gleiche Reihenfolge wie state.itineraries)
    private var pages: List<TransitPlan> = emptyList()
    private var base: List<TransitItinerary> = emptyList()
    /** Alle gefundenen Verbindungen, vor dem Zusammenfassen der Zugteile ([show]); [base] sind die gezeigten daraus. */
    private var found: List<TransitItinerary> = emptyList()
    private var userSelected = false
    private var searchFrom: LatLng? = null
    private var gpsWaitJob: Job? = null
    private var searchJob: Job? = null
    private var overlayJob: Job? = null

    // Begleitung
    private var progress: TransitProgress? = null
    private var activeBase: TransitItinerary? = null
    private var query: TransitQuery? = null
    private var lastFix: TransitFix? = null
    private var lastRefresh: Instant = Instant.EPOCH
    private var refreshFailures = 0
    private var refreshJob: Job? = null
    private var lastPhase: Pair<TransitPhase, Int>? = null
    /** Je Fahrt (Abschnitt): der nächste Halt, bis vor den schon `transitStop` geschrieben ist ([recordPassedStops]). */
    private val stopsRecorded = mutableMapOf<Int, Int>()
    private var lastNotification: Pair<String, String>? = null
    private var arrivedAt: Instant? = null
    private var startedAt: Instant = Instant.EPOCH
    private var plannedArrival: Instant = Instant.EPOCH

    // Fußweg-Führung
    private var walkLeg: Int? = null
    private var walkProgress: RouteProgress? = null
    private var walkJob: Job? = null
    private var walkRetryAt: Instant = Instant.EPOCH
    private val walkAnnounced = mutableSetOf<Pair<LatLng, Int>>()
    /** Gehrichtung aus der Bewegung, über die Neuberechnungen eines Fußwegs hinweg. */
    private var walkCourse = Guidance.WALK.progress.newMovementCourse()
    private var walkReroute = WalkReroute()
    private var walkBeeline = false
    private var walkWalking = false
    /** Gehen oder Fahren auf dem aktuellen Abschnitt ([WalkPace]); [walkResting] = die Fußführung ruht deshalb gerade. */
    private val walkPace = WalkPace()
    private var walkResting = false
    /** Vorläufiger Ausstieg und noch kein anhaltendes Gehen: die Fußführung hält sich zurück ([updateWalk]). */
    private var walkQuiet = false
    private var walkNewRouteSaid: Instant = Instant.EPOCH

    // Neuplanung
    private var replanJob: Job? = null
    private var replanRetryAt: Instant = Instant.EPOCH
    /** Zeitpunkt, zu dem der angetippte Vorschlag ([TransitReplan.accepting]) übernommen wird. */
    private var replanAcceptAt: Instant = Instant.EPOCH
    /** Für den laufenden Aufenthalt zu Fuß ist „ab hier“ schon gesucht ([tick]); im Fahrzeug wieder false. */
    private var replanAfoot = false
    /** Seit wann die Begleitung nicht mehr in einer Fahrt ist (null = in der Fahrt bzw. noch vor der ersten). */
    private var leftRideAt: Instant? = null
    private var replanBase: List<TransitItinerary> = emptyList()
    private var replanQuery: TransitQuery? = null
    private var replanDismissed = false
    /** Grund der laufenden/letzten Neuplanung (null = auf Wunsch): nimmt die Begleitung ihn zurück, verschwindet der Vorschlag. */
    private var replanProblem: TransitReplanReason? = null
    private var replanFailures = 0
    private var replanAutoRetry = false
    private var searchFallbackFailures = 0
    private var lastSearchFallback: Instant = Instant.EPOCH
    private var uncancelRounds = 0
    /** Zurückgenommener Vorschlag samt Grund ([REPLAN_REPEAT_S]). */
    private class Shelved(val reason: TransitReplanReason, val replan: TransitReplan, val base: List<TransitItinerary>, val query: TransitQuery?, val at: Instant)
    private var shelved: Shelved? = null

    /** Knappe Zeilen fürs App-Log (Gerätetest, Debug-Report). Keine Koordinaten, keine Zugangsdaten. */
    private fun log(message: String) = CrashLogger.log("ÖPNV: $message")
    private fun ms(sinceNs: Long) = (System.nanoTime() - sinceNs) / 1_000_000

    /**
     * Overlay mit Zeitlimit und Log-Zeile. null = Zeitlimit: ein hängender Anbieter hält weder die Liste noch die
     * Auffrischung auf (was er bis dahin geliefert hat, liegt im Cache des Overlays für den nächsten Aufruf).
     */
    private suspend fun overlaid(what: String, list: List<TransitItinerary>, firstLeg: Int = 0, withMessages: Boolean = false): RealtimeOverlay.Result? {
        val t0 = System.nanoTime()
        val r = withTimeoutOrNull(overlayTimeoutMs) { overlay.apply(list, clock(), firstLeg, withMessages) }
        log("Overlay $what: ${overlayLog(r, overlayTimeoutMs)}, ${ms(t0)} ms")
        return r
    }
    private var pendingBase: TransitItinerary? = null

    // ---------- Vorschau ----------

    /** Ziel im Modus ÖPNV gewählt: Verbindungen ab jetzt suchen. Ersetzt alles Vorherige. */
    fun open(destination: LatLng, name: String?) {
        close("neues Ziel")
        _state.value = TransitUiState(destination = destination, destinationName = name)
        search()
    }

    /** Abfahrt jetzt / Abfahrt um / Ankunft um: neu suchen. */
    fun setTime(time: TransitTime) {
        if (!_state.value.open || _state.value.companion) return
        _state.update { it.copy(time = time) }
        search()
    }

    /** @param approximate ohne frischen Fix die letzte bekannte Position nehmen (nach [awaitGpsTimeout]) */
    private fun search(approximate: Boolean = false) {
        val st = _state.value
        val to = st.destination ?: return
        searchJob?.cancel()
        overlayJob?.cancel()
        gpsWaitJob?.cancel()
        pages = emptyList()
        base = emptyList()
        userSelected = false
        val fresh = origin()
        val from = fresh ?: lastKnown().takeIf { approximate }
        searchFrom = from
        _state.update {
            it.copy(itineraries = emptyList(), selectedIndex = 0, loading = true, paging = null, canEarlier = false, canLater = false,
                waitingForGps = from == null, approximateOrigin = from != null && fresh == null, detail = false, error = null,
                realtimeSources = emptyList())
        }
        if (from == null) {
            log("Suche wartet auf GPS (letzte Position ${if (lastKnown() != null) "bekannt" else "unbekannt"})")
            // der nächste frische Fix sucht ([onFix]) — kommt keiner, nach kurzer Zeit die letzte bekannte Position
            gpsWaitJob = scope.launch {
                awaitGpsTimeout()
                if (_state.value.waitingForGps && lastKnown() != null) search(approximate = true)
            }
            return
        }
        val q = TransitQuery(from, to, st.time)
        val t0 = System.nanoTime()
        log("Suche ${st.time.javaClass.simpleName}, Start: ${if (fresh != null) "frischer Fix" else "letzte bekannte Position"}")
        searchJob = scope.launch {
            when (val r = repo.plan(q)) {
                is TransitResult.Ok -> {
                    log("Suche: ${r.value.itineraries.size} Verbindungen in ${ms(t0)} ms")
                    showPages(listOf(r.value))
                }
                is TransitResult.Error -> {
                    log("Suche fehlgeschlagen nach ${ms(t0)} ms: ${r.kind}${if (r.kind == TransitResult.Kind.HTTP) " ${r.detail}" else ""}")
                    _state.update { it.copy(loading = false, error = r.userMessage) }
                }
            }
        }
    }

    fun earlier() = page(TransitPaging.EARLIER)
    fun later() = page(TransitPaging.LATER)

    private fun page(dir: TransitPaging) {
        val st = _state.value
        if (st.loading || st.paging != null || st.companion || pages.isEmpty()) return
        _state.update { it.copy(paging = dir, error = null) }
        val t0 = System.nanoTime()
        searchJob = scope.launch {
            val earlier = dir == TransitPaging.EARLIER
            val r = if (earlier) repo.earlier(pages.first()) else repo.later(pages.last())
            log("Blättern $dir: " + (if (r is TransitResult.Ok) "${r.value.itineraries.size} Verbindungen" else "${(r as TransitResult.Error).kind}") + " in ${ms(t0)} ms")
            when (r) {
                is TransitResult.Ok -> showPages(if (earlier) listOf(r.value) + pages else pages + r.value)
                is TransitResult.Error -> _state.update {
                    it.copy(paging = null, error = if (r.kind != TransitResult.Kind.NO_RESULTS) r.userMessage
                        else if (earlier) "Keine früheren Verbindungen" else "Keine späteren Verbindungen")
                }
            }
        }
    }

    private fun showPages(newPages: List<TransitPlan>) {
        pages = newPages
        // Blättern liefert dieselbe Fahrt teils nochmal: einmal zeigen
        val all = newPages.flatMap { it.itineraries }
            .distinctBy { it.transitLegs.map { l -> Triple(l.tripId, l.from.name, l.to.name) }.ifEmpty { it.startTime } }
            .sortedBy { it.startTime }
        found = all
        // Die Liste steht sofort mit Fahrplandaten; die Echtzeit der Anbieter kommt nach und wird eingeblendet.
        // Schon gezeigte Verbindungen behalten ihr Overlay (Ausfall-Kennzeichen), bis die neue Antwort da ist.
        val known = _state.value.itineraries
        show(all, all.map { b -> known.firstOrNull { it.sameConnectionAs(b) && it.startTime == b.startTime } ?: b }, _state.value.realtimeSources)
        if (base.size < all.size) log("${all.size - base.size} Zugteil-Dubletten zusammengefasst")
        overlayJob?.cancel()
        overlayJob = scope.launch {
            var r = overlaid("Liste", all)
            if (r == null && found === all) {
                // Zeitlimit: Hinweis zeigen und einmal nachfassen — was die Anbieter inzwischen geliefert haben, liegt im
                // Cache des Overlays und kommt mit dem zweiten Versuch an
                _state.update { it.copy(realtimeUnavailable = true) }
                r = overlaid("Liste, 2. Versuch", all)
            }
            if (r != null && found === all) show(all, r.itineraries, r.sources)
        }
    }

    /**
     * [live] (= [all] mit Echtzeit, gleiche Reihenfolge) zeigen. Gekuppelte Zugteile werden erst hier zusammengefasst, mit
     * den Live-Daten: fällt einer von zweien aus, bleibt der andere ([mergeTwins]).
     */
    private fun show(all: List<TransitItinerary>, live: List<TransitItinerary>, sources: List<String>) {
        val shown = mergeTwins(live).sortedBy { it.startTime }
        base = shown.map { s -> all[live.indexOfFirst { it === s }] }
        publish(shown, sources)
    }

    /** [list] zeigen (gleiche Reihenfolge wie [base]); die Auswahl bleibt, außer sie fällt aus und war nicht selbst getippt. */
    private fun publish(list: List<TransitItinerary>, sources: List<String>) {
        val keep = _state.value.selected?.let { k -> list.indexOfFirst { it.sameConnectionAs(k) && it.startTime == k.startTime } }
            ?.takeIf { it >= 0 && (userSelected || !list[it].isCancelled) }
        _state.update {
            it.copy(itineraries = list, selectedIndex = keep ?: list.indexOfFirst { i -> !i.isCancelled }.coerceAtLeast(0),
                loading = false, paging = null, error = null, realtimeSources = sources, realtimeUnavailable = false,
                canEarlier = pages.firstOrNull()?.previousPageCursor != null, canLater = pages.lastOrNull()?.nextPageCursor != null)
        }
    }

    fun select(index: Int) {
        if (index !in _state.value.itineraries.indices || _state.value.companion) return
        userSelected = true
        _state.update { it.copy(selectedIndex = index) }
    }

    /** Zeitleiste der gewählten Verbindung öffnen (zweiter Tipp auf die Karte); lädt die Meldungen zur Linie nach. */
    fun openDetail() {
        val st = _state.value
        if (st.selected == null || st.companion) return
        _state.update { it.copy(detail = true) }
        loadMessages()
    }

    /** Zurück zur Liste („Alle Verbindungen“, Zurück-Taste). */
    fun closeDetail() = _state.update { it.copy(detail = false) }

    /** Meldungen zur Linie für die gewählte Verbindung (Overlay, [RealtimeOverlay.MESSAGES_TTL_S] im Cache). */
    private fun loadMessages() {
        val i = _state.value.selectedIndex
        val b = base.getOrNull(i) ?: return
        scope.launch {
            val r = overlaid("Zeitleiste", listOf(b), withMessages = true) ?: return@launch
            if (base.getOrNull(i) === b && !_state.value.companion) {
                _state.update { st -> st.copy(itineraries = st.itineraries.toMutableList().also { it[i] = r.itineraries[0] }) }
            }
        }
    }

    // ---------- Begleitung ----------

    /** „Begleitung starten“ für die gewählte Verbindung. false = nichts gewählt oder sie fällt aus. */
    fun start(): Boolean {
        val st = _state.value
        val chosen = st.selected?.takeIf { !it.isCancelled && !st.companion } ?: return false
        val dest = st.destination ?: return false
        val b = base.getOrNull(st.selectedIndex) ?: return false
        searchJob?.cancel()
        overlayJob?.cancel()
        query = pages.firstOrNull()?.query
        startedAt = clock()
        plannedArrival = chosen.endTime
        fx.companionStarted(dest, st.destinationName)
        begin(b, chosen, "start")
        return true
    }

    private fun begin(baseItinerary: TransitItinerary, shown: TransitItinerary, reason: String) {
        refreshJob?.cancel()
        replanJob?.cancel()
        clearWalk()
        activeBase = baseItinerary
        progress = TransitProgress(shown)
        lastRefresh = clock()
        refreshFailures = 0
        lastPhase = null
        stopsRecorded.clear()
        walkPace.reset()
        walkResting = false
        arrivedAt = null
        replanDismissed = false
        replanProblem = null
        replanFailures = 0
        replanAutoRetry = false
        replanAfoot = false
        leftRideAt = null
        searchFallbackFailures = 0
        lastSearchFallback = Instant.EPOCH
        uncancelRounds = 0
        shelved = null
        pendingBase = null
        replanBase = emptyList()
        log("Begleitung ($reason): ${summary(shown)}, ${shown.legs.size} Abschnitte")
        // mit Halte-Koordinaten und Geometrie der Abschnitte: ohne sie ist eine Fahrt nur indirekt auswertbar
        fx.record("transitSelected", summary(shown), mapOf("reason" to reason, "legs" to TripFormat.transitLegs(shown)))
        _state.update { it.copy(active = shown, guidance = null, walk = null, replan = null, detail = false, arrival = null) }
        tick()
    }

    /**
     * GPS-Fix, und zwar JEDER: [fix] roh — Genauigkeit und Alter bewertet [TransitProgress] selbst. Der Glätter der
     * Karte verwirft Sprünge über 250 km/h (im ICE fast alles), ungenaue Fixes und den ersten nach dem Tunnel; darum
     * hängt die Begleitung nicht an ihm. [smoothed] ist dessen Ergebnis für die Fußweg-Führung, null = verworfen.
     * In der Vorschau startet der erste frische Fix die wartende Suche.
     */
    fun onFix(fix: TransitFix, smoothed: LatLng? = fix.position) {
        val st = _state.value
        if (!st.open || st.finished) return
        lastFix = fix
        if (progress == null) {
            val fresh = origin() ?: return
            val from = searchFrom
            if (st.waitingForGps || st.approximateOrigin && from != null && fresh.distanceTo(from) > APPROX_RESEARCH_M) search()
            else if (st.approximateOrigin) _state.update { it.copy(approximateOrigin = false) }
            return
        }
        if (fix.accuracyM == null || fix.accuracyM <= RouteProgress.GOOD_FIX_ACCURACY_M) walkPace.update(fix.speedMs, clock())
        if (smoothed != null) walkProgress?.let {
            it.update(smoothed, null, fix.speedMs, fix.accuracyM, clock().toEpochMilli())
            TripRecorder.progress(it)
        }
        tick()
    }

    /** 1-s-Takt während der Begleitung: ohne GPS (U-Bahn) läuft die Schätzung nach Fahrplan weiter. */
    fun tick() {
        val p = progress ?: return
        val now = clock()
        val walkRestM = walkProgress?.remainingM  // vor updateWalk: am Ziel räumt es die Fußroute ab
        val g = p.update(now, lastFix)
        for (a in g.announcements) {
            log("Ansage${if (a.urgent) " (dringend)" else ""} ${a.key}: ${a.text}")
            fx.record("transitAnnounce", a.text, mapOf("key" to a.key, "urgent" to a.urgent))
            fx.speak(a.text, a.urgent)
        }
        recordPassedStops(g, now)
        if (lastPhase != g.phase to g.legIndex) {
            // Ausstieg zurückgenommen: die Fußroute fällt unten weg ([updateWalk] → [clearWalk], auch eine laufende Anfrage
            // und damit jede Ansage dazu), die Karte zeigt wieder die Verbindung
            if (rideResumed(lastPhase, g)) log("Zurück in der Fahrt (Abschnitt ${g.legIndex}): Fußführung verworfen")
            if (g.phase == TransitPhase.RIDE) leftRideAt = null else if (lastPhase?.first == TransitPhase.RIDE) leftRideAt = now
            lastPhase = g.phase to g.legIndex
            walkPace.reset()
            log("Phase ${g.phase}, Abschnitt ${g.legIndex} ${g.transitLeg?.lineLabel.orEmpty()}${if (g.estimating) " (ohne GPS, nach Fahrplan)" else ""}")
            fx.record("transitPhase", g.phase.name, mapOf("leg" to g.legIndex, "line" to g.transitLeg?.lineLabel, "estimating" to g.estimating,
                "toDepartureS" to g.secondsToDeparture, "toAlightS" to g.secondsToAlight))
        }
        _state.update { it.copy(active = p.itinerary, guidance = g) }
        updateWalk(g, now)
        // nach updateWalk: Panel und Benachrichtigung zeigen auf Fußwegen den Rest der Fußroute dieses Abschnitts
        val t = companionTexts(g, _state.value.walk)
        val note = t.action to listOfNotNull(t.countdown, t.countdownLabel).joinToString(" ")
        if (note != lastNotification) {
            lastNotification = note
            fx.notify(note.first, note.second)
        }

        if (g.phase == TransitPhase.ARRIVED) {
            val since = arrivedAt ?: now.also { arrivedAt = it; onArrived(p, g, it, walkRestM) }
            if (now.epochSecond - since.epochSecond >= ARRIVED_LINGER_S) finish()
            return
        }
        _state.value.replan?.accepting?.let { i -> if (!now.isBefore(replanAcceptAt)) { commitReplan(i); return } }
        pendingBase?.let { nb ->
            // übernommene neue Verbindung: gilt, sobald die laufende Fahrt zu Ende ist — schon beim vorläufigen Ausstieg
            // ([TransitAlight.PROVISIONAL]): am Umsteigepunkt zählt jede Minute, und wer sitzen bleibt, hätte den Umstieg
            // in beiden Fällen verpasst
            if (g.phase != TransitPhase.RIDE) { query = replanQuery; begin(nb, _state.value.replan?.pending ?: nb, "replan") }
            return
        }
        if (g.replanReason != null) {
            replanProblem = g.replanReason
            val r = _state.value.replan
            val s = shelved
            // „Ab hier“ (falsche Fahrt, Ausstieg verpasst) nach dem Aussteigen: Vorschläge aus dem Fahrzeug beginnen
            // dort, wo es bei der Suche war — einmal neu suchen ab der Position zu Fuß, das ersetzt sie. Aber erst, wenn
            // der Ausstieg gesichert ist (bestätigt, man geht seither, oder [REPLAN_AFOOT_WAIT_S] sind ohne Zurücknahme
            // vergangen): ein Halt, den die Begleitung vorläufig für einen Ausstieg hält, löst weder Suche noch Ansage aus.
            // Fährt man weiter, gilt das alles für den nächsten Ausstieg von vorn. Nicht, wenn der Nutzer geschlossen hat
            // oder gerade einen Vorschlag übernimmt.
            val riding = inVehicle(g)
            if (riding) replanAfoot = false
            if (g.replanReason.fromHere && !riding && !replanAfoot) {
                // unterwegs ausgestiegen: nur bestätigt — Gehen und Warten belegen dort nichts, im Schritttempo rollt auch
                // ein Fahrzeug
                val settled = if (g.replanReason == TransitReplanReason.LEFT_EARLY) g.alight == TransitAlight.CONFIRMED
                    else g.alight != TransitAlight.PROVISIONAL || walkPace.walked ||
                        leftRideAt?.let { now.epochSecond - it.epochSecond >= REPLAN_AFOOT_WAIT_S } == true
                if (settled && !replanDismissed && r?.accepting == null) {
                    replanJob?.cancel()
                    log("Neuplanung: ausgestiegen, Suche ab der aktuellen Position")
                    searchReplan(g, now)
                }
            } else if (r == null && !replanDismissed && s != null && s.reason == g.replanReason && now.epochSecond - s.at.epochSecond < REPLAN_REPEAT_S) {
                // derselbe Grund kurz nach der Entwarnung wieder (Anbieter widersprechen sich, GPS pendelt): der alte
                // Vorschlag kommt zurück, ohne neue Suche und ohne neue Ansage
                // ponytail: die Vorschläge sind bis zu 5 min alt (bei „falsche Fahrt“ ab der Position von vorhin); „Erneut suchen“ per Tipp
                shelved = null
                replanBase = s.base
                replanQuery = s.query
                log("Neuplanung: ${s.reason} wieder da, alter Vorschlag ohne neue Suche")
                _state.update { it.copy(replan = s.replan) }
            }
            // einmal suchen; nach einem Fehler von selbst erst wieder, wenn der (wachsende) Abstand um ist
            else if (!replanDismissed && (r == null || r.error != null && replanAutoRetry && !now.isBefore(replanRetryAt))) searchReplan(g, now)
        } else if (replanProblem != null) {
            withdrawReplan(g, now)
        }
        // zuletzt (die Auffrischung ruft tick() erneut): läuft auch nach Ausfall/„verpasst“ und nach dem Schließen des
        // Vorschlags weiter — sonst würde ein falscher Ausfall nie korrigiert, und wer bleibt, führe ohne Live-Daten
        maybeRefresh(p, g, now)
    }

    /**
     * Fahrtenschreiber und Log: je passiertem Zwischenhalt ein Ereignis `transitStop` (Zeit, Halt, per GPS oder nach
     * Fahrplan geschätzt, Abstand des Fixes zum Halt). Der Einstieg steht im Phasenwechsel zu RIDE, der Ausstieg im
     * Wechsel danach. Erkennt die Begleitung mehrere Halte auf einmal (Einstieg erst unterwegs bemerkt), bekommen sie
     * dieselbe Zeit — `batch` > 1 kennzeichnet das. Jeder Halt genau einmal, auch wenn die Begleitung die Fahrt
     * zwischendurch verlässt und wieder aufnimmt (Einstieg oder Ausstieg zurückgenommen).
     */
    private fun recordPassedStops(g: TransitGuidance, now: Instant) {
        val next = g.nextStopIndex?.takeIf { g.phase == TransitPhase.RIDE } ?: return
        val first = stopsRecorded[g.legIndex] ?: 1
        if (next <= first) return
        stopsRecorded[g.legIndex] = next
        val stops = g.currentLeg.allStops
        val fix = goodFix(now)
        for (i in first until next) {
            val s = stops[i]
            log("Halt $i/${stops.lastIndex} passiert: ${s.name} (${if (g.estimating) "geschätzt" else "GPS"})")
            fx.record("transitStop", s.name, mapOf(
                "leg" to g.legIndex, "line" to g.currentLeg.lineLabel, "index" to i, "of" to stops.lastIndex, "at" to now.toString(),
                "byGps" to !g.estimating, "batch" to next - first, "planned" to (s.scheduledDeparture ?: s.scheduledArrival)?.toString(),
                "expected" to s.time?.toString(), "distM" to fix?.position?.distanceTo(s.position), "speedMs" to fix?.speedMs
            ))
        }
    }

    /**
     * Die Begleitung nimmt „verpasst“, Ausfall oder „falsche Fahrt“ zurück (doch eingestiegen, Anbieter korrigiert sich):
     * Vorschlag weg, laufende Suche abbrechen, Wiederholung zurücksetzen.
     */
    private fun withdrawReplan(g: TransitGuidance, now: Instant) {
        val was = replanProblem
        replanProblem = null
        if (pendingBase != null) return  // schon für eine neue Verbindung entschieden: die Wahl bleibt (✕ nimmt sie zurück)
        val shown = _state.value.replan
        if (was != null && shown != null && shown.options.isNotEmpty()) shelved = Shelved(was, shown.copy(accepting = null), replanBase, replanQuery, now)
        replanJob?.cancel()
        replanDismissed = false
        replanFailures = 0
        replanAutoRetry = false
        log("Neuplanung zurückgenommen: $was gilt nicht mehr")
        fx.record("transitReplan", was?.name, mapOf("action" to "withdrawn"))
        _state.update { it.copy(replan = null) }
        // „doch eingestiegen“ sagt TransitProgress selbst an; die anderen Rücknahmen sonst niemand. Nach „Du bist offenbar
        // nicht in der …“ steigt sonst aus der richtigen Bahn aus, wer das Handy in der Tasche hat — darum dringend.
        val leg = g.currentLeg
        val text = when (was) {
            TransitReplanReason.CANCELLED -> "Entwarnung: Die Verbindung fährt doch wie geplant."
            TransitReplanReason.WRONG_TRIP -> if (g.phase != TransitPhase.RIDE) null else
                "Doch richtig: Du bist ${if (leg.mode.accusative == "den") "im" else "in der"} ${leg.lineLabel}."
            else -> null
        } ?: return
        log("Ansage Rücknahme $was: $text")
        fx.speak(text, was == TransitReplanReason.WRONG_TRIP)
    }

    /**
     * Live-Daten der Verbindung im Takt von [TransitProgress.refreshIntervalMs] (dessen Ruhe bei „verpasst“/Ausfall gilt
     * hier nicht, siehe [tick]). Weg: `refresh-itinerary`; liefert das die Verbindung nicht, selten die Suche
     * ([SEARCH_FALLBACK_MIN_S]); sonst nur das Overlay auf dem bisherigen Stand. Overlay nur für noch nicht bestiegene
     * Fahrten — die Zeiten der laufenden Fahrt behält [TransitProgress.updateItinerary].
     */
    private fun maybeRefresh(p: TransitProgress, g: TransitGuidance, now: Instant) {
        if (refreshJob?.isActive == true) return
        val interval = TransitProgress.refreshIntervalMs(g.copy(replanSuggested = false, replanReason = null), refreshFailures) ?: return
        if (now.toEpochMilli() - lastRefresh.toEpochMilli() < interval) return
        lastRefresh = now
        val b = activeBase ?: return
        val q = query ?: return
        val firstOpen = if (g.phase == TransitPhase.RIDE) g.legIndex + 1 else g.legIndex
        refreshJob = scope.launch {
            val t0 = System.nanoTime()
            var via = "refresh-itinerary"
            var r = repo.refreshById(b)
            if (r is TransitResult.Error && !r.offline) {
                if (searchFallbackFailures < MAX_SEARCH_FALLBACK_FAILURES && now.epochSecond - lastSearchFallback.epochSecond >= SEARCH_FALLBACK_MIN_S) {
                    via = "Suche"
                    lastSearchFallback = now
                    r = repo.refreshBySearch(q, b)
                    if (r is TransitResult.Ok) searchFallbackFailures = 0 else if (!(r as TransitResult.Error).offline) searchFallbackFailures++
                } else via = "nur Overlay"
            }
            if (progress !== p) return@launch
            val fresh = (r as? TransitResult.Ok)?.value
            // Transitous gescheitert: alte Daten weiter, das Overlay kann trotzdem einen Ausfall melden
            val src = fresh ?: b
            val o = overlaid("Auffrischung", listOf(src), firstLeg = firstOpen, withMessages = true)
            if (progress !== p) return@launch
            // Ein Ausfall, den nur ein Anbieter gemeldet hat, bleibt stehen, solange der Anbieter zu dieser Fahrt gerade
            // nichts sagt (Zeitlimit, Fehler, Pause) — erst seine ausdrückliche Korrektur nimmt ihn zurück.
            val result = o?.itineraries?.get(0) ?: src
            val old = p.itinerary
            val next = if (result.legs.size != old.legs.size || b.legs.size != old.legs.size) result else result.copy(legs = result.legs.mapIndexed { i, l ->
                if (l === src.legs[i] && !l.isCancelled && old.legs[i].isCancelled && !b.legs[i].isCancelled && old.legs[i].tripId == l.tripId) l.copy(cancelled = true) else l
            })
            val clears = next.legs.size == old.legs.size && next.legs.indices.any { old.legs[it].isCancelled && !next.legs[it].isCancelled }
            uncancelRounds = if (clears) uncancelRounds + 1 else 0
            val settled = if (!clears || uncancelRounds >= UNCANCEL_ROUNDS) next else {
                log("Ausfall nicht mehr gemeldet (Runde $uncancelRounds von $UNCANCEL_ROUNDS): bleibt bis zur Bestätigung")
                next.copy(legs = next.legs.mapIndexed { i, l -> if (old.legs[i].isCancelled && !l.isCancelled) l.copy(cancelled = true) else l })
            }
            val taken = p.updateItinerary(settled)
            if (!taken) log("Auffrischung verworfen: andere Verbindung (${next.legs.size} statt ${old.legs.size} Abschnitte, ${next.transitLegs.size} statt ${old.transitLegs.size} Fahrten)")
            if (fresh != null && taken) activeBase = fresh
            // nur ohne Netz den Takt strecken; liefert Transitous die Verbindung nicht, läuft das Overlay im normalen Takt weiter
            if ((r as? TransitResult.Error)?.offline == true) refreshFailures++ else refreshFailures = 0
            log("Auffrischung über $via: ${if (fresh != null && taken) "ok" else (r as? TransitResult.Error)?.kind ?: "verworfen"} in ${ms(t0)} ms")
            val shown = p.itinerary
            fx.record("transitRefresh", (r as? TransitResult.Error)?.kind?.name, mapOf(
                "ok" to (fresh != null && taken), "via" to via, "overlay" to o?.sources.orEmpty().joinToString(","), "overlayStats" to o?.summary(), "failures" to refreshFailures,
                "delaysS" to JSONArray(shown.transitLegs.map { it.departureDelaySec }), "live" to JSONArray(shown.transitLegs.map { it.isLive }),
                "cancelled" to JSONArray(shown.transitLegs.map { it.isCancelled })
            ))
            tick()
        }
    }

    // ---------- Fußweg-Führung ----------

    /**
     * Fußwege (zur Haltestelle, Umstieg im Freien, zum Ziel) mit der Führung des Fuß-Modus: Route zum Ende des Abschnitts,
     * Abbiege-Ansagen über [dueAnnouncement] mit [Guidance.WALK]. Nur mit brauchbarem GPS (unter der Erde keine Anfrage).
     * Die Zeit überwacht weiter [TransitProgress] („Geh jetzt los“, „Beeil dich“).
     *
     * - Gesprochen wird nur, während man geht ([WalkPace.isWalking]): nicht bei Fahrtempo, nicht kurz danach (bremsendes
     *   Fahrzeug, [WalkPace.settled]) und nicht im Stand. Wer
     *   kurz vor einer Abbiegung gestanden hat und losgeht, hört sie gleich als „Gleich …“ — er schneidet die Ecke oft,
     *   und die Route kommt dann nie auf die letzte Schwelle heran.
     * - Bei Fahrtempo ([WalkPace.isFast]) gibt es außerdem keine Routen-Anfrage, kein „Neue Route“ und keine Ankunft
     *   aus der Fußführung: wer nach einem irrtümlich erkannten Ausstieg weiterfährt, bekäme sonst im Takt neue Fußrouten
     *   und im Vorbeifahren „Ziel erreicht“. Hält das Fahrtempo an ([WalkPace.riding]), ruht die Fußführung ganz — die
     *   Fußroute fällt weg, Panel und Karte zeigen wieder die Verbindung —, bis man wieder geht; dann beginnt sie mit einer
     *   frischen Route ab der aktuellen Position.
     * - Route verlassen: neue Route in Gehrichtung bzw. Luftlinie statt immer neuer Wege zurück ([WalkReroute]), dazu
     *   einmal „Neue Route“ — bzw. „Bitte umkehren“, wenn die übernommene Route gegen die Gehrichtung beginnt. Einer
     *   Route gegen die Gehrichtung folgt man erkennbar nicht: [RouteProgress] rastet mit [walkCourse] dort nicht ein,
     *   und auf einem Querstück gilt [followsRoute] — keine Abbiege-Ansagen für sie.
     * - Ziel: Ankunft nach den Fuß-Regeln auf der Fußroute ([hasArrived]) an [TransitProgress.walkGuideArrived].
     * - Vorläufiger Ausstieg ([TransitAlight.PROVISIONAL], das Fahrzeug kann nur gehalten haben): die Fußroute wird
     *   geladen und gezeigt, aber es gibt keine Neuberechnung, kein „Neue Route“ und keine Abbiege-Ansagen, und die
     *   Ankunft nur im Gehtempo — bis der Ausstieg bestätigt ist oder man [WalkPace.RESUME_S] am Stück geht (so lange
     *   rollt kein Fahrzeug im Schritttempo; wer wirklich ausgestiegen ist, soll die erste Abbiegung nicht verpassen).
     * - Verlässt die Begleitung den Fußabschnitt wieder (Ausstieg zurückgenommen, [rideResumed]), räumt [clearWalk] ab:
     *   Route, Ansage-Merker und laufende Anfrage; die Karte zeigt wieder die Verbindung.
     */
    private fun updateWalk(g: TransitGuidance, now: Instant) {
        val leg = g.currentLeg
        val wanted = !leg.isTransit && g.phase != TransitPhase.ARRIVED &&
            (leg.distanceM ?: leg.from.position.distanceTo(leg.to.position)) >= WALK_GUIDE_MIN_M
        if (!wanted) { walkResting = false; clearWalk(); return }
        if (walkPace.riding != walkResting) {
            walkResting = walkPace.riding
            log("Fußführung Abschnitt ${g.legIndex}: ${if (walkResting) "ruht (anhaltendes Fahrtempo)" else "wieder aktiv (Gehtempo)"}")
            fx.record("transitWalk", if (walkResting) "rest" else "resume", mapOf("leg" to g.legIndex))
        }
        if (walkResting) { clearWalk(); return }
        if (walkLeg != g.legIndex) {
            clearWalk()
            walkLeg = g.legIndex
            walkCourse = Guidance.WALK.progress.newMovementCourse()
            walkReroute = WalkReroute()
            walkBeeline = false
            walkWalking = false
        }
        val fix = goodFix(now)
        val old = walkProgress
        val fast = WalkPace.isFast(fix?.speedMs)
        val provisional = g.alight == TransitAlight.PROVISIONAL
        walkQuiet = provisional && !walkPace.walked
        // auf der Luftlinie weiter nachfragen, auch wenn man zufällig auf ihr läuft
        if ((old == null || (old.offRoute || walkBeeline) && !walkQuiet) && walkJob?.isActive != true && !now.isBefore(walkRetryAt) && fix != null && !fast) {
            requestWalkRoute(fix.position, leg.to.position, g.legIndex, now, reroute = old != null)
        }
        val wp = walkProgress ?: return  // erst jetzt lesen: die Antwort kann schon da sein
        val toEnd = fix?.position?.distanceTo(leg.to.position)
        val steps = wp.route.steps
        val walking = WalkPace.isWalking(fix?.speedMs) && walkPace.settled(now)
        // wirkt nur auf dem letzten Fußweg; beim vorläufigen Ausstieg nur, wenn man wirklich geht (ein Fix mit Gehtempo)
        if (toEnd != null && !fast && (!provisional || walking && fix?.speedMs != null) && hasArrived(wp, toEnd, Guidance.WALK)) progress?.walkGuideArrived()
        val resumed = walking && !walkQuiet && !walkWalking
        walkWalking = walking && !walkQuiet
        val following = wp.matched && followsRoute(walkCourse.courseDeg, wp.bearingDeg)
        if (following && walking && !walkQuiet) {
            val last = Guidance.WALK.announceM!!.min().toDouble()
            // beim Losgehen: was ohnehin „Gleich …“ hieße ([announcementText]: unter dem 1,5-Fachen), jetzt sagen
            val distance = { i: Int -> wp.distanceToStep(i).let { if (resumed && it < last * 1.5) min(it, last) else it } }
            dueAnnouncement(steps, wp.stepIndex, distance, walkAnnounced, Guidance.WALK)?.let { fx.speak(it.text, false) }
        }
        val next = (wp.stepIndex + 1 until steps.size).firstOrNull { steps[it].isRelevantManeuver() }
            ?.takeIf { following && steps[it].maneuver.type != "arrive" }
        val remaining = toEnd?.takeIf { walkBeeline } ?: wp.remainingM
        val guide = WalkGuide(wp.route, next?.let { steps[it].toGermanInstruction() }, next?.let(wp::distanceToStep) ?: remaining, remaining, walkBeeline)
        _state.update { it.copy(walk = guide) }
    }

    private fun requestWalkRoute(from: LatLng, to: LatLng, legIndex: Int, now: Instant, reroute: Boolean) {
        walkRetryAt = now.plusSeconds(WALK_RETRY_S)
        val course = walkCourse.recentCourseDeg?.toFloat()?.takeIf { reroute }
        walkJob = scope.launch {
            val routes = walkRouter(from, to, course)?.filter { it.geometry.size >= 2 }?.takeIf { it.isNotEmpty() }
            if (walkLeg != legIndex || progress == null) return@launch
            val chosen = routes?.let { if (reroute) walkReroute.choose(it, course, clock().toEpochMilli()) else it.first() }
            val what = if (!reroute) "route" else if (routes != null && chosen == null) "beeline" else "recalc"
            log("Fußroute Abschnitt $legIndex${if (reroute) " (neu nach Verlassen, Gehrichtung ${course?.toInt() ?: "-"}°)" else ""}: " + when {
                routes == null -> "keine Route"
                chosen == null -> "${routes.size} Route(n) nur zurück und nicht kürzer (${routes[0].distance.toInt()} m) — Luftlinie"
                else -> "${chosen.distance.toInt()} m, ${chosen.steps.size} Schritte (Kandidat ${routes.indexOf(chosen) + 1} von ${routes.size})"
            })
            fx.record("transitWalk", what, mapOf("leg" to legIndex, "ok" to (routes != null), "distance" to (chosen ?: routes?.get(0))?.distance,
                "course" to course, "candidates" to routes?.size, "chosen" to chosen?.let(routes!!::indexOf)))
            if (routes == null) { walkRetryAt = clock().plusSeconds(WALK_FAIL_RETRY_S); return@launch }
            val route = (chosen ?: beelineRoute(from, to)).copy(alternatives = emptyList())
            walkBeeline = chosen == null
            if (walkBeeline) walkRetryAt = clock().plusMillis(WalkReroute.BEELINE_RETRY_MS)
            // nicht bei Fahrtempo (die Antwort kann eintreffen, wenn man schon wieder fährt)
            else if (reroute && !walkQuiet && !WalkPace.isFast(lastFix?.speedMs) && clock().epochSecond - walkNewRouteSaid.epochSecond >= WALK_NEW_ROUTE_SAY_S) {
                walkNewRouteSaid = clock()
                // die eine Rückführ-Route, die [WalkReroute] übernimmt: ohne Hinweis liefe man weiter von ihr weg
                fx.speak(if (course != null && !route.startsAlong(course)) "Bitte umkehren" else "Neue Route", false)
            }
            walkAnnounced.retainAll { a -> route.steps.any { it.maneuver.location == a.first } }
            val wp = RouteProgress(route, Guidance.WALK.progress, movement = walkCourse)
            walkProgress = wp
            TripRecorder.routeActivated(if (!reroute) "transitWalk" else if (walkBeeline) "transitWalkBeeline" else "transitWalkRecalc", route)
            _state.update { it.copy(walk = WalkGuide(route, null, wp.remainingM, wp.remainingM, walkBeeline)) }
        }
    }

    private fun clearWalk() {
        if (walkLeg == null && walkProgress == null) return
        walkJob?.cancel()
        walkLeg = null
        walkProgress = null
        walkRetryAt = Instant.EPOCH
        walkAnnounced.clear()
        _state.update { it.copy(walk = null) }
    }

    private fun goodFix(now: Instant): TransitFix? = lastFix?.takeIf {
        (it.accuracyM == null || it.accuracyM <= RouteProgress.GOOD_FIX_ACCURACY_M) &&
            now.epochSecond - it.time.epochSecond <= TransitProgress.FIX_MAX_AGE_S
    }

    // ---------- Neuplanung ----------

    /** Button „Neue Verbindung“ (Anschluss gefährdet/verpasst, Ausfall) bzw. „Erneut suchen“. */
    fun replan() {
        val g = _state.value.guidance ?: return
        replanDismissed = false
        replanFailures = 0
        searchReplan(g, clock())
    }

    /**
     * Neue Verbindungen zum selben Ziel suchen und vorschlagen — kein stilles Umplanen, übernommen wird per Tipp
     * ([acceptReplan]). Start: aktuelle Position; aus der laufenden Fahrt der geplante Ausstieg zur erwarteten Ankunft
     * dort — außer man sitzt in der falschen Fahrt oder ist am Ausstieg sitzen geblieben (dann ab hier, jetzt); ohne GPS
     * die Haltestelle, an der man steht.
     */
    /**
     * Noch im Fahrzeug? In der Fahrt — oder vor dem Einstieg in ein anderes Fahrzeug geraten (falsche Fahrt ohne
     * Ausstieg) und seither nicht wieder gegangen: auch dann beginnen Vorschläge dort, wo das Fahrzeug bei der Suche
     * war, und es wird nach dem Aussteigen einmal neu gesucht.
     */
    private fun inVehicle(g: TransitGuidance) = g.phase == TransitPhase.RIDE ||
        g.replanReason == TransitReplanReason.WRONG_TRIP && g.alight == null && !walkPace.walked

    private fun searchReplan(g: TransitGuidance, now: Instant) {
        if (replanJob?.isActive == true) return
        val p = progress ?: return
        val to = _state.value.destination ?: return
        val reason = g.replanReason
        val fromRide = g.phase == TransitPhase.RIDE && !reason.fromHere
        // „ab hier“ ohne Empfang: der letzte bekannte Ort ist näher an der Wahrheit als ein Halt des verlassenen Plans
        val from = if (fromRide) g.currentLeg.to.position
            else goodFix(now)?.position ?: lastFix?.position?.takeIf { reason.fromHere }
                ?: (if (g.currentLeg.isTransit) g.currentLeg.from else g.currentLeg.to).position
        val time = if (fromRide) TransitTime.DepartAt(now.plusSeconds((g.secondsToAlight ?: 0L).coerceAtLeast(0) + REPLAN_ALIGHT_BUFFER_S)) else TransitTime.Now
        val q = TransitQuery(from, to, time)
        val t0 = System.nanoTime()
        replanAfoot = !inVehicle(g)
        _state.update { it.copy(replan = TransitReplan(loading = true)) }
        replanJob = scope.launch {
            val r = repo.plan(q)
            if (progress !== p) return@launch
            if (r !is TransitResult.Ok) {
                val e = r as TransitResult.Error
                // „keine Verbindung“ bleibt so, bis jemand „Erneut suchen“ tippt; Netz-/Dienstfehler mit wachsendem Abstand
                replanAutoRetry = e.kind != TransitResult.Kind.NO_RESULTS
                val waitS = min(REPLAN_RETRY_S shl replanFailures.coerceAtMost(4), REPLAN_RETRY_MAX_S)
                replanFailures++
                replanRetryAt = clock().plusSeconds(waitS)
                log("Neuplanung (${reason ?: "auf Wunsch"}) fehlgeschlagen nach ${ms(t0)} ms: ${e.kind}" +
                    if (replanAutoRetry) ", nächster Versuch in $waitS s" else ", keine Wiederholung von selbst")
                fx.record("transitReplan", e.userMessage, mapOf("action" to "failed", "kind" to e.kind.name, "retryInS" to waitS.takeIf { replanAutoRetry }))
                _state.update { it.copy(replan = TransitReplan(error = e.userMessage)) }
                return@launch
            }
            val found = r.value.itineraries
            val live = overlaid("Neuplanung", found)?.itineraries ?: found
            if (progress !== p) return@launch
            // Zugteile erst mit den Live-Daten zusammenfassen: fällt der eine aus, bleibt der andere als Vorschlag
            val options = mergeTwins(live).filter { !it.isCancelled && !it.sameConnectionAs(p.itinerary) }.take(REPLAN_OPTIONS)
            // gleiche Reihenfolge in replanBase (ohne Overlay, fürs Auffrischen) und options (mit)
            replanBase = options.map { o -> found[live.indexOfFirst { it === o }] }
            replanQuery = q
            replanFailures = 0
            replanAutoRetry = false  // auch ohne Treffer: „keine andere Verbindung“ wird nicht von selbst wiederholt
            log("Neuplanung (${reason ?: "auf Wunsch"}): ${options.size} Vorschläge aus ${found.size} Verbindungen in ${ms(t0)} ms")
            fx.record("transitReplan", options.firstOrNull()?.let(::summary), mapOf("action" to "suggested", "options" to options.size, "fromRide" to fromRide, "reason" to reason?.name))
            _state.update { it.copy(replan = if (options.isEmpty()) TransitReplan(error = "Keine andere Verbindung gefunden") else TransitReplan(options = options)) }
            options.firstOrNull()?.firstTransitLeg?.let { l ->
                fx.speak("Neue Verbindung: ${l.lineLabel} um ${l.startTime.localTime(l.from.zone)} ab ${l.from.name}. Zum Übernehmen tippen.", false)
            }
        }
    }

    /**
     * Tipp auf einen Vorschlag: er wird angesagt und nach [REPLAN_UNDO_S] übernommen ([tick]); ein zweiter Tipp in dieser
     * Zeit nimmt die Wahl zurück. Kein sofortiges Übernehmen: ein versehentlicher Tipp (Handy in der Tasche) tauschte
     * sonst unbemerkt die Verbindung aus. Kein Bestätigungs-Dialog: unterwegs soll ein Tipp genügen.
     */
    fun acceptReplan(index: Int) {
        val r = _state.value.replan ?: return
        if (r.accepting != null) {
            log("Neuplanung: Wahl zurückgenommen")
            fx.record("transitReplan", null, mapOf("action" to "undone", "index" to r.accepting))
            _state.update { it.copy(replan = r.copy(accepting = null)) }
            fx.speak("Abgebrochen. Die bisherige Verbindung gilt weiter.", false)
            return
        }
        val opt = r.options.getOrNull(index) ?: return
        replanAcceptAt = clock().plusSeconds(REPLAN_UNDO_S)
        log("Neuplanung angetippt: ${summary(opt)}, wird in $REPLAN_UNDO_S s übernommen")
        fx.record("transitReplan", summary(opt), mapOf("action" to "tapped", "index" to index))
        _state.update { it.copy(replan = r.copy(accepting = index)) }
        val l = opt.firstTransitLeg
        fx.speak("${l?.let { "${it.lineLabel} um ${it.startTime.localTime(it.from.zone)}" } ?: "Die neue Verbindung"} wird übernommen. Zum Abbrechen noch einmal tippen.", false)
    }

    /** Die Bedenkzeit ist um: ab jetzt diese Verbindung begleiten (aus der laufenden Fahrt: ab dem Ausstieg). */
    private fun commitReplan(index: Int) {
        val opt = _state.value.replan?.options?.getOrNull(index)
        val b = replanBase.getOrNull(index)
        if (opt == null || b == null) { _state.update { it.copy(replan = it.replan?.copy(accepting = null)) }; return }
        log("Neuplanung übernommen: ${summary(opt)}")
        fx.record("transitReplan", summary(opt), mapOf("action" to "accepted", "index" to index))
        // aus der richtigen Fahrt heraus gilt die neue ab dem Ausstieg; in der falschen Fahrt (oder am Ausstieg vorbei) sofort
        if (_state.value.guidance?.phase == TransitPhase.RIDE && !replanProblem.fromHere) {
            pendingBase = b
            _state.update { it.copy(replan = TransitReplan(pending = opt)) }
        } else {
            query = replanQuery
            begin(b, opt, "replan")
        }
    }

    /** Vorschlag schließen: bei der alten Verbindung bleiben (kein erneutes automatisches Suchen). */
    fun dismissReplan() {
        replanJob?.cancel()
        replanDismissed = true
        replanAutoRetry = false
        pendingBase = null
        log("Neuplanung geschlossen: bleibt bei der bisherigen Verbindung")
        _state.update { it.copy(replan = null) }
    }

    // ---------- Ende ----------

    /** Abstand des letzten Fixes zum Ziel (Fahrtenschreiber: wie nah war „angekommen“ wirklich?). */
    private fun distToDestM(): Double? = lastFix?.let { f -> _state.value.destination?.let { f.position.distanceTo(it) } }

    /** Erster Takt am Ziel: Zusammenfassung fürs Panel und die Ankunft für den Fahrtenschreiber. */
    private fun onArrived(p: TransitProgress, g: TransitGuidance, now: Instant, walkRestM: Double?) {
        // ohne GPS meldet die Begleitung das Ziel erst Minuten nach Plan-Ende: als Ankunft gilt dann der Fahrplan
        val byGps = !g.estimating
        val arrival = TransitArrival(if (byGps) now else minOf(p.itinerary.endTime, now), startedAt, plannedArrival, byGps)
        log("Ankunft ${arrival.at.localTime()} (${if (byGps) "GPS" else "ohne GPS, nach Fahrplan"}), " +
            "${arrival.at.epochSecond - startedAt.epochSecond} s seit Start, ${arrival.at.epochSecond - plannedArrival.epochSecond} s gegen Plan")
        fx.record("transitArrived", summary(p.itinerary), mapOf(
            "at" to arrival.at.toString(), "byGps" to byGps, "durationS" to arrival.at.epochSecond - startedAt.epochSecond,
            "planDiffS" to arrival.at.epochSecond - plannedArrival.epochSecond, "distToDestM" to distToDestM(),
            "accuracyM" to lastFix?.accuracyM, "fixAgeS" to lastFix?.let { now.epochSecond - it.time.epochSecond }, "walkRemainingM" to walkRestM
        ))
        _state.update { it.copy(arrival = arrival) }
    }

    /**
     * [ARRIVED_LINGER_S] nach der Ankunft: die Begleitung ist vorbei — Dienst, Wake-Lock, Standort und Fahrtenschreiber
     * frei ([TransitEffects.companionEnded]). Verbindung und Zusammenfassung bleiben im Zustand ([TransitUiState.finished]):
     * das Panel verschwindet nicht von selbst, erst [close] (✕, Zurück, neues Ziel) räumt ab.
     */
    private fun finish() {
        refreshJob?.cancel()
        replanJob?.cancel()
        walkJob?.cancel()
        log("Begleitung beendet (arrived), Ankunftsanzeige bleibt stehen")
        fx.record("transitEnd", "arrived", mapOf("phase" to TransitPhase.ARRIVED.name, "distToDestM" to distToDestM()))
        progress = null
        activeBase = null
        query = null
        pendingBase = null
        lastNotification = null
        _state.update { it.copy(finished = true, walk = null, replan = null) }
        fx.companionEnded("arrived")
    }

    /** Modus verlassen (✕, Moduswechsel, neues Ziel; auch die Ankunftsanzeige schließen): alles abbrechen, Zustand leer. */
    fun close(reason: String = "user") {
        if (!_state.value.open) return
        val wasCompanion = progress != null
        gpsWaitJob?.cancel()
        searchJob?.cancel()
        overlayJob?.cancel()
        refreshJob?.cancel()
        replanJob?.cancel()
        walkJob?.cancel()
        if (wasCompanion) {
            log("Begleitung beendet ($reason) in Phase ${_state.value.guidance?.phase}")
            fx.record("transitEnd", reason, mapOf("phase" to _state.value.guidance?.phase?.name, "distToDestM" to distToDestM()))
        }
        progress = null
        activeBase = null
        query = null
        pages = emptyList()
        base = emptyList()
        replanBase = emptyList()
        pendingBase = null
        lastFix = null
        searchFrom = null
        lastNotification = null
        walkLeg = null
        walkProgress = null
        walkRetryAt = Instant.EPOCH
        walkAnnounced.clear()
        walkPace.reset()
        walkResting = false
        _state.value = TransitUiState()
        if (wasCompanion) fx.companionEnded(reason)
    }

    /** Für den Debug-Report: was der ÖPNV-Modus gerade denkt. */
    fun debugText(): String {
        val st = _state.value
        if (!st.open) return "ÖPNV: -\n${overlay.debugLine()}"
        val g = st.guidance
        return buildString {
            appendLine("ÖPNV: Ziel ${st.destinationName}, ${st.itineraries.size} Verbindungen, gewählt ${st.selectedIndex}, Zeit ${st.time}, " +
                "lädt=${st.loading} blättert=${st.paging} wartetAufGps=${st.waitingForGps} ungefährerStart=${st.approximateOrigin} Fehler=${st.error}")
            st.shown?.let { appendLine("Verbindung: ${summary(it)} live=${it.hasRealtime} fälltAus=${it.isCancelled} id=${it.id?.take(24)}") }
            if (g != null) {
                appendLine("Begleitung: ${g.phase} Abschnitt ${g.legIndex}/${st.active?.legs?.size} ${g.transitLeg?.lineLabel ?: ""}, " +
                    "Abfahrt in ${g.secondsToDeparture} s, Ausstieg in ${g.secondsToAlight} s, Verspätung ${g.delaySec} s, " +
                    "geschätzt=${g.estimating} gefährdet=${g.connectionAtRisk} verpasst=${g.connectionMissed} neuPlanen=${g.replanSuggested}")
                appendLine("Auffrischung: zuletzt ${lastRefresh.localTime()}, Fehler in Folge $refreshFailures; " +
                    "Fix ${lastFix?.let { "${it.position} ±${it.accuracyM} m, ${clock().epochSecond - it.time.epochSecond} s alt" } ?: "-"}")
                appendLine("Fußroute: Abschnitt $walkLeg ${walkProgress?.debugLine() ?: "-"}")
                st.replan?.let { appendLine("Neuplanung: lädt=${it.loading} Vorschläge=${it.options.map(::summary)} Fehler=${it.error} übernommen=${it.pending?.let(::summary)}") }
            }
            append(overlay.debugLine())
        }
    }
}
