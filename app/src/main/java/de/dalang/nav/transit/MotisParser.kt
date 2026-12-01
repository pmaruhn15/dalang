package de.dalang.nav.transit

import de.dalang.nav.navigation.LatLng
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * Parser für MOTIS-2-Antworten (`/api/v6/plan`, `/api/v6/trip`, `/api/v6/refresh-itinerary`),
 * Feldnamen laut github.com/motis-project/motis openapi.yaml (components/schemas Itinerary, Leg, Place).
 */
object MotisParser {

    fun parsePlan(body: String, query: TransitQuery): TransitPlan {
        val o = JSONObject(body)
        return TransitPlan(
            query = query,
            itineraries = o.optJSONArray("itineraries").objects().map(::parseItinerary),
            previousPageCursor = o.str("previousPageCursor"),
            nextPageCursor = o.str("nextPageCursor")
        )
    }

    fun parseItinerary(o: JSONObject): TransitItinerary {
        val legs = o.getJSONArray("legs").objects().map(::parseLeg)
        return TransitItinerary(
            id = o.str("id"),
            startTime = time(o.getString("startTime")),
            endTime = time(o.getString("endTime")),
            durationSec = o.optLong("duration"),
            transfers = o.optInt("transfers"),
            legs = legs
        )
    }

    fun parseLeg(o: JSONObject): TransitLeg {
        val mode = TransitMode.fromMotis(o.getString("mode"))
        val geom = o.optJSONObject("legGeometry")
        return TransitLeg(
            mode = mode,
            from = parsePlace(o.getJSONObject("from"), isStart = true),
            to = parsePlace(o.getJSONObject("to"), isStart = false),
            startTime = time(o.getString("startTime")),
            endTime = time(o.getString("endTime")),
            scheduledStartTime = time(o.getString("scheduledStartTime")),
            scheduledEndTime = time(o.getString("scheduledEndTime")),
            durationSec = o.optLong("duration"),
            realtime = o.optBoolean("realTime"),
            cancelled = o.optBoolean("cancelled"),
            scheduled = o.optBoolean("scheduled", true),
            line = if (mode.isTransit) parseLine(o) else null,
            tripId = o.str("tripId"),
            intermediateStops = o.optJSONArray("intermediateStops").objects().map { parsePlace(it, isStart = false) },
            geometry = geom?.let { decodePolyline(it.optString("points"), it.optInt("precision", 6)) } ?: emptyList(),
            distanceM = if (o.has("distance")) o.optDouble("distance") else null,
            walkSteps = o.optJSONArray("steps").objects().map(::parseStep),
            alerts = parseAlerts(o.optJSONArray("alerts")),
            interlineWithPreviousLeg = o.optBoolean("interlineWithPreviousLeg")
        )
    }

    private fun parseLine(o: JSONObject): TransitLine = TransitLine(
        name = o.str("displayName") ?: o.str("routeShortName") ?: o.str("tripShortName") ?: TransitMode.fromMotis(o.getString("mode")).label,
        shortName = o.str("routeShortName"),
        headsign = o.str("headsign")?.let(::cleanHeadsign) ?: o.optJSONObject("tripTo")?.str("name"),
        color = color(o.str("routeColor")),
        textColor = color(o.str("routeTextColor")),
        agency = o.str("agencyName")
    )

    private fun parsePlace(o: JSONObject, isStart: Boolean): TransitStop {
        val isStop = o.str("vertexType") != "NORMAL"
        val name = o.optString("name").let {
            when {
                isStop -> it
                it == "START" || (it.isBlank() && isStart) -> "Start"
                it == "END" || it.isBlank() -> "Ziel"
                else -> it
            }
        }
        val reasons = listOfNotNull(o.str("arrivalTimestampReason"), o.str("departureTimestampReason"))
        return TransitStop(
            name = name,
            position = LatLng(o.getDouble("lat"), o.getDouble("lon")),
            stopId = o.str("stopId"),
            parentId = o.str("parentId"),
            isStop = isStop,
            zone = o.str("tz")?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: DEFAULT_ZONE,
            scheduledArrival = o.str("scheduledArrival")?.let(::time),
            arrival = o.str("arrival")?.let(::time),
            scheduledDeparture = o.str("scheduledDeparture")?.let(::time),
            departure = o.str("departure")?.let(::time),
            scheduledTrack = o.str("scheduledTrack"),
            track = o.str("track"),
            description = o.str("description"),
            cancelled = o.optBoolean("cancelled"),
            boardingNotAllowed = o.str("pickupType") == "NOT_ALLOWED",
            alightingNotAllowed = o.str("dropoffType") == "NOT_ALLOWED",
            // PROPAGATED (fortgeschrieben) ist oft nur eine 0, auch bei Ausfällen → nicht „live“
            realtime = reasons.any { it == "OBSERVED" || it == "PREDICTED" },
            alerts = parseAlerts(o.optJSONArray("alerts"))
        )
    }

    private fun parseStep(o: JSONObject): WalkStep {
        val p = o.optJSONObject("polyline")
        return WalkStep(
            direction = o.optString("relativeDirection", "CONTINUE"),
            streetName = o.optString("streetName"),
            distanceM = o.optDouble("distance", 0.0),
            fromLevel = if (o.has("fromLevel")) o.optDouble("fromLevel") else null,
            toLevel = if (o.has("toLevel")) o.optDouble("toLevel") else null,
            geometry = p?.let { decodePolyline(it.optString("points"), it.optInt("precision", 6)) } ?: emptyList()
        )
    }

    private fun parseAlerts(a: JSONArray?): List<TransitAlert> = a.objects().map {
        TransitAlert(
            header = it.optString("headerText"),
            description = it.optString("descriptionText"),
            effect = it.str("effect"),
            severity = it.str("severityLevel"),
            url = it.str("url")
        )
    }

    /** RFC-3339-Zeitstempel („2026-01-15T08:57:00Z“, auch mit Offset) → Instant. */
    fun time(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    /**
     * Google-Polyline mit wählbarer Präzision (EncodedPolyline.precision: 6 ab /v2, 7 bei /v1).
     * Kaputte Eingaben enden still beim letzten vollständigen Punkt.
     */
    fun decodePolyline(encoded: String, precision: Int): List<LatLng> {
        val factor = Math.pow(10.0, precision.toDouble())
        val out = ArrayList<LatLng>()
        var i = 0
        var lat = 0L
        var lng = 0L
        fun next(): Long? {
            var result = 0L
            var shift = 0
            while (i < encoded.length) {
                val b = encoded[i++].code - 63
                result = result or ((b and 0x1f).toLong() shl shift)
                shift += 5
                if (b < 0x20) return if ((result and 1L) != 0L) (result shr 1).inv() else result shr 1
            }
            return null
        }
        while (i < encoded.length) {
            lat += next() ?: break
            lng += next() ?: break
            out.add(LatLng(lat / factor, lng / factor))
        }
        return out
    }

    /** „Musterplatz U S“ → „Musterplatz“, „Nordheim U via Lindenhof U“ → „Nordheim via Lindenhof“. */
    fun cleanHeadsign(h: String): String =
        h.replace(Regex("(\\s+[US])+(?=$|\\s+via\\s|\\s+-\\s)"), "").trim()

    private fun color(hex: String?): String? =
        hex?.trim()?.removePrefix("#")?.takeIf { it.matches(Regex("[0-9a-fA-F]{6}")) }?.let { "#${it.uppercase()}" }

    private fun JSONObject.str(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}
