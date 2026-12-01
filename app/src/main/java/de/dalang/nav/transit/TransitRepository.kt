package de.dalang.nav.transit

import de.dalang.nav.BuildConfig
import de.dalang.nav.navigation.LatLng
import de.dalang.nav.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Ergebnis einer ÖPNV-Anfrage: Wert oder Fehler mit deutscher Meldung fürs UI. */
sealed class TransitResult<out T> {
    data class Ok<T>(val value: T) : TransitResult<T>()
    data class Error(val kind: Kind, val detail: String = "") : TransitResult<Nothing>() {
        /** Kein Netz bzw. keine Antwort: derselbe Dienst wird gleich noch einmal nichts bringen. */
        val offline: Boolean get() = kind == Kind.NETWORK || kind == Kind.TIMEOUT
        val userMessage: String get() = when (kind) {
            Kind.NETWORK -> "Keine Verbindung zur Fahrplanauskunft"
            Kind.TIMEOUT -> "Fahrplanauskunft antwortet nicht"
            Kind.HTTP -> "Fahrplanauskunft gestört ($detail)"
            Kind.NO_RESULTS -> "Keine Verbindung gefunden"
            Kind.PARSE -> "Antwort der Fahrplanauskunft unlesbar"
            Kind.NOT_FOUND -> "Verbindung nicht mehr im Fahrplan"
        }
    }
    enum class Kind { NETWORK, TIMEOUT, HTTP, NO_RESULTS, PARSE, NOT_FOUND }
}

/**
 * Verbindungssuche und Live-Updates über Transitous (MOTIS 2, https://api.transitous.org).
 *
 * Abbrechbar: jeder Aufruf ist eine suspend-Funktion, deren Abbruch den OkHttp-Call abbricht.
 * Fair Use (transitous.org/api): > 720 `/plan`-Anfragen/Tag gelten als hohe Last — Live-Updates laufen
 * deshalb über `refresh-itinerary` (eine Anfrage je Verbindung) im Takt von [TransitProgress.refreshIntervalMs].
 */
class TransitRepository internal constructor(
    private val baseUrl: String,
    /** Antworten (mehrere 100 kB JSON mit Polylines) nicht auf dem Main-Thread lesen; Tests: an Ort und Stelle. */
    private val parseOn: CoroutineContext = Dispatchers.Unconfined,
    private val get: suspend (HttpUrl) -> Pair<Int, String>
) {
    constructor(client: OkHttpClient = defaultClient) : this(BASE_URL, Dispatchers.Default, { url -> client.fetch(url) })

    /** Verbindungen suchen. [cursor] = previous/nextPageCursor einer früheren Antwort mit derselben [query]. */
    suspend fun plan(query: TransitQuery, cursor: String? = null): TransitResult<TransitPlan> {
        val url = "$baseUrl/api/v6/plan".toHttpUrl().newBuilder()
            .addQueryParameter("fromPlace", place(query.from))
            .addQueryParameter("toPlace", place(query.to))
            .addQueryParameter("language", "de")
            // Umstiegs-Fußwege mit Geometrie und Dauer; ausdrücklich, statt sich auf den Standard des Servers zu verlassen
            .addQueryParameter("detailedTransfers", "true")
            .apply {
                when (val t = query.time) {
                    TransitTime.Now -> Unit
                    is TransitTime.DepartAt -> addQueryParameter("time", ISO.format(t.time))
                    is TransitTime.ArriveBy -> addQueryParameter("time", ISO.format(t.time)).addQueryParameter("arriveBy", "true")
                }
                if (cursor != null) addQueryParameter("pageCursor", cursor)
            }
            .build()
        val r = request(url) { MotisParser.parsePlan(it, query) }
        return if (r is TransitResult.Ok && r.value.itineraries.isEmpty()) TransitResult.Error(TransitResult.Kind.NO_RESULTS) else r
    }

    suspend fun earlier(plan: TransitPlan): TransitResult<TransitPlan> =
        plan.previousPageCursor?.let { plan(plan.query, it) } ?: TransitResult.Error(TransitResult.Kind.NO_RESULTS)

    suspend fun later(plan: TransitPlan): TransitResult<TransitPlan> =
        plan.nextPageCursor?.let { plan(plan.query, it) } ?: TransitResult.Error(TransitResult.Kind.NO_RESULTS)

    /**
     * Live-Daten für die gewählte Verbindung. Weg laut Spezifikation:
     * 1. `refresh-itinerary?itineraryId=<Itinerary.id>` — rekonstruiert genau diese Verbindung mit aktuellem
     *    Fahrplan/Echtzeit, eine Anfrage für alle Abschnitte (experimentell, „only supports walking at start/end“ —
     *    passt, weil wir Koordinaten mit Fußweg-Zu-/Abgang suchen).
     * 2. Scheitert das (ID-Format geändert, 4xx/5xx), erneute Suche ab der geplanten Abfahrt und Wiedererkennen
     *    über [TransitItinerary.sameConnectionAs]. `trip` je Abschnitt bräuchte n Anfragen und liefert die ganze Fahrt.
     */
    suspend fun refresh(query: TransitQuery, itinerary: TransitItinerary): TransitResult<TransitItinerary> {
        val r = refreshById(itinerary)
        return if (r is TransitResult.Error && !r.offline) refreshBySearch(query, itinerary) else r
    }

    /**
     * Schritt 1 von [refresh]: `refresh-itinerary` (zählt nicht zum `/plan`-Kontingent). NOT_FOUND = keine ID oder die
     * Antwort ist eine andere Verbindung — wer mag, sucht dann mit [refreshBySearch].
     */
    suspend fun refreshById(itinerary: TransitItinerary): TransitResult<TransitItinerary> {
        val id = itinerary.id ?: return TransitResult.Error(TransitResult.Kind.NOT_FOUND, "keine ID")
        val url = "$baseUrl/api/v6/refresh-itinerary".toHttpUrl().newBuilder()
            .addQueryParameter("itineraryId", id)
            .addQueryParameter("language", "de")
            .build()
        val r = request(url) { MotisParser.parseItinerary(JSONObject(it)) }
        if (r is TransitResult.Ok && !r.value.sameConnectionAs(itinerary)) {
            // nicht stumm verwerfen: zeigt, wenn der Dienst die ID anders auflöst (z. B. Abschnitte zusammenlegt)
            CrashLogger.log("TransitRepository: refresh-itinerary liefert eine andere Verbindung " +
                "(${r.value.legs.size} statt ${itinerary.legs.size} Abschnitte, ${r.value.transitLegs.size} statt ${itinerary.transitLegs.size} Fahrten)")
            return TransitResult.Error(TransitResult.Kind.NOT_FOUND, "andere Verbindung")
        }
        return r
    }

    /** Schritt 2 von [refresh]: Suche ab der geplanten Abfahrt und Wiedererkennen — kostet eine `/plan`-Anfrage. */
    suspend fun refreshBySearch(query: TransitQuery, itinerary: TransitItinerary): TransitResult<TransitItinerary> {
        val again = plan(query.copy(time = TransitTime.DepartAt(itinerary.legs.first().scheduledStartTime)))
        if (again !is TransitResult.Ok) return again as TransitResult.Error
        return again.value.itineraries.firstOrNull { it.sameConnectionAs(itinerary) }?.let { TransitResult.Ok(it) }
            ?: TransitResult.Error(TransitResult.Kind.NOT_FOUND)
    }

    private suspend fun <T> request(url: HttpUrl, parse: (String) -> T): TransitResult<T> = try {
        val (code, body) = get(url)
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
            CrashLogger.log("TransitRepository: HTTP $code ${url.encodedPath} $msg")
            TransitResult.Error(TransitResult.Kind.HTTP, "$code")
        } else TransitResult.Ok(withContext(parseOn) { parse(body) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: InterruptedIOException) {  // SocketTimeoutException + OkHttp-callTimeout
        TransitResult.Error(TransitResult.Kind.TIMEOUT, e.message.orEmpty())
    } catch (e: IOException) {
        TransitResult.Error(TransitResult.Kind.NETWORK, e.message.orEmpty())
    } catch (e: JSONException) {
        CrashLogger.logError("TransitRepository", "parse ${url.encodedPath}", e)
        TransitResult.Error(TransitResult.Kind.PARSE, e.message.orEmpty())
    } catch (e: RuntimeException) {  // DateTimeParseException u.ä. aus kaputten Feldern
        CrashLogger.logError("TransitRepository", "parse ${url.encodedPath}", e)
        TransitResult.Error(TransitResult.Kind.PARSE, e.message.orEmpty())
    }

    companion object {
        const val BASE_URL = "https://api.transitous.org"
        /** Transitous verlangt App-Name + Version (+ Kontakt, siehe Integration.md, offene Frage). */
        val USER_AGENT = de.dalang.nav.util.AppInfo.OPEN_DATA_USER_AGENT
        private val ISO = DateTimeFormatter.ISO_INSTANT

        /**
         * IPv4 zuerst: api.transitous.org und www.mvg.de haben auch IPv6-Adressen, OkHttp 4 probiert Adressen nacheinander
         * und wartet bei einer nicht erreichbaren den ganzen Verbindungs-Timeout ab, bevor die nächste drankommt. Der
         * Auto-Router löst es genauso (RouteRepository.ipv4First). Dazu ein kurzer Verbindungs-Timeout.
         */
        private val ipv4First = object : okhttp3.Dns {
            override fun lookup(hostname: String) =
                okhttp3.Dns.SYSTEM.lookup(hostname).sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
        }

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(ipv4First)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        /**
         * 5 Nachkommastellen (~1 m): genauer braucht die Auskunft nicht, und der Dienst erfährt den Standort nicht auf
         * 10 cm. Mit 4 Stellen (~10 m) können sich Fußwege und Verbindungen schon ändern.
         */
        private fun place(p: LatLng) = String.format(Locale.US, "%.5f,%.5f", p.lat, p.lng)

        /** GET mit dem gemeinsamen Client und User-Agent (auch für die Echtzeit-Anbieter, [MvgRealtimeProvider]). */
        internal suspend fun httpGet(url: HttpUrl): Pair<Int, String> = defaultClient.fetch(url)

        /** POST eines JSON-Körpers mit zusätzlichen Kopfzeilen ([DbRealtimeProvider]: Zugangsdaten — sie werden nirgends protokolliert). */
        internal suspend fun httpPostJson(url: HttpUrl, json: String, headers: Map<String, String>): Pair<Int, String> =
            defaultClient.fetch(url) { r -> headers.forEach { (k, v) -> r.header(k, v) }; r.post(json.toRequestBody("application/json".toMediaType())) }

        /** OkHttp-Call als abbrechbare suspend-Funktion (Coroutine-Abbruch → call.cancel()). */
        private suspend fun OkHttpClient.fetch(url: HttpUrl, configure: (Request.Builder) -> Unit = {}): Pair<Int, String> = suspendCancellableCoroutine { cont ->
            val call = newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).also(configure).build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use { it.code to it.body!!.string() } }
                    result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
                }
            })
        }
    }
}
