package de.dalang.nav.ui.transit

import de.dalang.nav.navigation.LatLng
import de.dalang.nav.transit.TransitGuidance
import de.dalang.nav.transit.TransitItinerary
import de.dalang.nav.transit.TransitLeg
import de.dalang.nav.transit.TransitLine
import de.dalang.nav.transit.TransitMode
import de.dalang.nav.transit.TransitProgress
import de.dalang.nav.transit.TransitStop
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Beispieldaten für Compose-Previews: eine frei erfundene Verbindung (Tram, Umstieg, Bus, Fußwege) auf einem künstlichen Raster. */
internal object TransitSamples {

    private val base: Instant get() = Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(300)

    /** Halt Nr. [i] auf dem Raster: je Schritt ein fester Versatz, [side] versetzt quer dazu (anderer Steig, Start, Ziel). */
    private fun stop(name: String, i: Int, t: Instant?, delayS: Long = 0, track: String? = null, side: Int = 0) =
        TransitStop(name, LatLng(50.000 + i * 0.004 + side * 0.0005, 8.000 + i * 0.006), stopId = name, scheduledArrival = t,
            arrival = t?.plusSeconds(delayS), scheduledDeparture = t, departure = t?.plusSeconds(delayS), track = track,
            scheduledTrack = track, realtime = delayS != 0L)

    private fun ride(mode: TransitMode, name: String, color: String, headsign: String, stops: List<TransitStop>): TransitLeg {
        val a = stops.first(); val b = stops.last()
        return TransitLeg(
            mode, a, b, a.departure!!, b.arrival!!, a.scheduledDeparture!!, b.scheduledArrival!!,
            durationSec = b.arrival.epochSecond - a.departure.epochSecond, realtime = a.realtime,
            line = TransitLine(name, name, headsign, color, "#FFFFFF", "Verkehrsbetriebe"), tripId = "$name-${a.name}",
            intermediateStops = stops.subList(1, stops.size - 1), geometry = stops.map { it.position }
        )
    }

    private fun walk(from: TransitStop, to: TransitStop, start: Instant, end: Instant, distance: Double) =
        TransitLeg(TransitMode.WALK, from, to, start, end, start, end, durationSec = end.epochSecond - start.epochSecond,
            realtime = false, line = null, tripId = null, intermediateStops = emptyList(),
            geometry = listOf(from.position, to.position), distanceM = distance)

    fun itinerary(offsetMin: Long = 0, delayS: Long = 0): TransitItinerary {
        val t = base.plusSeconds(offsetMin * 60)
        fun m(x: Long) = t.plusSeconds(x * 60)
        val start = stop("Start", 0, m(-3), side = 2).copy(isStop = false)
        val tram = listOf(stop("Musterplatz", 0, m(0), delayS, "Gl1"), stop("Beispielallee", 1, m(2), delayS),
            stop("Parkweg", 2, m(4), delayS), stop("Schulstraße", 3, m(7), delayS), stop("Marktplatz", 4, m(9), delayS))
        val bus = listOf(stop("Marktplatz", 4, m(13), side = 1), stop("Am Wäldchen", 6, m(16), side = 1), stop("Neustadt", 7, m(18), side = 1))
        val ziel = stop("Ziel", 7, m(22), side = 4).copy(isStop = false)
        val legs = listOf(
            walk(start, tram.first().copy(departure = null, scheduledDeparture = null, arrival = m(0), scheduledArrival = m(0)), m(-3), m(0), 110.0),
            ride(TransitMode.TRAM, "1", "#1565C0", "Hafen", tram),
            walk(tram.last(), bus.first(), m(9), m(11), 60.0),
            ride(TransitMode.BUS, "2", "#2E7D32", "Neustadt Nord", bus),
            walk(bus.last(), ziel, m(18), m(22), 170.0)
        )
        return TransitItinerary("sample-$offsetMin", m(-3), m(22), 25 * 60, 1, legs)
    }

    fun plan(): List<TransitItinerary> = listOf(itinerary(0), itinerary(10, delayS = 120), itinerary(20))

    fun guidanceWalking(): TransitGuidance = TransitProgress(itinerary()).update(base.minusSeconds(240), null)

    fun guidanceRiding(): TransitGuidance = TransitProgress(itinerary()).update(base.plusSeconds(250), null)
}
