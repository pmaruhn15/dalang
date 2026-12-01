package de.dalang.nav.transit

import androidx.compose.runtime.Immutable
import de.dalang.nav.navigation.LatLng
import de.dalang.nav.navigation.OsmRouteMatcher
import de.dalang.nav.navigation.RouteAlternatives
import de.dalang.nav.navigation.RouteProgress
import java.time.Instant
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** GPS-Fix für die Begleitung (ohne Android-Typen). */
data class TransitFix(val position: LatLng, val accuracyM: Float?, val speedMs: Float?, val time: Instant)

enum class TransitPhase { WALK_TO_STOP, WAIT, RIDE, TRANSFER, WALK_TO_DESTINATION, ARRIVED }

/**
 * Warum neu geplant werden sollte: verpasst, Ausfall, GPS zeigt eine andere Fahrt als geplant, am Ausstieg sitzen
 * geblieben ([MISSED_ALIGHT]: richtige Fahrt, aber über den Ausstieg hinaus — neu geplant wird wie bei [WRONG_TRIP] ab hier)
 * oder unterwegs ausgestiegen ([LEFT_EARLY]: richtige Fahrt, aber vor dem geplanten Ausstieg verlassen).
 * [MISSED_ALIGHT] und [WRONG_TRIP] gelten zuerst in der Phase RIDE (noch im Fahrzeug) und bleiben nach dem Ausstieg an
 * anderer Stelle in der folgenden Phase stehen (zu Fuß unterwegs, Neuplanung ab der Position), bis wieder ein geplanter
 * Abschnitt erreicht ist. [LEFT_EARLY] gibt es nur nach dem Ausstieg.
 */
enum class TransitReplanReason { MISSED, CANCELLED, WRONG_TRIP, MISSED_ALIGHT, LEFT_EARLY }

/**
 * Wie sicher der Ausstieg aus der letzten Fahrt ist (Signal für die Fußführung):
 * - [PROVISIONAL]: eben erkannt und noch widerrufbar — das Fahrzeug kann nur gehalten haben (Signal, Rückstau) oder der
 *   Fahrgast ist sitzen geblieben. Fußführung zurückhaltend: nichts anfordern oder ansagen, was im fahrenden Fahrzeug stört.
 * - [CONFIRMED]: endgültig ([TransitProgress.ALIGHT_CONFIRM_S] ohne Weiterfahrt vergangen und gegangen; wer nur am
 *   Stand erkannt wurde und am Ort stehen bleibt, bleibt bis [TransitProgress.ALIGHT_PROVISIONAL_MAX_S] [PROVISIONAL]).
 * - [REVERTED]: genau in diesem Update zurückgenommen — die Phase ist wieder RIDE, `legIndex` wieder die Fahrt; alles zum
 *   begonnenen Fußweg verwerfen. Im nächsten Update steht wieder null.
 */
enum class TransitAlight { PROVISIONAL, CONFIRMED, REVERTED }

/** Sprachhinweis; [key] ist je Ereignis eindeutig (Doppelansagen-Schutz liegt schon in [TransitProgress]). */
data class TransitAnnouncement(val key: String, val text: String, val urgent: Boolean = false)

@Immutable
data class TransitGuidance(
    val phase: TransitPhase,
    val legIndex: Int,
    val currentLeg: TransitLeg,
    /** Nächste zu besteigende bzw. gerade befahrene Fahrt (null = nur noch Fußweg). */
    val transitLeg: TransitLeg?,
    val transitLegIndex: Int?,
    /** Beim Fahren: die Fahrt nach dem nächsten Umstieg. */
    val nextTransfer: TransitLeg?,
    /** Beim Fahren: nächster Halt (bei Ankunft am Ausstieg = Ausstieg). */
    val nextStop: TransitStop?,
    /** Beim Fahren: Halte bis einschließlich Ausstieg. */
    val remainingStops: Int,
    val secondsToDeparture: Long?,
    val secondsToAlight: Long?,
    val secondsToArrival: Long,
    /** Abfahrts- (vor dem Einsteigen) bzw. Ankunftsverspätung (beim Fahren) von [transitLeg]. */
    val delaySec: Long?,
    /** Fußweg: Rest bis Haltestelle/Ziel (nur mit GPS). */
    val distanceToStopM: Double?,
    val connectionAtRisk: Boolean,
    val connectionMissed: Boolean,
    /** Verpasst, Ausfall oder falsche Fahrt: neu suchen (ab aktueller Position). */
    val replanSuggested: Boolean,
    /** Fortschritt aus Fahrplan/Zeit geschätzt (kein brauchbares GPS). */
    val estimating: Boolean,
    val announcements: List<TransitAnnouncement>,
    /** Grund zu [replanSuggested]; null = keine Neuplanung nötig. */
    val replanReason: TransitReplanReason? = null,
    /** Beim Fahren: Index von [nextStop] in `currentLeg.allStops` (0 = Einstieg); davor liegende Halte sind passiert. */
    val nextStopIndex: Int? = null,
    /** Stand des Ausstiegs aus der letzten Fahrt; null = vor dem ersten Ausstieg bzw. während einer Fahrt. */
    val alight: TransitAlight? = null
)

/**
 * Begleitlogik für eine gewählte ÖPNV-Verbindung, rein und ohne Android-Abhängigkeiten.
 *
 * Aufruf je GPS-Fix bzw. mindestens alle paar Sekunden (Timer, damit die Zeitschätzung im Tunnel weiterläuft):
 * `update(now, fix)`. Live-Updates der Verbindung über [updateItinerary]. Fortschritt läuft nur vorwärts
 * (Abschnitt, passierte Halte): GPS rastet auf Abschnitts-Geometrie und Halte ein; ohne brauchbares GPS
 * schätzt die Uhr gegen die Ist-Zeiten, verankert am zuletzt per GPS passierten Halt. Einzige Ausnahme vom
 * „nur vorwärts“ ist der widerrufbare Ausstieg.
 *
 * Ausstieg (Zustände einer Fahrt, mit GPS auf der Linie):
 * ```
 * FAHRT ──Haltezone erreicht──► HALTEZONE ──Stand am Halt · seitlich weggegangen · langer Stand davor ·
 *   │                              │         Stand, dann Gehen──────────────────────────────► AUSGESTIEGEN (vorläufig)
 *   │                              └─mit Fahrtempo weit hinter dem Halt──► DURCHGEFAHREN ──Ausstieg irgendwo──►  〃
 *   └─überfällig und lange Gehtempo am Stück (die Haltezone wurde nicht erkannt)─────────────────────────────►   〃
 * AUSGESTIEGEN (vorläufig) ──Fahrtempo in Fahrtrichtung──► zurück zu HALTEZONE bzw. DURCHGEFAHREN (Zurücknahme)
 *                          ──Frist um und weggegangen · nächste Fahrt bestiegen · Ziel──► AUSGESTIEGEN (bestätigt)
 * ```
 * - DURCHGEFAHREN meldet [TransitReplanReason.MISSED_ALIGHT], bleibt aber kein Endzustand: Wer danach nahe am geplanten
 *   Halt steht, ist normal ausgestiegen (Grund entfällt); wer woanders aussteigt, ist ab dort zu Fuß unterwegs (nächster
 *   Abschnitt, der Grund bleibt für die Neuplanung ab der Position stehen).
 * - Falsche Fahrt ([TransitReplanReason.WRONG_TRIP]) endet genauso mit dem Ausstieg irgendwo. „Irgendwo“ heißt in beiden
 *   Fällen vorsichtig — ohne Haltezone ist jeder Stand zunächst ein Halt des Fahrzeugs: langer Stand, Stand und danach
 *   Gehen, oder anhaltend Gehtempo. Zurück auf der Linie entfällt der Grund der falschen Fahrt.
 * - Fahrtempo hinter dem Ausstieg, das zur nächsten geplanten Fahrt passt (auf ihrer Linie, in der Frist ihres
 *   Einstiegs), ist der Anschluss: keine Zurücknahme, und nach einem Halt am Ausstieg auch kein DURCHGEFAHREN — der
 *   Ausstieg blieb dann nur unbemerkt.
 * - Fährt derselbe Zug als nächster Abschnitt weiter (durchgebunden), gibt es kein DURCHGEFAHREN und keine Zurücknahme:
 *   der Abschnitt endet, der nächste beginnt.
 * - Ohne GPS oder weit neben der Linie entscheidet die Uhr. Nach einer Zurücknahme tut sie das erst wieder, wenn GPS
 *   länger fehlt (sie lag offensichtlich falsch). Wer woanders ausgestiegen ist, wird nicht nach Uhr durch den alten
 *   Plan geführt (kein Fußweg, kein Einstieg, keine Ankunft nach Fahrplan).
 * - Die letzte Fahrt endet nur am geplanten Halt mit der Ankunft; sonst folgt ein Fußweg dorthin.
 * - Zeiten zählen in Sekunden zwischen den Fixes, nicht in Fixes — der Takt der Fixes wechselt. Eine Anzahl Fixes steht
 *   nur dort, wo es um Belege geht (ein einzelner Fix kann ein Ausreißer sein).
 * - Ansagen fallen je Ereignis nur einmal, auch über Zurücknahme und erneuten Ausstieg hinweg.
 * Den Stand meldet [TransitGuidance.alight].
 *
 * Abweichungen vom Plan:
 * - Frühere Fahrt auf derselben Strecke bestiegen ([BOARD_EARLY_S]): sie wird begleitet, ihre Zeiten hängen am Einstieg.
 * - Die Zeiten der laufenden Fahrt folgen den per GPS beobachteten Abfahrten ([ANCHOR_LATE_S]), früher wie später.
 * - Kein Wechsel und keine Zeitverschiebung aus einem einzelnen Fix: Einstieg, Abfahrt, Gegenrichtung und der Ausstieg
 *   unterwegs brauchen mehrere Fixes, ein Fix weit voraus ([ALONG_JUMP_M]) den nächsten als Bestätigung.
 * - Gegenrichtung ([WRONG_BACK_M]) ist wie „weit neben der Linie“ eine falsche Fahrt.
 * - Unterwegs ausgestiegen ([LEFT_SLOW_RAIL_S]): [TransitReplanReason.LEFT_EARLY], ab dort zu Fuß wie nach jeder
 *   anderen Stelle als dem geplanten Ausstieg. Wer so auf eigenem Weg das Ziel erreicht, ist angekommen.
 */
class TransitProgress(itinerary: TransitItinerary) {

    companion object {
        const val FIX_MAX_AGE_S = 15L             // älter = kein GPS
        const val AT_STOP_M = 50.0                // Fußweg: so nah an der Haltestelle = angekommen
        const val WALK_ON_PATH_M = 50.0           // weiter seitlich vom Fußweg: Luftlinie zur Haltestelle
        const val ON_LINE_M = 100.0               // so nah an der Linie = GPS passt zur Fahrt
        const val BOARD_ALONG_M = 150.0           // eingestiegen: so weit entlang der Linie ...
        const val BOARD_MIN_SPEED_MS = 4.0f       // ... und schneller als Gehen/Joggen
        /**
         * Einstieg per GPS braucht einen Beleg aus mehreren Fixes: eine Reihe an der Linie und vorwärts, und zwar seit der
         * Umgebung des Einstiegs — oder, wenn sie erst weiter vorn beginnt (Begleitung unterwegs gestartet, Empfang kam
         * spät), mindestens [BOARD_PROGRESS_M] weit. Ein einzelner Fix an der Linie ist auch ein Fahrzeug, das sie nur
         * kreuzt oder sich ihr von der Seite nähert. Fahrtempo zählt nur als Strecke: seit dem letzten Fix ohne
         * Fahrtempo müssen [BOARD_PROGRESS_M] zurückgelegt sein — ein einzelner schneller Fix ist Tempo-Rauschen oder
         * ein paar gerannte Schritte.
         * Mehr als [BOARD_EARLY_S] vor der Abfahrt ist es eine frühere Fahrt auf derselben Strecke: sie zählt nur mit
         * Fahrtempo und nur, wer am Einstieg gewartet hat und von dort lückenlos gesehen losfährt — oder, nach einer
         * Empfangslücke (Bahnsteig im Tunnel), wer davor am Einstieg war und danach [BOARD_UNSEEN_M] mit mindestens
         * [BOARD_UNSEEN_FIXES] Fixes in Folge mit Fahrtempo an der Linie gesehen wird. Was in der Lücke zurückgelegt
         * wurde, zählt nicht als Strecke mit Fahrtempo. Wer mit Empfang von der Seite an die Linie kommt oder von Anfang
         * an auf ihr unterwegs ist, ist nicht am Einstieg eingestiegen. Die Zeiten der früheren Fahrt hängen am Einstieg,
         * die Echtzeit der geplanten Fahrt gilt für sie nicht.
         * Wer am Einstieg gewartet hat und sich dann mit Fahrtempo mehr als [STRAY_M] von ihm entfernt und dabei wie beim
         * Fahren weit neben der Linie liegt ([WRONG_TRIP_M] — näher kann auch eine grobe Geometrie neben dem echten Weg
         * liegen), sitzt in einem anderen Fahrzeug: falsche Fahrt, schon vor der Abfahrtszeit. Nicht, wenn die Fahrt
         * ausfällt oder schon als verpasst gemeldet ist — dann ist ein anderes Fahrzeug kein Versehen.
         */
        const val BOARD_EARLY_S = 120L
        const val BOARD_PROGRESS_M = 100.0
        const val BOARD_UNSEEN_M = 300.0
        const val BOARD_UNSEEN_FIXES = 3
        const val STRAY_M = 300.0
        /**
         * Zwischenhalt passiert: im Stand so weit hinter seiner auf die Linie projizierten Koordinate, in Fahrt erst eine
         * Fahrzeuglänge dahinter ([ALIGHT_ZONE_TRAM_M] bzw. [ALIGHT_ZONE_TRAIN_M]). Die Koordinate liegt irgendwo am
         * Bahnsteig; wer vorn sitzt, rollt noch ein gutes Stück an ihr vorbei, bevor das Fahrzeug steht — und die Ansage
         * zum Ausstieg am nächsten Halt darf nicht fallen, solange es in den Halt davor einrollt. Bei einer Durchfahrt
         * ohne Halt kommt sie so wenige Sekunden später, beim Halt spätestens im Stand.
         */
        const val STOP_PASS_M = 30.0
        const val NEAR_STOP_M = 150.0             // noch an der Haltestelle
        const val MISSED_AWAY_S = 90L             // nach Abfahrt nicht eingestiegen und weg von der Haltestelle
        const val NOT_THERE_S = 180L              // am Steig, Fahrzeug so lange nach Abfahrt nicht weg: „noch nicht da“ ...
        const val MISSED_AT_STOP_S = 480L         // ... und erst so spät „verpasst“ (Verspätung, die keine Quelle kennt)
        const val UNBOARD_AFTER_S = 150L          // nach Uhr eingestiegen, GPS aber so lange nach Abfahrt noch am Einstieg: zurücknehmen ...
        const val UNBOARD_MAX_M = 500.0           // ... außer die Fahrt hat seither einen Halt passiert oder ist so weit gekommen (die Linie kann wieder am Einstieg vorbeiführen)
        const val GPS_HOLD_S = 60L                // so lange nach einem GPS-Fix am Steig nicht nach Uhr einsteigen lassen
        const val WRONG_TRIP_M = 300.0            // beim Fahren so weit neben der Linie ...
        const val WRONG_TRIP_FIXES = 5            // ... so viele gute Fixes in Folge ...
        const val WRONG_TRIP_MIN_S = 15L          // ... über mindestens so lange = falsche Fahrt
        /**
         * Ebenso falsche Fahrt: Gegenrichtung — über [WRONG_TRIP_MIN_S] und [WRONG_BACK_FIXES] Fixes mit Fahrtempo so
         * weit hinter dem schon erreichten Punkt der Linie, und der Rückstand ist dabei nicht kleiner geworden (wer nach
         * einem Sprung des Empfängers nach vorn wieder aufholt, fährt vorwärts). Einzelne Fixes dürfen ruckeln. Nicht,
         * wenn der Fix ebenso an den Teil der Linie voraus passt (Hin- und Rückweg auf derselben Trasse).
         */
        const val WRONG_BACK_M = 200.0
        const val WRONG_BACK_FIXES = 3
        const val ARRIVE_NO_GPS_S = 300L          // „voraussichtlich angekommen“ erst so lange nach Plan-Ende
        const val AT_DEPARTURE_S = 30L            // „zur Abfahrt am Steig“: bis so lange nach der Abfahrtszeit dort gesehen
        /**
         * Die Zeiten der Fahrt hängen an dem, was per GPS an ihren Halten beobachtet wird — gemessen an den Zeiten ohne
         * GPS, und jede Beobachtung ersetzt die davor (ab ihrem Halt). Fußwege danach und das Ende der Verbindung wandern
         * mit. Abweichungen unter [ANCHOR_LATE_S] sind die Auflösung des Fahrplans (ganze Minuten) und verschieben nichts.
         * - Abfahrt (Einstieg; oder das Fahrzeug stand am Halt und fährt wieder, lückenlos gesehen: der erste Fix mit
         *   Fahrtempo folgt höchstens [FIX_MAX_AGE_S] auf den letzten am Halt): gegen die Abfahrtszeit, früher wie später.
         * - Am Halt gesehen (im Stand, oder er wird in Fahrt gezählt — einer allein und lückenlos): nur außerhalb des
         *   Fensters von der Ankunfts- bis zur Abfahrtszeit. Davor gegen die Ankunft, danach gegen die Abfahrt; im Stand
         *   wächst die Verspätung so mit, statt erst bei der Abfahrt aufzutauchen. Im Fenster stimmt der Fahrplan: wo der
         *   Fahrgast im Fahrzeug sitzt und wo die Koordinate am Bahnsteig liegt, sagt nichts über die Abfahrt.
         * - Im Stand gilt als „am Halt“: ab einer Fahrzeuglänge vor dem nächsten Halt, sonst am zuletzt gezählten, solange
         *   das Fahrzeug nicht weiter dahinter steht, als ein langer Zug reicht — und nicht davor (den hat dann die Uhr
         *   gezählt, das GPS ist noch nicht dort).
         * - Was nicht gesehen wurde, verschiebt nichts: der erste Fix nach einer Empfangslücke ist keine Abfahrt, und
         *   mehrere Halte auf einmal sind keine Durchfahrt.
         */
        const val ANCHOR_LATE_S = 60L
        const val MAX_SPEED_MS = 100.0            // Zuwachs entlang der Linie je s höchstens (Ausreißer, späterer Linienteil) ...
        const val ALONG_SLACK_M = 30.0            // ... plus so viel
        const val ALONG_JUMP_M = 300.0            // weiter voraus als das gilt ein Fix erst, wenn der nächste ihn bestätigt
        /**
         * Ausstieg per GPS. Weder die Uhr (Verspätung, die keine Quelle kennt) noch die Nähe zum Halt allein (das Fahrzeug
         * rollt noch) taugen als Auslöser. Darum erst in der Haltezone — so weit vor dem Ausstieg entlang der Linie oder
         * Luftlinie, wie ein Fahrzeug lang ist: Straßenfahrzeuge (Tram, Bus) [ALIGHT_ZONE_TRAM_M], Züge
         * [ALIGHT_ZONE_TRAIN_M] — und dann:
         * - am Halt (innere Hälfte der Zone oder dahinter) [ALIGHT_STOPPED_FIXES] Fixes in Folge unter [ALIGHT_STOPPED_MS]:
         *   das Fahrzeug steht. Die Schwelle liegt über dem Rauschen des GPS-Tempos im Stand und unter Gehtempo; es zählt
         *   das kleinere aus Tempo-Angabe und Versatz zwischen den Fixes.
         * - mehr als [ALIGHT_LATERAL_M] seitlich der Linie (mehr als GPS-Streuung plus Fahrzeugbreite) und langsamer als
         *   [ALIGHT_WALK_MAX_MS]: ausgestiegen und losgegangen.
         * - Stand in der äußeren Hälfte der Zone (Ampel, Rückstau, Signal vor dem Halt) erst nach [ALIGHT_EARLY_STAND_S] —
         *   deutlich länger, als ein Fahrzeug an der Haltestelle hält — oder wenn auf den Stand [ALIGHT_WALK_AFTER_STAND_S]
         *   lang Gehtempo folgt (hinten ausgestiegen und am Bahnsteig entlang gegangen).
         * - überall auf der Linie, wenn die Haltezone nicht erkannt wurde (GPS-Lücke am Halt, früher ausgestiegen,
         *   Fahrzeug liegen geblieben): [ALIGHT_OVERDUE_S] nach der erwarteten Ankunft und durchgehend Gehtempo
         *   ([ALIGHT_WALK_MIN_MS] bis [ALIGHT_WALK_MAX_MS]) — kurz vor dem Ausstieg (näher als die Durchgefahren-Schwelle)
         *   seit [ALIGHT_OVERDUE_WALK_S], weiter vorn auf der Strecke erst seit [ALIGHT_OVERDUE_WALK_FAR_S]: im Stau rollt
         *   auch ein Fahrzeug eine Weile im Schritttempo, aber nicht so lange ohne Stand und ohne schneller zu werden.
         * Durchgefahren: [MISSED_ALIGHT_FIXES] Fixes in Folge mit mindestens [MISSED_ALIGHT_MIN_MS] (schneller als Gehen)
         * weiter hinter dem Halt als [MISSED_ALIGHT_M] bzw. bei Zügen [MISSED_ALIGHT_TRAIN_M]. Die Halt-Koordinate liegt
         * irgendwo am Bahnsteig; wer in einem langen Zug vorn sitzt, kommt bis zu einer Zuglänge dahinter zum Stehen —
         * darum bei Zügen die Länge der längsten Züge. Innerhalb desselben Abstands gilt ein Stand nach „durchgefahren“
         * noch als Ausstieg am geplanten Halt; weiter weg gelten die vorsichtigen Regeln ([leftVehicle]).
         */
        const val ALIGHT_ZONE_TRAM_M = 50.0
        const val ALIGHT_ZONE_TRAIN_M = 120.0
        const val ALIGHT_STOPPED_MS = 1.0f
        const val ALIGHT_STOPPED_FIXES = 2
        const val ALIGHT_LATERAL_M = 25.0
        const val ALIGHT_WALK_MIN_MS = 0.5f
        const val ALIGHT_WALK_MAX_MS = 3.0f
        const val ALIGHT_EARLY_STAND_S = 45L
        const val ALIGHT_WALK_AFTER_STAND_S = 5L
        const val ALIGHT_OVERDUE_S = 60L
        const val ALIGHT_OVERDUE_WALK_S = 60L
        const val ALIGHT_OVERDUE_WALK_FAR_S = 150L
        const val ALIGHT_WALKING_S = 20L
        const val MISSED_ALIGHT_M = 150.0
        const val MISSED_ALIGHT_TRAIN_M = 400.0
        const val MISSED_ALIGHT_MIN_MS = 3.0f
        const val MISSED_ALIGHT_FIXES = 2
        /**
         * Ausstieg widerrufbar: [ALIGHT_REVERT_FIXES] gute Fixes in Folge mit Fahrtempo nehmen ihn zurück, sobald die
         * Position mehr als [ALIGHT_REVERT_MOVE_M] (eine Fahrzeuglänge; Tempo-Ausreißer im Stand bewegen die Position nicht)
         * vom Ort des Ausstiegs entfernt ist. Fahrtempo heißt: mindestens [ALIGHT_REVERT_RUN_MS] (schneller, als jemand zum
         * Anschluss rennt) — oder mindestens [BOARD_MIN_SPEED_MS] höchstens [ALIGHT_LATERAL_M] neben der Linie bzw. ihrer
         * Verlängerung und nicht gegen die Fahrtrichtung, dabei wenigstens einmal [ALIGHT_REVERT_RUN_MS].
         * Bestätigt ist der Ausstieg [ALIGHT_CONFIRM_S] danach, sofern der Fahrgast gegangen ist: der Ausstieg wurde am
         * Gehen erkannt, oder danach [ALIGHT_WALKING_S] Gehtempo, oder ohne Fahrtempo [ALIGHT_LATERAL_M] quer zur Linie
         * oder zurück versetzt (nach vorn entlang der Linie rollt auch ein langsam anfahrendes Fahrzeug). Wer nur am Stand
         * erkannt wurde und am Ort bleibt, kann bei einem langen Aufenthalt noch im Fahrzeug sitzen und bleibt vorläufig,
         * bis er weggeht, die nächste Fahrt besteigt, das Ziel erreicht oder das Fahrzeug mit ihm weiterfährt — längstens
         * [ALIGHT_PROVISIONAL_MAX_S]: so lange steht ein Fahrzeug an einem Halt praktisch nie.
         */
        /**
         * Unterwegs ausgestiegen (weit vor dem Ausstieg, außerhalb seiner Haltezone) — nur mit GPS, und nur, wenn alles
         * zusammenkommt:
         * - seit [LEFT_SLOW_RAIL_S] bzw. bei Straßenfahrzeugen [LEFT_SLOW_STREET_S] kein Fahrtempo mehr. Stehenbleiben
         *   setzt die Frist nicht zurück — wer aussteigt, bleibt stehen, schaut, geht weiter; ebenso wenig ein einzelner
         *   Fix mit Fahrtempo (Tempo-Rauschen): die Frist endet erst mit [LEFT_FIXES] solchen in Folge. Steht das
         *   Fahrzeug an einem Halt, beginnt sie frühestens mit dessen Abfahrtszeit: ein planmäßiger Aufenthalt ist kein
         *   Befund, auch wenn die Position dabei wandert;
         * - davon mindestens [ALIGHT_WALKING_S] Gehtempo, gezählt nur zwischen zwei Fixes in Folge mit Gehtempo (ein
         *   einzelner solcher Fix zwischen zweien im Stand ist Tempo-Rauschen);
         * - seit Beginn dieser Zeit quer zur Linie oder an ihr zurück versetzt, um mehr als [ALIGHT_LATERAL_M] plus die
         *   mittlere Ungenauigkeit beider Fixes, und zwar an [LEFT_FIXES] Fixes in Folge. Gemessen wird die Änderung,
         *   nicht der Abstand zur Linie: ein Fahrzeug bleibt auf seiner Spur, auch wenn die neben der Linie der Auskunft
         *   liegt (versetzte Fahrbahn, Haltebucht, Umleitung). Quer zählt nur, wer dabei mehr als halb so weit quer
         *   wie nach vorn gekommen ist: nach vorn kriecht und rückt auch ein Fahrzeug auf, gleich wie lange, und seine
         *   Spur darf dabei in flachem Winkel von der Linie wegführen (Gleiswechsel, Umleitung) — das ist kein Ausstieg.
         * Der Befund ist zunächst vorläufig: der Grund steht da, eine neue Verbindung wird noch nicht gesucht. [LEFT_FIXES]
         * Fixes in Folge mit Fahrtempo nehmen ihn zurück (außer sie passen zur nächsten Fahrt) — auch später noch.
         * Bestätigt ist er erst, wenn ein Fahrzeug der Linie es nicht mehr sein kann: [LEFT_FIXES] Fixes in Folge ohne
         * Fahrtempo mehr als [LEFT_CONFIRM_M] neben der Linie, oder [ALIGHT_PROVISIONAL_MAX_S] ohne Zurücknahme. Gehen
         * allein bestätigt nicht — im Schritttempo rollt auch ein Fahrzeug.
         * Ohne diesen Befund läuft alles wie sonst, auch die Uhr; fehlender Empfang allein beendet keine Fahrt. Nur wenn
         * frische Fixes mehr als [ON_LINE_M] neben der Linie liegen und seit [CLOCK_HOLD_S] kein Fahrtempo mehr war,
         * steht die Uhr: der Fahrgast ist erkennbar nicht dort, wo sie die Fahrt vermutet — sie zählt dann keine Halte
         * und beendet die Fahrt nicht am geplanten Ausstieg.
         * Folgt keine Fahrt mehr und liegt der geplante Ausstieg höchstens [LEFT_WALK_M] entfernt, geht es ohne
         * Neuplanung zu Fuß dorthin weiter — die Ankunft stellt dann aber nur noch GPS fest.
         */
        const val LEFT_SLOW_RAIL_S = 120L
        const val LEFT_SLOW_STREET_S = 240L
        const val LEFT_FIXES = 2
        const val LEFT_CONFIRM_M = 150.0
        const val CLOCK_HOLD_S = 60L
        const val LEFT_WALK_M = 1000.0
        const val ALIGHT_CONFIRM_S = 60L
        const val ALIGHT_PROVISIONAL_MAX_S = 300L
        const val ALIGHT_REVERT_FIXES = 3
        const val ALIGHT_REVERT_MOVE_M = 50.0
        const val ALIGHT_REVERT_RUN_MS = 7.0f
        /**
         * Ziel erreicht per GPS: Luftlinie zum Zielpunkt (die Fußgeometrie der Verbindung endet oft an der Straße davor und
         * wäre zu früh). Ein einzelner Fix genügt nur, wenn seine Unsicherheit höchstens halb so groß ist wie die Schwelle;
         * sonst (etwa der erste Fix nach einer Empfangslücke) braucht es zwei in Folge. Liegt der Zielpunkt abseits jedes
         * Wegs (Gebäudemitte, Hof), kommt man nicht so nah heran: dann genügt [ARRIVE_NEAR_M] zusammen mit [ARRIVE_STAND_S]
         * Stillstand. Bleibt auch das aus, gilt wie ohne GPS die Uhr ([ARRIVE_NO_GPS_S] nach Plan-Ende, „voraussichtlich“) —
         * mit GPS aber nur in der Umgebung des Ziels ([NEAR_STOP_M]).
         */
        const val ARRIVE_DEST_M = 20.0
        const val ARRIVE_NEAR_M = 50.0
        const val ARRIVE_STAND_S = 30L
        /** Warten: eine Erinnerung so kurz vor der Abfahrt (mit Echtzeit [REMIND_LIVE_S]: „kommt jetzt“) … */
        const val REMIND_BEFORE_S = 120L
        const val REMIND_LIVE_S = 45L
        /** … nur, wenn die letzte Ansage zu dieser Fahrt so lange her ist. */
        const val REMIND_QUIET_S = 240L
        const val TRANSFER_SLACK_S = 30L          // Rechen-Puffer für „Anschluss ohne GPS erreichbar“
        const val TRANSFER_DWELL_S = 90L          // so lange nach dem Ausstieg am Umstiegshalt gewesen: wer dann auf der Linie des Anschlusses losfährt, ist umgestiegen
        const val GO_BUFFER_S = 120L              // „Geh jetzt los“ so viel vor knapper Ankunft
        const val HURRY_QUIET_S = 60L             // „Beeil dich“ frühestens so lange nach der letzten Ansage zu dieser Fahrt
        const val PLAN_MIN_S = 180L               // erst Übersicht ansagen, wenn Losgehen noch so weit weg
        const val ALIGHT_ANNOUNCE_S = 150L        // ohne Zwischenhalt: Ausstieg so früh ansagen
        const val DELAY_STEP_MIN = 2L             // Verspätung erneut ansagen ab so viel Änderung
        const val WALK_SPEED_MS = 1.2             // falls der Fußweg keine Dauer/Länge hat
        const val WALK_DEST_MIN_M = 50.0          // kürzere Restwege nicht ansagen

        /**
         * Takt der Live-Updates (Fair Use Transitous): 60 s, wenn in ≤ 30 min eine Abfahrt oder ein Umstieg
         * ansteht, sonst 5 min (auch beim Fahren ohne weiteren Umstieg: Ankunft ist nur Info); bei Fehlern
         * verdoppelt bis 5 min. null = keine (Fußweg zum Ziel, angekommen, Neuplanung nötig).
         */
        fun refreshIntervalMs(g: TransitGuidance, failures: Int = 0): Long? {
            if (g.phase == TransitPhase.ARRIVED || g.phase == TransitPhase.WALK_TO_DESTINATION || g.replanSuggested) return null
            val nextEventS = g.secondsToDeparture ?: g.secondsToAlight ?: return null
            val soon = nextEventS <= 30 * 60 && (g.phase != TransitPhase.RIDE || g.nextTransfer != null)
            val base = if (soon) 60_000L else 300_000L
            return min(base shl failures.coerceIn(0, 3), 300_000L)
        }
    }

    var itinerary: TransitItinerary = itinerary
        private set

    private val legs get() = itinerary.legs
    private var legIdx = 0
    private var boarded = false        // nur für Fahrt-Abschnitt an legIdx
    private var arrived = false
    private var missedLeg: Int? = null
    private var lastAtStop: Instant? = null      // letzter guter Fix am Einstieg der nächsten Fahrt, nicht eingestiegen
    private var offLine = 0                      // gute Fixes in Folge weit neben der befahrenen Linie
    private var offLineSince: Instant? = null
    private var lastFixTime: Instant? = null
    private var wrongTrip = false
    private var recovered: Int? = null           // in diesem Update nach „verpasst“ doch eingestiegen
    private var arrivedByGps = false
    private var passed = 0             // passierte Zwischenhalte auf der aktuellen Fahrt
    private var along = 0.0            // GPS-Position entlang des aktuellen Abschnitts (m, monoton)
    private var anchor: Anchor? = null               // zuletzt per GPS beobachteter Halt der laufenden Fahrt
    private var dwellAt: Int? = null                 // an diesem Halt steht das Fahrzeug, die Abfahrt steht noch aus ...
    private var dwellSeen: Instant? = null           // ... zuletzt dort ohne Fahrtempo gesehen ...
    private var dwellDue: Instant? = null            // ... und das war seine Abfahrtszeit, als es dort ankam
    private var alongAt: Instant? = null             // Zeit des letzten GPS-Werts von [along] auf der Fahrt
    private var aheadS: Double? = null               // Fix weit voraus ([ALONG_JUMP_M]), wartet auf Bestätigung
    private var aheadFixTime: Instant? = null
    private val atStopAtDeparture = mutableSetOf<Int>()  // Fahrten, an deren Steig der Nutzer zur Abfahrt per GPS stand
    private val alightedAt = mutableMapOf<Int, Instant>() // tatsächliches Ende gefahrener Abschnitte
    private val shiftS = mutableMapOf<Int, Long>()        // durchgebundene Abschnitte: Verspätung vom Zugteil davor
    private var inAlightZone = false                      // GPS hat die Haltezone des Ausstiegs erreicht (laufende Fahrt)
    private var stood = false                             // dort (bzw. auf der falschen Fahrt) gestanden und seither nicht gefahren
    private var halted = false                            // in der Haltezone stand das Fahrzeug mindestens einen Fix lang
    private var zoneFixTime: Instant? = null              // zuletzt für den Ausstieg ausgewerteter Fix
    private var pastFixes = 0                             // Fixes in Folge mit Fahrtempo weit hinter dem Ausstieg
    private var missedAlight = false                      // durchgefahren (laufende Fahrt)
    private var offPlan: TransitReplanReason? = null      // an anderer Stelle ausgestiegen: Grund bleibt bis zum nächsten geplanten Abschnitt
    private var offPlanQuiet = false                      // ... aber der Rest ist ein kurzer Fußweg: keine Neuplanung ([LEFT_WALK_M])
    private var clockVoid = false                         // Ausstieg nach Uhr wurde auf dieser Fahrt schon zurückgenommen
    private var pending: PendingAlight? = null            // vorläufiger Ausstieg
    private var alightReverted = false                    // in diesem Update zurückgenommen
    // Bewegung aus den guten Fixes (Ausstieg, Ankunft am Ziel)
    private var motionFix: TransitFix? = null
    private var lastGpsAt: Instant? = null                // Zeit des letzten guten Fixes ...
    private var lastGpsPos: LatLng? = null                // ... und sein Ort
    private var prevGpsAt: Instant? = null                // dasselbe für den guten Fix davor
    private var prevGpsPos: LatLng? = null
    private var startedAt: Instant? = null                // erstes Update dieser Begleitung
    private var speedNow: Float? = null                   // Tempo-Angabe, sonst Versatz seit dem vorigen Fix; null = unbekannt
    private var standFixes = 0                            // Fixes in Folge im Stand ...
    private var standSince: Instant? = null               // ... seit
    private var walkSince: Instant? = null                // seit wann durchgehend Gehtempo
    private var slowSince: Instant? = null                // seit wann ohne Fahrtempo (Stehen und Gehen zusammen) ...
    private var slowFrom: TransitFix? = null              // ... der Fix, mit dem das begann ...
    private var slowWalkS = 0L                            // ... und wie viel davon Gehtempo war (zwischen Fixes in Folge)
    private var slowWalking = false                       // der vorige Fix hatte Gehtempo
    private var rollFixes = 0                             // Fixes in Folge mit Fahrtempo ...
    private var rollSince: Instant? = null                // ... seit
    private var slowTrack: Hit? = null                    // Lage von [slowFrom] zur Linie der laufenden Fahrt ...
    private var slowTrackOf: Instant? = null              // ... bestimmt für die Langsamphase, die dann begann
    private var leftFixes = 0                             // Fixes in Folge mit dem Befund „unterwegs ausgestiegen“
    private var leftFixTime: Instant? = null
    private var leftEarly = false                         // laufende Fahrt unterwegs verlassen
    private var ownRide = false                           // laufende Fahrt ist eine frühere als die geplante
    private var anchored = false                          // Zeiten der laufenden Fahrt hängen an einer GPS-Beobachtung
    private var unshifted: TransitItinerary? = null       // ... und so sähe die Verbindung ohne das aus (Einstieg zurückgenommen)
    private var boardRun: BoardRun? = null                // Fixes in Folge an der Linie der nächsten Fahrt, vorwärts
    private var boardFixTime: Instant? = null
    private var boardOffAt: Instant? = null               // letzter guter Fix, der zu keiner solchen Reihe gehörte
    private var waitedAt: Int? = null                     // am Einstieg dieser Fahrt per GPS gewartet
    private var strayed = false                           // ... und mit einem Fahrzeug von dort weg, das nicht zur Linie passt
    private var backFixes = 0                             // Fixes mit Fahrtempo im Rückstand ([WRONG_BACK_M]) ...
    private var backSince: Instant? = null                // ... seit
    private var backS = 0.0                               // ... und der Rückstand beim ersten
    private var walkGuideArrived = false
    private var destFixes = 0                             // Fixes in Folge innerhalb [ARRIVE_DEST_M] vom Ziel
    private var destFixTime: Instant? = null
    private val lastSaidAt = mutableMapOf<Int, Instant>()  // letzte Ansage je Fahrt (Erinnerung beim Warten)
    private val spoken = mutableSetOf<String>()
    private val refDelayMin = mutableMapOf<Int, Long>()
    private val refPlatform = mutableMapOf<Int, String?>()
    private val geomCache = mutableMapOf<Int, LegGeom>()

    private class LegGeom(val cum: DoubleArray, val stopAlong: DoubleArray) {
        val length get() = cum.lastOrNull() ?: 0.0
    }

    /**
     * Beleg für den Einstieg in Fahrt [leg]: Reihe guter Fixes an ihrer Linie, vorwärts von [fromS] bis [s] (m entlang),
     * zuletzt mit dem Fix von [at]. [slowS]: bis dorthin lief sie ohne Fahrtempo. [joined]: unmittelbar davor lag ein
     * Fix abseits der Linie.
     */
    private class BoardRun(val leg: Int, val fromS: Double, val joined: Boolean, var at: Instant) {
        var s = fromS
        var slowS = fromS
        /** In der Umgebung des Einstiegs ohne Fahrtempo gesehen: dort gewartet, nicht vorbeigefahren. */
        var waited = false
        /** Erster Fix nach der letzten Empfangslücke lag hier; null = lückenlos gesehen. */
        var gapS: Double? = null
        /** Vor dieser Lücke war der Nutzer am Einstieg (dort gewartet, zuletzt dort gesehen, oder noch nie gesehen). */
        var gapFromStop = false
        /** Fixes in Folge mit Fahrtempo seit dem letzten ohne bzw. seit der Lücke. */
        var fastFixes = 0
    }

    /**
     * Per GPS beobachteter Halt [stop] der laufenden Fahrt zur Zeit [at]: [departed] = er liegt in Fahrt hinter dem
     * Fahrzeug (abgefahren bzw. der Einstieg), sonst steht es dort (angekommen).
     */
    private class Anchor(val stop: Int, val at: Instant, val departed: Boolean)

    /** Nächster Punkt einer Linie zu einem Ort: Strecke entlang, Abstand, und der Abstand mit Seite (links positiv). */
    private class Hit(val s: Double, val dist: Double, val side: Double)

    /** Stand der Fahrt [leg] beim vorläufigen Ausstieg (für die Zurücknahme). [appended] = Fußweg wurde dafür angehängt. */
    private class PendingAlight(
        val leg: Int, val at: Instant, val position: LatLng?, val passed: Int, val along: Double,
        val anchor: Anchor?, val inZone: Boolean, val missed: Boolean, val wrong: Boolean, val appended: Boolean,
        /** Ort des Ausstiegs entlang der Linie samt Verlängerung ([offLine]). */
        val alongExt: Double,
        val alongAt: Instant?,
        val ownRide: Boolean,
        val anchored: Boolean,
        val unshifted: TransitItinerary?,
        /** Unterwegs ausgestiegen ([LEFT_SLOW_RAIL_S]): eigene Regeln für Bestätigung und Zurücknahme. */
        val left: Boolean
    ) {
        var fast = 0
        var fastest = 0f
        var away = false
        var fixTime: Instant? = null
        /** Fixes in Folge ohne Fahrtempo weit neben der verlassenen Linie ([LEFT_CONFIRM_M]). */
        var off = 0
        /** Bestätigt, bleibt aber widerrufbar (nur [left]). */
        var confirmed = false
    }

    /** Live-Daten derselben Verbindung übernehmen. false = andere Verbindung (dann neue TransitProgress anlegen). */
    fun updateItinerary(new: TransitItinerary): Boolean {
        if (new.legs.size != legs.size || !new.sameConnectionAs(itinerary)) return false
        val n = new.legs[legIdx].intermediateStops.size
        if (n != legs[legIdx].intermediateStops.size) { anchor = null; passed = min(passed, n) }
        // Laufende Fahrt: das Overlay fragt sie nicht mehr ab; ohne echte Echtzeit im Update gelten die bisherigen
        // (Overlay-)Zeiten weiter, eine größere neue Verspätung wird übernommen.
        val cur = legs[legIdx]
        val upd = new.legs[legIdx]
        val sameStops = upd.intermediateStops.size == cur.intermediateStops.size
        val riding = cur.isTransit && boarded
        // die laufende Fahrt ohne ihre Verschiebung nach GPS: darauf bauen die neuen Daten auf
        val was = unshifted?.legs?.getOrNull(legIdx)?.takeIf { anchored } ?: cur
        val plain = new.copy(legs = new.legs.mapIndexed { i, l ->
            when {
                // was hinter einem liegt, bleibt so, wie es war: neue Daten zur geplanten Fahrt ändern die gefahrene nicht
                i < legIdx -> legs[i]
                i == legIdx && riding && !upd.isLive && sameStops -> latest(was, l)
                // durchgebunden: Verspätung des Zugteils davor bleibt, solange der Abschnitt keine eigene Echtzeit hat
                i >= legIdx && !l.isLive && (shiftS[i] ?: 0L) > 0L -> shifted(l, shiftS[i]!!)
                else -> l
            }
        })
        // frühere Fahrt als die geplante: deren Echtzeit (auch ein Ausfall) betrifft sie nicht
        itinerary = if (riding && ownRide && sameStops) plain.copy(legs = plain.legs.mapIndexed { i, l -> if (i == legIdx) cur else l }) else plain
        geomCache.clear()
        when {
            // die Beobachtung per GPS bleibt über neue Daten hinweg der Bezug
            riding && anchored -> { unshifted = plain; reanchor(); settle(legIdx) }
            // zu Fuß nach einer Fahrt: der Fußweg beginnt mit ihrem Ende
            legIdx > 0 && !cur.isTransit && legs[legIdx - 1].isTransit -> settle(legIdx - 1)
        }
        return true
    }

    /**
     * Zeiten von [leg] ab Halt [from] (0 = Einstieg) um [s] Sekunden später (negativ: früher) — gerechnet von den Zeiten
     * in [base] (gleiche Halte); alles andere und die Halte davor bleiben wie in [leg].
     */
    private fun shifted(leg: TransitLeg, s: Long, from: Int = 0, base: TransitLeg = leg): TransitLeg {
        val b = base.allStops
        fun st(i: Int, x: TransitStop) = if (i < from) x else x.copy(arrival = b[i].arrival?.plusSeconds(s), departure = b[i].departure?.plusSeconds(s))
        return leg.copy(from = st(0, leg.from), to = st(b.lastIndex, leg.to),
            intermediateStops = leg.intermediateStops.mapIndexed { i, x -> st(i + 1, x) },
            startTime = if (from == 0) base.startTime.plusSeconds(s) else leg.startTime, endTime = base.endTime.plusSeconds(s))
    }

    /** Zeiten der laufenden Fahrt ab dem zuletzt per GPS beobachteten Halt an dessen Beobachtung hängen ([ANCHOR_LATE_S]). */
    private fun reanchor() {
        val a = anchor ?: return
        val leg = legs[legIdx]
        if (!leg.isTransit || !boarded || a.stop > leg.allStops.lastIndex) return
        // gemessen wird an den Zeiten ohne GPS, nicht an der vorigen Verschiebung
        val base = unshifted?.legs?.getOrNull(legIdx)?.takeIf { anchored && it.allStops.size == leg.allStops.size } ?: leg
        val t = a.at.epochSecond
        val dep = stopTime(base, a.stop).epochSecond
        val arr = min(dep, base.allStops[a.stop].arrival?.epochSecond ?: dep)
        val off = if (a.departed || t > dep) t - dep else min(0L, t - arr)
        val s = if (abs(off) >= ANCHOR_LATE_S) off else 0L
        if (s == 0L && !anchored) return
        if (!anchored) unshifted = itinerary
        anchored = true
        itinerary = itinerary.copy(legs = legs.mapIndexed { i, l -> if (i == legIdx) shifted(l, s, a.stop, base) else l })
        settle(legIdx)
    }

    /** Einstieg zurückgenommen: was die Fahrt nach GPS an den Zeiten verschoben hat, gilt nicht mehr. */
    private fun unanchor() {
        unshifted?.takeIf { anchored && it.legs.size == legs.size }?.let { itinerary = it; geomCache.clear() }
        unshifted = null
        anchored = false
        ownRide = false
        anchor = null
        dwellAt = null
    }

    /** Fußwege direkt nach Abschnitt [k] beginnen mit dessen Ende; das Ende der Verbindung wandert mit. */
    private fun settle(k: Int) {
        val out = legs.toMutableList()
        var i = k + 1
        while (i < out.size && !out[i].isTransit) {
            val s = out[i - 1].endTime.epochSecond - out[i].startTime.epochSecond
            if (s != 0L) out[i] = shifted(out[i], s)
            i++
        }
        val end = out.last().endTime
        itinerary = itinerary.copy(legs = out, endTime = end, durationSec = end.epochSecond - itinerary.startTime.epochSecond)
    }

    /** [old] mit Zeiten mindestens so spät wie in [new] (je Halt). */
    private fun latest(old: TransitLeg, new: TransitLeg): TransitLeg {
        fun mx(a: Instant?, b: Instant?) = if (a == null) b else if (b == null || !b.isAfter(a)) a else b
        fun st(o: TransitStop, n: TransitStop) = o.copy(arrival = mx(o.arrival, n.arrival), departure = mx(o.departure, n.departure))
        return old.copy(
            from = st(old.from, new.from), to = st(old.to, new.to),
            intermediateStops = old.intermediateStops.zip(new.intermediateStops) { o, n -> st(o, n) },
            startTime = mx(old.startTime, new.startTime)!!, endTime = mx(old.endTime, new.endTime)!!,
            cancelled = old.cancelled || new.cancelled, alerts = (old.alerts + new.alerts).distinctBy { it.header }
        )
    }

    /**
     * Ankunft am Ziel meldet die genaue Fußführung (Controller: Fuß-Regeln auf der Fußroute). Gilt nur auf dem letzten
     * Fußweg; die nächste [update] meldet ARRIVED.
     */
    fun walkGuideArrived() {
        if (legIdx == legs.lastIndex && !legs[legIdx].isTransit) walkGuideArrived = true
    }

    fun update(now: Instant, fix: TransitFix?): TransitGuidance {
        val gps = fix?.takeIf {
            (it.accuracyM == null || it.accuracyM <= RouteProgress.GOOD_FIX_ACCURACY_M) &&
                now.epochSecond - it.time.epochSecond <= FIX_MAX_AGE_S
        }
        if (startedAt == null) startedAt = now
        observe(now, gps)
        advance(now, gps)

        val leg = legs[legIdx]
        val riding = leg.isTransit && boarded && !arrived
        val k: Int? = if (leg.isTransit) legIdx else (legIdx + 1 until legs.size).firstOrNull { legs[it].isTransit }
        val p: Int? = k?.let { kk -> (0 until kk).lastOrNull { legs[it].isTransit } }
        val tLeg = k?.let { legs[it] }

        if (k != null && !riding && gps != null && gps.position.distanceTo(legs[k].from.position) <= NEAR_STOP_M &&
            now.epochSecond <= legs[k].startTime.epochSecond + AT_DEPARTURE_S) atStopAtDeparture += k
        if (k != null && !riding && missedLeg == null && !arrived) checkMissed(k, p, now, gps)

        val walkRemainM = if (!leg.isTransit && gps != null) walkRemaining(legIdx, gps) else null
        val walkRemainS: Long = when {
            leg.isTransit -> 0L
            walkRemainM != null -> (walkRemainM / walkSpeed(leg)).toLong()
            else -> max(0L, leg.endTime.epochSecond - now.epochSecond).coerceAtMost(leg.durationSec)
        }

        val phase = when {
            arrived -> TransitPhase.ARRIVED
            riding -> TransitPhase.RIDE
            k == null -> TransitPhase.WALK_TO_DESTINATION
            p != null -> TransitPhase.TRANSFER
            leg.isTransit -> TransitPhase.WAIT
            else -> TransitPhase.WALK_TO_STOP
        }

        val alightAt = if (riding) expected(legIdx, leg.allStops.lastIndex) else null
        val secToDep = if (!riding && tLeg != null) tLeg.startTime.epochSecond - now.epochSecond else null
        val secToAlight = alightAt?.let { it.epochSecond - now.epochSecond }
        val nextStop = if (riding) leg.allStops[min(passed + 1, leg.allStops.lastIndex)] else null
        val remainingStops = if (riding) leg.allStops.lastIndex - passed else 0
        val nextTransferIdx = if (riding) (legIdx + 1 until legs.size).firstOrNull { legs[it].isTransit } else null
        val nextTransfer = nextTransferIdx?.let { legs[it] }

        // nächste Fahrt ist durchgebunden: sitzen bleiben statt umsteigen
        val stayOnNext = legs.getOrNull(legIdx + 1)?.let { it.isTransit && it.interlineWithPreviousLeg } == true
        // Anschluss: Restzeit bis Abfahrt gegen Fahrtende + Fußweg (beim Fahren) bzw. Rest-Fußweg
        val slackS: Long? = when {
            k == null || riding || arrived || missedLeg != null -> null
            else -> secToDep!! - walkRemainS
        }
        val ridingSlackS: Long? = if (nextTransferIdx != null) {
            legs[nextTransferIdx].startTime.epochSecond - (alightAt!!.epochSecond + walkSecBetween(legIdx, nextTransferIdx))
        } else null
        val atRisk = (slackS != null && slackS < 0 && (p != null || walkRemainM != null)) || (ridingSlackS != null && ridingSlackS < 0)
        // Ankunft am Ziel: Ende der Verbindung. Kommt die laufende Fahrt nach Schätzung später an als gemeldet, verschiebt
        // das das Ende nur, wenn keine eigene Fahrt mehr folgt oder derselbe Zug weiterfährt; vor einem Umstieg zehrt es
        // an der Umsteigezeit, erst was darüber hinausgeht, kommt hinzu. Auf dem letzten Fußweg mindestens der Restweg.
        val overrunS = if (riding && alightAt != null) max(0L, alightAt.epochSecond - leg.endTime.epochSecond) else 0L
        val extraS = if (ridingSlackS == null || stayOnNext) overrunS else min(overrunS, max(0L, -ridingSlackS))
        val lastWalkS = if (legIdx == legs.lastIndex && !leg.isTransit && !arrived) walkRemainS else 0L
        val secToArrival = max(lastWalkS, legs.last().endTime.epochSecond + extraS - now.epochSecond)
        // Ausfall voraus; auf der laufenden Fahrt zählt nur noch der Ausstieg
        val cancelIdx = (legIdx until legs.size).firstOrNull { legs[it].isTransit && legs[it].isCancelled }
            ?.takeIf { !arrived && !(riding && it == legIdx && !leg.to.cancelled && !leg.to.alightingNotAllowed) }
        val replanReason = when {
            arrived -> null
            riding && missedAlight -> TransitReplanReason.MISSED_ALIGHT
            offPlan != null && !offPlanQuiet -> offPlan
            riding && wrongTrip -> TransitReplanReason.WRONG_TRIP
            strayed -> TransitReplanReason.WRONG_TRIP
            missedLeg != null -> TransitReplanReason.MISSED
            cancelIdx != null -> TransitReplanReason.CANCELLED
            else -> null
        }
        val stayOn = riding && stayOnNext

        // --- Ansagen ---
        val out = mutableListOf<TransitAnnouncement>()
        fun say(key: String, text: String, urgent: Boolean = false) {
            if (!spoken.add(key)) return
            out += TransitAnnouncement(key, text, urgent)
            key.split(':').getOrNull(1)?.toIntOrNull()?.let { lastSaidAt[it] = now }
        }

        /** Einmal je Fahrt, zusammen mit ihrer ersten Ansage: man sitzt in einer früheren als der geplanten. */
        fun earlyNote() = if (ownRide && spoken.add("early:$legIdx")) "Du fährst früher als geplant. " else ""

        if (!arrived && cancelIdx != null) {
            val c = legs[cancelIdx]
            say("cancel:$cancelIdx", "${c.lineLabel} fällt aus. Neue Verbindung wird gesucht.", urgent = true)
        }
        when {
            arrived -> say("arrived", if (arrivedByGps) "Ziel erreicht." else "Voraussichtlich am Ziel.")
            riding && missedAlight -> say("missedalight:$legIdx",
                "Ausstieg an ${leg.to.name} verpasst. Steig am nächsten Halt aus, eine neue Verbindung wird gesucht.", urgent = true)
            offPlan != null && !offPlanQuiet -> Unit  // woanders ausgestiegen: keine Ansagen mehr zum alten Plan, die Neuplanung läuft
            riding && wrongTrip -> say("wrongtrip:$legIdx", "Du bist offenbar nicht ${leg.mode.dative} ${leg.lineLabel}. Neue Verbindung ab hier wird gesucht.", urgent = true)
            strayed && tLeg != null -> say("wrongtrip:$k", "Du bist offenbar nicht ${tLeg.mode.dative} ${tLeg.lineLabel}. Neue Verbindung ab hier wird gesucht.", urgent = true)
            // Ausfall voraus: nicht mehr zur Abfahrt führen — auf der laufenden Fahrt aber weiter den Ausstieg ansagen
            cancelIdx != null && !riding -> Unit
            missedLeg != null -> {
                val m = legs[missedLeg!!]
                val prefix = if (p != null) "Anschluss an ${m.mode.accusative} ${m.lineLabel}" else m.lineLabel
                say("missed:$missedLeg", "$prefix verpasst. Neue Verbindung wird gesucht.", urgent = true)
            }
            riding -> {
                if (recovered == legIdx) say("recovered:$legIdx", "Du bist ${leg.mode.dative} ${leg.lineLabel}, die Begleitung geht weiter.")
                val alightDue = nextStop == leg.to && (leg.intermediateStops.isNotEmpty() || (secToAlight ?: 0) <= ALIGHT_ANNOUNCE_S)
                if (alightDue && stayOn) {
                    val n = legs[legIdx + 1]
                    if (say1("stay:$legIdx", "Nächster Halt ${leg.to.name}, sitzen bleiben: die Fahrt geht als ${lineTo(n)} weiter.", ::say)) {
                        spoken += "transfer:${legIdx + 1}"
                        remember(legIdx + 1)
                    }
                } else if (alightDue) {
                    if ("alight:$legIdx" !in spoken) say("alight:$legIdx", "${earlyNote()}Nächster Halt ${leg.to.name}, dort aussteigen.")
                } else if (remainingStops >= 2 && "ride:$legIdx" !in spoken) {
                    val min = (max(0L, secToAlight ?: 0) + 30) / 60
                    say("ride:$legIdx", "${earlyNote()}$remainingStops Stationen bis ${leg.to.name}, etwa ${minutes(min)}.")
                }
                if (ridingSlackS != null && ridingSlackS < 0 && nextTransfer != null && cancelIdx == null && !stayOn)
                    say("risk:$nextTransferIdx", "Anschluss an ${nextTransfer.mode.accusative} ${nextTransfer.lineLabel} ist gefährdet.")
            }
            k != null && tLeg != null -> {
                val secToDepNN = secToDep!!
                if (p == null) {
                    val leaveInS = secToDepNN - walkRemainS - GO_BUFFER_S
                    if (phase == TransitPhase.WALK_TO_STOP) {
                        if ("plan:$k" !in spoken && "go:$k" !in spoken && leaveInS > PLAN_MIN_S) {
                            say("plan:$k", "${lineTo(tLeg)} fährt um ${tLeg.startTime.localTime(tLeg.from.zone)}${platform(tLeg)}. " +
                                "Losgehen in ${minutes(leaveInS / 60)}.")
                            remember(k)
                        } else if (leaveInS <= 0 || "plan:$k" !in spoken) {
                            // knapp: gleich die Eile ansagen statt beides nacheinander
                            val lead = if (atRisk) "Beeil dich" else "Geh jetzt los"
                            if (say1("go:$k", "$lead: ${lineTo(tLeg)} fährt ${inMinutes(secToDepNN)}${platform(tLeg)}${delayNote(tLeg)}.", ::say)) {
                                remember(k)
                                if (atRisk) spoken += "hurry:$k"
                            }
                        }
                    } else if (say1("go:$k", "${lineTo(tLeg)} fährt ${inMinutes(secToDepNN)}${platform(tLeg)}${delayNote(tLeg)}.", ::say)) remember(k)
                    if (notThere(k, now, secToDepNN)) say("notthere:$k", "${tLeg.lineLabel} ist noch nicht da, ${tLeg.mode.pronoun} verspätet sich offenbar.")
                    remind(k, tLeg, now, secToDepNN, ::say)
                    if (atRisk && "go:$k" in spoken && secondsSince(lastSaidAt[k], now) >= HURRY_QUIET_S)
                        say("hurry:$k", "Beeil dich: ${tLeg.lineLabel} fährt ${inMinutes(secToDepNN)}.", urgent = true)
                } else {
                    val time = if (secToDepNN < 60) "${tLeg.mode.pronoun} fährt jetzt" else "${minutes(secToDepNN / 60)} Zeit"
                    if (say1("transfer:$k", "Umsteigen in ${tLeg.mode.accusative} ${lineTo(tLeg)}, $time" +
                            "${platform(tLeg, prefix = ", ")}${delayNote(tLeg)}.", ::say)) remember(k)
                    if (atRisk && !tLeg.interlineWithPreviousLeg) say("risk:$k", "Anschluss an ${tLeg.mode.accusative} ${tLeg.lineLabel} ist gefährdet.")
                    if (notThere(k, now, secToDepNN)) say("notthere:$k", "${tLeg.lineLabel} ist noch nicht da, ${tLeg.mode.pronoun} verspätet sich offenbar.")
                    remind(k, tLeg, now, secToDepNN, ::say)
                }
                announceChanges(k, now, ::say)
            }
            else -> if (legIdx == legs.lastIndex && legs.take(legIdx).any { it.isTransit }) {
                val rest = walkRemainM ?: leg.distanceM ?: 0.0
                if (rest >= WALK_DEST_MIN_M) say("walkdest", "Noch ${(Math.round(rest / 50.0) * 50)} Meter zu Fuß zum Ziel.")
            }
        }

        return TransitGuidance(
            phase = phase,
            legIndex = legIdx,
            currentLeg = leg,
            transitLeg = tLeg,
            transitLegIndex = k,
            nextTransfer = nextTransfer,
            nextStop = nextStop,
            remainingStops = remainingStops,
            secondsToDeparture = secToDep,
            secondsToAlight = secToAlight,
            secondsToArrival = secToArrival,
            delaySec = tLeg?.let { if (riding) it.to.arrivalDelaySec ?: it.arrivalDelaySec else it.departureDelaySec },
            distanceToStopM = walkRemainM,
            connectionAtRisk = atRisk,
            connectionMissed = missedLeg != null,
            replanSuggested = replanReason != null,
            estimating = gps == null,
            announcements = out.sortedByDescending { it.urgent },
            replanReason = replanReason,
            nextStopIndex = if (riding) min(passed + 1, leg.allStops.lastIndex) else null,
            alight = when {
                alightReverted -> TransitAlight.REVERTED
                pending?.confirmed == false -> TransitAlight.PROVISIONAL
                !riding && (0 until legIdx).any { legs[it].isTransit } -> TransitAlight.CONFIRMED
                else -> null
            }
        )
    }

    // ---------- Fortschritt ----------

    /**
     * Bewegung aus den guten Fixes: Tempo (Angabe des Empfängers, sonst Versatz seit dem vorigen Fix — ein Fix ohne beides
     * sagt nichts und zählt weder als Stand noch als Fahrt), Stand und Gehtempo in Folge. Eine Lücke über
     * [FIX_MAX_AGE_S] beginnt neu.
     */
    private fun observe(now: Instant, gps: TransitFix?) {
        val prev = motionFix
        val gapS = prev?.let { (gps?.time ?: now).epochSecond - it.time.epochSecond }
        if (gapS != null && gapS > FIX_MAX_AGE_S) {
            motionFix = null; speedNow = null; standFixes = 0; standSince = null; walkSince = null
            // was in der Lücke war, ist unbekannt
            slowSince = null; slowFrom = null; slowWalkS = 0L; slowWalking = false
            rollFixes = 0; rollSince = null
        }
        if (gps == null || gps.time == prev?.time) return
        prevGpsAt = lastGpsAt
        prevGpsPos = lastGpsPos
        lastGpsAt = gps.time
        lastGpsPos = gps.position
        val dt = motionFix?.let { (gps.time.toEpochMilli() - it.time.toEpochMilli()) / 1000.0 }?.takeIf { it > 0 }
        val moved = dt?.let { (motionFix!!.position.distanceTo(gps.position) / it).toFloat() }
        motionFix = gps
        speedNow = gps.speedMs ?: moved
        // Stand: das kleinere aus Angabe und Versatz (die Angabe rauscht im Stand nach oben, der Versatz bei Sprüngen)
        if (listOfNotNull(gps.speedMs, moved).minOrNull()?.let { it < ALIGHT_STOPPED_MS } == true) {
            standFixes++
            if (standSince == null) standSince = gps.time
        } else { standFixes = 0; standSince = null }
        if ((speedNow ?: 0f) >= MISSED_ALIGHT_MIN_MS) stood = false
        val walking = speedNow?.let { it >= ALIGHT_WALK_MIN_MS && it < ALIGHT_WALK_MAX_MS } == true
        walkSince = if (walking) walkSince ?: gps.time else null
        // ohne Fahrtempo: Stehen und Gehen zusammen, bis wieder ein Fix Fahrtempo zeigt. Als Gehen zählt nur die Zeit
        // zwischen zwei Fixes in Folge mit Gehtempo.
        val v = speedNow
        if (v != null && v >= BOARD_MIN_SPEED_MS) {
            if (rollFixes++ == 0) rollSince = gps.time
            slowWalking = false
            // die Langsamphase endet erst mit dem zweiten Fix in Folge mit Fahrtempo: ein einzelner ist Tempo-Rauschen
            if (rollFixes >= 2) { slowSince = null; slowFrom = null; slowWalkS = 0L }
        } else {
            rollFixes = 0
            rollSince = null
        }
        if (v != null && v < BOARD_MIN_SPEED_MS) {
            if (slowSince == null) { slowSince = gps.time; slowFrom = gps }
            if (walking && slowWalking && dt != null) slowWalkS += Math.round(dt)
            slowWalking = walking
        }
    }

    private fun secondsSince(t: Instant?, now: Instant): Long = t?.let { now.epochSecond - it.epochSecond } ?: -1L

    private fun advance(now: Instant, gps: TransitFix?) {
        recovered = null
        alightReverted = false
        checkPendingAlight(now, gps)
        while (!arrived) {
            val leg = legs[legIdx]
            // woanders ausgestiegen oder Fahrt verpasst und auf eigenem Weg am Ziel: der Plan führt nicht mehr dorthin, das
            // Ziel bleibt es
            if ((offPlan != null || missedLeg != null) && !(legIdx == legs.lastIndex && !leg.isTransit) && atDestination(now, gps)) {
                arrived = true; arrivedByGps = true; pending = null
                return
            }
            if (!leg.isTransit) {
                if (legIdx == legs.lastIndex) {
                    val d = gps?.position?.distanceTo(leg.to.position)
                    if (gps != null) walkRemaining(legIdx, gps)  // nur für die Anzeige (Restweg)
                    arrivedByGps = walkGuideArrived || atDestination(now, gps)
                    // sonst die Uhr: deutlich nach Plan-Ende und dann „voraussichtlich“ (schlechtes GPS am Ziel, Zielpunkt
                    // unerreichbar abseits); Plan-Ende zählt frühestens ab dem tatsächlichen Ausstieg
                    val planEnd = maxOf(leg.endTime, (alightedAt[legIdx - 1] ?: leg.startTime).plusSeconds(leg.durationSec))
                    // ... und nur im Plan: wer woanders ausgestiegen ist, ist nicht nach Uhr am Ziel
                    arrived = arrivedByGps ||
                        offPlan == null && now.epochSecond >= planEnd.epochSecond + ARRIVE_NO_GPS_S && (d == null || d <= NEAR_STOP_M)
                    return
                }
                // woanders ausgestiegen: der Fußweg des Plans gilt nicht nach Uhr als gegangen
                val reached = if (gps != null) walkRemaining(legIdx, gps) <= AT_STOP_M else offPlan == null && !now.isBefore(leg.endTime)
                if (gps != null && legs[legIdx + 1].isTransit && boardingSeen(legIdx + 1, gps, now)) { next(boardedNext = true); onBoarded(now, gps); continue }
                if (reached) { next(boardedNext = false); continue }
                return
            }
            if (!boarded) {
                val fromStop = gps?.position?.distanceTo(leg.from.position)
                if (fromStop != null && fromStop <= NEAR_STOP_M) { lastAtStop = now; waitedAt = legIdx; strayed = false }
                // auch nach „verpasst“ weiter auf den Einstieg achten (Verspätung, die keine Quelle kannte)
                val board = !leg.isCancelled && if (gps != null) boardingSeen(legIdx, gps, now)
                    else offPlan == null && missedLeg != legIdx && !now.isBefore(leg.startTime) && feasible(legIdx) &&
                        lastAtStop?.let { now.epochSecond - it.epochSecond >= GPS_HOLD_S } != false
                if (board) { boarded = true; along = 0.0; onBoarded(now, gps); continue }
                // am Einstieg gewartet und mit Fahrtempo weit weg, ohne dass der Fix an die Linie passt: anderes Fahrzeug.
                // „Passt nicht“ heißt wie beim Fahren weit neben der Linie ([WRONG_TRIP_M]): die Geometrie kann grob sein,
                // und die richtige Fahrt verläuft dann ein Stück neben ihr
                if (gps != null && !leg.isCancelled && missedLeg == null && waitedAt == legIdx && rollFixes >= 2 && fromStop!! > STRAY_M &&
                    boardRun?.let { it.leg == legIdx && it.at == gps.time } != true && leg.geometry.size >= 2 &&
                    OsmRouteMatcher.deviations(listOf(gps.position), leg.geometry)[0] > WRONG_TRIP_M) strayed = true
                return
            }
            // nach Uhr eingestiegen, GPS zeigt den Nutzer aber weiter am Einstieg: zurücknehmen, damit „verpasst“ greifen kann
            // ... aber nicht, wenn die Fahrt per GPS schon einen Halt oder ein gutes Stück weit gekommen ist
            val firstStopM = if (leg.geometry.size >= 2) geom(legIdx).stopAlong.getOrNull(1) else null
            val underway = along >= UNBOARD_MAX_M || firstStopM != null && along >= firstStopM + STOP_PASS_M
            if (gps != null && !underway && now.epochSecond - leg.startTime.epochSecond >= UNBOARD_AFTER_S &&
                gps.position.distanceTo(leg.from.position) <= NEAR_STOP_M && alongLine(legIdx, gps) < BOARD_ALONG_M) {
                boarded = false
                lastAtStop = now
                passed = 0
                along = 0.0
                unanchor()
                return
            }
            // ab der Haltezone nicht mehr auf die falsche Fahrt achten: hinter dem Ausstieg endet die Linie, wer dort
            // weiterfährt, ist durchgefahren oder sitzt schon in der nächsten Fahrt
            val wrong = !missedAlight && !inAlightZone && watchWrongTrip(now, gps)
            if (wrong && !leftVehicle(now, gps)) return
            if (!wrong) trackStops(now, gps)
            if (wrong || alighted(now, gps)) {
                val elsewhere = when {
                    wrong -> TransitReplanReason.WRONG_TRIP
                    missedAlight -> TransitReplanReason.MISSED_ALIGHT
                    leftEarly -> TransitReplanReason.LEFT_EARLY
                    else -> null
                }
                // letzte Fahrt: am Ziel ist nur, wer am geplanten Halt aussteigt (ohne GPS: wer nach Uhr ankommt)
                val atStop = gps == null || inAlightZone || gps.position.distanceTo(leg.to.position) <= NEAR_STOP_M
                if (legIdx == legs.lastIndex && elsewhere == null && atStop) { arrived = true; return }
                val end = if (gps != null) now else minOf(now, expected(legIdx, leg.allStops.lastIndex))
                // sonst von dort zu Fuß zum geplanten Ausstieg (= Ziel), widerrufbar wie jeder Ausstieg
                val appended = legIdx == legs.lastIndex
                if (appended) itinerary = itinerary.copy(legs = legs + walkFrom(gps?.position ?: leg.to.position, leg.to, end))
                val interlined = legs[legIdx + 1].let { it.isTransit && it.interlineWithPreviousLeg }
                val alongExt = if (gps != null && leg.geometry.size >= 2) offLine(legIdx, gps.position, along).first else along
                val snapshot = PendingAlight(legIdx, now, gps?.position, passed, along, anchor, inAlightZone, missedAlight, wrong, appended, alongExt, alongAt,
                    ownRide, anchored, unshifted, left = elsewhere == TransitReplanReason.LEFT_EARLY)
                // am Gehen erkannt (nicht nur am Stand): der Fahrgast hat das Fahrzeug verlassen
                snapshot.away = gps != null && secondsSince(walkSince, gps.time) >= ALIGHT_WALK_AFTER_STAND_S
                alightedAt[legIdx] = end
                if (interlined) {
                    // derselbe Zug fährt weiter: Abfahrt = tatsächliche Ankunft + geplante Standzeit
                    val n = legs[legIdx + 1]
                    val dwell = max(0L, n.scheduledStartTime.epochSecond - leg.scheduledEndTime.epochSecond)
                    val s = end.epochSecond + dwell - n.startTime.epochSecond
                    if (s > 0) {
                        shiftS[legIdx + 1] = s
                        itinerary = itinerary.copy(legs = legs.mapIndexed { i, l -> if (i == legIdx + 1) shifted(l, s) else l })
                    }
                }
                val walkable = elsewhere == TransitReplanReason.LEFT_EARLY && gps != null &&
                    (legIdx + 1 until legs.size).none { legs[it].isTransit } && gps.position.distanceTo(leg.to.position) <= LEFT_WALK_M
                next(boardedNext = false)
                offPlan = elsewhere
                offPlanQuiet = walkable
                pending = snapshot.takeIf { !interlined }  // durchgebunden: kein Ausstieg, nichts zurückzunehmen
                continue
            }
            return
        }
    }

    /** Am Zielpunkt (nicht im Vorbeifahren) oder in seiner Nähe zum Stehen gekommen — siehe [ARRIVE_DEST_M]. */
    private fun atDestination(now: Instant, gps: TransitFix?): Boolean {
        val d = gps?.position?.distanceTo(legs.last().to.position) ?: return false
        if (gps.time != destFixTime) {
            destFixTime = gps.time
            destFixes = if (d <= ARRIVE_DEST_M) destFixes + 1 else 0
        }
        val sure = destFixes >= 2 || (gps.accuracyM ?: 0f) <= ARRIVE_DEST_M / 2
        return d <= ARRIVE_DEST_M && sure && (speedNow ?: 0f) < ALIGHT_WALK_MAX_MS ||
            d <= ARRIVE_NEAR_M && secondsSince(standSince, now) >= ARRIVE_STAND_S
    }

    /** Fußweg von [from] zum Halt [to] ab [start] (Luftlinie, [WALK_SPEED_MS]). */
    private fun walkFrom(from: LatLng, to: TransitStop, start: Instant): TransitLeg {
        val d = from.distanceTo(to.position)
        val end = start.plusSeconds((d / WALK_SPEED_MS).toLong())
        return TransitLeg(TransitMode.WALK, TransitStop("Ausstieg", from, isStop = false), to, start, end, start, end,
            end.epochSecond - start.epochSecond, geometry = listOf(from, to.position), distanceM = d)
    }

    /**
     * Vorläufigen Ausstieg bestätigen oder zurücknehmen (siehe [ALIGHT_CONFIRM_S]) — auch über den folgenden Fußweg
     * hinaus, falls der sofort als gegangen gilt (Umstieg am Nachbarsteig). Fahrtempo in Fahrtrichtung der verlassenen
     * Fahrt heißt: noch im Fahrzeug — außer es passt zur nächsten Fahrt ([onNextRide]): dann ist es deren Einstieg, den
     * [boardingSeen] erkennt. Ob der Ausstieg nach einer Zurücknahme inzwischen durchfahren ist, entscheidet danach wie
     * sonst der Abstand hinter dem Halt.
     */
    private fun checkPendingAlight(now: Instant, gps: TransitFix?) {
        val a = pending ?: return
        // am Ziel, wieder in einer Fahrt, oder nach „unterwegs ausgestiegen“ zurück im Plan: nichts mehr zurückzunehmen
        if (arrived || boarded || a.confirmed && offPlan == null) { pending = null; return }
        if (gps != null && gps.time != a.fixTime) {
            a.fixTime = gps.time
            val v = speedNow ?: 0f
            // Lage zur verlassenen Linie bzw. ihrer Verlängerung (die Richtung einer falschen Fahrt und eines Abschnitts
            // ohne Geometrie ist unbekannt)
            val line = if (!a.wrong && legs[a.leg].geometry.size >= 2) offLine(a.leg, gps.position, a.along) else null
            val onLine = line != null && line.second <= ALIGHT_LATERAL_M
            // Fahrzeug, nicht Läufer: über Lauftempo — oder mit Fahrtempo auf der Linie in Fahrtrichtung, dann aber
            // wenigstens einmal über Lauftempo (auch an der Linie entlang wird gerannt und Rad gefahren)
            val ahead = onLine && line!!.first >= a.alongExt - ALONG_SLACK_M
            // am Umstiegshalt gewesen ([TRANSFER_DWELL_S]): danach ist Fahrtempo auf der Linie des Anschlusses der Anschluss
            val dwelt = !a.left && a.position != null && now.epochSecond - a.at.epochSecond >= TRANSFER_DWELL_S
            val driving = v >= BOARD_MIN_SPEED_MS && (a.left || v >= ALIGHT_REVERT_RUN_MS || ahead) &&
                !onNextRide(a.leg, gps, now, cancelledToo = true, early = !ahead || dwelt, tight = ahead && dwelt)
            if (driving) { a.fast++; a.fastest = max(a.fastest, v) } else { a.fast = 0; a.fastest = 0f }
            if (a.left) {
                // unterwegs ausgestiegen: billig zurückzunehmen, teuer zu bestätigen
                if (a.fast >= LEFT_FIXES) { revertAlight(a, now); return }
                a.off = if (v < BOARD_MIN_SPEED_MS && line != null && line.second > LEFT_CONFIRM_M) a.off + 1 else 0
                if (a.off >= LEFT_FIXES) a.confirmed = true
            }
            val moved = a.position?.distanceTo(gps.position)
            // gegangen: ohne Fahrtempo quer zur Linie oder zurück versetzt — nach vorn entlang der Linie rollt auch ein
            // langsam anfahrendes Fahrzeug, dort zählt nur anhaltendes Gehtempo
            val forward = onLine && line!!.first > a.alongExt
            if (v < BOARD_MIN_SPEED_MS && moved != null && moved >= ALIGHT_LATERAL_M && line != null && !forward ||
                secondsSince(walkSince, gps.time) >= ALIGHT_WALKING_S) a.away = true
            if (a.fast >= ALIGHT_REVERT_FIXES && a.fastest >= ALIGHT_REVERT_RUN_MS && (moved == null || moved >= ALIGHT_REVERT_MOVE_M)) {
                revertAlight(a, now)
                return
            }
        }
        // bestätigt nach der Frist — aber nur, wer gegangen ist: wer am Ort bleibt, kann auch noch im haltenden Fahrzeug
        // sitzen (langer Aufenthalt), allerdings nicht beliebig lange. Ohne Ort (Ausstieg nach Uhr) zählt die Frist allein.
        val age = now.epochSecond - a.at.epochSecond
        if (a.left) { if (age > ALIGHT_PROVISIONAL_MAX_S) a.confirmed = true }
        else if (age > ALIGHT_CONFIRM_S && (a.position == null || a.away) || age > ALIGHT_PROVISIONAL_MAX_S) pending = null
    }

    /** Vorläufigen Ausstieg [a] zurücknehmen: die Fahrt läuft mit dem Stand von vorher weiter. */
    private fun revertAlight(a: PendingAlight, now: Instant) {
        if (a.appended) { itinerary = itinerary.copy(legs = legs.dropLast(1)); geomCache.clear() }
        next(boardedNext = true)
        legIdx = a.leg
        passed = a.passed
        along = a.along
        anchor = a.anchor
        // Zeit des letzten Werts von damals: seither kann das Fahrzeug weit gekommen sein (Ausstieg nach Uhr im Tunnel)
        alongAt = a.alongAt ?: now
        inAlightZone = a.inZone
        halted = a.inZone
        missedAlight = a.missed
        wrongTrip = a.wrong
        clockVoid = true
        ownRide = a.ownRide
        anchored = a.anchored
        unshifted = a.unshifted
        alightedAt.remove(a.leg)
        if ((missedLeg ?: -1) > a.leg) missedLeg = null
        pending = null
        alightReverted = true
    }

    /**
     * Passt der Fix zur nächsten geplanten Fahrt nach Abschnitt [after] — auf ihrer Linie und frühestens [BOARD_EARLY_S]
     * vor ihrer Abfahrt (dieselbe Frist wie beim Einstieg, siehe [boardingSeen])? Dann ist Fahrtempo hinter dem Ausstieg
     * weder „sitzen geblieben“ noch „durchgefahren“, sondern der Anschluss. [cancelledToo]: auch wenn die Fahrt ausfällt
     * — dann fährt dort die nächste der Linie, in der verlassenen Fahrt sitzt der Fahrgast jedenfalls nicht mehr.
     * [early]: ohne die Frist — wer nicht in Fahrtrichtung der verlassenen Linie unterwegs ist oder nach dem Ausstieg
     * eine Weile am Umstiegshalt war, kann auf der Linie des Anschlusses nur in einer früheren Fahrt sitzen.
     * [tight]: nur dicht an der Linie des Anschlusses ([ALIGHT_LATERAL_M]) — wer nach dem Aufenthalt in Fahrtrichtung der
     * verlassenen Linie weiterfährt, ist am Halt sonst immer in der Nähe des Anschlusses, auch wenn der woandershin führt.
     */
    private fun onNextRide(after: Int, gps: TransitFix, now: Instant, cancelledToo: Boolean = false, early: Boolean = false, tight: Boolean = false): Boolean {
        val n = (after + 1 until legs.size).firstOrNull { legs[it].isTransit }?.let { legs[it] } ?: return false
        return (cancelledToo || !n.isCancelled) && (early || now.epochSecond >= n.startTime.epochSecond - BOARD_EARLY_S) && n.geometry.size >= 2 &&
            OsmRouteMatcher.deviations(listOf(gps.position), n.geometry)[0] <= (if (tight) ALIGHT_LATERAL_M else ON_LINE_M)
    }

    private fun next(boardedNext: Boolean) {
        legIdx++
        boarded = boardedNext
        passed = 0
        along = 0.0
        anchor = null
        alongAt = null
        lastAtStop = null
        offLine = 0
        offLineSince = null
        wrongTrip = false
        inAlightZone = false
        stood = false
        halted = false
        zoneFixTime = null
        pastFixes = 0
        missedAlight = false
        offPlan = null
        offPlanQuiet = false
        clockVoid = false
        leftEarly = false
        leftFixes = 0
        ownRide = false
        anchored = false
        unshifted = null
        dwellAt = null
        aheadS = null
        backFixes = 0
        backSince = null
        strayed = false
    }

    /**
     * Eingestiegen in [legIdx]: war die Fahrt als verpasst gemeldet, ist sie es nicht mehr. Per GPS erkannt und deutlich
     * neben der Abfahrtszeit (Verspätung, die keine Quelle kannte, die nächste oder eine frühere Fahrt auf der Strecke):
     * Zeiten ab jetzt ([ANCHOR_LATE_S]).
     */
    private fun onBoarded(now: Instant, gps: TransitFix?) {
        if (missedLeg == legIdx) { missedLeg = null; recovered = legIdx }
        offPlan = null
        offPlanQuiet = false
        pending = null
        lastAtStop = null
        alongAt = now
        // so weit hat die Reihe der Fixes den Einstieg belegt
        val seen = boardRun?.takeIf { it.leg == legIdx }?.s
        boardRun = null
        strayed = false
        // was vor dem Einstieg war (Warten, Gehen am Steig), sagt nichts über die Fahrt
        slowSince = null; slowFrom = null; slowWalkS = 0L; slowWalking = false
        if (gps != null) {
            along = seen ?: alongLine(legIdx, gps)
            // weit entlang erkannt (Begleitung erst unterwegs gestartet): bis dorthin passierte Halte zählen
            val g = if (legs[legIdx].geometry.size >= 2) geom(legIdx) else null
            if (g != null) passed = (1 until legs[legIdx].allStops.lastIndex).count { g.stopAlong[it] + STOP_PASS_M <= along }
            ownRide = now.epochSecond < legs[legIdx].startTime.epochSecond - BOARD_EARLY_S
            if (abs(now.epochSecond - stopTime(legs[legIdx], passed).epochSecond) > ANCHOR_LATE_S) { anchor = Anchor(passed, now, departed = true); reanchor() }
        }
    }

    /**
     * Beim Fahren: mehrere gute Fixes in Folge weit neben der Linie = andere Fahrt (gemeinsame Stammstrecke, falscher Ast),
     * ebenso Fahrtempo weit hinter dem schon erreichten Punkt der Linie (Gegenrichtung, [WRONG_BACK_M]).
     * Dann steht der Fortschritt (keine Schätzung nach Uhr), bis GPS wieder auf der Linie liegt. true = falsche Fahrt.
     */
    private fun watchWrongTrip(now: Instant, gps: TransitFix?): Boolean {
        val leg = legs[legIdx]
        if (gps != null && gps.time != lastFixTime && leg.geometry.size >= 2) {
            lastFixTime = gps.time
            val lateral = OsmRouteMatcher.deviations(listOf(gps.position), leg.geometry)[0]
            // Gegenrichtung: der Fix passt nicht an den Teil der Linie voraus, wohl aber weit hinter den erreichten Punkt
            val ahead = nearest(legIdx, gps.position, along - ALONG_SLACK_M, Double.MAX_VALUE)
            val back = if (ahead != null && ahead.dist <= ON_LINE_M) null
                else nearest(legIdx, gps.position, 0.0, along - WRONG_BACK_M)?.takeIf { it.dist <= ON_LINE_M }
            if (back == null) backFixes = 0
            else if ((gps.speedMs ?: speedNow ?: 0f) >= BOARD_MIN_SPEED_MS) {
                // Rückstand gehalten und nicht kleiner geworden; einzelne Fixes dürfen ruckeln
                val lag = along - back.s
                if (backFixes++ == 0) { backSince = gps.time; backS = lag }
                if (backFixes >= WRONG_BACK_FIXES && gps.time.epochSecond - backSince!!.epochSecond >= WRONG_TRIP_MIN_S && lag >= backS) wrongTrip = true
            }
            if (lateral > WRONG_TRIP_M) {
                if (offLine++ == 0) offLineSince = gps.time
                if (offLine >= WRONG_TRIP_FIXES && gps.time.epochSecond - offLineSince!!.epochSecond >= WRONG_TRIP_MIN_S) wrongTrip = true
            } else if (lateral <= ON_LINE_M && back == null) {
                offLine = 0
                if (wrongTrip) { wrongTrip = false; stood = false }
            }
        }
        return wrongTrip
    }

    /**
     * Fahrzeug irgendwo verlassen (falsche Fahrt, durchgefahren)? Ohne Haltezone ist jeder Stand zunächst ein Halt des
     * Fahrzeugs (Haltestelle, Ampel, Signal) — darum nur die vorsichtigen Regeln von [ALIGHT_ZONE_TRAM_M]: langer Stand,
     * Stand und danach Gehen, oder anhaltend Gehtempo; ohne GPS nach langer Funkstille.
     */
    private fun leftVehicle(now: Instant, gps: TransitFix?): Boolean {
        if (gps == null) return secondsSince(lastGpsAt, now) >= ARRIVE_NO_GPS_S
        if (standFixes >= ALIGHT_STOPPED_FIXES) stood = true
        val walkingS = secondsSince(walkSince, gps.time)
        return secondsSince(standSince, gps.time) >= ALIGHT_EARLY_STAND_S ||
            stood && walkingS >= ALIGHT_WALK_AFTER_STAND_S || walkingS >= ALIGHT_WALKING_S
    }

    /**
     * Lage von [p] zur Fahrt [k]: Strecke entlang der Linie (gesucht ab [fromS] − 100 m) und Querabstand, je in m. Hinter
     * dem Linienende gilt die gerade Verlängerung ihrer letzten Strecke: die Geometrie endet am Ausstieg, das Fahrzeug
     * fährt dort aber zunächst geradeaus weiter — „neben der Linie“ ist erst, wer quer dazu weggeht.
     */
    private fun offLine(k: Int, p: LatLng, fromS: Double): Pair<Double, Double> {
        val line = legs[k].geometry
        val g = geom(k)
        val along = RouteAlternatives.along(line, g.cum, p, fromS)
        val lateral = OsmRouteMatcher.deviations(listOf(p), line)[0]
        val end = line.last()
        val before = line.lastOrNull { it.distanceTo(end) >= 1.0 }
        if (along < g.length - 1.0 || before == null) return along to lateral
        val kx = 111_320.0 * cos(Math.toRadians(end.lat))
        val ux = (end.lng - before.lng) * kx
        val uy = (end.lat - before.lat) * 111_320.0
        val wx = (p.lng - end.lng) * kx
        val wy = (p.lat - end.lat) * 111_320.0
        val len = hypot(ux, uy)
        val ahead = (wx * ux + wy * uy) / len
        return if (ahead <= 0) along to lateral else g.length + ahead to abs(wx * uy - wy * ux) / len
    }

    /** GPS-Position entlang der Fahrt [k] (m ab Einstieg). */
    private fun alongLine(k: Int, gps: TransitFix): Double =
        if (legs[k].geometry.size < 2) 0.0 else RouteAlternatives.along(legs[k].geometry, geom(k).cum, gps.position, 0.0)

    /** Am Steig mit GPS, Abfahrt seit [NOT_THERE_S] vorbei, nicht eingestiegen: Fahrzeug offenbar verspätet. */
    private fun notThere(k: Int, now: Instant, secToDep: Long): Boolean =
        legIdx == k && !boarded && missedLeg == null && -secToDep >= NOT_THERE_S && k in atStopAtDeparture &&
            lastAtStop?.let { now.epochSecond - it.epochSecond <= FIX_MAX_AGE_S } == true

    private fun checkMissed(k: Int, p: Int?, now: Instant, gps: TransitFix?) {
        val dep = legs[k].startTime.epochSecond
        val late = now.epochSecond - dep
        if (late < 0) return
        if (gps != null) {
            val nearStop = gps.position.distanceTo(legs[k].from.position) <= NEAR_STOP_M
            // lange Geduld nur, wenn er schon zur Abfahrt am Steig stand (sonst ist das Fahrzeug wohl weg)
            val limit = when {
                !nearStop -> MISSED_AWAY_S
                k in atStopAtDeparture -> MISSED_AT_STOP_S
                else -> NOT_THERE_S
            }
            if (late >= limit) missedLeg = k
        } else if (p != null && !feasible(k) && !legs[k].interlineWithPreviousLeg) missedLeg = k
    }

    /** Ohne GPS: Anschluss laut Ist-Zeiten erreichbar (Ankunft vorher + Fußweg ≤ Abfahrt + Puffer)? */
    private fun feasible(k: Int): Boolean {
        if (legs[k].interlineWithPreviousLeg) return true  // sitzen bleiben
        val p = (0 until k).lastOrNull { legs[it].isTransit } ?: return true
        val arr = if (p == legIdx && boarded) expected(p, legs[p].allStops.lastIndex) else alightedAt[p] ?: legs[p].endTime
        return arr.epochSecond + walkSecBetween(p, k) <= legs[k].startTime.epochSecond + TRANSFER_SLACK_S
    }

    private fun walkSecBetween(p: Int, k: Int) = (p + 1 until k).sumOf { if (legs[it].isTransit) 0L else legs[it].durationSec }

    /** Einstieg in Fahrt [k] per GPS belegt? Regeln siehe [BOARD_EARLY_S]. */
    private fun boardingSeen(k: Int, gps: TransitFix, now: Instant): Boolean {
        val leg = legs[k]
        if (leg.geometry.size < 2) return false
        val fast = (gps.speedMs ?: speedNow ?: 0f) >= BOARD_MIN_SPEED_MS
        if (gps.time != boardFixTime || boardRun?.leg != k) {
            boardFixTime = gps.time
            // Empfangslücke vor diesem Fix: kein guter Fix in den Sekunden davor, obwohl die Begleitung lief
            val gap = (prevGpsAt ?: startedAt)?.let { gps.time.epochSecond - it.epochSecond > FIX_MAX_AGE_S } == true
            // die Reihe hält, solange der Fix an der Linie liegt, wo das Fahrzeug seit dem vorigen sein kann, und nicht
            // zurückfällt; sie beginnt an der frühesten Stelle der Linie, an der der Fix liegt
            val run = boardRun?.takeIf { it.leg == k }
            val on = run?.let { r ->
                val reach = MAX_SPEED_MS * max(1L, gps.time.epochSecond - r.at.epochSecond) + ALONG_SLACK_M
                nearest(k, gps.position, r.s - ALONG_SLACK_M, r.s + reach)?.takeIf { it.dist <= ON_LINE_M }
            }
            // vor der Lücke am Einstieg: dort gewartet, zuletzt in seiner Umgebung gesehen — oder noch nie gesehen
            val fromStop = run?.waited == true || prevGpsPos?.let { it.distanceTo(leg.from.position) <= NEAR_STOP_M } ?: true
            val cur = if (run != null && on != null) run.also { it.s = max(it.s, on.s); it.at = gps.time } else {
                val joined = run != null || boardOffAt?.let { gps.time.epochSecond - it.epochSecond <= FIX_MAX_AGE_S } == true
                firstOnLine(k, gps.position)?.let { BoardRun(k, it.s, joined, gps.time) }
            }
            boardRun = cur
            if (cur == null) boardOffAt = gps.time
            else {
                // was in der Lücke zurückgelegt wurde, hat niemand gesehen: Fahrtempo zählt erst wieder ab hier
                if (gap) { cur.gapS = cur.s; cur.gapFromStop = fromStop; cur.fastFixes = 0 }
                if (fast) cur.fastFixes++ else {
                    cur.slowS = cur.s
                    cur.fastFixes = 0
                    // am Einstieg (wieder) ohne Fahrtempo gesehen: ab hier zählt, was lückenlos folgt
                    if (cur.s <= BOARD_ALONG_M) { cur.waited = true; cur.gapS = null }
                }
            }
        }
        val run = boardRun?.takeIf { it.leg == k && it.at == gps.time } ?: return false
        if (run.s < BOARD_ALONG_M) return false
        val fromStop = run.fromS <= BOARD_ALONG_M
        // Fahrtempo über Strecke, nicht nur an einem Fix
        val rolled = fast && run.s - run.slowS >= BOARD_PROGRESS_M
        // frühere Fahrt: nur mit Fahrtempo — wer am Einstieg gewartet hat und von dort lückenlos gesehen wird, oder nach
        // einer Empfangslücke über eine lange, gesehene Strecke
        if (now.epochSecond < leg.startTime.epochSecond - BOARD_EARLY_S) {
            val gapS = run.gapS ?: return rolled && fromStop && run.waited
            return rolled && run.gapFromStop && run.s - max(run.slowS, gapS) >= BOARD_UNSEEN_M && run.fastFixes >= BOARD_UNSEEN_FIXES
        }
        if (!fromStop && run.s - run.fromS < BOARD_PROGRESS_M) return false
        // langsam (Ampel, Stau) zählt erst weiter entlang der Linie
        return rolled || run.s >= 2 * BOARD_ALONG_M
    }

    /**
     * Nächster Punkt der Linie von Fahrt [k] zu [p], gesucht nur zwischen [sMin] und [sMax] entlang der Linie. Wo sie
     * sich selbst nahekommt (Gegenspur, Schleife, Hin- und Rückweg auf derselben Trasse), entscheidet erst der Bereich,
     * welcher Teil gemeint ist. null = die Linie hat dort keinen Punkt.
     */
    private fun nearest(k: Int, p: LatLng, sMin: Double, sMax: Double): Hit? {
        val line = legs[k].geometry
        if (line.size < 2 || sMin > sMax) return null
        val cum = geom(k).cum
        val kx = 111_320.0 * cos(Math.toRadians(p.lat))
        var best: Hit? = null
        for (i in 0 until line.size - 1) {
            val len = cum[i + 1] - cum[i]
            if (len <= 0.0 || cum[i + 1] < sMin || cum[i] > sMax) continue
            val ax = (line[i].lng - p.lng) * kx
            val ay = (line[i].lat - p.lat) * 111_320.0
            val dx = (line[i + 1].lng - line[i].lng) * kx
            val dy = (line[i + 1].lat - line[i].lat) * 111_320.0
            val l2 = dx * dx + dy * dy
            val t = (if (l2 < 1e-9) 0.0 else -(ax * dx + ay * dy) / l2)
                .coerceIn(((sMin - cum[i]) / len).coerceIn(0.0, 1.0), ((sMax - cum[i]) / len).coerceIn(0.0, 1.0))
            val ex = ax + t * dx
            val ey = ay + t * dy
            val d = hypot(ex, ey)
            if (best == null || d < best.dist) best = Hit(cum[i] + t * len, d, if (dy * ex - dx * ey >= 0) d else -d)
        }
        return best
    }

    /** Früheste Stelle der Linie von Fahrt [k], an der [p] liegt ([ON_LINE_M]) — dort beginnt, wer einsteigt. */
    private fun firstOnLine(k: Int, p: LatLng): Hit? {
        var hit = nearest(k, p, 0.0, Double.MAX_VALUE)?.takeIf { it.dist <= ON_LINE_M } ?: return null
        while (true) hit = nearest(k, p, 0.0, hit.s - 2 * ON_LINE_M)?.takeIf { it.dist <= ON_LINE_M } ?: return hit
    }

    private fun trackStops(now: Instant, gps: TransitFix?) {
        val leg = legs[legIdx]
        val stops = leg.allStops
        val lastInter = stops.lastIndex - 1
        val g = if (leg.geometry.size >= 2) geom(legIdx) else null
        val matched = gps != null && g != null && OsmRouteMatcher.deviations(listOf(gps.position), leg.geometry)[0] <= ON_LINE_M
        if (matched) {
            // nur im seit dem letzten Wert erreichbaren Teil der Linie suchen: wo sie sich selbst nahekommt (Schleife,
            // Gegenrichtung, Wende mit Fahrtrichtungswechsel), rastet ein Fix sonst auf den späteren Teil ein
            val dt = alongAt?.let { max(0L, now.epochSecond - it.epochSecond) } ?: Long.MAX_VALUE / 1000
            val reach = along + MAX_SPEED_MS * dt + ALONG_SLACK_M
            val upto = g!!.cum.indexOfFirst { it >= reach }.let { if (it < 0) leg.geometry.size else max(2, it + 1) }
            val raw = min(RouteAlternatives.along(leg.geometry.subList(0, upto), g.cum, gps!!.position, along), reach)
            if (raw <= along + ALONG_JUMP_M) {
                along = max(along, raw)
                alongAt = now
                aheadS = null
            } else if (gps.time != aheadFixTime) {
                // weit voraus: ein einzelner Fix (Ausreißer nach einer Empfangslücke) setzt den Fortschritt nicht — erst
                // der nächste, der ihn bestätigt
                val before = aheadS?.takeIf { secondsSince(aheadFixTime, gps.time) <= FIX_MAX_AGE_S }
                aheadFixTime = gps.time
                aheadS = raw
                if (before != null && raw >= before - ALONG_SLACK_M) { along = max(along, min(raw, before)); alongAt = now }
            }
            val street = leg.mode == TransitMode.TRAM || leg.mode == TransitMode.BUS
            val zone = if (street) ALIGHT_ZONE_TRAM_M else ALIGHT_ZONE_TRAIN_M
            val standing = standFixes >= ALIGHT_STOPPED_FIXES
            val n = (1..lastInter).count { g.stopAlong[it] + (if (standing) STOP_PASS_M else zone) <= along }
            val counted = n - passed
            if (counted > 0) passed = n
            // Beobachtungen am Halt, siehe [ANCHOR_LATE_S]
            val standsAt = when {
                !standing -> null
                passed < lastInter && along >= g.stopAlong[passed + 1] - zone -> passed + 1
                passed >= 1 && along >= g.stopAlong[passed] - zone &&
                    along <= g.stopAlong[passed] + (if (street) MISSED_ALIGHT_M else MISSED_ALIGHT_TRAIN_M) -> passed
                else -> null
            }
            // inzwischen ist ein späterer Halt gezählt: die Abfahrt von dem davor wurde nicht gesehen
            if (dwellAt?.let { it < passed } == true && standsAt == null) dwellAt = null
            val dwell = dwellAt
            when {
                standsAt != null -> {
                    if (dwellAt != standsAt) dwellDue = stopTime(leg, standsAt)
                    dwellAt = standsAt
                    dwellSeen = gps.time
                    anchor = Anchor(standsAt, gps.time, departed = false)
                    reanchor()
                }
                dwell == null -> {
                    val seamless = prevGpsAt?.let { gps.time.epochSecond - it.epochSecond <= FIX_MAX_AGE_S } == true
                    if (counted == 1 && seamless && anchor?.stop != passed) { anchor = Anchor(passed, gps.time, departed = false); reanchor() }
                }
                // rückt am Halt auf: die Abfahrt steht noch aus
                rollFixes == 0 -> dwellSeen = gps.time
                // wieder in Fahrt (zwei Fixes in Folge mit Fahrtempo, ein einzelner ist Tempo-Rauschen): abgefahren, als das
                // Fahrtempo begann
                rollFixes >= 2 -> {
                    val since = rollSince
                    if (since != null && secondsSince(dwellSeen, since) in 0..FIX_MAX_AGE_S) { anchor = Anchor(dwell, since, departed = true); reanchor() }
                    dwellAt = null
                }
            }
        } else if (!(g != null && clockHeld(gps))) {
            var n = passed
            while (n < lastInter && !now.isBefore(expected(legIdx, n + 1))) n++
            passed = n
        }
    }

    /** Frischer Fix (hier: neben der Linie) und seit [CLOCK_HOLD_S] kein Fahrtempo: die Uhr führt die Fahrt nicht weiter. */
    private fun clockHeld(gps: TransitFix?) = gps != null && secondsSince(slowSince, gps.time) >= CLOCK_HOLD_S

    /** Laufende Fahrt zu Ende? Regeln und Schwellen siehe [ALIGHT_ZONE_TRAM_M]; setzt [missedAlight]. */
    private fun alighted(now: Instant, gps: TransitFix?): Boolean {
        val leg = legs[legIdx]
        val expectedAt = expected(legIdx, leg.allStops.lastIndex)
        // nach einer Zurücknahme lag die Uhr falsch: sie zählt erst wieder, wenn GPS länger fehlt
        val due = !now.isBefore(expectedAt) && (!clockVoid || gps == null && secondsSince(lastGpsAt, now) >= GPS_HOLD_S)
        val g = if (leg.geometry.size >= 2) geom(legIdx) else null
        // durchgefahren und GPS weg: nach langer Funkstille gilt die Fahrt als beendet (wo, zeigt der nächste Fix)
        if (gps == null && missedAlight) return secondsSince(lastGpsAt, now) >= ARRIVE_NO_GPS_S
        if (gps == null) return due
        val toStop = gps.position.distanceTo(leg.to.position)
        val street = leg.mode == TransitMode.TRAM || leg.mode == TransitMode.BUS
        val pastM = if (street) MISSED_ALIGHT_M else MISSED_ALIGHT_TRAIN_M
        val stopped = standFixes >= ALIGHT_STOPPED_FIXES
        // Abschnitt ohne Liniengeometrie: die Uhr — nach einer Zurücknahme mit GPS der Stand am geplanten Halt, sonst die
        // vorsichtigen Regeln
        if (g == null) return if (clockVoid) toStop <= pastM && stopped || leftVehicle(now, gps) else due
        val fresh = gps.time != zoneFixTime
        zoneFixTime = gps.time
        val walkingS = secondsSince(walkSince, gps.time)
        if (missedAlight) {
            // am geplanten Halt (innerhalb der Schwelle) zählt der Stand sofort und der Grund entfällt; sonst ist ein
            // kurzer Halt nur ein Halt des Fahrzeugs
            if (toStop > pastM) return leftVehicle(now, gps)
            if (!stopped && walkingS < ALIGHT_WALKING_S) return false
            missedAlight = false
            return true
        }
        val lateral = OsmRouteMatcher.deviations(listOf(gps.position), leg.geometry)[0]
        val zone = if (street) ALIGHT_ZONE_TRAM_M else ALIGHT_ZONE_TRAIN_M
        val end = g.stopAlong.last()
        // Luftlinie nur kurz vor dem Linienende: vorher kann die Linie schon am Ausstieg vorbeiführen (Schleife, Halt der
        // Gegenrichtung)
        if (!inAlightZone && (lateral <= ON_LINE_M && along >= end - zone || toStop <= zone && along >= end - pastM)) inAlightZone = true
        // überfällig und Gehtempo am Stück: kurz vor dem Ausstieg (die Haltezone wurde knapp nicht erkannt) bald, weiter
        // vorn auf der Strecke erst nach deutlich längerem Gehen — im Stau rollt auch ein Fahrzeug eine Weile im Schritttempo
        val overdueWalking = now.epochSecond - expectedAt.epochSecond >= ALIGHT_OVERDUE_S &&
            walkingS >= if (along >= end - pastM) ALIGHT_OVERDUE_WALK_S else ALIGHT_OVERDUE_WALK_FAR_S
        if (!inAlightZone && leftMidway(leg, gps, lateral)) {
            // kurz vor dem Ausstieg ist es der Ausstieg, dessen Haltezone nicht erkannt wurde
            leftEarly = toStop > pastM
            return true
        }
        if (!inAlightZone) return if (lateral <= ON_LINE_M) overdueWalking else due && !clockHeld(gps)
        // ab hier entscheidet GPS, nicht die Uhr
        val speed = speedNow
        if (fresh) pastFixes = if (toStop > pastM && speed != null && speed >= MISSED_ALIGHT_MIN_MS) pastFixes + 1 else 0
        if (standFixes >= 1) halted = true
        if (pastFixes >= MISSED_ALIGHT_FIXES) {
            // der Abschnitt ist zu Ende, nichts verpasst: derselbe Zug fährt als nächster Abschnitt weiter (durchgebunden),
            // oder das Fahrzeug hat gehalten, der Ausstieg blieb unbemerkt (zügig umgestiegen, seltene Fixes) und das ist
            // schon die nächste Fahrt
            if (legs.getOrNull(legIdx + 1)?.let { it.isTransit && it.interlineWithPreviousLeg } == true ||
                halted && onNextRide(legIdx, gps, now)) return true
            missedAlight = true
            return false
        }
        if (stopped) stood = true
        val atStop = toStop <= zone / 2 || along >= end - zone / 2
        // seitlich: neben der Linie bzw. hinter dem Halt neben ihrer Verlängerung (dort steht ein langes Fahrzeug)
        val beside = offLine(legIdx, gps.position, along).second > ALIGHT_LATERAL_M
        return atStop && stopped ||
            beside && speed != null && speed < ALIGHT_WALK_MAX_MS ||
            secondsSince(standSince, gps.time) >= ALIGHT_EARLY_STAND_S ||
            stood && walkingS >= ALIGHT_WALK_AFTER_STAND_S ||
            overdueWalking
    }

    /** Unterwegs ausgestiegen? Regeln und Schwellen siehe [LEFT_SLOW_RAIL_S]. Nur, wenn die Fahrt per GPS gesehen wurde. */
    private fun leftMidway(leg: TransitLeg, gps: TransitFix, lateral: Double): Boolean {
        val from = slowFrom
        // Lage zur Linie beim Beginn der Langsamphase
        if (slowTrackOf != slowSince) {
            slowTrackOf = slowSince
            slowTrack = from?.let { nearest(legIdx, it.position, along - ON_LINE_M, Double.MAX_VALUE) }
        }
        val was = slowTrack
        val street = leg.mode == TransitMode.TRAM || leg.mode == TransitMode.BUS
        // am Halt: die Frist läuft frühestens ab dessen Abfahrtszeit
        val due = dwellDue?.takeIf { dwellAt != null }
        val since = slowSince?.let { if (due != null && due.isAfter(it)) due else it }
        val longSlow = from != null && along >= BOARD_ALONG_M &&
            secondsSince(since, gps.time) >= (if (street) LEFT_SLOW_STREET_S else LEFT_SLOW_RAIL_S)
        var found = longSlow && was != null && slowWalkS >= ALIGHT_WALKING_S
        if (found) {
            val need = ALIGHT_LATERAL_M + ((from!!.accuracyM ?: 0f) + (gps.accuracyM ?: 0f)) / 2
            val isNow = nearest(legIdx, gps.position, min(was!!.s, along) - ALONG_JUMP_M, max(was.s, along) + ALONG_JUMP_M)
            // versetzt seit damals, und zwar an der Spur zurück oder quer zu ihr — und dann nicht bloß schräg nach vorn
            val across = isNow?.let { abs(it.side - was.side) } ?: 0.0
            found = isNow != null && from.position.distanceTo(gps.position) >= need &&
                (across >= need && 2 * across > isNow.s - was.s || isNow.s <= was.s - need)
        }
        // weit neben der Linie und so lange ohne Fahrtempo: dort fährt die Fahrt nicht, gleich auf welchem Weg man hinkam —
        // sonst hielte die Uhr ([clockHeld]) ohne Ende, ohne dass je ein Befund entsteht
        if (!found && longSlow && lateral > ON_LINE_M) found = true
        if (gps.time != leftFixTime) {
            leftFixTime = gps.time
            leftFixes = if (found) leftFixes + 1 else 0
        }
        return found && leftFixes >= LEFT_FIXES
    }

    /** Erwartete Zeit an Halt [i] der Fahrt [legI]: Ist-Zeit, bei GPS-Anker mindestens Anker + Fahrzeit laut Fahrplan. */
    private fun expected(legI: Int, i: Int): Instant {
        val leg = legs[legI]
        val t = stopTime(leg, i)
        val a = anchor?.takeIf { legI == legIdx && i > it.stop } ?: return t
        val viaAnchor = a.at.plusSeconds(t.epochSecond - stopTime(leg, a.stop).epochSecond)
        return if (viaAnchor.isAfter(t)) viaAnchor else t
    }

    private fun stopTime(leg: TransitLeg, i: Int): Instant {
        val stops = leg.allStops
        val s = stops[i]
        return (if (i == stops.lastIndex) s.arrival ?: s.departure else s.departure ?: s.arrival)
            ?: if (i == stops.lastIndex) leg.endTime else leg.startTime
    }

    private fun walkRemaining(i: Int, gps: TransitFix): Double {
        val leg = legs[i]
        val straight = gps.position.distanceTo(leg.to.position)
        if (leg.geometry.size < 2) return straight
        if (OsmRouteMatcher.deviations(listOf(gps.position), leg.geometry)[0] > WALK_ON_PATH_M) return straight
        val g = geom(i)
        along = max(along, RouteAlternatives.along(leg.geometry, g.cum, gps.position, along))
        return max(0.0, g.length - along)
    }

    private fun walkSpeed(leg: TransitLeg): Double {
        val d = leg.distanceM ?: 0.0
        return if (d > 0 && leg.durationSec > 0) (d / leg.durationSec).coerceIn(0.8, 2.0) else WALK_SPEED_MS
    }

    private fun geom(i: Int): LegGeom = geomCache.getOrPut(i) {
        val line = legs[i].geometry
        val cum = OsmRouteMatcher.cumulative(line)
        var s = 0.0
        val stopAlong = legs[i].allStops.map { st -> RouteAlternatives.along(line, cum, st.position, s).also { s = max(s, it) } }
        LegGeom(cum, stopAlong.toDoubleArray())
    }

    // ---------- Texte ----------

    /** Ansage einmalig; true wenn jetzt gesprochen. */
    private inline fun say1(key: String, text: String, say: (String, String, Boolean) -> Unit): Boolean {
        if (key in spoken) return false
        say(key, text, false)
        return true
    }

    /**
     * Langes Warten an der Haltestelle: eine Erinnerung kurz vor der Abfahrt („… kommt in 2 Minuten“, mit Echtzeit
     * kurz davor „kommt jetzt“) — nur am Steig und nur, wenn zu dieser Fahrt länger nichts gesagt wurde.
     */
    private fun remind(k: Int, leg: TransitLeg, now: Instant, secToDep: Long, say: (String, String, Boolean) -> Unit) {
        if (legIdx != k || boarded || missedLeg != null) return
        val window = if (leg.isLive) REMIND_LIVE_S else REMIND_BEFORE_S
        if (secToDep !in 0..window) return
        val last = lastSaidAt[k] ?: return
        if (now.epochSecond - last.epochSecond <= REMIND_QUIET_S) return
        say("remind:$k", "${leg.lineLabel} kommt ${inMinutes(secToDep)}.", false)
    }

    /** Bezugswerte nach Übersichts-/Losgeh-/Umsteige-Ansage: Verspätung und Gleis sind damit bekannt. */
    private fun remember(k: Int) {
        refDelayMin[k] = delayMin(legs[k])
        refPlatform[k] = legs[k].departurePlatform
    }

    /** Verspätungs- und Gleisänderungen der Fahrt [k] nach der ersten Ansage. */
    private fun announceChanges(k: Int, now: Instant, say: (String, String, Boolean) -> Unit) {
        val leg = legs[k]
        val ref = refDelayMin[k] ?: return
        val d = delayMin(leg)
        if (abs(d - ref) >= DELAY_STEP_MIN && leg.startTime.isAfter(now)) {
            val at = leg.startTime.localTime(leg.from.zone)
            val text = when {
                d > 0 -> "${leg.lineLabel} hat jetzt ${minutes(d)} Verspätung, Abfahrt $at."
                d < 0 -> "${leg.lineLabel} fährt ${minutes(-d)} früher, Abfahrt $at."
                else -> "${leg.lineLabel} fährt wieder pünktlich, Abfahrt $at."
            }
            say("delay:$k:$d", text, false)
            refDelayMin[k] = d
        }
        val plat = leg.departurePlatform
        if (plat != null && plat != refPlatform[k]) {
            // Gleis erst jetzt bekannt (Echtzeit-Overlay) ist kein Wechsel
            say("track:$k:$plat", "${if (refPlatform[k] != null) "Gleiswechsel: " else ""}${leg.lineLabel} fährt von Gleis $plat.", false)
            refPlatform[k] = plat
        }
    }

    private fun delayMin(leg: TransitLeg) = Math.round(leg.departureDelaySec / 60.0)

    private fun lineTo(leg: TransitLeg) = leg.lineLabel + (leg.line?.headsign?.let { " Richtung $it" } ?: "")

    private fun platform(leg: TransitLeg, prefix: String = " von ") =
        leg.departurePlatform?.let { "${prefix}Gleis $it" } ?: ""

    private fun delayNote(leg: TransitLeg): String {
        val d = delayMin(leg)
        return when {
            d >= 2 -> ", ${minutes(d)} verspätet"
            d <= -1 -> ", ${minutes(-d)} früher"
            else -> ""
        }
    }

    private fun inMinutes(sec: Long): String {
        val m = sec / 60
        return if (m <= 0) "jetzt" else "in ${if (m == 1L) "einer Minute" else "$m Minuten"}"
    }

    private fun minutes(m: Long) = if (m == 1L) "1 Minute" else "$m Minuten"

    /** „in der Tram 1“ / „im Bus 2“. */
    private val TransitMode.dative get() = if (accusative == "den") "im" else "in der"
    /** „sie fährt“ (S-/U-Bahn, Tram) / „er fährt“ (Bus, Zug). */
    private val TransitMode.pronoun get() = if (accusative == "den") "er" else "sie"
}
