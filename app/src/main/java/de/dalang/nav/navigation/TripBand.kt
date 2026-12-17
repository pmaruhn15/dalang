package de.dalang.nav.navigation

/**
 * Fortschrittsband der Fahrt, alle Lagen als Anteil 0..1 der Route: [progress] die eigene Position, [jams] die
 * Stauabschnitte voraus, [stop] das Zwischenziel (null = keins voraus). [delayS] = Zeitverlust in den Stauabschnitten
 * voraus gegenüber freier Fahrt.
 */
data class TripBand(val progress: Float, val jams: List<ClosedFloatingPointRange<Float>>, val stop: Float?, val delayS: Double) {
    /** Dasselbe Band als Rest einer Fahrt, von der der Anteil [done] schon hinter einem liegt: es füllt den Platz danach. */
    fun after(done: Float): TripBand {
        fun at(share: Float) = done + (1f - done) * share
        return copy(progress = at(progress), jams = jams.map { at(it.start)..at(it.endInclusive) }, stop = stop?.let(::at))
    }

    companion object {
        /**
         * Anteil der Fahrt, der vor einer neuen Route liegt: so gewählt, dass die Anzeige beim Wechsel stehen bleibt —
         * [shown] zeigte sie zuletzt, [onRoute] ist der Fortschritt auf der neuen Route im selben Augenblick.
         */
        fun doneBefore(shown: Float, onRoute: Float): Float =
            if (onRoute < 1f) ((shown - onRoute) / (1f - onRoute)).coerceIn(0f, 1f) else 0f
    }
}

/**
 * Meter ab Start auf der Linie einer Route ([lineM] lang), wenn noch [remainingM] bis zum Ziel bleiben. Der Rest zählt
 * entlang der Linie; nur vor dem ersten Standort steht dort die Länge laut Route — dann ist noch nichts gefahren.
 */
fun routeAlongM(route: Route, lineM: Double, remainingM: Double): Double =
    if (remainingM == route.distance) 0.0 else (lineM - remainingM).coerceIn(0.0, lineM)

/** Stück der Linie, in dem [alongM] Meter nach dem Start liegen ([cum] = Meter ab Start je Punkt, mindestens zwei). */
private fun pieceAt(cum: DoubleArray, alongM: Double): Int =
    cum.binarySearch(alongM).let { if (it >= 0) it else -it - 2 }.coerceIn(0, cum.lastIndex - 1)

/**
 * Meter ab Start, an denen [pos] auf der Linie [line] liegt: ihr nächster Punkt, gesucht nur [windowM] um [nearM]
 * herum — eine Route kann denselben Ort mehrmals berühren.
 */
fun alongLine(line: List<LatLng>, cum: DoubleArray, pos: LatLng, nearM: Double, windowM: Double = 150.0): Double {
    if (line.size < 2) return 0.0
    val kx = Math.cos(Math.toRadians(pos.lat))  // Grad Länge → Grad Breite: zum Vergleichen der Abstände genügt das
    var best = nearM
    var bestD = Double.MAX_VALUE
    for (i in pieceAt(cum, nearM - windowM)..pieceAt(cum, nearM + windowM)) {
        val ax = (line[i].lng - pos.lng) * kx
        val ay = line[i].lat - pos.lat
        val dx = (line[i + 1].lng - line[i].lng) * kx
        val dy = line[i + 1].lat - line[i].lat
        val len2 = dx * dx + dy * dy
        val t = if (len2 > 0) (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0) else 0.0
        val d = Math.hypot(ax + t * dx, ay + t * dy)
        if (d < bestD) {
            bestD = d
            best = cum[i] + t * (cum[i + 1] - cum[i])
        }
    }
    return best
}

/** Richtung der Linie [alongM] Meter nach ihrem Start in Grad ab Nord; null, wenn sie keine hat. */
fun lineBearing(line: List<LatLng>, cum: DoubleArray, alongM: Double): Float? {
    if (line.size < 2) return null
    val at = pieceAt(cum, alongM)
    // Stücke ohne Länge haben keine Richtung: das nächste davor oder dahinter nehmen
    val i = (at until line.lastIndex).firstOrNull { cum[it + 1] > cum[it] } ?: (at downTo 0).firstOrNull { cum[it + 1] > cum[it] } ?: return null
    return de.dalang.nav.util.GeoUtils.calculateBearing(line[i].lat, line[i].lng, line[i + 1].lat, line[i + 1].lng).toFloat()
}

/**
 * Der gefahrene Teil der Linie [line] ab Punkt [from] bis [alongM] Meter nach dem Start ([cum] = Meter ab Start je
 * Punkt); leer, wenn die Fahrt [from] noch nicht erreicht hat. Der letzte Punkt liegt genau bei [alongM].
 */
fun passedLine(line: List<LatLng>, cum: DoubleArray, alongM: Double, from: Int = 0): List<LatLng> {
    if (line.size < 2 || from !in 0 until line.lastIndex || alongM <= cum[from]) return emptyList()
    val i = cum.binarySearch(alongM).let { if (it >= 0) it else -it - 2 }.coerceIn(from, line.lastIndex - 1)
    val f = if (cum[i + 1] > cum[i]) ((alongM - cum[i]) / (cum[i + 1] - cum[i])).coerceIn(0.0, 1.0) else 0.0
    val a = line[i]
    val b = line[i + 1]
    return line.subList(from, i + 1) + LatLng(a.lat + (b.lat - a.lat) * f, a.lng + (b.lng - a.lng) * f)
}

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
        val here = routeAlongM(route, total, remainingM)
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
