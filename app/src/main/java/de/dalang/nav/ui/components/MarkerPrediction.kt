package de.dalang.nav.ui.components

import de.dalang.nav.navigation.LatLng
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Ego-Marker/Kamera ohne Nachlauf: Bei 1-Hz-GPS lief die Anzeige linear vom alten zum neuen Fix und stand
 * damit immer eine Fix-Periode hinter der Position (36 km/h ≈ 10 m, in Kurven sichtbar "zieht hinterher").
 * Stattdessen läuft sie auf die Prognose "letzter Fix + v·Δt" — beim nächsten Fix ist sie im Mittel dort,
 * wo das Auto ist. Liegt eine Route nah und in Fahrtrichtung, wird entlang der Route prognostiziert und deren
 * Richtung als Bearing genommen (Abbiegen: Pfeil dreht mit, statt bis 5 km/h auf dem alten Kurs zu stehen).
 *
 * Rein rechnerisch (keine Android-/MapLibre-Abhängigkeit), damit unit-testbar.
 */
internal object MarkerPrediction {
    /** Darunter keine Extrapolation (Ampel, Rangieren: GPS-Speed/-Kurs sind dort Rauschen). */
    const val MIN_SPEED_MS = 1.0f
    /** Weiter als das von der angezeigten Position: springen statt hinschwenken (GPS-Rückkehr, Teleport). */
    const val JUMP_M = 50.0
    /** Route gilt als "darauf", wenn der Fix so nah dran ist (Anzeige ist ohnehin bis 30 m gesnappt). */
    const val ROUTE_MAX_LATERAL_M = 15.0
    /** Nur Routensegmente in Fahrtrichtung (Hin-/Rückweg auf derselben Straße, Kreuzungen). */
    const val ROUTE_MAX_ANGLE_DEG = 75.0
    /** Fix-Intervall-Grenzen: Location-Request ist 1 s; Ausreißer-Lücken nicht weit extrapolieren. */
    const val MIN_INTERVAL_MS = 500L
    const val MAX_INTERVAL_MS = 1500L
    const val DEFAULT_INTERVAL_MS = 1000L
    /** Kompass-Drehung zwischen zwei Fixes: mindestens so lang animieren (kurz vor dem nächsten Fix spränge sie sonst). */
    const val TURN_MS = 150L

    private const val M_PER_DEG = 111_320.0

    /** Animation bis zum nächsten Fix: von [start] nach [end] in [durationMs] ab [startedAtMs]; [bearing] = Ziel-Rotation. */
    data class Plan(val start: LatLng, val end: LatLng, val bearing: Float, val startedAtMs: Long, val durationMs: Long) {
        fun remainingMs(nowMs: Long) = (startedAtMs + durationMs - nowMs).coerceIn(0L, durationMs)

        /**
         * Zu Fuß hat sich zwischen zwei Fixes der Kompass gedreht: von der angezeigten Position [shown] weiter zum selben
         * Ziel, Rotation neu.
         */
        fun turned(shown: LatLng?, bearing: Float, nowMs: Long) =
            copy(start = shown ?: start, bearing = bearing, startedAtMs = nowMs, durationMs = remainingMs(nowMs).coerceAtLeast(TURN_MS))
    }

    /** Erwartetes Intervall bis zum nächsten Fix = letztes gemessenes, begrenzt. */
    fun intervalMs(lastFixAtMs: Long, nowMs: Long): Long =
        if (lastFixAtMs <= 0L) DEFAULT_INTERVAL_MS else (nowMs - lastFixAtMs).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    /**
     * @param shown aktuell angezeigte Marker-Position (null = noch keine)
     * @param gpsBearing GPS-Kurs dieses Fixes
     * @param fallbackBearing Kurs für langsame Fahrt (letzter verlässlicher Kurs)
     * @param rotation zu Fuß der Kompass: Karte und Pfeil zeigen die Blickrichtung, wie man das Handy hält — nur die
     *   Position läuft entlang der Route. null (Auto, Rad) = Richtung der Route bzw. der Fahrt.
     */
    fun plan(
        shown: LatLng?, fix: LatLng, speedMs: Float, gpsBearing: Float, fallbackBearing: Float,
        dtMs: Long, route: List<LatLng>?, nowMs: Long, rotation: Float? = null
    ): Plan {
        val moving = speedMs >= MIN_SPEED_MS
        val target = predict(fix, if (moving) speedMs * dtMs / 1000.0 else 0.0,
            if (moving) gpsBearing else fallbackBearing, route)
        val jump = shown == null || shown.distanceTo(fix) > JUMP_M
        val start = if (jump) fix else shown!!
        // Prognose überschossen (Bremsen): nicht sichtbar zurücklaufen, sondern warten, bis das Auto aufholt.
        // Im Stand doch zum Fix gleiten (sonst bliebe der Marker ein paar Meter vor dem Auto stehen).
        val behind = moving && !jump && along(start, target.first, target.second) < 0
        return Plan(start, if (behind) start else target.first, rotation ?: target.second, nowMs, dtMs)
    }

    /** Position nach [distM] ab [fix] + Bearing dort; entlang der Route, wenn passend, sonst geradlinig. */
    fun predict(fix: LatLng, distM: Double, bearing: Float, route: List<LatLng>?): Pair<LatLng, Float> {
        val cosLat = cos(Math.toRadians(fix.lat))
        fun x(p: LatLng) = (p.lng - fix.lng) * cosLat * M_PER_DEG
        fun y(p: LatLng) = (p.lat - fix.lat) * M_PER_DEG
        fun toLatLng(px: Double, py: Double) = LatLng(fix.lat + py / M_PER_DEG, fix.lng + px / (cosLat * M_PER_DEG))

        // Nächstes Segment in Fahrtrichtung (Fix = Ursprung), Score = Abstand + 0,1 m/° Richtungsabweichung
        var best = -1
        var bestT = 0.0
        var bestScore = Double.MAX_VALUE
        if (route != null) for (i in 0 until route.size - 1) {
            val ax = x(route[i]); val ay = y(route[i])
            val dx = x(route[i + 1]) - ax; val dy = y(route[i + 1]) - ay
            val len2 = dx * dx + dy * dy
            if (len2 < 1e-6) continue
            val t = ((-ax * dx - ay * dy) / len2).coerceIn(0.0, 1.0)
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d > ROUTE_MAX_LATERAL_M) continue
            val angle = angleDiff(bearingOf(dx, dy), bearing)
            if (angle > ROUTE_MAX_ANGLE_DEG) continue
            val score = d + 0.1 * angle
            if (score < bestScore) { bestScore = score; best = i; bestT = t }
        }

        if (best < 0) {
            val rad = Math.toRadians(bearing.toDouble())
            return toLatLng(sin(rad) * distM, cos(rad) * distM) to bearing
        }

        // Vom Lotpunkt aus die Route entlanglaufen
        val r = route!!
        var i = best
        var qx = x(r[i]) + bestT * (x(r[i + 1]) - x(r[i]))
        var qy = y(r[i]) + bestT * (y(r[i + 1]) - y(r[i]))
        var left = distM
        while (true) {
            val bx = x(r[i + 1]); val by = y(r[i + 1])
            val seg = hypot(bx - qx, by - qy)
            val segBearing = bearingOf(x(r[i + 1]) - x(r[i]), y(r[i + 1]) - y(r[i]))
            if (left <= seg || i + 2 >= r.size) {
                val f = if (seg > 0) (left / seg).coerceAtMost(1.0) else 0.0
                return toLatLng(qx + (bx - qx) * f, qy + (by - qy) * f) to segBearing
            }
            left -= seg
            qx = bx; qy = by
            i++
        }
    }

    /** Vorzeichenbehafteter Abstand von [from] nach [to] in Richtung [bearing] (Meter). */
    private fun along(from: LatLng, to: LatLng, bearing: Float): Double {
        val rad = Math.toRadians(bearing.toDouble())
        val dx = (to.lng - from.lng) * cos(Math.toRadians(from.lat)) * M_PER_DEG
        val dy = (to.lat - from.lat) * M_PER_DEG
        return dx * sin(rad) + dy * cos(rad)
    }

    private fun bearingOf(dx: Double, dy: Double): Float =
        ((Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0).toFloat()

    fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }
}

/** Angezeigte Ego-Pose. Bewusst kein Compose-State: wird pro Animationsframe geschrieben. */
internal class ShownPose {
    var pos: LatLng? = null
    var rotation = 0f
    var lastFixAtMs = 0L
}
