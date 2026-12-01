package de.dalang.nav.ui.components

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Spurpfeil-Geometrie (reines Kotlin, kein Android): EIN Pfeilkörper pro Spur.
 * Alle Äste starten am Schaftfuß und laufen deckungsgleich über den Schaft, dann im Kreisbogen
 * in ihre Richtung – als EIN gestrichener Pfad (Strich-Union, keine Kappen/Nähte an der Gabelung)
 * plus EIN gefüllter Pfad für die Spitzen. Compose-Canvas (NavigationPanel) und SVG-Vorschau
 * zeichnen exakt diese Ops. Raster [GRID]x[GRID], y nach unten.
 */
object LaneArrowGeometry {
    const val GRID = 48f
    private const val W = 7f          // Strichstärke
    private const val HEAD_L = 9.5f   // Spitzenlänge
    private const val HEAD_H = 8f    // halbe Spitzenbreite
    private const val BOTTOM = 47f    // Schaftfuß (gerade abgeschnitten)
    private const val TOP = 1f

    sealed interface Op
    data class MoveTo(val x: Float, val y: Float) : Op
    data class LineTo(val x: Float, val y: Float) : Op
    data class CubicTo(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val x: Float, val y: Float) : Op
    data object Close : Op

    /** [stroke] mit [strokeWidth] streichen (Butt-Cap, Round-Join), [fill] füllen. */
    data class Glyph(val stroke: List<Op>, val fill: List<Op>, val strokeWidth: Float)

    /** Richtung -> Abbiegewinkel in Grad (0 geradeaus, + rechts, -180 Wende links). */
    fun angleOf(direction: String): Int = when (direction.lowercase().replace("_", "").replace(" ", "")) {
        "left" -> -90
        "right" -> 90
        "slightleft", "mergeleft", "mergetoleft" -> -45
        "slightright", "mergeright", "mergetoright" -> 45
        "sharpleft" -> -135
        "sharpright" -> 135
        "uturn", "uturnleft", "uturnright", "reverse" -> -180
        else -> 0  // straight/through/none/unbekannt
    }

    /** Ast: ab Schaft-Höhe [j] Kreisbogen mit Radius [r] auf Winkel [a], dann [leg] gerade, dann Spitze. */
    private class Branch(val a: Int, val j: Float, val r: Float, val leg: Float)

    private fun layout(angles: Set<Int>): List<Branch> {
        val straight = 0 in angles
        val uturn = -180 in angles
        return angles.sorted().map { a ->
            val side = if (a < 0) -1 else 1
            val sameSideSlight = side * 45 in angles
            when (abs(a)) {
                0 -> Branch(0, BOTTOM, 0f, 0f)
                45 -> when {
                    straight -> Branch(a, 38f, 14f, 12f)              // tief und weich, Spitzen bleiben frei
                    side * 90 in angles -> Branch(a, 30f, 8f, 15f)    // oberer Ast
                    else -> Branch(a, 29f, 8f, 13f)
                }
                90 -> when {
                    a < 0 && uturn -> Branch(a, 29f, 10f, 3f)         // über dem Wende-Haken
                    sameSideSlight -> Branch(a, 40f, 8f, 6f)          // unter dem Halb-Ast
                    side * 135 in angles -> Branch(a, 26f, 8f, 3f)   // über dem Scharf-Ast
                    straight -> Branch(a, 35f, 10f, 3f)
                    else -> Branch(a, 32f, 10f, 3f)
                }
                135 -> if (side * 90 in angles) Branch(a, 38f, 5f, 4f) else Branch(a, 26f, 7f, 5f)
                // Wende: allein großer U-Bogen; in Kombination kleiner Haken tief am Schaft,
                // Spitze zeigt links neben dem Schaft nach unten (unter einem evtl. Links-Ast)
                else -> if (angles.size == 1) Branch(a, 22f, 9f, 6f) else Branch(a, 37f, 8f, 0f)
            }
        }
    }

    fun glyph(directions: List<String>): Glyph {
        val angles = directions.map(::angleOf).toSet().ifEmpty { setOf(0) }
        val stroke = mutableListOf<Op>()
        val fill = mutableListOf<Op>()
        for (b in layout(angles)) {
            stroke += MoveTo(0f, BOTTOM)
            var x: Float; var y: Float
            var h = 0.0  // Richtung in rad, 0 = hoch, + = im Uhrzeigersinn
            if (b.a == 0) {
                x = 0f; y = TOP + HEAD_L
            } else {
                stroke += LineTo(0f, b.j)
                val s = if (b.a > 0) 1 else -1
                val total = Math.toRadians(abs(b.a).toDouble())
                val n = ceil(total / (Math.PI / 2) - 1e-9).toInt()
                val seg = total / n
                val k = 4.0 / 3.0 * tan(seg / 4) * b.r
                // Kreismittelpunkt = Start + s*r*Normale(h); Normale(h) = (cos h, sin h)
                val cx = s * b.r.toDouble(); val cy = b.j.toDouble()
                var px = 0.0; var py = b.j.toDouble()
                repeat(n) {
                    val h1 = h + s * seg
                    val qx = cx - s * b.r * cos(h1); val qy = cy - s * b.r * sin(h1)
                    stroke += CubicTo(
                        (px + k * sin(h)).toFloat(), (py - k * cos(h)).toFloat(),
                        (qx - k * sin(h1)).toFloat(), (qy + k * cos(h1)).toFloat(),
                        qx.toFloat(), qy.toFloat()
                    )
                    px = qx; py = qy; h = h1
                }
                x = (px + b.leg * sin(h)).toFloat(); y = (py - b.leg * cos(h)).toFloat()
            }
            val dx = sin(h).toFloat(); val dy = -cos(h).toFloat()
            stroke += LineTo(x + dx, y + dy)  // 1 Einheit in die Spitze hinein: keine Haarlinie an der Basis
            fill += MoveTo(x + dx * HEAD_L, y + dy * HEAD_L)
            fill += LineTo(x - dy * HEAD_H, y + dx * HEAD_H)
            fill += LineTo(x + dy * HEAD_H, y - dx * HEAD_H)
            fill += Close
        }
        return fit(Glyph(stroke, fill, W))
    }

    /** Horizontal zentrieren; nur falls zu groß, gleichmäßig verkleinern (Fuß bleibt unten). */
    private fun fit(g: Glyph): Glyph {
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y0 = Float.MAX_VALUE
        fun acc(x: Float, y: Float, pad: Float) { x0 = min(x0, x - pad); x1 = max(x1, x + pad); y0 = min(y0, y - pad) }
        fun pts(ops: List<Op>, pad: Float) = ops.forEach {
            when (it) {
                is MoveTo -> acc(it.x, it.y, pad)
                is LineTo -> acc(it.x, it.y, pad)
                is CubicTo -> { acc(it.x1, it.y1, pad); acc(it.x2, it.y2, pad); acc(it.x, it.y, pad) }
                Close -> {}
            }
        }
        pts(g.stroke, W / 2); pts(g.fill, 0f)
        val margin = 1f
        val sc = min(1f, min((GRID - 2 * margin) / (x1 - x0), (BOTTOM - margin) / (BOTTOM - y0)))
        val tx = GRID / 2 - sc * (x0 + x1) / 2
        val ty = BOTTOM * (1 - sc)
        fun t(ops: List<Op>) = ops.map {
            when (it) {
                is MoveTo -> MoveTo(tx + sc * it.x, ty + sc * it.y)
                is LineTo -> LineTo(tx + sc * it.x, ty + sc * it.y)
                is CubicTo -> CubicTo(tx + sc * it.x1, ty + sc * it.y1, tx + sc * it.x2, ty + sc * it.y2, tx + sc * it.x, ty + sc * it.y)
                Close -> Close
            }
        }
        return Glyph(t(g.stroke), t(g.fill), W * sc)
    }
}
