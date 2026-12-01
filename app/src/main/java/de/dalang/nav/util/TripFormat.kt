package de.dalang.nav.util

import de.dalang.nav.navigation.LatLng
import de.dalang.nav.navigation.Route
import de.dalang.nav.transit.TransitItinerary
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dateiformat des Fahrtenschreibers (Vertrag mit der Auswertung, format = 2; 2 = additiv: status.age_ms, Events alternatives/rerouteCheck/ttsEngine,
 * seit 1.7.1 auch hereRoutes/routeSource/osmMatch/startCheck und alternatives.reason; seit 1.8 meta.mode car|bike|walk
 * (fehlt = car), meta.profile (Rad-Profil), Event travelMode, routeSource auch mit Rad-/Fuß-Dienst; ÖPNV (meta.mode transit):
 * transitSelected.legs mit Halten und Geometrie ([transitLegs]), Events transitStop (je passiertem Halt) und transitArrived,
 * transitEnd.distToDestM, transitRefresh.overlayStats). Reines Kotlin/org.json,
 * keine Android-Abhängigkeit außer org.json -> Unit-Tests. Alle `t` = elapsedRealtimeNanos.
 * NDJSON: genau eine Zeile pro Eintrag, ohne Zeilenumbruch im Inhalt (org.json escaped \n).
 */
object TripFormat {
    const val FORMAT = 2
    const val IMU_HEADER = "t_ns,sensor,x,y,z\n"

    /** null und nicht-endliche Zahlen -> JSON null (JSONObject.put(k, null) würde den Key löschen, NaN wirft). */
    private fun JSONObject.n(k: String, v: Any?): JSONObject {
        val ok = v != null && !(v is Double && !v.isFinite()) && !(v is Float && !v.isFinite())
        // Float -> Double über toString: sonst 3.9000000953674316 statt 3.9
        put(k, if (!ok) JSONObject.NULL else if (v is Float) v.toString().toDouble() else v)
        return this
    }

    fun fixLine(
        t: Long, wall: Long, lat: Double, lng: Double, acc: Float?, speed: Float?,
        bearing: Float?, alt: Double?, vacc: Float?, sacc: Float?
    ): String = JSONObject().n("t", t).n("wall", wall).n("lat", lat).n("lng", lng).n("acc", acc)
        .n("speed", speed).n("bearing", bearing).n("alt", alt).n("vacc", vacc).n("sacc", sacc).toString()

    /** [ageMs]: Alter des letzten GNSS-Fixes beim Schreiben (Tunnel-Erkennung: Status kann eingefroren sein). */
    fun statusLine(t: Long, used: Int, visible: Int, cn0mean: Double?, ageMs: Long? = null): String =
        JSONObject().n("t", t).n("type", "status").n("sats", used).n("visible", visible)
            .n("cn0mean", cn0mean?.let { Math.round(it * 10) / 10.0 }).n("age_ms", ageMs).toString()

    class AltInfo(
        val durationS: Double, val distanceM: Double, val deltaS: Double, val divergeLenM: Double,
        val divergeAtM: Double, val label: String?, val geometry: List<LatLng>
    )

    /** data-Map für Event `alternatives`; Geometrie des abweichenden Teils auf [tolM] vereinfacht. */
    fun alternativesData(alts: List<AltInfo>, tolM: Double = 20.0): Map<String, Any?> = mapOf(
        "count" to alts.size,
        "alts" to JSONArray().also { arr ->
            for (a in alts) arr.put(
                JSONObject().n("duration", round1(a.durationS)).n("distance", round1(a.distanceM)).n("deltaS", round1(a.deltaS))
                    .n("divergeLenM", round1(a.divergeLenM)).n("divergeAtM", round1(a.divergeAtM)).n("label", a.label)
                    .put("geometry", JSONArray().also { g -> for (p in simplify(a.geometry, tolM)) g.put(JSONArray().put(p.lat).put(p.lng)) })
            )
        }
    )

    /** data-Map für Event `hereRoutes`: Request (from/to/course) + je Route Summary, Labels, Step-Zahl, Geometrie (~[tolM]). */
    fun hereRoutesData(from: LatLng, to: LatLng, courseDeg: Float?, routes: List<Route>, tolM: Double = 5.0): Map<String, Any?> = mapOf(
        "lat" to from.lat, "lng" to from.lng, "toLat" to to.lat, "toLng" to to.lng, "course" to courseDeg,
        "routes" to JSONArray().also { arr ->
            for (r in routes) arr.put(
                JSONObject().n("duration", round1(r.duration)).n("typicalDuration", r.typicalDuration?.let(::round1))
                    .n("distance", round1(r.distance)).n("steps", r.steps.size).put("labels", JSONArray(r.labels))
                    .put("geometry", JSONArray().also { g -> for (p in simplify(r.geometry, tolM)) g.put(JSONArray().put(p.lat).put(p.lng)) })
            )
        }
    )

    /** data-Map für Event `rerouteCheck`; decision: none|offered|accepted|vetoed|expired|etaUpdate. */
    fun rerouteCheckData(
        candidateS: Double, currentRemainingS: Double, sameRoute: Boolean, divergeAheadM: Double?, decision: String, label: String?
    ): Map<String, Any?> = mapOf(
        "candidateS" to round1(candidateS), "currentRemainingS" to round1(currentRemainingS), "sameRoute" to sameRoute,
        "divergeAheadM" to divergeAheadM?.let(::round1), "decision" to decision, "label" to label
    )

    /**
     * `legs` des Events `transitSelected` (ÖPNV-Begleitung, additiv): je Abschnitt Linie,
     * Zeiten und — neu — alle Halte mit Koordinaten und Soll-/Ist-Zeiten (`stops`: Einstieg, Zwischenhalte, Ausstieg; bei
     * Fußwegen Anfang und Ende) sowie die Geometrie der Auskunft (`geometry`, [lat, lng], auf [tolM] vereinfacht). Damit
     * lassen sich GPS-Spur und Ereignisse (`transitStop`, `transitPhase`, `transitArrived`) gegen Halte, Linie und den
     * Fußweg der Auskunft prüfen.
     */
    fun transitLegs(itinerary: TransitItinerary, tolM: Double = 5.0): JSONArray = JSONArray().also { arr ->
        for (l in itinerary.legs) arr.put(
            JSONObject().n("mode", l.mode.name).n("line", l.line?.name).n("headsign", l.line?.headsign).n("from", l.from.name).n("to", l.to.name)
                .n("fromId", l.from.stopId).n("tripId", l.tripId).n("dep", l.scheduledStartTime.toString()).n("arr", l.scheduledEndTime.toString())
                .n("delayS", l.departureDelaySec).n("cancelled", l.isCancelled).n("live", l.isLive).n("distanceM", l.distanceM?.let(::round1))
                .put("stops", JSONArray().also { s ->
                    for (x in l.allStops) s.put(JSONObject().n("name", x.name).n("id", x.stopId).n("lat", x.position.lat).n("lng", x.position.lng)
                        .n("arr", x.scheduledArrival?.toString()).n("dep", x.scheduledDeparture?.toString())
                        .n("arrLive", x.arrival?.toString()).n("depLive", x.departure?.toString()))
                })
                .put("geometry", JSONArray().also { g -> for (p in simplify(l.geometry, tolM)) g.put(JSONArray().put(p.lat).put(p.lng)) })
        )
    }

    /** Douglas-Peucker (iterativ) in lokalen Metern (equirektangulär); erhält Anfang und Ende. */
    fun simplify(pts: List<LatLng>, tolM: Double): List<LatLng> {
        if (pts.size < 3) return pts
        val k = 111_320.0
        val cosLat = Math.cos(Math.toRadians(pts[0].lat))
        val x = DoubleArray(pts.size) { pts[it].lng * k * cosLat }
        val y = DoubleArray(pts.size) { pts[it].lat * k }
        val keep = BooleanArray(pts.size).also { it[0] = true; it[pts.size - 1] = true }
        val stack = ArrayDeque<IntArray>().also { it.add(intArrayOf(0, pts.size - 1)) }
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            var dmax = -1.0; var idx = -1
            val dx = x[b] - x[a]; val dy = y[b] - y[a]; val len = Math.hypot(dx, dy)
            for (i in a + 1 until b) {
                val d = if (len == 0.0) Math.hypot(x[i] - x[a], y[i] - y[a])
                else Math.abs(dy * (x[i] - x[a]) - dx * (y[i] - y[a])) / len
                if (d > dmax) { dmax = d; idx = i }
            }
            if (idx >= 0 && dmax > tolM) { keep[idx] = true; stack.add(intArrayOf(a, idx)); stack.add(intArrayOf(idx, b)) }
        }
        return pts.filterIndexed { i, _ -> keep[i] }
    }

    /**
     * Schneidet eine nach hartem Kill abgeschnittene letzte Zeile (kein '\n' am Ende) ab.
     * @return true, wenn etwas abgeschnitten wurde (Aufrufer markiert das in meta.json).
     */
    fun repairNdjson(f: java.io.File): Boolean {
        if (!f.isFile || f.length() == 0L) return false
        java.io.RandomAccessFile(f, "rw").use { r ->
            var pos = r.length()
            r.seek(pos - 1)
            if (r.read() == '\n'.code) return false
            val buf = ByteArray(8192)
            var cut = 0L
            while (pos > 0) {
                val n = minOf(buf.size.toLong(), pos).toInt()
                pos -= n; r.seek(pos); r.readFully(buf, 0, n)
                val i = (n - 1 downTo 0).firstOrNull { buf[it] == '\n'.code.toByte() }
                if (i != null) { cut = pos + i + 1; break }
            }
            r.setLength(cut)
        }
        return true
    }

    /** ndjson-Dateien einer Fahrt; jede Zeile geht sofort ans OS (überlebt Prozess-Kill, kein fsync). */
    class NdjsonWriters(private val dir: java.io.File) {
        private val writers = HashMap<String, java.io.BufferedWriter>()
        private fun w(name: String) = writers.getOrPut(name) {
            java.io.BufferedWriter(java.io.OutputStreamWriter(java.io.FileOutputStream(java.io.File(dir, name), true), Charsets.UTF_8), 16 * 1024)
        }
        fun open(name: String) { w(name) }
        fun line(name: String, text: String) { val x = w(name); x.write(text); x.write("\n"); x.flush() }
        fun close() { writers.values.forEach { runCatching { it.close() } }; writers.clear() }
    }

    fun progressLine(
        t: Long, s: Double, lateral: Double?, estimating: Boolean, step: Int,
        distNext: Double, remaining: Double, matched: Boolean
    ): String = JSONObject().n("t", t).n("s", round1(s)).n("lateral", lateral?.let(::round1))
        .n("estimating", estimating).n("step", step).n("distNext", round1(distNext))
        .n("remaining", round1(remaining)).n("matched", matched).toString()

    fun eventLine(t: Long, type: String, text: String?, data: Map<String, Any?>?): String {
        val d = JSONObject()
        data?.forEach { (k, v) -> d.n(k, v) }
        return JSONObject().n("t", t).n("type", type).n("text", text).put("data", d).toString()
    }

    /** geometry von Hand (bis zehntausende Punkte, kein JSONArray-Objektwald), Rest über org.json. */
    fun routeLine(t: Long, reason: String, r: Route): String {
        val sb = StringBuilder(r.geometry.size * 24 + 4096)
        sb.append("{\"t\":").append(t).append(",\"reason\":").append(JSONObject.quote(reason))
        sb.append(",\"distance\":").append(num(r.distance))
        sb.append(",\"duration\":").append(num(r.duration))
        sb.append(",\"geometry\":[")
        r.geometry.forEachIndexed { i, p ->
            if (i > 0) sb.append(',')
            sb.append('[').append(p.lat).append(',').append(p.lng).append(']')
        }
        sb.append("],\"steps\":")
        val steps = JSONArray()
        for (s in r.steps) steps.put(
            JSONObject().n("type", s.maneuver.type).n("modifier", s.maneuver.modifier)
                .n("lat", s.maneuver.location.lat).n("lng", s.maneuver.location.lng)
                .n("distance", s.distance).n("duration", s.duration).n("instruction", s.instruction)
                .n("lanes", s.laneInfo?.lanes?.isNotEmpty() == true)
        )
        return sb.append(steps.toString()).append('}').toString()
    }

    fun metaJson(
        app: String, device: String, android: Int, tester: String, startWall: Long, endWall: Long,
        startElapsedNs: Long, destLat: Double?, destLng: Double?, destName: String?,
        incomplete: Boolean, imuClockOffsetNs: Long?, truncated: List<String> = emptyList(),
        mode: String = "car", profile: String? = null
    ): String = JSONObject().n("format", FORMAT).n("app", app).n("device", device).n("android", android)
        .n("mode", mode).also { if (profile != null) it.n("profile", profile) }
        .n("tester", tester).n("startWall", startWall).n("endWall", endWall).n("startElapsedNs", startElapsedNs)
        .put("dest", JSONObject().n("lat", destLat).n("lng", destLng).n("name", destName))
        .n("incomplete", incomplete).n("imuClockOffsetNs", imuClockOffsetNs)
        .also { if (truncated.isNotEmpty()) it.put("truncated", JSONArray(truncated)) }.toString()

    private fun num(v: Double) = if (v.isFinite()) v.toString() else "null"

    private fun round1(v: Double) = Math.round(v * 10) / 10.0

    private val POW10 = longArrayOf(1, 10, 100, 1000, 10_000, 100_000)

    /**
     * Eine CSV-Zeile `t_ns,sensor,x,y,z\n` ohne Allokation (Festkomma statt Float.toString: kürzer, schneller,
     * besser komprimierbar). [ncols] = 1 -> y,z leer (Pressure). Rundung: acc 3, gyr/grv 4, pre 3 Stellen.
     */
    fun imuRow(sb: StringBuilder, t: Long, sensor: String, dec: Int, x: Float, y: Float, z: Float, ncols: Int) {
        sb.append(t).append(',').append(sensor).append(',')
        fixed(sb, x.toDouble(), dec)
        sb.append(',')
        if (ncols > 1) fixed(sb, y.toDouble(), dec)
        sb.append(',')
        if (ncols > 2) fixed(sb, z.toDouble(), dec)
        sb.append('\n')
    }

    fun fixed(sb: StringBuilder, v: Double, dec: Int) {
        val scale = POW10[dec]
        var n = Math.round(v * scale)
        if (n < 0) { sb.append('-'); n = -n }
        sb.append(n / scale)
        if (dec > 0) {
            sb.append('.')
            val f = n % scale
            var d = scale / 10
            while (d > 0) { sb.append(((f / d) % 10).toInt()); d /= 10 }
        }
    }
}
