package de.dalang.nav.transit

import androidx.compose.runtime.Immutable
import de.dalang.nav.navigation.LatLng
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * ÖPNV-Modelle (aus der MOTIS-API von Transitous, siehe [MotisParser]).
 * Zeiten sind [Instant] (UTC, wie von der API geliefert); Anzeige über [localTime] in der Zeitzone der Haltestelle.
 */

/** Verkehrsmittel, zusammengefasst aus MOTIS `Mode` (openapi.yaml, components/schemas/Mode). */
enum class TransitMode(val label: String) {
    WALK("Fußweg"),
    BUS("Bus"),
    TRAM("Tram"),
    SUBWAY("U-Bahn"),
    SUBURBAN("S-Bahn"),
    REGIONAL("Regionalzug"),
    LONG_DISTANCE("Fernzug"),
    FERRY("Fähre"),
    OTHER("ÖPNV");

    val isTransit: Boolean get() = this != WALK

    /** Akkusativ-Artikel für „Umsteigen in die Tram 1“ / „in den Bus 2“. */
    val accusative: String get() = when (this) {
        BUS, REGIONAL, LONG_DISTANCE -> "den"
        else -> "die"
    }

    companion object {
        fun fromMotis(mode: String): TransitMode = when (mode) {
            "WALK" -> WALK
            "BUS", "COACH" -> BUS
            "TRAM" -> TRAM
            "SUBWAY" -> SUBWAY
            "SUBURBAN", "METRO" -> SUBURBAN  // METRO = alter Name von SUBURBAN (< v5)
            "REGIONAL_RAIL", "REGIONAL_FAST_RAIL", "RAIL" -> REGIONAL
            "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL" -> LONG_DISTANCE
            "FERRY" -> FERRY
            else -> OTHER
        }
    }
}

@Immutable
data class TransitAlert(
    val header: String,
    val description: String,
    /** MOTIS AlertEffect, z.B. NO_SERVICE, SIGNIFICANT_DELAYS, DETOUR, STOP_MOVED. */
    val effect: String?,
    /** MOTIS AlertSeverityLevel: INFO, WARNING, SEVERE, UNKNOWN_SEVERITY. */
    val severity: String?,
    val url: String?
)

/** Halt bzw. Start/Ziel (MOTIS `Place`). Ist-Zeiten = Soll-Zeiten, wenn keine Echtzeit vorliegt. */
@Immutable
data class TransitStop(
    val name: String,
    val position: LatLng,
    val stopId: String? = null,
    val parentId: String? = null,
    /** false = Start-/Zielkoordinate (vertexType NORMAL), true = Haltestelle. */
    val isStop: Boolean = true,
    val zone: ZoneId = DEFAULT_ZONE,
    val scheduledArrival: Instant? = null,
    val arrival: Instant? = null,
    val scheduledDeparture: Instant? = null,
    val departure: Instant? = null,
    val scheduledTrack: String? = null,
    val track: String? = null,
    /** z.B. „Steig 51+52“, „Gleis 12-13“ (GTFS stop_desc). */
    val description: String? = null,
    val cancelled: Boolean = false,
    /** Ein-/Ausstieg laut Echtzeit/Fahrplan nicht möglich (pickupType/dropoffType NOT_ALLOWED). */
    val boardingNotAllowed: Boolean = false,
    val alightingNotAllowed: Boolean = false,
    /**
     * Zeit ist echte Echtzeit (TimestampReason OBSERVED/PREDICTED). Leg.realTime ist schon bei PROPAGATED
     * true — das ist (geprüft 11/2026) oft nur eine fortgeschriebene 0, auch bei Ausfällen.
     */
    val realtime: Boolean = false,
    val alerts: List<TransitAlert> = emptyList()
) {
    /** Abfahrt, sonst Ankunft (Zwischenhalt ohne Abfahrt). */
    val time: Instant? get() = departure ?: arrival
    val departureDelaySec: Long? get() = delay(scheduledDeparture, departure)
    val arrivalDelaySec: Long? get() = delay(scheduledArrival, arrival)

    private fun delay(s: Instant?, r: Instant?) = if (s != null && r != null) r.epochSecond - s.epochSecond else null
}

/** Linie eines Verkehrsmittels-Abschnitts. */
@Immutable
data class TransitLine(
    /** Anzeigename: „S9“, „U9“, „7“, „ICE 100“ (MOTIS displayName). */
    val name: String,
    val shortName: String?,
    /** Richtung (Fahrtziel am Fahrzeug), bereinigt um „U“/„S“-Anhängsel. */
    val headsign: String?,
    /** „#RRGGBB“ oder null. */
    val color: String?,
    val textColor: String?,
    val agency: String?
)

/** Fußweg-Anweisung (MOTIS `StepInstruction`). */
@Immutable
data class WalkStep(
    /** MOTIS Direction: DEPART, LEFT, SLIGHTLY_RIGHT, CONTINUE, STAIRS, ELEVATOR, … */
    val direction: String,
    val streetName: String,
    val distanceM: Double,
    val fromLevel: Double?,
    val toLevel: Double?,
    val geometry: List<LatLng>
)

/** Abschnitt einer Verbindung: Fußweg oder Fahrt mit einem Verkehrsmittel. */
@Immutable
data class TransitLeg(
    val mode: TransitMode,
    val from: TransitStop,
    val to: TransitStop,
    val startTime: Instant,
    val endTime: Instant,
    val scheduledStartTime: Instant,
    val scheduledEndTime: Instant,
    val durationSec: Long,
    /** MOTIS Leg.realTime (auch PROPAGATED); fürs „live“-Kennzeichen [isLive] nehmen. */
    val realtime: Boolean = false,
    val cancelled: Boolean = false,
    /** false = Zusatzfahrt (MOTIS `scheduled`). */
    val scheduled: Boolean = true,
    val line: TransitLine? = null,
    val tripId: String? = null,
    val intermediateStops: List<TransitStop> = emptyList(),
    val geometry: List<LatLng> = emptyList(),
    /** Nur Fußwege: Länge laut API. */
    val distanceM: Double? = null,
    val walkSteps: List<WalkStep> = emptyList(),
    val alerts: List<TransitAlert> = emptyList(),
    val interlineWithPreviousLeg: Boolean = false
) {
    val isTransit: Boolean get() = mode.isTransit
    /** Abfahrt oder Ankunft aus echter Echtzeit (nicht nur fortgeschrieben). */
    val isLive: Boolean get() = from.realtime || to.realtime
    val departureDelaySec: Long get() = startTime.epochSecond - scheduledStartTime.epochSecond
    val arrivalDelaySec: Long get() = endTime.epochSecond - scheduledEndTime.epochSecond

    /** Fahrt fällt aus oder Ein-/Ausstieg entfällt. */
    val isCancelled: Boolean get() = cancelled || from.cancelled || to.cancelled ||
        (isTransit && (from.boardingNotAllowed || to.alightingNotAllowed))

    /** Linie fürs Display: „S9“, „U9“, „Bus 7“, „Tram 1“, „ICE 100“. */
    val lineLabel: String get() {
        val n = line?.name ?: return mode.label
        return if ((mode == TransitMode.BUS || mode == TransitMode.TRAM) && n.firstOrNull()?.isDigit() == true) "${mode.label} $n" else n
    }

    val departurePlatform: String? get() = platformOf(from.track, mode)
    val scheduledDeparturePlatform: String? get() = platformOf(from.scheduledTrack, mode)
    val arrivalPlatform: String? get() = platformOf(to.track, mode)
    val scheduledArrivalPlatform: String? get() = platformOf(to.scheduledTrack, mode)
    val platformChanged: Boolean get() = changed(scheduledDeparturePlatform, departurePlatform)
    val arrivalPlatformChanged: Boolean get() = changed(scheduledArrivalPlatform, arrivalPlatform)

    private fun changed(s: String?, r: String?) = s != null && r != null && s != r

    /** Halte in Fahrtreihenfolge inkl. Ein- und Ausstieg. */
    val allStops: List<TransitStop> get() = listOf(from) + intermediateStops + to
}

/** Verbindung (MOTIS `Itinerary`). */
@Immutable
data class TransitItinerary(
    /** Opaque ID für `refresh-itinerary` (experimentell laut Spezifikation). */
    val id: String?,
    val startTime: Instant,
    val endTime: Instant,
    val durationSec: Long,
    val transfers: Int,
    val legs: List<TransitLeg>
) {
    val transitLegs: List<TransitLeg> get() = legs.filter { it.isTransit }
    val firstTransitLeg: TransitLeg? get() = legs.firstOrNull { it.isTransit }
    val hasRealtime: Boolean get() = legs.any { it.isTransit && it.isLive }
    val isCancelled: Boolean get() = legs.any { it.isCancelled }

    /** Gleiche Fahrten (Trip + Ein-/Ausstieg) — zum Wiedererkennen nach Live-Updates. */
    fun sameConnectionAs(other: TransitItinerary): Boolean {
        fun key(i: TransitItinerary) = i.transitLegs.map { Triple(it.tripId, it.from.name, it.to.name) }
        return key(this) == key(other)
    }
}

/** Abfahrtszeit-Vorgabe einer Suche. */
sealed class TransitTime {
    object Now : TransitTime()
    data class DepartAt(val time: Instant) : TransitTime()
    data class ArriveBy(val time: Instant) : TransitTime()
}

/** Suchanfrage; bleibt fürs Blättern (früher/später) unverändert (Spezifikation `pageCursor`). */
data class TransitQuery(val from: LatLng, val to: LatLng, val time: TransitTime = TransitTime.Now)

data class TransitPlan(
    val query: TransitQuery,
    val itineraries: List<TransitItinerary>,
    val previousPageCursor: String?,
    val nextPageCursor: String?
)

val DEFAULT_ZONE: ZoneId = ZoneId.of("Europe/Berlin")
private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm")

/** „9:57“ in der Zeitzone [zone] (Sommerzeit über java.time). */
fun Instant.localTime(zone: ZoneId = DEFAULT_ZONE): String = HH_MM.format(atZone(zone))

/**
 * Gleis/Steig, wie es Fahrgäste am Bahnsteig sehen — oder null.
 * Grund: In den DELFI-Daten (Deutschland) ist `track` bei S-/U-Bahn, Tram und Bus meist eine interne
 * Steig-Nummer (zweistellig, mit description „Steig n+m“), nur manche Halte
 * liefern „Gl2“. Fern-/Regionalzüge haben echte Gleise (auch bei Gleiswechsel).
 * ponytail: Heuristik aus den Daten eines Verbunds; in anderen Verbünden ggf. pro Feed nachschärfen.
 */
fun platformOf(track: String?, mode: TransitMode): String? {
    val t = track?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    Regex("^(?:Gleis|Gl\\.?)\\s*(\\S.*)$", RegexOption.IGNORE_CASE).find(t)?.let { return it.groupValues[1] }
    return t.takeIf { mode == TransitMode.REGIONAL || mode == TransitMode.LONG_DISTANCE }
}
