package de.dalang.nav.transit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.CoroutineContext

/**
 * Echtzeit der Münchner Verkehrsgesellschaft über die Schnittstelle ihrer Web-Auskunft
 * (`https://www.mvg.de/api/bgw-pt/v3/`, ohne Schlüssel). Liefert für den MVV-Raum, was Transitous fehlt:
 * Ausfälle, U-Bahn-/Tram-/Bus-Echtzeit, Gleisnummern, Hinweise und Meldungen (geprüft 11/2026).
 *
 * Die Schnittstelle ist undokumentiert und laut mvg.de/impressum.html für private, nicht-kommerzielle, „gemäßigte
 * Nutzung“ nur geduldet (widerrufbar). Deshalb: abschaltbar (Einstellungen), nur für angezeigte Verbindungen, kurzer
 * Cache ([RealtimeOverlay]); ändert sich das Format, wirft der Parser und die App läuft ohne Overlay weiter.
 *
 * Halt-IDs: Transitous nutzt für Deutschland die DELFI-IDs mit Präfix [PREFIX]; ohne Präfix sind das die
 * `globalId`s der MVG (Station = erste drei Teile, `stopPointGlobalId` = ganzer Steig).
 */
class MvgRealtimeProvider internal constructor(
    private val baseUrl: String,
    /** Wie [TransitRepository]: Antworten nicht auf dem Main-Thread lesen (Meldungen ~260 kB). */
    private val parseOn: CoroutineContext = Dispatchers.Unconfined,
    private val enabled: () -> Boolean = { true },
    private val get: suspend (HttpUrl) -> Pair<Int, String>
) : RealtimeProvider {
    constructor(enabled: () -> Boolean) : this(BASE_URL, Dispatchers.Default, enabled, { url -> TransitRepository.httpGet(url) })

    override val name = "MVG"
    override val active get() = enabled()
    override val hasMessageFeed get() = true

    /** Alle Verkehrsmittel im MVV-Raum (S-Bahn und Regionalzüge kennt die MVG aus zweiter Hand — dort geht die DB vor). */
    override fun stationKey(stop: TransitStop, mode: TransitMode): String? = dhidStation(stop)?.takeIf { it.split(':')[1] in MVV_AGS }

    override suspend fun departures(stationKey: String, modes: Set<TransitMode>, now: Instant, offsetMin: Int): List<LiveDeparture> {
        val url = "$baseUrl/departures".toHttpUrl().newBuilder()
            .addQueryParameter("globalId", stationKey)
            .addQueryParameter("limit", LIMIT.toString())
            .addQueryParameter("offsetInMinutes", offsetMin.toString())
            .addQueryParameter("transportTypes", modes.flatMap(::transportTypes).distinct().joinToString(","))
            .build()
        val body = body(url)
        return withContext(parseOn) { parseDepartures(body) }
    }

    override suspend fun messages(): List<LiveMessage> {
        val body = body("$baseUrl/messages".toHttpUrl())
        return withContext(parseOn) { parseMessages(body) }
    }

    private suspend fun body(url: HttpUrl): String {
        val (code, body) = get(url)
        if (code !in 200..299) throw IOException("HTTP $code ${url.encodedPath}")
        return body
    }

    companion object {
        const val BASE_URL = "https://www.mvg.de/api/bgw-pt/v3"
        /** Präfix der DELFI-Halte in Transitous; dahinter steht die bundesweite Haltestellen-ID (DHID). */
        const val PREFIX = "de-DELFI_"

        /** Stations-DHID (Form `de:<Gebiet>:<Nr>`, ohne Bereich und Steig) eines DELFI-Halts; null = anderer Feed oder keine DHID. */
        internal fun dhidStation(stop: TransitStop): String? {
            val p = stop.stopId?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.split(':') ?: return null
            return if (p.size >= 3 && p[0] == "de" && p[1].isNotEmpty() && p[2].isNotEmpty()) "de:${p[1]}:${p[2]}" else null
        }
        const val LIMIT = 80
        private val RAIL_TYPES = setOf("UBAHN", "SBAHN", "BAHN")

        /**
         * Kreise (amtlicher Gemeindeschlüssel), deren Stationen die MVG-Auskunft kennt.
         * ponytail: abgelesen aus den Stations-IDs der MVG-Meldungen (11/2026), keine offizielle Liste. Fehlt ein
         * Kreis, gibt es dort nur kein Overlay; kommt der MVV-Raum dazu, hier ergänzen.
         */
        val MVV_AGS = setOf(
            "09162", "09163", "09173", "09174", "09175", "09177", "09178", "09179", "09180", "09181",
            "09182", "09184", "09187", "09188", "09190", "09274"
        )

        private fun transportTypes(mode: TransitMode): List<String> = when (mode) {
            TransitMode.SUBWAY -> listOf("UBAHN")
            TransitMode.SUBURBAN -> listOf("SBAHN")
            TransitMode.TRAM -> listOf("TRAM")
            TransitMode.BUS -> listOf("BUS", "REGIONAL_BUS")
            TransitMode.REGIONAL, TransitMode.LONG_DISTANCE -> listOf("BAHN")
            else -> listOf("UBAHN", "SBAHN", "TRAM", "BUS", "REGIONAL_BUS", "BAHN", "SCHIFF", "RUFTAXI")
        }

        /**
         * Antwort von `/departures`: Array von Abfahrten. Pflichtfelder `plannedDepartureTime` (ms), `label`, `cancelled` —
         * fehlen sie überall, gilt das Format als geändert (Exception statt stiller „kein Ausfall“-Auskunft).
         */
        internal fun parseDepartures(body: String): List<LiveDeparture> {
            val a = JSONArray(body)
            val out = (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val planned = o.optLong("plannedDepartureTime").takeIf { it > 0 } ?: return@mapNotNull null
                val label = o.optString("label").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!o.has("cancelled")) return@mapNotNull null
                val infos = o.optJSONArray("infos")
                val notes = (0 until (infos?.length() ?: 0)).mapNotNull { infos!!.optJSONObject(it)?.optString("message") } +
                    (if (o.optBoolean("sev")) listOf("Ersatzverkehr") else emptyList())
                LiveDeparture(
                    line = label,
                    destination = o.optString("destination"),
                    stopPointId = o.optString("stopPointGlobalId").takeIf { it.isNotBlank() }?.let { PREFIX + it },
                    planned = Instant.ofEpochMilli(planned),
                    // realtime=false: realtimeDepartureTime ist nur die Soll-Zeit
                    expected = if (o.optBoolean("realtime")) o.optLong("realtimeDepartureTime").takeIf { it > 0 }?.let(Instant::ofEpochMilli) else null,
                    cancelled = o.optBoolean("cancelled"),
                    // Gleis nur bei Schiene/U-Bahn; bei Bus/Tram ist es die Halteposition (kein „Gleis“ ansagen)
                    platform = if (o.isNull("platform") || o.optString("transportType") !in RAIL_TYPES) null
                        else o.opt("platform")?.toString()?.takeIf { it.isNotBlank() },
                    notes = notes.map(::plain).filter { it.isNotBlank() }.distinct()
                )
            }
            if (a.length() > 0 && out.isEmpty()) throw JSONException("MVG departures: Format unbekannt")
            return out
        }

        /** Antwort von `/messages`: alle aktuellen Meldungen mit Linien, Stationen und Gültigkeit. */
        internal fun parseMessages(body: String): List<LiveMessage> {
            val a = JSONArray(body)
            val out = (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val title = plain(o.optString("title")).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val lines = o.optJSONArray("lines") ?: return@mapNotNull null
                val stations = o.optJSONArray("stationGlobalIds")
                LiveMessage(
                    title = title,
                    text = plain(o.optString("description")),
                    lines = (0 until lines.length()).mapNotNull { lines.optJSONObject(it)?.optString("label")?.takeIf { l -> l.isNotBlank() } }.toSet(),
                    stationKeys = (0 until (stations?.length() ?: 0)).map { stations!!.optString(it) }.toSet(),
                    validFrom = o.ms("validFrom"),
                    validTo = o.ms("validTo"),
                    incident = o.optString("type") == "INCIDENT"
                )
            }
            if (a.length() > 0 && out.isEmpty()) throw JSONException("MVG messages: Format unbekannt")
            return out
        }

        private fun JSONObject.ms(key: String): Instant? = optLong(key).takeIf { it > 0 }?.let(Instant::ofEpochMilli)

        /** HTML und MVG-Linkschreibweise „[Text|URL]“ raus. */
        internal fun plain(s: String): String = s
            .replace(Regex("\\[([^|\\]]*)\\|[^\\]]*]"), "$1")
            .replace(Regex("</?[a-zA-Z][^>]*>"), " ")  // nur Tags: Titel enthalten „A <> B“
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")
            .replace(Regex("\\s+"), " ").trim()
    }
}
