package de.dalang.nav.navigation

/** Zusammenhängender Lauf einer Route > 50 m neben einer Basisroute. s-Werte = m entlang der Basisroute. */
data class DivergingSegment(
    val geometry: List<LatLng>,
    val baseStartS: Double,
    val baseEndS: Double,
    val lengthM: Double
)

/** Vorschau-Alternative: eigene (HERE-)Route + abweichende Teile gegenüber der Hauptroute. */
data class AlternativeRoute(
    val route: Route,
    val segments: List<DivergingSegment>,
    val durationDifference: Double  // + = langsamer als die Hauptroute
)

/** Umleitungs-Angebot während der Fahrt (grün + Panel-Karte mit Countdown). */
data class RerouteOffer(
    val route: Route,                      // HERE-Kandidat ab Check-Position
    val segments: List<DivergingSegment>,  // abweichend von der Restroute (grün)
    val savingS: Double,
    val label: String?,                    // „über <Straße>“
    val divergeS: Double,                  // Abzweig, m entlang der AKTUELLEN Route
    val createdMs: Long,
    val deadlineMs: Long,
    val restGeometry: List<LatLng>         // Restroute zum Check-Zeitpunkt (Hysterese „nicht zurück“)
) {
    /**
     * Grund, das Angebot (im Countdown oder bei der Übernahme) zu verwerfen, sonst null:
     * Tunnel-Schätzung (neuer RouteProgress hätte keinen Match), Abzweig zu nah für einen sauberen
     * Wechsel, Angebot zu alt.
     */
    fun discardReason(progressS: Double, speedMs: Double, estimating: Boolean, nowMs: Long, wrongWay: Boolean = false): String? = when {
        wrongWay -> "Falschfahrt"  // s steht still, Abzweig-Lage stimmt nicht mehr
        estimating -> "Tunnel"
        !RouteAlternatives.canStillSwitch(progressS, divergeS, speedMs) -> "Abzweig zu nah"
        nowMs - createdMs > RouteAlternatives.OFFER_MAX_AGE_MS -> "zu alt"
        else -> null
    }
}

/** Hysterese-Gedächtnis einer Navigation. */
class RerouteMemory {
    /** Gesperrte Strecke: abgelehnter Kandidat oder gerade verlassene Route. */
    data class Blocked(val geometry: List<LatLng>, val untilMs: Long, val minSavingS: Double)

    var lastChangeMs: Long? = null   // Wechsel oder Ablehnung
    var lastChangeSavingS = 0.0
    val blocked = mutableListOf<Blocked>()

    fun clear() { lastChangeMs = null; lastChangeSavingS = 0.0; blocked.clear() }

    fun vetoed(candidate: List<LatLng>, savingS: Double, nowMs: Long) {
        lastChangeMs = nowMs; lastChangeSavingS = savingS
        blocked += Blocked(candidate, nowMs + RouteAlternatives.VETO_BLOCK_MS, savingS + RouteAlternatives.VETO_EXTRA_S)
    }

    fun switched(leftRest: List<LatLng>, savingS: Double, nowMs: Long) {
        lastChangeMs = nowMs; lastChangeSavingS = savingS
        blocked += Blocked(leftRest, nowMs + RouteAlternatives.HYSTERESIS_MS, RouteAlternatives.HYSTERESIS_EXTRA_S)
    }
}

enum class RerouteAction { NONE, TRAFFIC_UPDATE, OFFER }

/** Ergebnis eines proaktiven Checks. Zeiten in s; [tCurrent] = eigene Route mit aktuellem Verkehr. */
data class RerouteDecision(
    val action: RerouteAction,
    val reason: String,
    val tCurrent: Double?,
    val currentFromSameResponse: Boolean,  // false = Rückfall remainingTimeS (alter Verkehrsstand)
    val current: Route?,                   // eigene Route in der HERE-Antwort
    val candidate: Route?,
    val savingS: Double?,
    val divergeAheadM: Double?,
    val sameRoute: Boolean,                // schnellste Antwort = eigene Strecke
    val retrySoon: Boolean = false,        // Abzweig zu nah: in 60 s nochmal prüfen
    val candidateGeometry: List<LatLng>? = null  // Kandidat ab Restrouten-Anfang (gleicher Bezug wie divergeAheadM)
)

/** Fahrtenschreiber-Hook-Daten eines proaktiven Checks (siehe MainViewModel.onRerouteCheck). */
data class RerouteCheck(
    val atMs: Long,             // Wandzeit des Checks (auch beim späteren Ausgang des Angebots)
    val tCandidate: Double?,    // s, schnellste ANDERE Route der Antwort
    val tCurrent: Double?,      // s, eigene Restroute
    val currentSource: String,  // "here" = gleiche HERE-Antwort, "fallback" = remainingTimeS (alter Verkehrsstand)
    val sameRoute: Boolean,     // schnellste Antwort = eigene Strecke
    val divergeAheadM: Double?, // Abzweig voraus (m)
    val savingS: Double?,
    val decision: String,       // wie TripFormat: none | etaUpdate | offered | accepted | vetoed | expired
    val reason: String
) {
    companion object {
        fun of(atMs: Long, d: RerouteDecision) = RerouteCheck(
            atMs, d.candidate?.duration, d.tCurrent, if (d.currentFromSameResponse) "here" else "fallback",
            d.sameRoute, d.divergeAheadM, d.savingS,
            when (d.action) { RerouteAction.NONE -> "none"; RerouteAction.TRAFFIC_UPDATE -> "etaUpdate"; RerouteAction.OFFER -> "offered" },
            d.reason
        )
    }
}

/**
 * Reine Geometrie-/Entscheidungslogik für Alternativrouten (ohne Android → Unit-Tests).
 */
object RouteAlternatives {

    /** Korridor für „liegt auf der Route“. */
    const val SAME_CORRIDOR_M = 40.0
    /** Anteil (nach Länge) im Korridor, ab dem eine Route als dieselbe Strecke gilt. */
    const val SAME_SHARE = 0.9

    /** Geometrie ab Position [s] (m entlang [line]); erster Punkt = interpolierte Position. */
    fun restGeometry(line: List<LatLng>, s: Double): List<LatLng> {
        if (line.size < 2 || s <= 0.0) return line
        val cum = OsmRouteMatcher.cumulative(line)
        val i = (1 until line.size).firstOrNull { cum[it] > s } ?: return listOf(line.last())
        val seg = cum[i] - cum[i - 1]
        val t = if (seg > 0) (s - cum[i - 1]) / seg else 0.0
        val a = line[i - 1]
        val b = line[i]
        return listOf(LatLng(a.lat + t * (b.lat - a.lat), a.lng + t * (b.lng - a.lng))) + line.subList(i, line.size)
    }

    /**
     * Anteil der Länge von [geom], deren Segmente mit beiden Endpunkten höchstens [corridorM] neben
     * einer der [lines] liegen (0..1). Ohne Richtung: Gegenfahrbahn zählt als gleich.
     */
    fun shareWithin(geom: List<LatLng>, lines: List<List<LatLng>>, corridorM: Double = SAME_CORRIDOR_M): Double {
        if (geom.size < 2 || lines.none { it.isNotEmpty() }) return 0.0
        val dev = DoubleArray(geom.size) { Double.MAX_VALUE }
        for (l in lines) if (l.isNotEmpty()) OsmRouteMatcher.deviations(geom, l).forEachIndexed { i, d -> if (d < dev[i]) dev[i] = d }
        var total = 0.0
        var inside = 0.0
        for (i in 0 until geom.size - 1) {
            val len = geom[i].distanceTo(geom[i + 1])
            total += len
            if (dev[i] <= corridorM && dev[i + 1] <= corridorM) inside += len
        }
        return if (total > 0) inside / total else 1.0
    }

    /** [candidate] liegt zu ≥ 90 % (Länge) im 40-m-Korridor der Restroute: reines Verkehrs-Update, kein Wechsel. */
    fun sameRoute(rest: List<LatLng>, candidate: List<LatLng>): Boolean =
        shareWithin(candidate, listOf(rest)) >= SAME_SHARE

    // --- Abweichende Segmente ---
    const val OFF_M = 50.0         // Punkt weiter weg = abweichend
    const val GAP_JOIN_M = 200.0   // kürzere Rückkehr auf die Basisroute = ein Segment
    const val MIN_SEGMENT_M = 300.0

    /**
     * Abweichende Läufe von [other] gegenüber [base] (statt einer Spanne erster..letzter Abweichung:
     * die gemeinsame Mitte einer Doppel-Abweichung lag sonst als graue „Parallelstraße“ daneben).
     * Lage auf [base] monoton gesucht (Hin-/Rückweg derselben Straße nicht verwechseln).
     */
    fun divergingSegments(base: List<LatLng>, other: List<LatLng>): List<DivergingSegment> {
        if (base.size < 2 || other.size < 2) return emptyList()
        val dev = OsmRouteMatcher.deviations(other, base)
        val cum = OsmRouteMatcher.cumulative(other)
        val runs = mutableListOf<IntRange>()
        var i = 0
        while (i < other.size) {
            if (dev[i] <= OFF_M) { i++; continue }
            var j = i
            while (j + 1 < other.size && dev[j + 1] > OFF_M) j++
            val a = maxOf(0, i - 1)
            val b = minOf(other.size - 1, j + 1)
            val last = runs.lastOrNull()
            if (last != null && cum[a] - cum[last.last] < GAP_JOIN_M) runs[runs.size - 1] = last.first..b else runs += a..b
            i = j + 1
        }
        val baseCum = OsmRouteMatcher.cumulative(base)
        var fromS = 0.0
        return runs.filter { cum[it.last] - cum[it.first] >= MIN_SEGMENT_M }.map { r ->
            val s0 = along(base, baseCum, other[r.first], fromS)
            val s1 = maxOf(s0, along(base, baseCum, other[r.last], s0))
            fromS = s1
            DivergingSegment(other.subList(r.first, r.last + 1), s0, s1, cum[r.last] - cum[r.first])
        }
    }

    /** Position (m) der Projektion von [p] auf [line], nur ab [fromS] − 100 m gesucht. */
    internal fun along(line: List<LatLng>, cum: DoubleArray, p: LatLng, fromS: Double): Double {
        val kx = 111_320.0 * Math.cos(Math.toRadians(p.lat))
        var best = Double.MAX_VALUE
        var bestS = fromS
        for (k in 0 until line.size - 1) {
            if (cum[k + 1] < fromS - 100.0) continue
            val ax = (line[k].lng - p.lng) * kx
            val ay = (line[k].lat - p.lat) * 111_320.0
            val dx = (line[k + 1].lng - line[k].lng) * kx
            val dy = (line[k + 1].lat - line[k].lat) * 111_320.0
            val len = dx * dx + dy * dy
            val t = if (len < 1e-9) 0.0 else (-(ax * dx + ay * dy) / len).coerceIn(0.0, 1.0)
            val d = Math.hypot(ax + t * dx, ay + t * dy)
            if (d < best) { best = d; bestS = cum[k] + t * (cum[k + 1] - cum[k]) }
        }
        return bestS
    }

    /** Punkt in der Mitte (nach Strecke) einer Polylinie. */
    fun midpoint(line: List<LatLng>): LatLng? {
        if (line.isEmpty()) return null
        val cum = OsmRouteMatcher.cumulative(line)
        return restGeometry(line, cum.last() / 2).first()
    }

    // --- Vorschau-Filter (Meter statt Polyline-Indizes) ---
    const val PREVIEW_MAX = 2
    const val MIN_DIVERGING_M = 1_000.0
    const val MIN_DIVERGING_SHARE = 0.05
    const val MIN_DIVERGE_AFTER_START_M = 300.0
    const val MAX_SLOWER_SHARE = 0.30
    const val MAX_SLOWER_S = 20 * 60.0
    const val DUPLICATE_SHARE = 0.7

    /**
     * Alternativen für die Vorschau: abweichender Teil ≥ 1 km und ≥ 5 % der Strecke, Abzweig ≥ 300 m
     * nach Start, höchstens +30 % / +20 min, Fast-Duplikate (> 70 % gemeinsamer Abweichung) zusammengefasst
     * (schnellere bleibt), max. 2 nach Dauer.
     */
    fun filterPreview(
        main: Route, alternatives: List<Route>,
        minDivergingM: Double = MIN_DIVERGING_M, minDivergeAfterStartM: Double = MIN_DIVERGE_AFTER_START_M
    ): List<AlternativeRoute> {
        val candidates = alternatives.mapNotNull { alt ->
            val diff = alt.duration - main.duration
            if (diff > MAX_SLOWER_SHARE * main.duration || diff > MAX_SLOWER_S) return@mapNotNull null
            val segs = divergingSegments(main.geometry, alt.geometry)
            val len = segs.sumOf { it.lengthM }
            if (segs.isEmpty() || len < minDivergingM || len < MIN_DIVERGING_SHARE * main.distance) return@mapNotNull null
            if (segs.first().baseStartS < minDivergeAfterStartM) return@mapNotNull null
            AlternativeRoute(alt, segs, diff)
        }.sortedBy { it.route.duration }
        val kept = mutableListOf<AlternativeRoute>()
        for (a in candidates) if (kept.none { duplicate(a, it) }) kept += a
        return kept.take(PREVIEW_MAX)
    }

    private fun duplicate(a: AlternativeRoute, b: AlternativeRoute): Boolean {
        val ga = a.segments.map { it.geometry }
        val gb = b.segments.map { it.geometry }
        return ga.any { shareWithin(it, gb, OFF_M) > DUPLICATE_SHARE } || gb.any { shareWithin(it, ga, OFF_M) > DUPLICATE_SHARE }
    }

    /** Erster HERE-Straßenname von [route], den keine der [others] trägt („über <Straße>“). */
    fun viaLabel(route: Route, others: List<Route>): String? =
        route.labels.firstOrNull { l -> others.none { l in it.labels } }

    /** Dauer gerundet (nicht abgeschnitten): „48 min“, „1 h 05“. */
    fun durationLabel(seconds: Double): String {
        val m = Math.round(seconds / 60.0).toInt()
        return if (m >= 60) "${m / 60} h ${"%02d".format(m % 60)}" else "$m min"
    }

    // --- Umleitung während der Fahrt (Entscheidungen 1/2 des Nutzers) ---
    const val MIN_SAVING_S = 180.0          // ≥ 3 min …
    const val MIN_SAVING_SHARE = 0.10       // … UND ≥ 10 % der Restzeit
    const val SHORT_TRIP_S = 20 * 60.0      // Restzeit darunter: 2 min reichen
    const val SHORT_TRIP_SAVING_S = 120.0
    const val FALLBACK_FACTOR = 1.5         // eigene Route nicht in der Antwort: alter Verkehrsstand → +50 %
    // Vorlauf beim Check: Ansage + 10 s Countdown + OSM-Anpassung (bis ~7 s) + Reserve für die Voransage
    const val MIN_DIVERGE_AHEAD_M = 1_000.0
    const val DIVERGE_AHEAD_S = 45.0        // Abzweig ≥ max(1000 m, 45 s × v) voraus
    // Bei der Übernahme muss noch so viel Abstand sein, sonst verwerfen (statt „In 150 Metern …“)
    const val SWITCH_MIN_M = 500.0
    const val SWITCH_AHEAD_S = 15.0
    const val HYSTERESIS_MS = 10 * 60_000L
    const val HYSTERESIS_EXTRA_S = 300.0    // in der Sperrzeit nur mit ≥ 5 min mehr Ersparnis
    const val VETO_BLOCK_MS = 30 * 60_000L
    const val VETO_EXTRA_S = 180.0          // abgelehnter Kandidat erst mit ≥ 3 min mehr Ersparnis wieder
    const val SIMILAR_SHARE = 0.8
    const val OFFER_MAX_AGE_MS = 60_000L
    const val OFFER_COUNTDOWN_MS = 10_000L

    /** Reicht der Abstand zum Abzweig noch für einen Wechsel mit Voransage? */
    fun canStillSwitch(progressS: Double, divergeS: Double, speedMs: Double): Boolean =
        divergeS - progressS >= maxOf(SWITCH_MIN_M, SWITCH_AHEAD_S * speedMs)

    /**
     * Kandidat auf die Projektion des Restrouten-Anfangs kürzen: die HERE-Route beginnt an der
     * Request-Position, die bis zu (Latenz × v) hinter dem Restrouten-Anfang liegen kann — sonst
     * zählte der Versatz als Abweichung (Abzweig „0 m voraus“).
     */
    fun alignToRest(rest: List<LatLng>, candidate: List<LatLng>): List<LatLng> {
        if (rest.isEmpty() || candidate.size < 2) return candidate
        val s = along(candidate, OsmRouteMatcher.cumulative(candidate), rest.first(), 0.0)
        return if (s > 1.0 && s < MAX_START_OFFSET_M) restGeometry(candidate, s) else candidate
    }
    const val MAX_START_OFFSET_M = 2_000.0

    /** Wende-Manöver vor bzw. kurz nach dem Abzweig (Korridorvergleich ist richtungslos: Gegenfahrbahn = gleich). */
    internal fun uturnBefore(route: Route, geom: List<LatLng>, aheadM: Double): Boolean {
        val turns = route.steps.filter { it.maneuver.modifier == "uturn" || it.maneuver.type == "uturn" }
        if (turns.isEmpty() || geom.size < 2) return false
        val cum = OsmRouteMatcher.cumulative(geom)
        return turns.any { along(geom, cum, it.maneuver.location, 0.0) <= aheadM + 100.0 }
    }

    /** Mindest-Ersparnis für eine Umleitung bei Restzeit [tRest]. */
    fun requiredSavingS(tRest: Double, sameResponse: Boolean): Double =
        (if (tRest < SHORT_TRIP_S) SHORT_TRIP_SAVING_S else maxOf(MIN_SAVING_S, MIN_SAVING_SHARE * tRest)) *
            (if (sameResponse) 1.0 else FALLBACK_FACTOR)

    /** Strecke (m entlang [candidate]) bis zur ersten Abweichung (> 50 m) von [rest]; null = weicht nie ab. */
    fun divergeAheadM(rest: List<LatLng>, candidate: List<LatLng>): Double? {
        val dev = OsmRouteMatcher.deviations(candidate, rest)
        val i = dev.indexOfFirst { it > OFF_M }
        if (i < 0) return null
        return OsmRouteMatcher.cumulative(candidate)[maxOf(0, i - 1)]
    }

    /**
     * Proaktiver Check: [candidates] = HERE-Antwort ab aktueller Position (gleicher Verkehrsstand),
     * [rest] = Restroute ab progress.s, [fallbackRemainingS] = bisherige Restzeit (nur falls die eigene
     * Route nicht in der Antwort steckt).
     */
    fun decideReroute(
        rest: List<LatLng>,
        fallbackRemainingS: Double,
        candidates: List<Route>,
        speedMs: Double,
        memory: RerouteMemory,
        nowMs: Long
    ): RerouteDecision {
        val aligned = candidates.map { it to alignToRest(rest, it.geometry) }
        val current = aligned.firstOrNull { sameRoute(rest, it.second) }
        val tCur = current?.first?.duration ?: fallbackRemainingS
        val others = aligned.filter { it !== current && !sameRoute(rest, it.second) }
        val noUturn = others.filter { (r, g) -> !uturnBefore(r, g, divergeAheadM(rest, g) ?: Double.MAX_VALUE) }
        val bestPair = noUturn.minByOrNull { it.first.duration }
        val best = bestPair?.first
        fun result(action: RerouteAction, reason: String, saving: Double? = null, ahead: Double? = null, retry: Boolean = false) =
            RerouteDecision(action, reason, tCur, current != null, current?.first, best, saving, ahead,
                sameRoute = current != null && (best == null || best.duration >= current.first.duration), retrySoon = retry,
                candidateGeometry = bestPair?.second)
        val keep = if (current != null) RerouteAction.TRAFFIC_UPDATE else RerouteAction.NONE

        if (candidates.isEmpty()) return result(RerouteAction.NONE, "keine Antwort")
        if (best == null && others.isNotEmpty() && noUturn.isEmpty()) return result(keep, "nur Kandidaten mit Wende")
        if (best == null || best.duration >= tCur) return result(keep, if (current != null) "gleiche Strecke" else "keine schnellere")
        val saving = tCur - best.duration
        if (saving < requiredSavingS(tCur, current != null)) return result(keep, "Ersparnis zu klein", saving)
        val bestGeom = bestPair?.second ?: return result(keep, "keine schnellere")
        val ahead = divergeAheadM(rest, bestGeom) ?: return result(keep, "kein Abzweig", saving)
        if (ahead < maxOf(MIN_DIVERGE_AHEAD_M, DIVERGE_AHEAD_S * speedMs)) return result(keep, "Abzweig zu nah", saving, ahead, retry = true)
        val last = memory.lastChangeMs
        if (last != null && nowMs - last < HYSTERESIS_MS && saving < memory.lastChangeSavingS + HYSTERESIS_EXTRA_S)
            return result(keep, "Hysterese", saving, ahead)
        memory.blocked.removeAll { it.untilMs <= nowMs }
        if (memory.blocked.any { saving < it.minSavingS && shareWithin(bestGeom, listOf(it.geometry)) >= SIMILAR_SHARE })
            return result(keep, "abgelehnt/verlassen", saving, ahead)
        return result(RerouteAction.OFFER, "schneller", saving, ahead)
    }

    // --- Stau-Ansage ohne bessere Alternative (Entscheidung 5) ---
    const val JAM_DELAY_S = 10 * 60.0
    const val JAM_REPEAT_MS = 15 * 60_000L

    /**
     * [delayS] = HERE-Restzeit jetzt − geplante Restzeit derselben Strecke (Step-Zeiten der aktiven Route;
     * Pausen zählen also nicht). Ansage, wenn sie seit der letzten Ansage ([announcedDelayS]) um ≥ 10 min
     * gewachsen ist und die letzte ≥ 15 min her ist.
     */
    fun shouldAnnounceJam(delayS: Double, announcedDelayS: Double, lastJamMs: Long?, nowMs: Long): Boolean =
        delayS - announcedDelayS >= JAM_DELAY_S && (lastJamMs == null || nowMs - lastJamMs >= JAM_REPEAT_MS)
}

/** Eine Route der Vorschau: [segments] = was grau gezeichnet wird (gewählte: ihr Unterschied zur nächstbesten). */
class PreviewLine(
    val index: Int,
    val route: Route,
    val segments: List<List<LatLng>>,
    val badgePoint: LatLng?,
    val badgeMain: String,
    val badgeSub: String?,
    val selected: Boolean
)

/** Vorschau aus Hauptroute + Alternativen (rechenintensiv: nicht im Main-Thread aufrufen). */
fun previewLines(route: Route, selectedIndex: Int): List<PreviewLine> {
    val routes = listOf(route) + route.alternatives.map { it.route }
    val sel = selectedIndex.coerceIn(routes.indices)
    val fastest = routes.minOf { it.duration }
    val nextBest = routes.indices.filter { it != sel }.minByOrNull { routes[it].duration } ?: sel
    return routes.mapIndexed { i, r ->
        val base = if (i == sel) routes[nextBest] else routes[sel]
        val segs = RouteAlternatives.divergingSegments(base.geometry, r.geometry)
        val badgeAt = segs.maxByOrNull { it.lengthM }?.geometry ?: r.geometry.takeIf { i == sel }
        // Differenz der angezeigten (gerundeten) Minuten: 16,4 vs. 17,6 min zeigt "16 min" / "18 min" -> "+2 min", nicht "+1"
        val diffMin = Math.round(r.duration / 60.0) - Math.round(fastest / 60.0)
        val sub = when {
            r.duration == fastest -> "schnellste"
            diffMin == 0L -> "gleich schnell"
            else -> "+$diffMin min"
        }
        PreviewLine(i, r, segs.map { it.geometry }, badgeAt?.let { RouteAlternatives.midpoint(it) },
            RouteAlternatives.durationLabel(r.duration), sub, i == sel)
    }
}
