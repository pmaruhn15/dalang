package de.dalang.nav.navigation

/**
 * Fortschrittsband der Fahrt, alle Lagen als Anteil 0..1 der Route: [progress] die eigene Position, [jams] die
 * Stauabschnitte voraus, [stop] das Zwischenziel (null = keins voraus). [delayS] = Zeitverlust in den Stauabschnitten
 * voraus gegenüber freier Fahrt.
 */
data class TripBand(val progress: Float, val jams: List<ClosedFloatingPointRange<Float>>, val stop: Float?, val delayS: Double)

/**
 * Maßstab des Fortschrittsbands einer Route: nach Strecke oder nach Fahrzeit ([byTime]). Nach Fahrzeit ist ein Stau so
 * breit, wie er dauert, nach Strecke so breit, wie er lang ist. Die Fahrzeit je Abschnitt kommt aus den Verkehrsdaten
 * der Route; wo sie fehlen, gilt ihr Durchschnittstempo — ohne Verkehrsdaten sind beide Maßstäbe gleich.
 */
class TripScale(private val route: Route, byTime: Boolean) {
    private val cum = OsmRouteMatcher.cumulative(route.geometry)  // Meter ab Start je Punkt der Linie
    private val last = cum.lastIndex
    private val usable = last >= 1 && cum[last] > 0
    private val scale = (if (byTime && usable) times() else cum).takeIf { usable && it[last] > 0 } ?: cum
    // als Stau gilt, was auch die Karte als Stau einfärbt
    private val jams = if (!usable) emptyList() else route.trafficSegments.filter {
        (it.level == TrafficLevel.ORANGE || it.level == TrafficLevel.RED) && start(it) < end(it)
    }

    private fun start(seg: TrafficSegment) = cum[seg.startIndex.coerceIn(0, last)]
    private fun end(seg: TrafficSegment) = cum[seg.endIndex.coerceIn(0, last)]

    /** Sekunden ab Start je Punkt der Linie. */
    private fun times(): DoubleArray {
        val pace = DoubleArray(cum.size) { route.duration / cum[last] }  // Sekunden je Meter ab Punkt i
        for (seg in route.trafficSegments) {
            if (seg.durationS <= 0 || start(seg) >= end(seg)) continue
            for (i in seg.startIndex.coerceIn(0, last) until seg.endIndex.coerceIn(0, last)) pace[i] = seg.durationS / (end(seg) - start(seg))
        }
        val t = DoubleArray(cum.size)
        for (i in 1..last) t[i] = t[i - 1] + (cum[i] - cum[i - 1]) * pace[i - 1]
        return t
    }

    /** Lage (0..1) des Punkts [alongM] Meter nach dem Start. */
    private fun at(alongM: Double): Float {
        val i = cum.binarySearch(alongM).let { if (it >= 0) it else -it - 2 }.coerceIn(0, last - 1)
        val f = if (cum[i + 1] > cum[i]) ((alongM - cum[i]) / (cum[i + 1] - cum[i])).coerceIn(0.0, 1.0) else 0.0
        return ((scale[i] + (scale[i + 1] - scale[i]) * f) / scale[last]).toFloat()
    }

    /** Band für den Stand der Fahrt: noch [remainingM] bis zum Ziel. */
    fun band(remainingM: Double): TripBand {
        if (!usable) return TripBand(0f, emptyList(), null, 0.0)
        val total = cum[last]
        val k = if (route.distance > 0) total / route.distance else 1.0  // Länge laut Route → Länge der Linie
        val here = (total - remainingM * k).coerceIn(0.0, total)
        val ahead = jams.filter { end(it) > here }
        val stopStep = route.steps.indices.firstOrNull { isInnerStop(route.steps, it) && route.steps[it].maneuver.type == "arrive" }
        val stopM = stopStep?.let { s -> route.steps.take(s).sumOf { it.distance } * k }?.takeIf { it > here }
        return TripBand(
            progress = at(here),
            jams = ahead.map { at(maxOf(start(it), here))..at(end(it)) },
            stop = stopM?.let(::at),
            // ein angefangener Stau zählt mit dem Teil, der noch vor einem liegt
            delayS = ahead.sumOf { it.delayS * (end(it) - maxOf(start(it), here)) / (end(it) - start(it)) }
        )
    }
}
