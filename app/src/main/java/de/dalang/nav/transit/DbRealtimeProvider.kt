package de.dalang.nav.transit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import kotlin.coroutines.CoroutineContext

/** Zugangsdaten einer Anwendung im DB API Marketplace. Nur lokal in den Einstellungen; nie loggen. */
class DbCredentials(val clientId: String, val apiKey: String) {
    override fun toString() = "DbCredentials(***)"

    companion object {
        /** null, solange eines der beiden Felder leer ist. */
        fun of(clientId: String, apiKey: String): DbCredentials? =
            if (clientId.isBlank() || apiKey.isBlank()) null else DbCredentials(clientId.trim(), apiKey.trim())
    }
}

/**
 * Echtzeit der Deutschen Bahn über den offenen Baustein „OpenBoards“ des DB API Marketplace: Abfahrtstafeln für die
 * Eisenbahn bundesweit (S-Bahn, Regional- und Fernverkehr; keine U-Bahn, Tram, Bus) mit Soll-/Prognosezeiten, Soll- und
 * tatsächlichem Gleis, Haltausfällen und Störungstexten.
 *
 * Umgesetzt strikt nach der offiziellen Beschreibung — **nie gegen den echten Dienst getestet** (dafür braucht es
 * Zugangsdaten des Nutzers):
 * - Anleitung https://developer-docs.deutschebahn.com/doku/apis/open_boards.html (Endpunkt, Kopfzeilen, Beispielanfrage)
 * - OpenAPI „OpenBoards“ 1.0.3 aus dem Marketplace (Schemas `OpenDepartureBoardRequest`, `DepartureBoardResponse`,
 *   `Departure`, `Platform`, `TransportWithDirectionAndVia`, `MessagesMultiLanguage`). Die Spezifikation enthält keine
 *   Beispielantwort; die Test-Antwort ist aus den Schemas gebaut.
 *
 * Zugang: jede Anfrage trägt `DB-Client-Id` und `DB-Api-Key` einer im Marketplace angelegten Anwendung (Plan „Free“:
 * 10 Aufrufe/s). Ohne [credentials] ist der Anbieter inaktiv und stellt keine Anfrage. Die Zugangsdaten stehen nur in
 * den Kopfzeilen — nie in URL, Fehlertext, Log, Debug-Report oder Fahrtenschreiber.
 *
 * Halt-IDs: die Anfrage nimmt die Stations-DHID direkt (`stopPlaceOrStation.dhids`, „dhids for particular platforms
 * are not supported“) — das ist die DELFI-ID aus Transitous ohne Präfix, Bereich und Steig.
 */
class DbRealtimeProvider internal constructor(
    private val baseUrl: String,
    private val parseOn: CoroutineContext = Dispatchers.Unconfined,
    private val credentials: () -> DbCredentials?,
    private val post: suspend (HttpUrl, String, Map<String, String>) -> Pair<Int, String>
) : RealtimeProvider {
    constructor(credentials: () -> DbCredentials?) :
        this(BASE_URL, Dispatchers.Default, credentials, { url, json, headers -> TransitRepository.httpPostJson(url, json, headers) })

    override val name = "DB"
    override val active get() = credentials() != null

    /** Nur Eisenbahn, an jedem deutschen DELFI-Halt. */
    override fun stationKey(stop: TransitStop, mode: TransitMode): String? =
        if (mode in TYPES.keys) MvgRealtimeProvider.dhidStation(stop) else null

    override suspend fun departures(stationKey: String, modes: Set<TransitMode>, now: Instant, offsetMin: Int): List<LiveDeparture> {
        val start = now.plusSeconds(offsetMin * 60L)
        val body = board(JSONObject().put("dhids", JSONArray().put(stationKey)), start, modes.flatMap { TYPES[it].orEmpty() }.distinct())
        return withContext(parseOn) { parseDepartures(body) }
    }

    /**
     * Prüft die Zugangsdaten mit der Beispielanfrage der DB-Anleitung (Frankfurt (Main) Hbf, EVA 8000105) und sagt in einem
     * Satz, was herauskam — für die Statuszeile in den Einstellungen.
     */
    suspend fun check(now: Instant): String = try {
        if (credentials() == null) "nicht eingerichtet (Client-ID und API-Key fehlen)"
        else {
            val n = parseDepartures(board(JSONObject().put("evaNumbers", JSONArray().put("8000105")), now, emptyList())).size
            "verbunden ($n Abfahrten Frankfurt Hbf)"
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "Fehler: " + when {
            e is IOException && e.message.orEmpty().startsWith("HTTP 401") -> "Zugangsdaten abgelehnt (HTTP 401) — Client-ID und API-Key prüfen"
            e is IOException && e.message.orEmpty().startsWith("HTTP 403") -> "kein Zugriff (HTTP 403) — ist „OpenBoards“ für die Anwendung abonniert?"
            e is IOException && e.message.orEmpty().startsWith("HTTP 429") -> "zu viele Anfragen (HTTP 429)"
            e is JSONException -> "Antwort unlesbar (Format geändert?)"
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    /** `POST /departures` nach `OpenDepartureBoardRequest`. */
    private suspend fun board(station: JSONObject, from: Instant, types: List<String>): String {
        val c = credentials() ?: throw IOException("keine Zugangsdaten")
        val start = from.truncatedTo(ChronoUnit.SECONDS)  // „yyyy-MM-ddTHH:mm:ssZ“, ohne Sekundenbruchteile
        val request = JSONObject()
            .put("stopPlaceOrStation", station)
            .put("timeWindow", JSONObject().put("timeStart", start.toString()).put("timeEnd", start.plusSeconds(WINDOW_MIN * 60L).toString()))
            .put("maxViaStops", 1)
            .put("maxEntriesPerTransportType", MAX_ENTRIES)
            .put("languages", JSONArray().put("deu"))
        if (types.isNotEmpty()) request.put("transportTypes", JSONArray(types))
        val url = "$baseUrl/departures".toHttpUrl()
        val (code, body) = post(url, request.toString(), mapOf("DB-Client-Id" to c.clientId, "DB-Api-Key" to c.apiKey))
        if (code !in 200..299) throw IOException("HTTP $code ${url.encodedPath}")  // ohne Antworttext: der könnte die Anfrage spiegeln
        return body
    }

    companion object {
        const val BASE_URL = "https://apis.deutschebahn.com/db-api-marketplace/apis/open-boards/v1"
        /** Fenster je Anfrage: Zeitfenster des Overlays (20 min) + 5 min Vorlauf + Verspätungen. */
        const val WINDOW_MIN = 45
        /** Höchstwert laut Spezifikation (je Produktklasse). */
        const val MAX_ENTRIES = 50
        const val MAX_NOTES = 3

        /** `transportTypes` (Produktklassen) je Verkehrsmittel. */
        private val TYPES = mapOf(
            TransitMode.SUBURBAN to listOf("CITY_TRAIN"),
            TransitMode.REGIONAL to listOf("REGIONAL_TRAIN", "INTER_REGIONAL_TRAIN"),
            TransitMode.LONG_DISTANCE to listOf("HIGH_SPEED_TRAIN", "INTERCITY_TRAIN", "INTER_REGIONAL_TRAIN")
        )

        /**
         * `DepartureBoardResponse`: `departures[]` (Pflicht: `timeSchedule`, `time`, `timeType`, `transport`, `journeyInfo`),
         * `stopPlaces[]` (Namen zu den EVA-Nummern) und `messages` (Texte, von den Abfahrten per ID verwiesen).
         * Fehlen die Pflichtfelder überall, gilt das Format als geändert.
         */
        internal fun parseDepartures(body: String): List<LiveDeparture> {
            val root = JSONObject(body)
            val deps = root.optJSONArray("departures") ?: throw JSONException("DB departures: Format unbekannt")
            val names = root.optJSONArray("stopPlaces").objects().associate { it.optString("evaNumber") to deu(it.optJSONArray("localizedNames"), "name") }
            val texts = messageTexts(root.optJSONObject("messages"))
            val out = deps.objects().mapNotNull { d ->
                val planned = time(d.optString("timeSchedule")) ?: return@mapNotNull null
                val t = d.optJSONObject("transport") ?: return@mapNotNull null
                val info = d.optJSONObject("journeyInfo")
                val category = t.optString("category")
                val line = t.optJSONObject("line")?.optString("name").orEmpty()
                val description = t.optString("journeyDescription")
                val aliases = listOfNotNull(
                    line.takeIf { it.isNotBlank() }, description.takeIf { it.isNotBlank() },
                    "$category${t.optInt("journeyNumber")}".takeIf { category.isNotBlank() && t.has("journeyNumber") },
                    "$category$line".takeIf { category.isNotBlank() && line.isNotBlank() && !line.startsWith(category, ignoreCase = true) }
                )
                if (aliases.isEmpty()) return@mapNotNull null
                val ids = d.optJSONArray("messages")
                val notes = (0 until (ids?.length() ?: 0)).mapNotNull { texts[ids!!.optInt(it)] } +
                    listOfNotNull("Ersatzverkehr".takeIf { t.has("replacementTransport") }, "Kein Ein- und Ausstieg".takeIf { d.optBoolean("noPassengerChange") })
                val platform = d.optJSONObject("platform")
                LiveDeparture(
                    line = aliases.first(),
                    aliases = aliases.drop(1),
                    destination = t.optJSONObject("direction")?.optJSONArray("texts")?.optString(0)?.takeIf { it.isNotBlank() }
                        ?: info?.optJSONObject("destination")?.optString("evaNumber")?.let { names[it] }.orEmpty(),
                    stopPointId = platform?.optString("ifopt")?.takeIf { it.isNotBlank() }?.let { MvgRealtimeProvider.PREFIX + it },
                    planned = planned,
                    // SCHEDULE: `time` ist nur die Soll-Zeit; PREVIEW = Prognose, REAL = schon passiert
                    expected = if (d.optString("timeType") in setOf("PREVIEW", "REAL")) time(d.optString("time")) else null,
                    // Haltausfall hier, ganze Fahrt ausgefallen, oder kein Fahrgastwechsel: nicht einsteigbar
                    cancelled = d.optBoolean("cancelled") || info?.optBoolean("journeyCancelled") == true || d.optBoolean("noPassengerChange"),
                    platform = (platform ?: d.optJSONObject("platformSchedule"))?.optString("name")?.takeIf { it.isNotBlank() },
                    plannedPlatform = d.optJSONObject("platformSchedule")?.optString("name")?.takeIf { it.isNotBlank() },
                    notes = notes.distinct().take(MAX_NOTES)
                )
            }
            if (deps.length() > 0 && out.isEmpty()) throw JSONException("DB departures: Format unbekannt")
            return out
        }

        /**
         * Texte je `messageID` für Reisende: Störungskommunikation, Verspätungsgrund (RIS-Kundengrund), Hinweistext.
         * Fahrtmerkmale (Fahrradmitnahme …) und Qualitätsabweichungen (WLAN …) bleiben weg.
         */
        private fun messageTexts(m: JSONObject?): Map<Int, String> {
            val out = HashMap<Int, String>()
            for (bucket in listOf("disruptions", "risCauseCodes", "notes")) for (o in m?.optJSONArray(bucket).objects()) {
                val d = o.optJSONArray("descriptions")
                val text = MvgRealtimeProvider.plain(deu(d, "textShort").ifBlank { deu(d, "text") })
                if (text.isNotBlank() && o.has("messageID")) out[o.optInt("messageID")] = text
            }
            return out
        }

        /** Feld [key] des deutschen Eintrags einer mehrsprachigen Liste, sonst des ersten. */
        private fun deu(list: JSONArray?, key: String): String {
            val all = list.objects()
            return (all.firstOrNull { it.optString("language") == "deu" } ?: all.firstOrNull())?.optString(key).orEmpty()
        }

        private fun time(s: String): Instant? = runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    }
}
