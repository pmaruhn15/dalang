package de.dalang.nav.navigation

import de.dalang.nav.navigation.tunnel.TunnelEstimate
import de.dalang.nav.util.GeoUtils
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Fortschritt entlang der Route: projiziert GPS-Fixes auf die Routen-Polyline und führt die
 * kumulierte Distanz [s] (m ab Routenstart). Daraus: aktueller Step, Distanz zum Manöver ENTLANG
 * der Route, Restdistanz/-zeit, Ankunft, Off-Route und Koppelnavigation bei GPS-Ausfall (Tunnel).
 *
 * Why: Luftlinie zu Manöverpunkten schaltet zu früh weiter und verwechselt Hin- und Rückweg.
 *
 * Matching: nur in einem Fenster ab dem letzten Fortschritt (kleine Rücksprünge erlaubt);
 * Segmente gegen die GPS-Fahrtrichtung (> 90°) zählen nicht, so matchen Gegenfahrbahn und Rückweg
 * einer Wende nicht. Unter den Kandidaten gewinnt kleinster Seitenabstand + Abweichung von der
 * erwarteten Position (s + v·dt). Der erste Fix einer Route sucht global (übernommene Alternative
 * beginnt am alten Start). Manöverpunkte werden einmalig der Reihe nach auf der Polyline verortet.
 *
 * Reines Kotlin, Zeiten in ms (Wanduhr). Logging über [log] (MainViewModel → CrashLogger).
 */
/**
 * Voransage-Schwellen, die bei Distanz [d] (entlang Route) jetzt verbraucht werden; leer = nichts sagen.
 * Fällig ist eine Ansage, sobald eine noch offene Schwelle unterschritten ist. Kleinere Schwellen
 * werden mitverbraucht, wenn die Ansage gleich klänge: bei 70 m heißt es gerundet schon "In 50 Metern"
 * — sonst kommt bei 50 m dieselbe Ansage nochmal.
 */
fun consumeAnnouncements(d: Double, thresholds: List<Int>, done: Set<Int>): List<Int> =
    if (thresholds.none { d <= it && it !in done }) emptyList()
    else thresholds.filter { d <= it || d < it * 1.5 }

/**
 * "Bitte wenden" bei Falschfahrt fällig: [sinceLastMs]/[sinceLastM] seit der letzten Wende-Ansage
 * (null = noch keine in dieser Falschfahrt). Wiederholung erst nach 60 s oder 500 m, sonst nervt es.
 */
fun wrongWayAnnounceDue(sinceLastMs: Long?, sinceLastM: Double): Boolean =
    sinceLastMs == null || sinceLastMs >= RouteProgress.WRONG_WAY_REPEAT_MS || sinceLastM >= RouteProgress.WRONG_WAY_REPEAT_M

/**
 * Nach einer Falschfahrt: verbrauchte Voransage-Schwellen (Manöver-Ort, m) wieder freigeben, die noch VOR einem liegen
 * (kleiner als die jetzige Distanz [distanceTo] zum Manöver). Schwellen, an denen man schon vorbei ist, bleiben
 * verbraucht — sonst sofort eine Doppelansage.
 */
fun reopenAnnouncements(announced: MutableSet<Pair<LatLng, Int>>, distanceTo: Map<LatLng, Double>) {
    announced.removeAll { (loc, th) -> distanceTo[loc]?.let { th < it } == true }
}

/**
 * Vorschau-Route beim Start neu berechnen? Grund oder null: Route älter als [STALE_START_AGE_MS] (die Vorschau
 * kann lange offen stehen, der Verkehr ist dann ein anderer), Fix > [STALE_START_DIST_M] vom Routenstart (inzwischen
 * weitergefahren oder -gegangen) oder in Fahrt (≥ [STALE_START_MIN_SPEED_MS]) Kurs > 90° gegen den Routenanfang (man
 * fährt in die Gegenrichtung los: die Route rastet nicht ein).
 */
fun staleStartReason(route: Route, ageMs: Long, fix: LatLng?, speedMs: Float?, courseDeg: Float?): String? {
    val g = route.geometry
    if (g.size < 2) return null
    if (ageMs > STALE_START_AGE_MS) return "Route ${ageMs / 1000} s alt"
    if (fix == null) return null
    val d = fix.distanceTo(g[0])
    if (d > STALE_START_DIST_M) return "Start ${d.toInt()} m entfernt"
    if (courseDeg == null || (speedMs ?: 0f) < STALE_START_MIN_SPEED_MS) return null
    // Anfangsrichtung über die ersten ~20 m (Doppel-/Kurzpunkte am Start sind richtungslos)
    var i = 1
    while (i < g.size - 1 && g[0].distanceTo(g[i]) < 20.0) i++
    val b = GeoUtils.calculateBearing(g[0].lat, g[0].lng, g[i].lat, g[i].lng)
    val diff = abs(courseDeg - b) % 360
    return if ((if (diff > 180) 360 - diff else diff) > 90) "Kurs ${courseDeg.toInt()}° gegen Routenanfang ${b.toInt()}°" else null
}
const val STALE_START_AGE_MS = 60_000L
const val STALE_START_DIST_M = 30.0
const val STALE_START_MIN_SPEED_MS = 3f  // = MIN_HEADING_SPEED_MS: darunter schickt routingCourse() keinen Kurs mit

/**
 * Schwellen des Matchings, die vom Verkehrsmittel abhängen (Werte und Begründung: [Guidance]). Default = Auto,
 * die bisherigen Konstanten. Koppelnavigation (Tunnel) hängt nicht hieran: sie läuft nur im Auto (MainViewModel).
 */
class ProgressParams(
    val maxLateralM: Double = RouteProgress.MAX_LATERAL_M,
    /** GPS-Kurs erst ab diesem Tempo verwenden; unendlich = nie (zu Fuß, Ersatz: [movementCourseBaseM]). */
    val minHeadingSpeedMs: Double = RouteProgress.MIN_HEADING_SPEED_MS,
    /** Ab diesem Tempo gilt man vor dem ersten Match als "unterwegs ohne Match". */
    val minMovingSpeedMs: Double = RouteProgress.MIN_HEADING_SPEED_MS,
    val offRouteMisses: Int = RouteProgress.OFF_ROUTE_MISSES,
    val arrivalRemainingM: Double = RouteProgress.ARRIVAL_REMAINING_M,
    val preMatchStartRadiusM: Double = RouteProgress.PRE_MATCH_START_RADIUS_M,
    val preMatchDriveM: Double = RouteProgress.PRE_MATCH_DRIVE_M,
    val startFarM: Double = RouteProgress.START_FAR_M,
    /**
     * Manöver über die Schrittlängen des Routing-Dienstes auf der Linie verorten statt über die Nähe zur Linie.
     * Rad/Fuß: auf Plätzen windet sich die Route enger als die 20 m Suchtoleranz und läuft Punkte doppelt an —
     * per Nähe landen dort mehrere Manöver auf derselben Stelle.
     */
    val stepsByDistance: Boolean = false,
    /**
     * Ungenaue Fixes (> [RouteProgress.GOOD_FIX_ACCURACY_M]) nicht als Fehltreffer zählen. Rad/Fuß haben keine
     * Koppelnavigation, die eine GPS-Lücke (Unterführung, Passage) überbrückt: ohne das wäre nach wenigen Sekunden
     * Off-Route, und die Neuberechnung startete an der weggedrifteten Position.
     */
    val ignoreInaccurateMisses: Boolean = false,
    /**
     * Kurs-Ersatz aus der Bewegung über mindestens so viele Meter (0 = aus), wo der GPS-Kurs nicht taugt (zu Fuß):
     * Richtung vom jüngsten guten Fix, der so weit zurückliegt, zur aktuellen Position — nur beim Geradeauslaufen
     * ([MovementCourse]). 15 m bei ~5 m korreliertem Lagefehler ≈ 17° Streuung: genug für "falsch herum"
     * (≥ 135° gegen die Route) und den 90°-Kursfilter, mehr nicht.
     */
    val movementCourseBaseM: Double = 0.0,
) {
    fun newMovementCourse() = MovementCourse(movementCourseBaseM, minMovingSpeedMs)
}

/**
 * Kurs aus der Bewegung ([ProgressParams.movementCourseBaseM]), nur beim Geradeauslaufen: zwei aufeinanderfolgende
 * Basisstrecken der letzten 30 s müssen auf 45° übereinstimmen — direkt nach einer Ecke zeigt die Basis noch in die alte
 * Richtung (im Zickzack gäbe das falsche "Bitte wenden"). null auch im Stand (dort wandert die Position nur)
 * und bei ungenauem Fix.
 *
 * Eigene Klasse, weil der Kurs zur Person gehört und nicht zur Route: [RouteProgress] wird je Route neu angelegt und
 * kennt nach einer Neuberechnung zunächst keinen Kurs — eine Route, die hinter einem beginnt, würde so am Start
 * einrasten. Wer die Instanz über die Routen hinweg weitergibt (Fuß-Modus, ÖPNV-Fußweg),
 * hat ihn sofort; die Gehrichtung für die Neuberechnung ist [recentCourseDeg].
 */
class MovementCourse(private val baseM: Double, private val minMovingSpeedMs: Double) {
    /** Jüngste gute Fixes (Position, Zeit). */
    private val trail = ArrayDeque<Pair<LatLng, Long>>()

    companion object {
        /**
         * So lange bzw. so weit gilt die zuletzt gemessene Gehrichtung noch ([recentCourseDeg]). 10 m liegen über dem
         * Wandern der Position im Stand und unter der Strecke, ab der eine neue Richtung überhaupt messbar wird; 15 s
         * decken das Zögern an einer Ecke und kurze Tempo-Aussetzer — wer länger steht, kann sich umgedreht haben.
         */
        const val HOLD_MS = 15_000L
        const val HOLD_M = 10.0
    }

    /** Ergebnis des letzten [update]: stabile Gehrichtung (° ab Nord) oder null. */
    var courseDeg: Double? = null; private set

    /**
     * Die zuletzt gültige Gehrichtung, solange sie höchstens [HOLD_MS] alt ist und man seither höchstens [HOLD_M]
     * weitergekommen ist — für die Neuberechnung: an der Ampel, im Moment des Abbiegens und bei einem einzelnen Fix
     * unter dem Mindesttempo liefert [courseDeg] nichts, die Richtung, aus der man kommt, gilt aber noch. Nicht für das
     * Matching und nicht für [followsRoute]: hinter einer Ecke zeigt sie noch in die alte Richtung.
     */
    var recentCourseDeg: Double? = null; private set
    private var held: Triple<Double, LatLng, Long>? = null

    fun update(pos: LatLng, v: Double, good: Boolean, nowMs: Long): Double? {
        courseDeg = measure(pos, v, good, nowMs)?.also { held = Triple(it, pos, nowMs) }
        recentCourseDeg = held?.takeIf { nowMs - it.third <= HOLD_MS && it.second.distanceTo(pos) <= HOLD_M }?.first
        return courseDeg
    }

    private fun measure(pos: LatLng, v: Double, good: Boolean, nowMs: Long): Double? {
        if (baseM <= 0 || !good) return null
        while (trail.isNotEmpty() && nowMs - trail.first().second > 30_000) trail.removeFirst()
        val i = trail.indexOfLast { it.first.distanceTo(pos) >= baseM }
        val a = trail.getOrNull(i)?.first
        val before = a?.let { p -> trail.subList(0, i).lastOrNull { it.first.distanceTo(p) >= baseM }?.first }
        trail.addLast(pos to nowMs)
        if (a == null || before == null || v < minMovingSpeedMs) return null
        val course = GeoUtils.calculateBearing(a.lat, a.lng, pos.lat, pos.lng)
        val d = abs(course - GeoUtils.calculateBearing(before.lat, before.lng, a.lat, a.lng)) % 360
        return course.takeIf { (if (d > 180) 360 - d else d) <= RouteProgress.FAR_HEADING_DIFF_DEG }
    }
}

/** @param movement Kurs aus der Bewegung; eine eigene Instanz weitergeben, damit er Neuberechnungen überlebt ([MovementCourse]). */
class RouteProgress(
    val route: Route, private val params: ProgressParams = ProgressParams(),
    private val movement: MovementCourse = params.newMovementCourse(), private val log: (String) -> Unit = {}
) {

    companion object {
        const val MAX_LATERAL_M = 60.0          // weiter weg = nicht auf der Route
        const val MAX_HEADING_DIFF_DEG = 90.0   // GPS-Kurs vs. Segment; darüber Gegenrichtung
        const val MIN_HEADING_SPEED_MS = 3.0    // darunter ist der GPS-Kurs Rauschen
        // Im Stand gilt der zuletzt gefahrene Kurs weiter — für einen kurzen Halt, solange man noch dort steht
        const val STANDING_COURSE_MS = 600_000L
        const val STANDING_COURSE_RADIUS_M = 30.0
        const val BACK_TOLERANCE_M = 50.0       // erlaubter Rücksprung (GPS-Rauschen, Tunnel-Überschätzung)
        const val AHEAD_BASE_M = 100.0          // Suchfenster nach vorn: s + 2·v·dt + 100 m
        const val ALONG_PENALTY = 0.2           // Kosten (m) je m Abweichung von s + v·dt
        const val PASS_MARGIN_M = 10.0          // Manöver gilt erst so weit dahinter als passiert
        const val OFF_ROUTE_MISSES = 3          // so viele Fixes in Folge ohne Match = Off-Route
        const val ARRIVAL_REMAINING_M = 30.0    // Restroute entlang der Straße
        const val LOCATE_TOL_M = 20.0           // Manöverpunkt so nah an der Polyline = gefunden
        const val GOOD_FIX_ACCURACY_M = 50f     // schlechtere Fixes zählen nicht als GPS-Empfang
        // Koppelnavigation (Tunnel)
        const val GPS_LOSS_MS = 3000L           // so lange kein guter Fix -> schätzen
        const val DR_MIN_SPEED_MS = 2.0         // darunter nicht schätzen (Stau/Ampel)
        const val DR_MAX_MS = 300_000L          // max 5 min ...
        const val DR_MAX_M = 8_000.0            // ... bzw. 8 km (längste dt. Straßentunnel)
        // Wiederfinden nach der Schätzung, wenn das normale Fenster nichts findet: so schnell kann man seit ihrem Beginn
        // höchstens gewesen sein; begrenzt auf DR_MAX_MS und RECOVER_SPEED_FACTOR · DR_MAX_M
        const val RECOVER_SPEED_FACTOR = 1.3       // × Einfahrtempo ...
        const val RECOVER_MIN_SPEED_MS = 28.0      // ... mindestens 100 km/h
        const val GRACE_AFTER_DR_MS = 8000L     // erste Fixes nach Tunnel sind oft ungenau: kein Off-Route
        const val PRE_MATCH_START_RADIUS_M = 150.0  // vor dem ersten Match: Off-Route erst weiter weg vom Routenstart ...
        const val PRE_MATCH_DRIVE_M = 100.0         // ... oder nach so viel gefahrener Strecke ohne Match
        const val START_FAR_M = 200.0               // guter Fix so weit vom Start, nie gematcht: Route von altem Standort, sofort neu
        const val AMBIGUOUS_MARGIN_M = 25.0         // erster Fix ohne Kurs: zweiter Ast so viel weiter weg = mehrdeutig, nicht festlegen
        const val AMBIGUOUS_APART_M = 150.0         // ... wenn so weit entlang der Route auseinander (Hin-/Rückweg)
        const val FAR_LATERAL_M = 25.0              // weiter seitlich (und wachsend) nur Treffer in Fahrtrichtung ...
        const val FAR_HEADING_DIFF_DEG = 45.0       // ... höchstens so viel Kurs gegen das Segment (sonst Abzweig geradeaus vorbei)
        // Falschfahrt: auf der eigenen Route, aber falsch herum (siehe [wrongWay])
        const val WRONG_WAY_LATERAL_M = 40.0        // so nah an einem Segment (Fahrbahnbreite + GPS-Rauschen)
        const val WRONG_WAY_MIN_DIFF_DEG = 135.0    // Kurs so weit gegen das Segment; 90..135° = Kreuzung/Kurve, zählt nicht
        const val WRONG_WAY_RIGHT_DIFF_DEG = 45.0   // Route irgendwo in DIESER Richtung so nah = keine Falschfahrt ...
        const val WRONG_WAY_RIGHT_MARGIN_M = 10.0   // ... höchstens so viel weiter weg als das Segment gegen die Richtung
        const val WRONG_WAY_MIN_FIXES = 3           // Hysterese: so viele Fixes in Folge ...
        const val WRONG_WAY_MIN_MS = 3000L          // ... über mindestens so lange
        const val WRONG_WAY_END_FIXES = 3           // so viele Fixes in Folge ohne Kandidat beenden sie (Kurve, Knoten nicht)
        const val WRONG_WAY_TURN_DEG = 90.0         // Match beendet sie sofort, wenn der Kurs sich so weit gedreht hat (gewendet)
        const val WRONG_WAY_BACK_M = 200.0          // Suchfenster hinter s (man fährt ja rückwärts entlang der Route)
        const val WRONG_WAY_UTURN_ZONE_M = 60.0     // so nah an einem Wende-Manöver der Route: kein Falschfahrt-Kandidat
        const val WRONG_WAY_RECALC_MS = 25_000L     // anhaltende Falschfahrt: neu berechnen nach so langer Zeit ...
        const val WRONG_WAY_RECALC_M = 300.0        // ... bzw. Strecke
        const val WRONG_WAY_REPEAT_MS = 60_000L     // "Bitte wenden" höchstens so oft ...
        const val WRONG_WAY_REPEAT_M = 500.0        // ... bzw. nach so viel Strecke wieder
        private const val M_PER_DEG = 6371000.0 * Math.PI / 180
    }

    private val g = route.geometry
    private val nSeg = max(g.size - 1, 0)
    private val cum = DoubleArray(g.size).also { c ->
        for (i in 1 until g.size) c[i] = c[i - 1] + g[i - 1].distanceTo(g[i])
    }
    val lengthM: Double = cum.lastOrNull() ?: 0.0

    /** Lage der Manöverpunkte (Step-Anfänge) auf der Polyline, monoton. */
    private val stepS = DoubleArray(route.steps.size).also { arr ->
        if (params.stepsByDistance) {
            val total = route.steps.sumOf { it.distance }
            var before = 0.0
            route.steps.forEachIndexed { i, step ->
                arr[i] = if (total > 0) before / total * lengthM else 0.0
                before += step.distance
            }
            return@also
        }
        var j0 = 0
        var prev = 0.0
        route.steps.forEachIndexed { i, step ->
            var best: Hit? = null
            for (j in j0 until nSeg) {
                val h = hit(step.maneuver.location, j)
                if (best == null || h.d < best.d) best = h
                // Minimum gefunden und nah genug: nicht weitersuchen (Rückweg einer Wende kommt später vorbei)
                else if (best.d < LOCATE_TOL_M) break
            }
            prev = max(best?.s ?: prev, prev)
            arr[i] = prev
            j0 = best?.seg ?: j0
        }
    }

    // --- Ergebnis ---
    var s = 0.0; private set
    var lateralM = 0.0; private set
    /** Position auf der Route (letzter Match bzw. Schätzung); null bis zum ersten Match. */
    var position: LatLng? = null; private set
    var bearingDeg = 0f; private set
    var stepIndex = 0; private set
    var matched = false; private set
    var estimating = false; private set
    var lastGoodFixMs = 0L; private set
    /**
     * Falschfahrt: nahe der Route (≤ [WRONG_WAY_LATERAL_M]), Kurs ≥ [WRONG_WAY_MIN_DIFF_DEG] gegen das Segment, in Fahrt,
     * über [WRONG_WAY_MIN_FIXES] Fixes / [WRONG_WAY_MIN_MS] — und nirgends auf der Route ein passendes Segment in
     * Fahrtrichtung (früh gewendet vor einer Routen-Wende, Rückweg derselben Straße). Zählt nicht als Off-Route,
     * bis [WRONG_WAY_RECALC_MS]/[WRONG_WAY_RECALC_M] erreicht sind ([offRoute] → Neuberechnung mit Kurs).
     * Endet beim ersten Match in Fahrtrichtung oder wenn man sich von der Route entfernt.
     */
    var wrongWay = false; private set
    /** Erster Fix der laufenden Falschfahrt (inkl. Hysterese), 0 = keine. */
    var wrongWaySinceMs = 0L; private set
    /** Gefahrene Strecke seit [wrongWaySinceMs]. */
    var wrongWayM = 0.0; private set

    // --- intern ---
    private var initialized = false
    private var misses = 0
    private var preMatchDrivenM = 0.0
    private var lastMoveMs = 0L
    private var graceUntilMs = 0L
    private val speeds = ArrayDeque<Double>()
    var drSpeedMs = 0.0; private set
    /** Beginn der laufenden bzw. letzten Schätzung: Zeit (ms, wie nowMs) und Lage des letzten guten Fixes davor. */
    var drStartMs = 0L; private set
    private var goodS = 0.0  // s des letzten GUTEN Fixes: Startpunkt der Schätzung
    var drStartS = 0.0; private set
    /** Tempo, mit dem die laufende bzw. letzte Schätzung begann. */
    private var drEntrySpeedMs = 0.0
    /** GPS-Tempo (Median der letzten Fixes) am Beginn der Schätzung — das Tempo des bisherigen Verfahrens. */
    var drGpsSpeedMs = 0.0; private set
    /** Ende der Schätzung durch das Limit: danach wächst das Wiederfinde-Fenster nicht weiter. */
    private var recoverUntilMs = Long.MAX_VALUE
    /** Letztes Wiederfinden: vordere Grenze des Suchfensters (m) und ob der Match erst im erweiterten Teil lag. */
    var recoverToS = Double.NaN; private set
    var recoveredAhead = false; private set
    private var drExhausted = false
    /** [Tunnel-Schätzer] Die laufende Schätzung folgt dem IMU-Schätzer (seit ihrem Beginn durchgehend gesund). */
    var drTunnel = false; private set
    /** Nach Schätzung: Position kann weit danebenliegen — ab drStartS neu suchen, bis wieder ein Match da ist. */
    private var recovering = false
    // Letzter Fix jeder Qualität: meldet er Stillstand, pausiert die Schätzung (Stau im Tunnel, Ampel in Häuserschlucht)
    private var lastAnyFixMs = 0L
    private var lastAnySpeed: Double? = null
    private var wrongFixes = 0
    private var ambiguousLogged = false
    private var lastPos: LatLng? = null
    private var rewindSteps = false
    private var wrongLost = 0           // Fixes in Folge ohne Kandidat während einer Falschfahrt
    private var wrongHeading = 0.0      // GPS-Kurs beim letzten Kandidaten
    private var wrongOnFastRoad = false // Falschfahrt auf Autobahn/Schnellstraße: Wenden unmöglich, sofort neu berechnen
    /** Lage des letzten Falschfahrt-Treffers auf der Route (NaN = keiner seit dem letzten Match): dort sucht das Matching mit. */
    private var wrongS = Double.NaN
    /** Lage der Wende-Manöver der Route: dort fährt man planmäßig kurz gegen die Gegenrichtung. */
    private val uturnS = route.steps.indices
        .filter { route.steps[it].maneuver.modifier == "uturn" || route.steps[it].maneuver.type == "uturn" }.map { stepS[it] }

    val remainingM: Double get() = (lengthM - s).coerceAtLeast(0.0)

    /** Lage des Manövers von Step [i] auf der Route (m ab Start); für die Offline-Auswertung. */
    fun stepPositionM(i: Int): Double = stepS[i]

    /** Distanz entlang der Route bis zum Manöver von Step [i] (Routenende, falls es ihn nicht gibt). */
    fun distanceToStep(i: Int): Double =
        if (i in stepS.indices) (stepS[i] - s).coerceAtLeast(0.0) else remainingM

    val offRoute: Boolean get() = misses >= params.offRouteMisses && !estimating && lastMoveMs >= graceUntilMs || wrongWayRecalcDue

    /** Falschfahrt hält an: neu berechnen (mit Kurs, HERE plant dann die Wende an der nächsten Gelegenheit). */
    val wrongWayRecalcDue: Boolean get() =
        wrongWay && (wrongOnFastRoad || lastMoveMs - wrongWaySinceMs >= WRONG_WAY_RECALC_MS || wrongWayM >= WRONG_WAY_RECALC_M)

    /** Routenende entlang der Straße erreicht (nicht aus Schätzung). Entartete Route (Ziel ≈ Start) = sofort. */
    val atRouteEnd: Boolean get() = !estimating &&
        (lengthM < params.arrivalRemainingM || matched && remainingM <= params.arrivalRemainingM)

    /** Restzeit: aktueller Step anteilig nach Strecke, Rest voll (Routing-Zeiten). */
    fun remainingTimeS(): Double {
        val steps = route.steps
        if (steps.isEmpty()) return if (lengthM > 0) route.duration * remainingM / lengthM else 0.0
        var t = 0.0
        for (i in stepIndex until steps.size) {
            val end = if (i + 1 < steps.size) stepS[i + 1] else lengthM
            val len = end - stepS[i]
            t += steps[i].duration * if (len > 0) ((end - max(s, stepS[i])) / len).coerceIn(0.0, 1.0) else 0.0
        }
        return t
    }

    /**
     * Neuer GPS-Fix. [accuracyM] > [GOOD_FIX_ACCURACY_M] zählt nicht als Empfang und wird während
     * der Schätzung ignoriert (manche GNSS-Chips liefern im Tunnel eigene, wegdriftende Positionen).
     */
    fun update(pos: LatLng, gpsBearingDeg: Float?, speedMs: Float?, accuracyM: Float?, nowMs: Long) {
        if (nSeg == 0) return
        val good = accuracyM == null || accuracyM <= GOOD_FIX_ACCURACY_M
        val vOrNull = speedMs?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
        lastAnyFixMs = nowMs
        lastAnySpeed = vOrNull
        if (estimating) {
            if (!good) return
            estimating = false
            recovering = true
            graceUntilMs = nowMs + GRACE_AFTER_DR_MS
            log("GPS zurück nach ${(nowMs - drStartMs) / 1000}s, ${(s - drStartS).toInt()}m geschätzt (s=${s.toInt()})")
        }
        val v = vOrNull ?: 0.0
        if (good) {
            lastGoodFixMs = nowMs
            drExhausted = false
            speeds.addLast(v)
            if (speeds.size > 3) speeds.removeFirst()
        }
        val dt = if (lastMoveMs > 0) ((nowMs - lastMoveMs) / 1000.0).coerceIn(0.0, 30.0) else 0.0
        lastMoveMs = nowMs
        val heading = gpsBearingDeg?.takeIf { v >= params.minHeadingSpeedMs }?.toDouble() ?: movement.update(pos, v, good, nowMs)
        // GPS-Kurs passt zur Bewegung seit dem letzten Fix (nach einer Parkhaus-Ausfahrt hängt der Kurs oft nach)
        val prev = lastPos
        lastPos = pos
        val headingPlausible = heading != null && prev != null && prev.distanceTo(pos) >= 3.0 &&
            angleDiff(heading, GeoUtils.calculateBearing(prev.lat, prev.lng, pos.lat, pos.lng)) <= FAR_HEADING_DIFF_DEG
        val sPred = s + v * dt
        // Nach Schätzung kann die Wahrheit irgendwo zwischen Tunneleinfahrt und Schätzung (oder davor) liegen
        val from = (if (!initialized) 0.0 else if (recovering) drStartS - BACK_TOLERANCE_M else s - BACK_TOLERANCE_M)
            // Nach Falschfahrt gewendet: wieder dort einrasten, wo man jetzt ist (weit hinter s)
            .let { if (wrongS.isNaN()) it else min(it, wrongS - BACK_TOLERANCE_M - 2 * v * dt) }
        val to = if (initialized) sPred + AHEAD_BASE_M + v * dt else lengthM
        val penalty = if (initialized && !recovering) ALONG_PENALTY else 0.0

        var best: Hit? = null
        var bestCost = Double.MAX_VALUE
        var nearest = Double.MAX_VALUE
        var againstHeading = false
        var farCrossing = false
        // Erster Fix ohne Kurs: alle Kandidaten merken (Hin-/Rückweg derselben Straße)
        val firstNoHeading = if (!initialized && heading == null) ArrayList<Hit>() else null
        for (j in segAt(from)..segAt(to)) {
            if (cum[j + 1] - cum[j] < 0.1) continue  // Doppelpunkt: keine Richtung
            val h = hit(pos, j)
            nearest = min(nearest, h.d)
            if (h.d > params.maxLateralM) continue
            if (heading != null && angleDiff(heading, segBearing(j)) > MAX_HEADING_DIFF_DEG) {
                againstHeading = true
                continue
            }
            // Geradeaus an einem Abzweig der Route vorbei: s bliebe am Knick stehen, gematcht bis zum vollen Seitenabstand,
            // Off-Route erst Sekunden später (der Kurs steht dort fast quer zum Segment). Weiter als 25 m seitlich, wachsend und
            // quer (> 45°) = kein Treffer. Am Ende des Suchfensters (s holt nach Fehltreffern auf) passt der Kurs.
            // Nicht vor dem ersten Match/nach Tunnel (Position dann unsicher), nicht im Stand und nur mit plausiblem Kurs.
            if (heading != null && headingPlausible && initialized && !recovering && h.d > FAR_LATERAL_M && h.d > lateralM &&
                angleDiff(heading, segBearing(j)) > FAR_HEADING_DIFF_DEG) {
                farCrossing = true
                continue
            }
            firstNoHeading?.add(h)
            val cost = h.d + penalty * abs(h.s - sPred)
            if (cost < bestCost) { bestCost = cost; best = h }
        }
        // Ohne Kurs bei zwei gleich guten Ästen weit auseinander nicht festlegen: sonst rastet der Start auf dem Rückweg
        // statt dem Hinweg ein, dann Fahrt in Hinweg-Richtung -> nichts im Fenster, Off-Route. Mit Kurs sucht der nächste Fix global.
        val b0 = best
        if (firstNoHeading != null && b0 != null && firstNoHeading.any { it.d <= b0.d + AMBIGUOUS_MARGIN_M && abs(it.s - b0.s) > AMBIGUOUS_APART_M }) {
            if (params.minHeadingSpeedMs.isFinite()) {
                if (!ambiguousLogged) log("Start mehrdeutig ohne Kurs (s=${b0.s.toInt()}, ${b0.d.toInt()}m; " +
                    firstNoHeading.filter { abs(it.s - b0.s) > AMBIGUOUS_APART_M }.minByOrNull { it.d }?.let { "s=${it.s.toInt()}, ${it.d.toInt()}m" } + ") — warte auf Kurs")
                matched = false
                lateralM = b0.d
                return
            }
            // Modus ohne Kurs (zu Fuß): es kommt nie einer. Man steht am Anfang der Route -> der frühere Ast,
            // sonst rastet der Start auf dem Rückweg kurz vor dem Ziel ein ("Ziel erreicht" beim Loslaufen).
            best = firstNoHeading.filter { it.d <= b0.d + AMBIGUOUS_MARGIN_M }.minByOrNull { it.s }
        }

        // Wiederfinden nach einer Schätzung: lag sie weit hinter der Wahrheit (im Tunnel beschleunigt), liegt die Wahrheit
        // vor dem Fenster oben -> früher kein Match (oder nur das Ende des letzten Fenster-Segments), Off-Route und
        // Neuberechnung direkt hinter dem Tunnel. Dann — und NUR dann, wenn das bisherige Fenster nichts Echtes findet —
        // weiter vorn suchen, so weit man seit Beginn der Schätzung höchstens gekommen sein kann. Nur mit GPS-Kurs (ohne
        // ihn könnte ein Fix dicht neben der Gegenfahrbahn auf dem Rückweg einer Hin-und-zurück-Route einrasten)
        // und nur eindeutig: liegt ein zweiter Abschnitt in Fahrtrichtung ähnlich nah (Rundkurs, Parallelfahrbahn),
        // bleibt es beim bisherigen Ergebnis.
        recoveredAhead = false
        if (recovering) recoverToS = to
        val oldBest = best
        val endOnly = oldBest != null && oldBest.seg == segAt(to) && oldBest.t >= 1.0  // nur das Fensterende: Wahrheit liegt davor
        if ((oldBest == null || endOnly) && recovering && initialized && heading != null) {
            val elapsedS = min(min(nowMs, recoverUntilMs) - drStartMs, DR_MAX_MS) / 1000.0
            val toAhead = min(min(drStartS + elapsedS * max(RECOVER_SPEED_FACTOR * drEntrySpeedMs, RECOVER_MIN_SPEED_MS),
                drStartS + RECOVER_SPEED_FACTOR * DR_MAX_M), lengthM)
            recoverToS = max(to, toAhead)
            var ahead: Hit? = null
            var second: Hit? = null
            for (j in segAt(to) + 1..segAt(toAhead)) {
                if (cum[j + 1] - cum[j] < 0.1) continue
                val h = hit(pos, j)
                nearest = min(nearest, h.d)
                if (h.d > params.maxLateralM) continue
                if (angleDiff(heading, segBearing(j)) > MAX_HEADING_DIFF_DEG) { againstHeading = true; continue }
                val a = ahead
                if (a == null || h.d < a.d) {
                    if (a != null && abs(a.s - h.s) > AMBIGUOUS_APART_M && (second == null || a.d < second.d)) second = a
                    ahead = h
                } else if (abs(a.s - h.s) > AMBIGUOUS_APART_M && (second == null || h.d < second.d)) second = h
            }
            val a = ahead
            if (a != null && second != null && second.d <= a.d + AMBIGUOUS_MARGIN_M) {
                log("Wiederfinden mehrdeutig (s=${a.s.toInt()}, ${a.d.toInt()}m; s=${second.s.toInt()}, ${second.d.toInt()}m) — bleibt beim bisherigen Fenster")
            } else if (a != null && (oldBest == null || a.d < oldBest.d)) {
                best = a
                recoveredAhead = true
                log("Wiederfinden vor dem Suchfenster: s=${a.s.toInt()} (Fenster bis ${to.toInt()}, erweitert bis ${toAhead.toInt()})")
            }
        }

        // Falschfahrt-Kandidat: ohne Match, oder während einer (vermuteten) Falschfahrt auch trotz Match. Dort beendet
        // ein Match sie nur, wenn man gewendet hat (Kurs ≥ 90° anders als bei der Falschfahrt), er sauber ist (< 45°,
        // Lot im Segment) und kein näheres Segment gegen die Richtung liegt. Sonst rastete beim Zurückfahren zu einer
        // scharfen Routen-Abbiegung der Zubringer ein (30° zum Kurs, nahe am Knoten), die Falschfahrt endete und es kam
        // eine Voransage für die Abbiegung. Solche Fixes zählen wie Fixes ohne Kandidat (s. u.).
        val wrong = if (good && heading != null && (best == null || wrongFixes > 0)) wrongWayHit(pos, heading, v, dt) else null
        if (best != null && wrongFixes > 0 && heading != null && good && (wrong != null ||
                angleDiff(heading, wrongHeading) < WRONG_WAY_TURN_DEG || angleDiff(heading, segBearing(best.seg)) >= WRONG_WAY_RIGHT_DIFF_DEG ||
                best.t <= 0.0 || best.t >= 1.0)) best = null

        if (best == null) {
            matched = false
            lateralM = nearest
            // Falschfahrt-Kandidat: nicht als Fehltreffer zählen (sonst nach 3 s Recalc, ohne "Bitte wenden")
            if (wrong != null) {
                if (wrongFixes == 0) { wrongWaySinceMs = nowMs; wrongWayM = 0.0 } else wrongWayM += v * dt
                wrongFixes++
                wrongLost = 0
                wrongS = wrong.s
                wrongHeading = heading ?: wrongHeading
                if (!wrongWay && wrongFixes >= WRONG_WAY_MIN_FIXES && nowMs - wrongWaySinceMs >= WRONG_WAY_MIN_MS) {
                    wrongWay = true
                    wrongOnFastRoad = isFastRoad(route.steps.getOrNull(stepS.indexOfLast { it <= wrong.s }))
                    log("Falschfahrt erkannt: Route bei s=${wrong.s.toInt()} ${wrong.d.toInt()}m seitlich, GPS ${heading?.toInt()}° " +
                        "vs. Segment ${segBearing(wrong.seg).toInt()}°, seit ${(nowMs - wrongWaySinceMs) / 1000}s/${wrongWayM.toInt()}m" +
                        if (wrongOnFastRoad) ", Schnellstraße: sofort neu berechnen" else "")
                }
                // Bei JEDEM Kandidaten: ein Stand-Match an der Ampel dazwischen verbraucht es sonst, und ein danach noch
                // falsch überfahrenes Manöver bliebe beim Wenden übersprungen
                if (wrongWay) rewindSteps = true
                return
            }
            // Ohne verwertbaren Kurs (Stand, ungenauer Fix) lässt sich Falschfahrt nicht prüfen: Zustand halten
            if (wrongFixes > 0 && (heading == null || !good)) return
            // Ein einzelner Fix ohne Kandidat (Kurve 90-135°, Ausreißer) beendet sie nicht
            if (wrongFixes > 0 && ++wrongLost < WRONG_WAY_END_FIXES) return
            if (wrongFixes > 0) endWrongWay("weg von der Route", nowMs)
            if (!good && params.ignoreInaccurateMisses) return
            if (initialized) misses++
            else {
                // Vor dem ersten Match (Start auf Parkplatz/in Tiefgarage > 60 m neben der Straße) im Stand nicht
                // zählen — sonst Recalc-Schleife mit immer derselben Route. Zählen, sobald man sich vom Routenstart
                // entfernt oder ohne Match fährt (sonst: Kreisen neben dem Start ohne Neuberechnung, dafür Ansagen der
                // alten Route). Weit weg = Route vom veralteten Standort: sofort.
                val fromStart = pos.distanceTo(g[0])
                if (good && v >= params.minMovingSpeedMs) preMatchDrivenM += v * dt
                if (good && fromStart > params.startFarM) misses = max(misses, params.offRouteMisses)
                else if (fromStart > params.preMatchStartRadiusM || preMatchDrivenM > params.preMatchDriveM) misses++
            }
            if (misses == 1 || misses == params.offRouteMisses) {
                log("kein Match (${misses}x): nächstes Segment ${nearest.toInt()}m" +
                    (if (againstHeading) ", nahe Segmente gegen Fahrtrichtung (GPS ${heading?.toInt()}°)" else "") +
                    (if (farCrossing) ", nur quere Treffer mit wachsendem Abstand" else "") +
                    ", s=${s.toInt()}/${lengthM.toInt()}")
            }
            return
        }
        // Match ohne Kurs (Stand) beendet keine Falschfahrt: er ignoriert die Richtung
        if (wrongFixes > 0 && heading != null && good) endWrongWay("wieder in Fahrtrichtung", nowMs)
        if (!initialized) log("Start: s=${best.s.toInt()}/${lengthM.toInt()}m, seitlich ${best.d.toInt()}m")
        initialized = true
        matched = true
        misses = 0
        s = best.s
        if (good) goodS = s
        lateralM = best.d
        position = pointOf(best.seg, best.t)
        bearingDeg = segBearing(best.seg).toFloat()
        recovering = false
        wrongS = Double.NaN
        if (rewindSteps) {
            // Nach Falschfahrt zurück über schon passierte Manöver: die stehen wieder an
            rewindSteps = false
            while (stepIndex > 0 && stepS[stepIndex] + PASS_MARGIN_M > s) stepIndex--
        }
        advanceSteps()
    }

    /**
     * 1-Hz-Takt: bei GPS-Ausfall s mit dem zuletzt gemessenen Tempo (Median der letzten 3 Fixes)
     * entlang der Route vorschieben. true = [position] ist eine neue Schätzung.
     *
     * [Tunnel-Schätzer] [tunnel] = gesunde IMU-Schätzung (navigation/tunnel, nur Auto-Modus) oder null. Mit ihr folgen
     * Lage und Tempo dem Schätzer (Bremsen, Anfahren, Stillstand im Tunnel); die Schätzung beginnt dann auch nach
     * Stau/Ampel, sobald er Fahrt meldet. Ohne sie — oder sobald er im Ausfall ausfällt — gilt das bisherige Verhalten
     * (konstantes Tempo; nach einem Ausfall des Schätzers mit seinem letzten Tempo). Grenzen und Pausen bleiben gleich.
     */
    fun deadReckon(nowMs: Long, tunnel: TunnelEstimate? = null): Boolean {
        // Ein aktueller (auch ungenauer) Fix meldet Stillstand: nicht schätzen bzw. Schätzung anhalten
        val standing = nowMs - lastAnyFixMs <= GPS_LOSS_MS && (lastAnySpeed ?: Double.MAX_VALUE) < DR_MIN_SPEED_MS
        if (standing) {
            if (estimating) lastMoveMs = nowMs
            return false
        }
        if (!estimating) {
            if (!matched || recovering || drExhausted || lastGoodFixMs == 0L || nowMs - lastGoodFixMs <= GPS_LOSS_MS) return false
            // [Tunnel-Schätzer] gesund: sein Tempo statt des letzten GPS-Tempos
            val v = (tunnel?.v ?: speeds.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }).coerceAtMost(70.0)
            // Auch das letzte Tempo prüfen: beim Abbremsen hinkt der Median hinterher.
            if (v < DR_MIN_SPEED_MS || (tunnel == null && (speeds.lastOrNull() ?: 0.0) < DR_MIN_SPEED_MS)) return false
            estimating = true
            drTunnel = tunnel != null
            drSpeedMs = v
            drEntrySpeedMs = v
            drGpsSpeedMs = speeds.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }.coerceAtMost(70.0)
            // Ab dem letzten GUTEN Fix schätzen: ungenaue Fixes in den ersten Sekunden des Ausfalls
            // hielten s fest und die Strecke dazwischen ging verloren.
            s = goodS
            lastMoveMs = lastGoodFixMs
            drStartMs = lastGoodFixMs
            drStartS = s
            recoverUntilMs = Long.MAX_VALUE
            log("kein guter GPS-Fix seit ${nowMs - lastGoodFixMs}ms — Schätzung startet bei s=${s.toInt()}, v=${(v * 3.6).toInt()} km/h" + if (drTunnel) " (IMU)" else "")
        }
        if (nowMs - drStartMs > DR_MAX_MS || s - drStartS > DR_MAX_M) {
            estimating = false
            drExhausted = true
            recovering = true
            recoverUntilMs = nowMs
            log("Schätzung abgebrochen (Limit) nach ${(nowMs - drStartMs) / 1000}s, ${(s - drStartS).toInt()}m")
            return false
        }
        // [Tunnel-Schätzer] Lage und Tempo vom Schätzer, nie rückwärts; fällt er aus, konstant mit seinem letzten Tempo weiter
        val est = tunnel?.takeIf { drTunnel && it.s.isFinite() && it.v.isFinite() && it.v >= 0 }
        if (drTunnel && est == null) {
            drTunnel = false
            // Fiel er im Stand aus, bliebe die Lage mit Tempo 0 für immer stehen: dann das GPS-Tempo von vor dem Ausfall
            if (drSpeedMs < DR_MIN_SPEED_MS) drSpeedMs = drGpsSpeedMs
            log("IMU-Schätzung nicht mehr gesund — weiter mit konstant ${(drSpeedMs * 3.6).toInt()} km/h")
        }
        if (est != null) {
            s = min(max(s, est.s), lengthM)
            drSpeedMs = est.v.coerceAtMost(70.0)
        } else {
            // Ab letztem Fix bzw. letzter Schätzung hochrechnen
            s = min(s + drSpeedMs * ((nowMs - lastMoveMs) / 1000.0).coerceIn(0.0, 5.0), lengthM)
        }
        lastMoveMs = nowMs
        val j = segAt(s)
        val len = cum[j + 1] - cum[j]
        position = pointOf(j, if (len > 0) ((s - cum[j]) / len).coerceIn(0.0, 1.0) else 0.0)
        bearingDeg = segBearing(j).toFloat()
        lateralM = 0.0
        // Kein Step-Advance aus der Schätzung: sie kann im Tunnel deutlich danebenliegen (der Step spränge vor und zurück).
        // Ein geschätzt passiertes Manöver musste beim Wiederfinden zurückgenommen werden; dessen Voransagen waren
        // dann verbraucht und die des Folgemanövers zu früh gesprochen. So bleibt das Manöver Ziel der Voransagen
        // (Distanz 0, sobald die Schätzung drüber ist), bis ein GPS-Fix es bestätigt.
        return true
    }

    fun debugLine(): String {
        val next = stepIndex + 1
        val nextTxt = route.steps.getOrNull(next)?.let { "${it.maneuver.type} in ${distanceToStep(next).toInt()}m" } ?: "Ziel"
        return "RouteProgress: s=${s.toInt()}/${lengthM.toInt()}m, Rest ${remainingM.toInt()}m, seitlich ${lateralM.toInt()}m, " +
            "Step $stepIndex/${route.steps.size}, nächstes $nextTxt, " +
            (if (matched) "matched" else "KEIN Match ($misses)") +
            (if (wrongFixes > 0) ", FALSCHFAHRT${if (wrongWay) "" else "?"} ${wrongWayM.toInt()}m" else "") +
            (if (estimating) ", SCHÄTZUNG${if (drTunnel) " (IMU)" else ""} seit ${(lastMoveMs - drStartMs) / 1000}s v=${(drSpeedMs * 3.6).toInt()} km/h" else "")
    }

    // --- intern ---

    private fun advanceSteps() {
        while (stepIndex + 1 < stepS.size && stepS[stepIndex + 1] + PASS_MARGIN_M <= s) {
            stepIndex++
            log("Manöver $stepIndex (${route.steps[stepIndex].maneuver.type}) passiert: s=${s.toInt()}, Manöver bei ${stepS[stepIndex].toInt()}")
        }
    }

    private fun endWrongWay(why: String, nowMs: Long) {
        if (wrongWay) log("Falschfahrt beendet ($why) nach ${(nowMs - wrongWaySinceMs) / 1000}s, ${wrongWayM.toInt()}m")
        wrongWay = false
        wrongFixes = 0
        wrongLost = 0
        wrongOnFastRoad = false
        wrongWaySinceMs = 0L
        wrongWayM = 0.0
        // wrongS/rewindSteps bleiben bis zum nächsten Match: kehrt man nach dem Verlassen doch auf die Route zurück,
        // muss das Matching dort suchen und überfahrene Manöver zurücknehmen
    }

    /**
     * Nächstes Segment gegen die Fahrtrichtung in Reichweite (hinter s bzw. dem letzten Treffer), außer an
     * Wende-Manövern der Route. null, wenn die Route irgendwo nah in Fahrtrichtung neben einem verläuft — dann ist man
     * auf einem anderen Teil der Route (früh gewendet, Rückweg) und Off-Route/Recalc regelt das.
     * Vor dem ersten Match nie: Rangieren auf dem Parkplatz neben dem Start war "Bitte wenden", und bei falscher
     * Startrichtung ist das normale Off-Route nach ~100 m (Recalc mit Kurs) schneller als 25 s/300 m.
     */
    private fun wrongWayHit(pos: LatLng, heading: Double, v: Double, dt: Double): Hit? {
        if (!initialized) return null
        val ref = if (wrongS.isNaN()) s else min(s, wrongS)
        val from = ref - WRONG_WAY_BACK_M - 2 * v * dt
        val to = s + AHEAD_BASE_M + v * dt
        var best: Hit? = null
        for (j in segAt(from)..segAt(to)) {
            if (cum[j + 1] - cum[j] < 0.1) continue
            val h = hit(pos, j)
            if (h.d > WRONG_WAY_LATERAL_M || (best != null && h.d >= best.d)) continue
            // Neben dem Segment, nicht hinter seinem Ende: sonst gilt Abbiegen in die Gegenrichtung des Routen-Abzweigs
            // als Falschfahrt
            if (wrongFixes == 0 && (h.t <= 0.0 || h.t >= 1.0)) continue
            if (angleDiff(heading, segBearing(j)) < WRONG_WAY_MIN_DIFF_DEG) continue
            if (uturnS.any { abs(it - h.s) <= WRONG_WAY_UTURN_ZONE_M }) continue
            best = h
        }
        if (best == null) return null
        // ponytail: ganze Polyline je Kandidaten-Fix (O(n), nur bei Falschfahrt-Verdacht); Gitter-Index, falls das auf langen Routen zählt
        for (j in 0 until nSeg) {
            if (cum[j + 1] - cum[j] < 0.1) continue
            if (angleDiff(heading, segBearing(j)) > WRONG_WAY_RIGHT_DIFF_DEG) continue
            // Nur NEBEN dem Segment (das Ende eines Zubringers am Knoten ist kein paralleler Routenteil) und nicht
            // deutlich weiter weg als der Treffer gegen die Richtung: an einer scharfen Abbiegung liegt der Zubringer
            // in flachem Winkel zum Kurs weit daneben, man fährt aber dicht neben dem Abzweig zurück
            val h = hit(pos, j)
            if (h.d <= min(WRONG_WAY_LATERAL_M, best.d + WRONG_WAY_RIGHT_MARGIN_M) && h.t > 0.0 && h.t < 1.0) return null
        }
        return best
    }

    private class Hit(val seg: Int, val t: Double, val d: Double, val s: Double)

    /** Projektion von p auf Segment j (lokal eben, für Segmentlängen < einige km genau genug). */
    private fun hit(p: LatLng, j: Int): Hit {
        val a = g[j]
        val b = g[j + 1]
        val kx = M_PER_DEG * cos(Math.toRadians(a.lat))
        val bx = (b.lng - a.lng) * kx
        val by = (b.lat - a.lat) * M_PER_DEG
        val px = (p.lng - a.lng) * kx
        val py = (p.lat - a.lat) * M_PER_DEG
        val len2 = bx * bx + by * by
        val t = if (len2 > 0) ((px * bx + py * by) / len2).coerceIn(0.0, 1.0) else 0.0
        val dx = px - t * bx
        val dy = py - t * by
        return Hit(j, t, sqrt(dx * dx + dy * dy), cum[j] + t * (cum[j + 1] - cum[j]))
    }

    /** Größtes Segment j mit cum[j] <= dist. */
    private fun segAt(dist: Double): Int {
        var lo = 0
        var hi = nSeg - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (cum[mid] <= dist) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun pointOf(j: Int, t: Double): LatLng {
        val a = g[j]
        val b = g[j + 1]
        return LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
    }

    private fun segBearing(j: Int) = GeoUtils.calculateBearing(g[j].lat, g[j].lng, g[j + 1].lat, g[j + 1].lng)

    private fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360
        return if (d > 180) 360 - d else d
    }
}
