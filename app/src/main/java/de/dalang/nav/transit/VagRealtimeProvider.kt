package de.dalang.nav.transit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.coroutines.CoroutineContext

/**
 * Echtzeit der VAG Nürnberg über die offene PULS-API (`https://start.vag.de/dm/api/`, CC-BY 4.0, ohne Registrierung;
 * Schnittstellenbeschreibung v1.2.1 vom 18.11.2020, https://opendata.vag.de/dataset/api-echtzeitauskunft).
 * Transitous hat für U-Bahn, Tram und Bus in Nürnberg/Fürth praktisch keine Prognosen (geprüft 11/2026).
 *
 * Liefert Prognose-Abfahrt, bei Bahnen das Gleis und Sonderinformationen der Haltestelle. **Ausfälle kennt die API
 * nicht** (kein Feld in der Beschreibung) — eine ausgefallene Fahrt fehlt höchstens in der Antwort und bleibt dann,
 * wie sie in Transitous steht.
 *
 * Halt-IDs: die VGN-Kennung ist der Mittelteil der DELFI-ID (`de:<Gemeinde>:<Kennung>` ↔ Kennung;
 * geprüft 11/2026).
 */
class VagRealtimeProvider internal constructor(
    private val baseUrl: String,
    private val parseOn: CoroutineContext = Dispatchers.Unconfined,
    private val enabled: () -> Boolean = { true },
    private val get: suspend (HttpUrl) -> Pair<Int, String>
) : RealtimeProvider {
    constructor(enabled: () -> Boolean) : this(BASE_URL, Dispatchers.Default, enabled, { url -> TransitRepository.httpGet(url) })

    override val name = "VAG"
    override val active get() = enabled()

    /** Alle Verkehrsmittel an Halten in Nürnberg und Fürth (S-Bahn und Regionalzüge nur aus zweiter Hand — dort geht die DB vor). */
    override fun stationKey(stop: TransitStop, mode: TransitMode): String? =
        MvgRealtimeProvider.dhidStation(stop)?.split(':')?.takeIf { it[1] in AGS && it[2].all(Char::isDigit) }?.get(2)

    override suspend fun departures(stationKey: String, modes: Set<TransitMode>, now: Instant, offsetMin: Int): List<LiveDeparture> {
        // ohne Product-Filter: Transitous führt U-Bahn-Linien dort teils als Tram, der Filter träfe dann daneben
        val url = "$baseUrl/abfahrten.json/vgn/$stationKey".toHttpUrl().newBuilder()
            .addQueryParameter("timedelay", offsetMin.toString())
            .addQueryParameter("timespan", TIMESPAN_MIN.toString())
            .addQueryParameter("limitcount", LIMIT.toString())
            .build()
        val (code, body) = get(url)
        if (code !in 200..299) throw IOException("HTTP $code ${url.encodedPath}")
        return withContext(parseOn) { parseDepartures(body) }
    }

    companion object {
        const val BASE_URL = "https://start.vag.de/dm/api"
        /** Fenster je Anfrage: Zeitfenster des Overlays (20 min) + 5 min Vorlauf + Verspätungen. */
        const val TIMESPAN_MIN = 45
        const val LIMIT = 150

        /**
         * Nürnberg und Fürth (amtlicher Gemeindeschlüssel).
         * ponytail: die API kennt auch VAG-Halte im Umland; die bleiben ohne Overlay, bis jemand dort fährt.
         */
        val AGS = setOf("09564", "09563")
        private val RAIL_PRODUCTS = setOf("UBahn", "SBahn", "RBahn")

        /**
         * Antwort von `abfahrten.json`: `Abfahrten[]` mit `Linienname`, `Richtungstext`, `AbfahrtszeitSoll`/`AbfahrtszeitIst`
         * (ISO 8601), `Prognose`, `HaltesteigText`, `Produkt`; dazu `Sonderinformationen` der Haltestelle.
         * Fehlen die Pflichtfelder überall, gilt das Format als geändert.
         */
        internal fun parseDepartures(body: String): List<LiveDeparture> {
            val root = JSONObject(body)
            val a = root.optJSONArray("Abfahrten") ?: throw JSONException("VAG abfahrten: Format unbekannt")
            val info = root.optJSONArray("Sonderinformationen")
            val infos = (0 until (info?.length() ?: 0)).mapNotNull { i ->
                // laut Beschreibung Objekte mit „Text“, tatsächlich einfache Zeichenketten
                (info!!.optJSONObject(i)?.optString("Text") ?: info.optString(i)).trim().takeIf { it.isNotEmpty() }
            }
            val out = (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val line = o.optString("Linienname").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val planned = time(o.optString("AbfahrtszeitSoll")) ?: return@mapNotNull null
                val product = o.optString("Produkt")
                LiveDeparture(
                    line = line,
                    destination = o.optString("Richtungstext"),
                    stopPointId = null,  // „Haltepunkt“ ist eine VAG-eigene Kennung
                    planned = planned,
                    expected = if (o.optBoolean("Prognose")) time(o.optString("AbfahrtszeitIst")) else null,
                    cancelled = false,
                    // Bus und Tram: Haltesteig-Nummern, keine Gleise
                    platform = o.optString("HaltesteigText").trim().takeIf { it.isNotEmpty() && product in RAIL_PRODUCTS },
                    notes = infos.filter { mentions(it, line) }
                )
            }
            if (a.length() > 0 && out.isEmpty()) throw JSONException("VAG abfahrten: Format unbekannt")
            return out
        }

        private fun time(s: String): Instant? = runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()

        /**
         * Nennt die Sonderinformation diese Linie („Linie 6 fährt …“, „Li. 7“, „U1“)?
         * ponytail: nur diese Schreibweisen; „Linien 5 und 6“ trifft die 6 nicht. Dann fehlt der Hinweis, falsch zugeordnet wird nichts.
         */
        internal fun mentions(text: String, line: String): Boolean {
            val l = Regex.escape(line)
            return Regex("(?i)\\b(linie|li\\.)\\s*$l\\b").containsMatchIn(text) ||
                (line.firstOrNull()?.isLetter() == true && Regex("(?i)(?<![\\w])$l\\b").containsMatchIn(text))
        }
    }
}
