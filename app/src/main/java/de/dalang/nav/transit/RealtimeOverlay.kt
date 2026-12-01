package de.dalang.nav.transit

import de.dalang.nav.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.time.Instant
import kotlin.math.abs

/** Abfahrt laut Echtzeit-Anbieter, anbieterneutral. */
data class LiveDeparture(
    /** Linie, wie der Anbieter sie nennt („U9“, „RE 5“); verglichen wird ohne Leerzeichen/Großschreibung. */
    val line: String,
    val destination: String,
    /** Transitous-stopId des Steigs, wenn der Anbieter ihn kennt — trennt die beiden Richtungen einer Linie. */
    val stopPointId: String?,
    val planned: Instant,
    /** Prognose des Anbieters; null = er hat für diese Fahrt keine Echtzeit. */
    val expected: Instant?,
    val cancelled: Boolean,
    /** Gleis, wie es am Bahnsteig steht. */
    val platform: String?,
    /** Hinweise zu genau dieser Fahrt („Fährt nur bis Musterplatz“). */
    val notes: List<String> = emptyList(),
    /** Weitere Schreibweisen der Linie beim Anbieter (DB: Linie, Fahrtbezeichnung, Gattung + Nummer). */
    val aliases: List<String> = emptyList(),
    /** Gleis laut Fahrplan, wenn der Anbieter es getrennt nennt (macht einen Gleiswechsel erkennbar). */
    val plannedPlatform: String? = null
)

/** Meldung des Anbieters zu Linien (Baustelle, Störung). */
data class LiveMessage(
    val title: String,
    val text: String,
    val lines: Set<String>,
    /** Betroffene Stationen im Schlüssel-Format des Anbieters ([RealtimeProvider.stationKey]); leer = ganze Linie. */
    val stationKeys: Set<String>,
    val validFrom: Instant?,
    val validTo: Instant?,
    /** Akute Störung (sonst geplante Änderung). */
    val incident: Boolean
)

/**
 * Echtzeit-Zusatzquelle eines Verkehrsverbunds bzw. der Bahn: liefert, was Transitous dort nicht hat (geprüft
 * 11/2026: Ausfälle, U-Bahn-/Tram-Echtzeit, Gleise, Meldungen). Welcher Anbieter für eine Fahrt zuständig ist, entscheidet
 * er selbst über Halt-ID und Verkehrsmittel ([stationKey]). Abgleich, Rangfolge, Cache und Ausfall-Schutz macht
 * [RealtimeOverlay].
 */
interface RealtimeProvider {
    /** Für den Quellenhinweis („Echtzeit: MVG“). */
    val name: String

    /** Eingeschaltet und einsatzbereit (Einstellungen; DB: Zugangsdaten eingetragen). Inaktive Anbieter werden nie gefragt. */
    val active: Boolean get() = true

    /** Hat der Anbieter einen eigenen Abruf für Meldungen ([messages])? */
    val hasMessageFeed: Boolean get() = false

    /** Schlüssel der Station dieses Halts beim Anbieter; null = für Halt oder Verkehrsmittel [mode] nicht zuständig. */
    fun stationKey(stop: TransitStop, mode: TransitMode): String?

    /**
     * Abfahrten an der Station ab [now] + [offsetMin] für die Verkehrsmittel [modes], mindestens
     * [RealtimeOverlay.BUCKET_MIN] + 5 min weit. Wirft bei Netz- oder Formatfehler.
     */
    suspend fun departures(stationKey: String, modes: Set<TransitMode>, now: Instant, offsetMin: Int): List<LiveDeparture>

    /** Aktuelle Meldungen im Gebiet des Anbieters (nur mit [hasMessageFeed]). Wirft bei Netz- oder Formatfehler. */
    suspend fun messages(): List<LiveMessage> = emptyList()
}

/**
 * Legt die Daten der [providers] über Transitous-Verbindungen: Ausfall, Verspätung, Gleis und Hinweise je Abschnitt,
 * abgeglichen per Station + Linie + Soll-Abfahrt.
 *
 * Rangfolge = Reihenfolge von [providers]: je Fahrt wird der erste zuständige Anbieter gefragt; der nächste nur, wenn
 * der davor scheitert oder die Fahrt nicht kennt. Eine Fahrt bekommt ihre Angaben also immer aus genau einer Quelle —
 * gemischt wird nie.
 *
 * Sparsam (die MVG-Schnittstelle ist nur für „gemäßigte Nutzung“ geduldet): gefragt wird nur für die übergebenen
 * Verbindungen — eine Anfrage je Einstiegs-Station und [BUCKET_MIN]-Zeitfenster, Antworten [DEPARTURES_TTL_S] im Cache,
 * höchstens [MAX_REQUESTS] je Aufruf, Meldungen [MESSAGES_TTL_S]. Von selbst (Timer) fragt die Klasse nie.
 *
 * Robust: scheitert ein Anbieter (Netz, geändertes Format), bleiben die Verbindungen unverändert; nach
 * [MAX_FAILURES] Fehlern in Folge pausiert er [PAUSE_S].
 */
class RealtimeOverlay(
    private val providers: List<RealtimeProvider>,
    /** Zeitlimit je Anfrage an einen Anbieter; Überschreitung zählt als Fehler (Pause, nächster Anbieter). */
    private val requestTimeoutMs: Long = RealtimeOverlay.REQUEST_TIMEOUT_MS,
    private val enabled: () -> Boolean = { true }
) {

    companion object {
        /** Knapp unter dem Minutentakt der Live-Auffrischung: die bekommt frische Daten, Blättern/Auswählen den Cache. */
        const val DEPARTURES_TTL_S = 50L
        /** Meldungen (alle Linien des Anbieters, bei der MVG ~260 kB) ändern sich selten; Störungen an der Fahrt selbst kommen mit den Abfahrten. */
        const val MESSAGES_TTL_S = 30 * 60L
        /** Nur Abfahrten in diesem Fenster um jetzt: davor ist sie vorbei, weiter voraus gibt es keine Prognosen. */
        const val LOOKBACK_S = 10 * 60L
        const val LOOKAHEAD_S = 60 * 60L
        /**
         * Zeitfenster je Anfrage. ponytail: eine Antwort ([MvgRealtimeProvider.LIMIT] Abfahrten) muss Fenster + 5 min
         * abdecken — reicht bis ~190 Abfahrten/h der gefragten Verkehrsmittel; an noch dichteren Knoten bleiben die
         * hinteren Abschnitte ohne Overlay. Dann Fenster verkleinern.
         */
        const val BUCKET_MIN = 20
        const val MAX_REQUESTS = 8
        const val REQUEST_TIMEOUT_MS = 3_000L
        /** Gleichzeitige Anfragen je Anbieter (Fair Use: die MVG-Schnittstelle ist nur geduldet). */
        const val PARALLEL_PER_PROVIDER = 3
        const val MATCH_TOLERANCE_S = 60L
        const val MAX_FAILURES = 3
        const val PAUSE_S = 10 * 60L
        const val MAX_MESSAGES_PER_LEG = 3

        internal fun normLine(s: String) = s.filterNot { it.isWhitespace() }.uppercase()
        private fun normName(s: String?) = s.orEmpty().lowercase().filter { it.isLetterOrDigit() }

        /** Ortsnamen-Wörter eines Fahrtziels ohne Allerweltswörter (die teilen sich auch Gegenrichtungen). */
        private val COMMON_WORDS = setOf("platz", "straße", "strasse", "str", "weg", "allee", "ring", "bay", "obb", "via", "station")
        private val ABBREVIATIONS = mapOf("hbf" to "hauptbahnhof", "bf" to "bahnhof", "bhf" to "bahnhof")
        private fun words(s: String?) = s.orEmpty().lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .map { ABBREVIATIONS[it] ?: it }.filter { it.length >= 3 && it !in COMMON_WORDS }.toSet()

        /**
         * Gleiche Richtung laut Fahrtziel: normalisiert ineinander enthalten, oder die Ortswörter der kürzeren Seite stehen
         * alle in der anderen („Flughafen Beispielstadt“ ⊂ „Beispielstadt Flughafen Terminal“, „Hauptbahnhof“ ⊂ „Beispielstadt Hbf“). Wörter
         * aus dem Namen des Einstiegs (Stadtname) zählen nicht, Allerweltswörter („Platz“, „Straße“) nie.
         */
        internal fun sameDestination(headsign: String?, destination: String, boarding: String): Boolean {
            val a = normName(headsign)
            val b = normName(destination)
            if (a.isEmpty() || b.isEmpty()) return false
            if (a in b || b in a) return true
            val city = words(boarding)
            fun sig(x: Set<String>) = (x - city).ifEmpty { x }
            val wa = sig(words(headsign))
            val wb = sig(words(destination))
            if (wa.isEmpty() || wb.isEmpty()) return false
            val (short, long) = if (wa.size <= wb.size) wa to wb else wb to wa
            return long.containsAll(short)
        }

        /**
         * Die Abfahrt zu [leg]: gleiche Linie, Soll-Abfahrt ± [MATCH_TOLERANCE_S], und keine Gegenrichtung — auch wenn es
         * nur einen Kandidaten gibt (fehlt unsere Fahrt beim Anbieter, wäre sonst die ausgefallene Gegenrichtung „unsere“):
         * - Fahrtziel auf beiden Seiten bekannt und keines enthält das andere ⇒ verwerfen;
         * - Steig auf beiden Seiten bekannt und verschieden (weder gleich noch Station ⊃ Steig) ⇒ verwerfen, außer das
         *   Fahrtziel bestätigt die Fahrt (Steig-Codes von DELFI und Anbieter sind nicht überall gleich geschnitten).
         * Bei mehreren Kandidaten entscheidet dann der gleiche Steig, das Ziel, die genaue Zeit. Bleibt es mehrdeutig und die
         * Kandidaten widersprechen sich, lieber nichts (kein falscher Ausfall).
         */
        internal fun match(leg: TransitLeg, departures: List<LiveDeparture>): LiveDeparture? {
            val line = leg.line ?: return null
            val names = setOfNotNull(normLine(line.name), line.shortName?.let(::normLine))
            val headsign = normName(line.headsign)
            fun destKnown(d: LiveDeparture) = headsign.isNotEmpty() && normName(d.destination).isNotEmpty()
            fun destMatches(d: LiveDeparture) = destKnown(d) && sameDestination(line.headsign, d.destination, leg.from.name)
            fun incompatible(a: String, b: String) = a != b && !a.startsWith("$b:") && !b.startsWith("$a:")
            fun stopConflict(d: LiveDeparture): Boolean {
                val a = d.stopPointId ?: return false
                val b = leg.from.stopId ?: return false
                return incompatible(a, b)
            }
            fun sameLine(d: LiveDeparture) = normLine(d.line) in names || d.aliases.any { normLine(it) in names }
            // Ring-/Schleifenlinie: dasselbe Ziel an verschiedenen Steigen (beide Richtungen) bzw. Ziel = Einstieg —
            // dann sagt das Ziel nichts über die Richtung, nur der gleiche Steig zählt
            fun ring(d: LiveDeparture) = normName(d.destination) == normName(leg.from.name) || departures.any { o ->
                o !== d && sameLine(o) && normName(o.destination) == normName(d.destination) &&
                    o.stopPointId != null && d.stopPointId != null && incompatible(o.stopPointId, d.stopPointId)
            }
            var c = departures.filter { d ->
                sameLine(d) && abs(d.planned.epochSecond - leg.scheduledStartTime.epochSecond) <= MATCH_TOLERANCE_S &&
                    !(destKnown(d) && !destMatches(d)) && !(stopConflict(d) && !destMatches(d)) &&
                    !(ring(d) && (d.stopPointId == null || d.stopPointId != leg.from.stopId))
            }
            fun narrow(keep: (LiveDeparture) -> Boolean) { if (c.size > 1) c.filter(keep).takeIf { it.isNotEmpty() }?.let { c = it } }
            narrow { it.stopPointId != null && it.stopPointId == leg.from.stopId }
            if (headsign.isNotEmpty()) narrow(::destMatches)
            narrow { it.planned == leg.scheduledStartTime }
            val first = c.firstOrNull() ?: return null
            return first.takeIf { c.all { it.cancelled == first.cancelled && it.expected == first.expected && it.platform == first.platform } }
        }

        /** Gleisname ohne vorangestelltes „Gleis“/„Gl.“ („Gleis 12 A-C“ → „12 A-C“). */
        private fun cleanPlatform(p: String) = p.trim().replace(Regex("^(?:Gleis|Gl\\.?)\\s*",RegexOption.IGNORE_CASE), "").takeIf { it.isNotEmpty() }

        /**
         * [leg] mit den Angaben des Anbieters. Er kennt nur die Abfahrt am Einstieg; deren Verspätung verschiebt auch
         * Zwischenhalte und Ausstieg (die Zeitschätzung ohne GPS zählt danach die Halte), außer Transitous hat dort eine
         * echte, größere Prognose.
         */
        internal fun merge(leg: TransitLeg, d: LiveDeparture): TransitLeg {
            var from = leg.from
            var to = leg.to
            var stops = leg.intermediateStops
            var start = leg.startTime
            var end = leg.endTime
            // Anbieter ohne Echtzeit für genau diese Abfahrt (MVG realtime=false, VAG ohne Prognose, DB nur Plan):
            // nicht „live“ — sonst stünde bei der fortgeschriebenen 0 von Transitous „pünktlich“
            if (d.expected == null) {
                from = from.copy(realtime = false)
                to = to.copy(realtime = false)
                stops = stops.map { it.copy(realtime = false) }
            }
            d.expected?.let { exp ->
                // Verspätung gegen die Soll-Zeit des Anbieters (VAG rechnet auf Sekunden, der Fahrplan auf Minuten)
                val delay = (exp.epochSecond - d.planned.epochSecond).coerceAtLeast(0)
                start = leg.scheduledStartTime.plusSeconds(delay)
                from = from.copy(departure = start, realtime = true)
                fun shift(planned: Instant?, current: Instant?, ownRt: Boolean): Instant? {
                    val t = planned?.plusSeconds(delay) ?: return current
                    return if (ownRt && current != null && current.isAfter(t)) current else t
                }
                stops = stops.map { s -> s.copy(arrival = shift(s.scheduledArrival, s.arrival, s.realtime), departure = shift(s.scheduledDeparture, s.departure, s.realtime)) }
                end = shift(leg.scheduledEndTime, leg.endTime, leg.to.realtime)!!
                to = to.copy(arrival = end)
            }
            d.platform?.let(::cleanPlatform)?.let { p ->
                // Soll-Gleis: vom Anbieter, sonst das bisherige, wenn es ein echtes ist (S-/U-Bahn: DELFI-Steigcode, siehe platformOf)
                val planned = d.plannedPlatform?.let(::cleanPlatform)?.let { "Gleis $it" }
                    ?: from.scheduledTrack?.takeIf { platformOf(it, leg.mode) != null } ?: "Gleis $p"
                from = from.copy(track = "Gleis $p", scheduledTrack = planned)
            }
            val notes = d.notes.filter { n -> leg.alerts.none { it.header == n } }.map { TransitAlert(it, "", null, null, null) }
            return leg.copy(from = from, to = to, intermediateStops = stops, startTime = start, endTime = end,
                cancelled = leg.cancelled || d.cancelled, alerts = leg.alerts + notes)
        }

        /** Meldungen zur Linie von [leg], die zeitlich und (wenn angegeben) örtlich passen; Störungen zuerst. */
        internal fun messagesFor(leg: TransitLeg, messages: List<LiveMessage>, stationKey: (TransitStop) -> String?): List<TransitAlert> {
            val line = normLine(leg.line?.name ?: return emptyList())
            val stations by lazy { leg.allStops.mapNotNull(stationKey).toSet() }
            return messages.filter { m ->
                m.lines.any { normLine(it) == line } &&
                    (m.validFrom == null || !m.validFrom.isAfter(leg.endTime)) && (m.validTo == null || !m.validTo.isBefore(leg.scheduledStartTime)) &&
                    (m.stationKeys.isEmpty() || m.stationKeys.any { it in stations })
            }.sortedByDescending { it.incident }.take(MAX_MESSAGES_PER_LEG)
                .map { TransitAlert(it.title, it.text, if (it.incident) "INCIDENT" else "SCHEDULE_CHANGE", if (it.incident) "WARNING" else "INFO", null) }
        }

        /**
         * Verbindung [it] mit den zusammengeführten Abschnitten [legs]: ein Fußweg nach einer verspäteten Fahrt beginnt
         * erst mit deren Ankunft, das Ende der Verbindung wandert mit. Gerechnet wird von den Soll-Zeiten aus —
         * erneutes Anwenden ändert nichts, eine kleiner gewordene Verspätung zieht die Zeiten wieder vor.
         */
        internal fun carryDelay(it: TransitItinerary, legs: List<TransitLeg>): TransitItinerary {
            val out = legs.toMutableList()
            for (i in 1..out.lastIndex) {
                val leg = out[i]
                if (leg.isTransit) continue
                val start = maxOf(out[i - 1].endTime, minOf(leg.startTime, leg.scheduledStartTime))
                val end = start.plusSeconds(leg.scheduledEndTime.epochSecond - leg.scheduledStartTime.epochSecond)
                if (start != leg.startTime || end != leg.endTime) out[i] = leg.copy(startTime = start, endTime = end)
            }
            val end = out.last().endTime
            return it.copy(legs = out, endTime = end, durationSec = end.epochSecond - it.startTime.epochSecond)
        }
    }

    /** [sources]: Anbieter, deren Daten in [itineraries] eingeflossen sind (Quellenhinweis). */
    /**
     * [sources]: Anbieter, deren Daten wirklich in die Anzeige einfließen (Prognose, Ausfall, Gleis, Hinweis/Meldung) —
     * für den Quellenhinweis. Nur erkannt ohne solche Daten („laut Fahrplan“) zählt nicht. [stats]: je Anbieter fürs Protokoll.
     */
    data class Result(val itineraries: List<TransitItinerary>, val sources: List<String>, val stats: Map<String, ProviderStats> = emptyMap()) {
        /** „MVG: 3 Anfragen, 2 Fahrten erkannt (Prognose 1, Ausfall 0, Gleis 1, Hinweis/Meldung 0)“; leer = nichts gefragt/erkannt. */
        fun summary(): String = stats.entries.joinToString("; ") { (n, s) ->
            "$n: ${s.requests} Anfragen, ${s.matched} Fahrten erkannt (Prognose ${s.forecast}, Ausfall ${s.cancelled}, Gleis ${s.platform}, Hinweis/Meldung ${s.notes})"
        }
    }

    /** Je Anbieter und Aufruf: Anfragen (ohne Cache-Treffer), erkannte Fahrten und was davon übernommen wurde. */
    data class ProviderStats(val requests: Int = 0, val matched: Int = 0, val forecast: Int = 0, val cancelled: Int = 0, val platform: Int = 0, val notes: Int = 0)

    private class Cached<T>(val at: Instant, val value: T)

    private val mutex = Mutex()  // gleichzeitige Aufrufe (Liste + Detail) fragen dieselbe Station nicht doppelt
    private val departures = HashMap<String, Cached<List<LiveDeparture>>>()
    private val messages = HashMap<String, Cached<List<LiveMessage>>>()
    private val failures = HashMap<String, Int>()
    private val pausedUntil = HashMap<String, Instant>()
    private val lastOk = HashMap<String, Instant>()
    private val lastError = HashMap<String, String>()
    /** Zahl der Anfragen an die Anbieter seit App-Start (Debug-Report, Tests). */
    var requestCount = 0
        private set

    /**
     * Echtzeit-Daten über [itineraries] legen. Verbindungen ohne zuständigen Anbieter und bei Fehlern unverändert.
     * @param firstLeg Abschnitte davor nicht abfragen (Begleitung: schon gefahren)
     * @param withMessages auch Meldungen zur Linie holen (nur für die gewählte Verbindung)
     */
    suspend fun apply(itineraries: List<TransitItinerary>, now: Instant, firstLeg: Int = 0, withMessages: Boolean = false): Result {
        if (!enabled() || itineraries.isEmpty()) return Result(itineraries, emptyList())
        return mutex.withLock { applyLocked(itineraries, now, firstLeg, withMessages) }
    }

    private suspend fun applyLocked(itineraries: List<TransitItinerary>, now: Instant, firstLeg: Int, withMessages: Boolean): Result {
        /** Fahrt [leg] der Verbindung [itin] mit ihren zuständigen Anbietern in Rangfolge (Anbieter, Stations-Schlüssel). */
        class Want(val itin: Int, val leg: Int, val candidates: List<Pair<RealtimeProvider, String>>)

        val usable = providers.filter { it.active && pausedUntil[it.name]?.isAfter(now) != true }
        val wants = ArrayList<Want>()
        itineraries.forEachIndexed { i, it ->
            it.legs.forEachIndexed { l, leg ->
                if (l < firstLeg || !leg.isTransit) return@forEachIndexed
                val candidates = usable.mapNotNull { p -> p.stationKey(leg.from, leg.mode)?.let { p to it } }
                if (candidates.isNotEmpty()) wants += Want(i, l, candidates)
            }
        }
        if (wants.isEmpty()) return Result(itineraries, emptyList())
        departures.values.removeAll { now.epochSecond - it.at.epochSecond > DEPARTURES_TTL_S }

        val legs = itineraries.map { it.legs.toMutableList() }
        fun leg(w: Want) = itineraries[w.itin].legs[w.leg]
        fun inSec(w: Want) = leg(w).scheduledStartTime.epochSecond - now.epochSecond
        val sources = LinkedHashSet<String>()
        val stats = LinkedHashMap<String, ProviderStats>()
        fun stat(p: RealtimeProvider, f: (ProviderStats) -> ProviderStats) { stats[p.name] = f(stats[p.name] ?: ProviderStats()) }
        val failed = HashSet<String>()
        var fetched = 0

        // Abfahrten: je Station und Zeitfenster eine Anfrage, früheste zuerst. Runde n fragt für die noch offenen Fahrten
        // deren n-ten Anbieter — der nächste kommt nur dran, wenn der davor scheitert oder die Fahrt nicht kennt.
        // Die Anfragen einer Runde laufen parallel (je Anbieter höchstens PARALLEL_PER_PROVIDER), ausgewertet wird in
        // fester Reihenfolge: das Ergebnis hängt nicht davon ab, welche Antwort zuerst kommt.
        var open = wants.filter { inSec(it) in -LOOKBACK_S..LOOKAHEAD_S }
        var rank = 0
        while (open.isNotEmpty()) {
            val matched = HashSet<Want>()
            val groups = open.groupBy { w -> w.candidates[rank].let { (p, station) -> Triple(p, station, (inSec(w) / 60 - 5).coerceAtLeast(0) / BUCKET_MIN * BUCKET_MIN) } }
                .entries.sortedBy { e -> e.value.minOf(::inSec) }
            fun key(g: Map.Entry<Triple<RealtimeProvider, String, Long>, List<Want>>) =
                "${g.key.first.name}|${g.key.second}|${g.key.third}|${g.value.map { leg(it).mode }.toSortedSet()}"
            // fehlende Antworten holen (Obergrenze MAX_REQUESTS je Aufruf, in Reihenfolge vergeben)
            val toFetch = LinkedHashMap<String, Map.Entry<Triple<RealtimeProvider, String, Long>, List<Want>>>()
            for (g in groups) {
                val k = key(g)
                if (g.key.first.name in failed || departures.containsKey(k) || k in toFetch) continue
                if (fetched >= MAX_REQUESTS) break
                fetched++
                toFetch[k] = g
            }
            suspend fun fetch(k: String): kotlin.Result<List<LiveDeparture>> {
                val g = toFetch.getValue(k)
                val (p, station, offsetMin) = g.key
                return timed { p.departures(station, g.value.map { leg(it).mode }.toSortedSet(), now, offsetMin.toInt()) }
            }
            val results = coroutineScope {
                toFetch.keys.groupBy { toFetch.getValue(it).key.first }.map { (p, keys) ->
                    async {
                        val out = ArrayList<Pair<String, kotlin.Result<List<LiveDeparture>>>>()
                        var rest = keys
                        // nicht sicher gesund (Start, Fehler zuletzt): erst eine Anfrage — scheitert sie, keine weiteren
                        if ((failures[p.name] ?: 0) > 0 || lastOk[p.name] == null) {
                            val r = fetch(keys.first())
                            out += keys.first() to r
                            rest = if (r.isFailure) emptyList() else keys.drop(1)
                        }
                        val gate = Semaphore(PARALLEL_PER_PROVIDER)
                        val stop = AtomicBoolean(false)  // nach einem Fehler keine weiteren Anfragen an diesen Anbieter starten
                        out += rest.map { k ->
                            async { gate.withPermit { if (stop.get()) null else k to fetch(k).also { if (it.isFailure) stop.set(true) } } }
                        }.awaitAll().filterNotNull()
                        out
                    }
                }.awaitAll().flatten()
            }
            // Buchführung je Anbieter: ein Fehler in diesem Aufruf zählt einmal (wie bisher nacheinander)
            for ((k, r) in results) {
                requestCount++
                stat(toFetch.getValue(k).key.first) { it.copy(requests = it.requests + 1) }
                r.onSuccess { departures[k] = Cached(now, it) }
            }
            for ((p, rs) in results.groupBy { toFetch.getValue(it.first).key.first }) {
                val error = rs.firstNotNullOfOrNull { it.second.exceptionOrNull() }
                if (error != null) recordFailure(p, now, failed, error) else recordOk(p, now)
            }
            for (g in groups) {
                val p = g.key.first
                val deps = departures[key(g)]?.value ?: continue
                for (w in g.value) match(leg(w), deps)?.let { d ->
                    legs[w.itin][w.leg] = merge(legs[w.itin][w.leg], d)
                    matched += w
                    val forecast = d.expected != null
                    val platform = d.platform != null  // Anbieter liefern Gleise nur bei Schiene/U-Bahn
                    val notes = d.notes.isNotEmpty()
                    stat(p) { it.copy(matched = it.matched + 1, forecast = it.forecast + if (forecast) 1 else 0,
                        cancelled = it.cancelled + if (d.cancelled) 1 else 0, platform = it.platform + if (platform) 1 else 0,
                        notes = it.notes + if (notes) 1 else 0) }
                    if (forecast || d.cancelled || platform || notes) sources += p.name
                }
            }
            rank++
            open = open.filter { it !in matched && it.candidates.size > rank }
        }

        // Meldungen zur Linie: vom ersten zuständigen Anbieter, der welche führt
        if (withMessages) for (p in usable.filter { it.hasMessageFeed && it.name !in failed }) {
            val mine = wants.filter { w -> w.candidates.firstOrNull { it.first.hasMessageFeed }?.first === p }
            if (mine.isEmpty()) continue
            val msgs = messages[p.name]?.takeIf { now.epochSecond - it.at.epochSecond <= MESSAGES_TTL_S }?.value
                ?: run {
                    requestCount++
                    stat(p) { it.copy(requests = it.requests + 1) }
                    timed { p.messages() }.fold(
                        { recordOk(p, now); messages[p.name] = Cached(now, it); it },
                        { recordFailure(p, now, failed, it); null })
                } ?: continue
            for (w in mine) {
                val cur = legs[w.itin][w.leg]
                val add = messagesFor(cur, msgs) { p.stationKey(it, cur.mode) }.filter { a -> cur.alerts.none { it.header == a.header } }
                if (add.isNotEmpty()) {
                    legs[w.itin][w.leg] = cur.copy(alerts = cur.alerts + add)
                    sources += p.name
                    stat(p) { it.copy(notes = it.notes + 1) }
                }
            }
        }
        return Result(itineraries.mapIndexed { i, it -> if (legs[i] == it.legs) it else carryDelay(it, legs[i]) }, sources.toList(), stats)
    }

    /**
     * Eine Anfrage mit eigenem Zeitlimit [requestTimeoutMs]: Überschreitung ist ein Fehler wie Netz/Format (Pause,
     * nächster Anbieter). Ein Abbruch von außen (Begleitung beendet, Zeitlimit des Aufrufers) wird durchgereicht.
     */
    private suspend fun <T> timed(block: suspend () -> T): kotlin.Result<T> = try {
        kotlin.Result.success(withTimeout(requestTimeoutMs) { block() })
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()  // nicht unser Zeitlimit, sondern ein Abbruch von außen
        kotlin.Result.failure(IOException("Zeitlimit $requestTimeoutMs ms"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        kotlin.Result.failure(e)
    }

    private fun recordOk(p: RealtimeProvider, now: Instant) {
        failures[p.name] = 0
        lastOk[p.name] = now
    }

    private fun recordFailure(p: RealtimeProvider, now: Instant, failed: MutableSet<String>, e: Throwable) {
        // Netz weg, Zugang abgelehnt, Zeitlimit oder Format geändert: ohne diesen Anbieter weiter; in diesem Aufruf nicht weiter fragen
        failed += p.name
        val n = (failures[p.name] ?: 0) + 1
        failures[p.name] = n
        val error = "${e.javaClass.simpleName} ${e.message.orEmpty()}".take(120)
        lastError[p.name] = error
        if (n >= MAX_FAILURES) pausedUntil[p.name] = now.plusSeconds(PAUSE_S)
        CrashLogger.log("RealtimeOverlay: ${p.name}: $error (Fehler $n in Folge${if (n >= MAX_FAILURES) ", Pause ${PAUSE_S / 60} min" else ""})")
    }

    /** Für den Debug-Report: Zustand je Anbieter. Enthält nie Zugangsdaten (Fehlertexte nennen nur Status und Pfad). */
    fun debugLine(): String = "Echtzeit-Overlay: ${if (enabled()) "an" else "aus"}, $requestCount Anfragen; " + providers.joinToString("; ") { p ->
        "${p.name} ${if (p.active) "aktiv" else "inaktiv"}, letzte Antwort ${lastOk[p.name]?.localTime() ?: "-"}, Fehler in Folge ${failures[p.name] ?: 0}" +
            (pausedUntil[p.name]?.let { ", Pause bis ${it.localTime()}" } ?: "") + (lastError[p.name]?.let { ", letzter Fehler: $it" } ?: "")
    }
}
