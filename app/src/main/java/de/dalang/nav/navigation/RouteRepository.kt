package de.dalang.nav.navigation

import de.dalang.nav.config.HereConfig
import de.dalang.nav.util.CrashLogger
import de.dalang.nav.util.TripRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LaneInfo(
    val lanes: List<Lane>,
    val recommendedLaneIndex: Int  // -1 wenn keine Empfehlung
)

data class Lane(
    val directions: List<String>,  // Mehrere Richtungen möglich: ["straight", "right"]
    val isRecommended: Boolean
)

data class RouteStep(
    val instruction: String,
    val distance: Double,
    val duration: Double,
    val maneuver: Maneuver,
    val geometry: List<LatLng>,
    val laneInfo: LaneInfo? = null,
    val isMotorway: Boolean? = null,  // aus OSM via OSRM-"classes"; null = unbekannt
    val freeFlowDuration: Double? = null,  // unskalierte OSRM-Dauer (Straßentyp-Einstufung)
    val sign: String? = null,  // Schildzeile zum Manöver am Anfang des Steps ([signLine]); null = Straßenname genügt
    val ref: String? = null  // Nummer der Straße dieses Steps ([roadRef]); null = keine bekannt
)

data class Maneuver(
    val type: String,
    val modifier: String?,
    val location: LatLng,
    val exit: Int? = null  // Kreisverkehr-Ausfahrt (1, 2, 3, etc.)
)

data class LatLng(
    val lat: Double,
    val lng: Double
) {
    fun distanceTo(other: LatLng): Double {
        val r = 6371000.0 // Erdradius in Metern
        val lat1 = Math.toRadians(lat)
        val lat2 = Math.toRadians(other.lat)
        val deltaLat = Math.toRadians(other.lat - lat)
        val deltaLng = Math.toRadians(other.lng - lng)

        val a = Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2) +
                Math.cos(lat1) * Math.cos(lat2) *
                Math.sin(deltaLng / 2) * Math.sin(deltaLng / 2)
        val c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))

        return r * c
    }
}

/**
 * Traffic-Stufe basierend auf jamFactor (HERE) oder Geschwindigkeitsverhältnis
 * GREEN: Frei fließend (jamFactor 0-3)
 * YELLOW: Leicht verlangsamt (jamFactor 3-6)
 * ORANGE: Zähfließend (jamFactor 6-8)
 * RED: Stau (jamFactor 8-10)
 */
enum class TrafficLevel {
    GREEN, YELLOW, ORANGE, RED
}

data class TrafficSegment(
    val startIndex: Int,  // Index in route geometry
    val endIndex: Int,
    val level: TrafficLevel,
    val durationS: Double = 0.0,  // Fahrzeit durch den Abschnitt bei aktuellem Verkehr; 0 = unbekannt
    val delayS: Double = 0.0  // davon Zeitverlust gegenüber freier Fahrt
)

data class Route(
    val distance: Double,
    val duration: Double,
    val geometry: List<LatLng>,
    val steps: List<RouteStep>,
    val hasTrafficData: Boolean = false,
    val typicalDuration: Double? = null,  // Typische Dauer ohne Verkehr
    val trafficSegments: List<TrafficSegment> = emptyList(),  // Verkehrs-Segmente für Farbcodierung
    val alternatives: List<AlternativeRoute> = emptyList(),   // nur Vorschau, siehe RouteAlternatives
    val labels: List<String> = emptyList(),  // HERE routeLabels: wichtigste unterscheidende Straßen (z. B. eine Autobahnnummer)
    val beeline: Boolean = false  // keine Route, nur die Luftlinie zum Ziel ([beelineRoute]): gestrichelt und so benannt
)

/**
 * @param httpClient Basis-Client aller Anfragen (Tests: Interceptor statt Netz)
 * @param hereAvailable HERE konfiguriert und Kontingent frei — nur im Auto-Profil gefragt
 * @param valhallaBaseUrl Routing-Server für Rad/Fuß aus den Einstellungen, bei jedem Abruf neu gelesen
 */
class RouteRepository(
    httpClient: OkHttpClient = OkHttpClient(),
    private val hereAvailable: () -> Boolean = { HereConfig.isConfigured() && HereConfig.canMakeRequest() },
    private val valhallaBaseUrl: () -> String? = { VALHALLA_BASE_URL }
) {

    private val client = httpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)  // Gesamtobergrenze je Request (Funkloch)
        .build()

    // OSM-Anpassung ist nur Verfeinerung: harte Obergrenze pro Anfrage, sonst blockiert ein
    // hängender OSRM-Request die Zielauswahl, bis sein Timeout abläuft.
    // IPv4 zuerst: ist der Dienst per IPv6 nicht erreichbar, hängt OkHttp 4 (probiert Adressen
    // nacheinander) bis zum Timeout.
    private val ipv4First = object : okhttp3.Dns {
        override fun lookup(hostname: String) =
            okhttp3.Dns.SYSTEM.lookup(hostname).sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
    }
    private val osrmClient = client.newBuilder()
        .callTimeout(4, TimeUnit.SECONDS)
        .dns(ipv4First)
        .build()
    // Rad/Fuß: der Dienst liefert die ganze Route (kein 4-s-Limit wie bei der OSM-Verfeinerung). Knapper als der
    // Auto-Client (15/15/20 s): die Dienste antworten schnell, und im Funkloch werden zwei nacheinander
    // versucht — mit langen Timeouts je Dienst stünde die Ladeanzeige entsprechend lange.
    internal val modeClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .dns(ipv4First)
        .build()

    /**
     * @param courseDeg Fahrtrichtung am Start (GPS-Kurs, ° ab Nord im Uhrzeigersinn) oder null = beliebig. Auto und
     *   Rad (Valhalla `heading`); zu Fuß ohne Wirkung (Neuberechnung in Gehrichtung: [getWalkRoutes]).
     * @param profile Rad/Fuß gehen an den Dienst des Profils ([modeRouters]) — nie an HERE. Alternativen des Dienstes
     *   stehen wie beim Auto in [Route.alternatives] (Vorschau).
     */
    suspend fun getRoute(from: LatLng, to: LatLng, courseDeg: Float? = null, profile: RoutingProfile = RoutingProfile.CAR): Route? = withContext(Dispatchers.IO) {
        if (profile != RoutingProfile.CAR) {
            return@withContext modeRoutes(profile, from, to, courseDeg.takeIf { profile.mode == TravelMode.BIKE })?.let { routes ->
                val main = routes.first()
                main.copy(alternatives = RouteAlternatives.filterPreview(main, routes.drop(1), SLOW_MIN_DIVERGING_M, 0.0))
            }
        }
        // HERE API nutzen wenn konfiguriert UND Limit nicht erreicht
        if (hereAvailable()) {
            val hereResult = getRouteFromHereWithAlternatives(from, to, courseDeg)
            if (hereResult != null && hereResult.first.geometry.isNotEmpty()) {
                val hereMain = hereResult.first

                // HERE wählt die Strecke (Verkehr), OSM liefert Linie/Manöver/Spuren passend zur Karte.
                // Scheitert das, wie bisher: HERE-Route + OSRM-Spuren per Nähe.
                val (osmMain, plainOsrmBody) = matchHereToOsm(hereMain)
                val mainRoute = osmMain ?: enrichRouteWithOsrmLanes(hereMain, from, to, plainOsrmBody)
                TripRecorder.event("routeSource", if (osmMain != null) "osm" else "here", mapOf("course" to courseDeg))

                // Alternativen behalten HERE-Geometrie (nur graue Anzeige; OSM-Anpassung kostete je
                // 1-3 weitere OSRM-Anfragen à >= 1 s wegen Rate-Limit)
                mainRoute.copy(alternatives = processAlternatives(mainRoute, hereResult.second), labels = hereMain.labels)
            } else {
                CrashLogger.log("RouteRepository: HERE failed, fallback to OSRM")
                TripRecorder.event("routeSource", "osrm", mapOf("course" to courseDeg, "reason" to "hereFailed"))
                getRouteFromOsrm(from, to, courseDeg)
            }
        } else {
            // Debug: Warum wird HERE nicht verwendet?
            val hasKey = HereConfig.getApiKey().isNotBlank()
            val isEnabled = HereConfig.isEnabled()
            CrashLogger.log("RouteRepository: Using OSRM (HERE: key=$hasKey, enabled=$isEnabled, canRequest=${HereConfig.canMakeRequest()})")
            getRouteFromOsrm(from, to, courseDeg)
        }
    }

    /**
     * Rohe HERE-Routen (Haupt + Alternativen, gleicher Verkehrsstand) für den proaktiven Check —
     * ohne OSM-Anpassung. null = HERE nicht verfügbar (OSRM hat keinen Verkehr: kein Vergleich möglich).
     */
    suspend fun getRouteCandidates(from: LatLng, to: LatLng, courseDeg: Float? = null): List<Route>? = withContext(Dispatchers.IO) {
        if (!hereAvailable()) return@withContext null
        getRouteFromHereWithAlternatives(from, to, courseDeg)?.let { listOf(it.first) + it.second }
    }

    /** Rad/Fuß: Hauptroute + Alternativen des Dienstes ([modeRouters]), fertig für die Führung (kein Abgleich nötig). null = keine Antwort/Route. */
    suspend fun getModeRoutes(from: LatLng, to: LatLng, profile: RoutingProfile, courseDeg: Float? = null): List<Route>? =
        withContext(Dispatchers.IO) { modeRoutes(profile, from, to, courseDeg.takeIf { profile.mode == TravelMode.BIKE }) }

    /**
     * Fußrouten für die Neuberechnung unterwegs, beste zuerst; die Wahl trifft [WalkReroute]. [courseDeg] = stabile
     * Gehrichtung ([MovementCourse]) oder null. Erst ohne Kurs (was der Dienst für das Beste hält, samt Alternativen).
     * Beginnt davon nichts in Gehrichtung, die Dienste der Reihe nach mit Kurs fragen, bis einer eine Route in
     * Gehrichtung hat, und sie anhängen: Valhalla beginnt mit `heading` in dieser Richtung — außer es hält den Weg
     * dorthin für gesperrt ([ValhallaModeRouter]); ein zweiter Dienst kann das anders bewerten. Ein Dienst, dessen
     * Anfrage den Kurs nicht kennt (OSRM), wird dabei nicht ein zweites Mal dasselbe gefragt.
     */
    suspend fun getWalkRoutes(from: LatLng, to: LatLng, courseDeg: Float?): List<Route>? = withContext(Dispatchers.IO) {
        val asked = mutableSetOf<String>()
        val best = modeRoutes(RoutingProfile.WALK, from, to, null, asked) ?: return@withContext null
        if (courseDeg == null || best.any { it.startsAlong(courseDeg) }) return@withContext best
        best + modeRoutes(RoutingProfile.WALK, from, to, courseDeg, asked) { routes -> routes.any { it.startsAlong(courseDeg) } }.orEmpty()
    }

    /**
     * Dienste je Rad-/Fuß-Profil, der Reihe nach versucht (ehrenamtliche FOSSGIS-Server ohne Verfügbarkeitszusage).
     * - Rad und Fuß: Valhalla. Rad "Ausgewogen" = Hybrid-Rad, use_roads 0,2 (bevorzugt Radinfrastruktur, meidet
     *   Hauptstraßen ohne Radweg); "Schnellste" = Rennrad-Kosten, use_roads 0,8, 22 km/h (direkter, öfter auf der
     *   Straße); Fuß = pedestrian.
     * - Server: der in den Einstellungen eingetragene ([valhallaBaseUrl], zur Laufzeit gelesen — kein Neustart); ist
     *   das nicht der FOSSGIS-Standard, folgt dieser als erster Rückfall.
     * - Letzter Rückfall FOSSGIS-OSRM: routed-foot (plausibel) bzw. routed-bike (fahrbare Wege, aber Umwege und
     *   unbrauchbare Zeiten — Dauer deshalb aus der Distanz bei 16 km/h).
     */
    internal fun modeRouters(profile: RoutingProfile): List<ModeRouter> {
        val servers = listOf(normalizeValhallaBaseUrl(valhallaBaseUrl()) ?: VALHALLA_BASE_URL, VALHALLA_BASE_URL).distinct()
        fun valhalla(source: String, costing: String, options: Map<String, Any>) =
            servers.map { ValhallaModeRouter(source, costing, options, ::parseOsrmRoutes, it) }
        return when (profile) {
            RoutingProfile.WALK -> valhalla("valhalla-pedestrian", "pedestrian", emptyMap()) +
                OsrmModeRouter("fossgis-foot", "$FOSSGIS_BASE_URL/routed-foot", ::parseOsrmRoutes)
            RoutingProfile.BIKE_BALANCED, RoutingProfile.BIKE_FASTEST -> valhalla(
                if (profile == RoutingProfile.BIKE_FASTEST) "valhalla-bike-fastest" else "valhalla-bike-balanced", "bicycle",
                if (profile == RoutingProfile.BIKE_FASTEST) mapOf("bicycle_type" to "Road", "use_roads" to 0.8, "use_hills" to 0.6, "cycling_speed" to 22)
                else mapOf("bicycle_type" to "Hybrid", "use_roads" to 0.2, "use_hills" to 0.3, "avoid_bad_surfaces" to 0.4)
            ) + OsrmModeRouter("fossgis-bike", "$FOSSGIS_BASE_URL/routed-bike", ::parseOsrmRoutes, speedMs = 16 / 3.6)
            RoutingProfile.CAR -> error("Auto routet über HERE/OSRM (getRoute)")
        }
    }

    /**
     * Daten des Fahrtenschreiber-Events `routeSource` für einen Rad-/Fuß-Abruf: vom Server nur der Hostname — die
     * eingestellte Adresse kann Zugangsdaten enthalten.
     */
    internal fun routeSourceData(profile: RoutingProfile, requestUrl: HttpUrl, routes: Int): Map<String, Any?> =
        mapOf("mode" to profile.mode.key, "profile" to profile.name, "routes" to routes, "host" to requestUrl.host)

    private val modeRequestGate = Mutex()
    private var lastModeRequestMs = 0L

    /**
     * @param asked schon gestellte Anfragen (URLs) über mehrere Aufrufe hinweg: dieselbe wird nicht wiederholt
     * @param accept Antwort eines Dienstes annehmen? Sonst den nächsten fragen.
     */
    private suspend fun modeRoutes(
        profile: RoutingProfile, from: LatLng, to: LatLng, courseDeg: Float?, asked: MutableSet<String> = mutableSetOf(),
        accept: (List<Route>) -> Boolean = { true }
    ): List<Route>? {
        for (router in modeRouters(profile)) {
            if (!asked.add(router.url(from, to, courseDeg))) continue
            // Fair-Use der FOSSGIS-Server: höchstens 1 Anfrage/s je Nutzer. Wer schnell Rad/Fuß/Rad umschaltet, wartet
            // hier — und der überholte Auftrag wird in der Pause abgebrochen, statt den Server zu fragen.
            modeRequestGate.withLock {
                delay(lastModeRequestMs + MODE_REQUEST_GAP_MS - System.currentTimeMillis())
                // Abgebrochen (Moduswechsel, ✕), während der vorige Dienst hing: den nächsten nicht mehr fragen.
                // delay() prüft das nicht, wenn die Pause schon um ist.
                coroutineContext.ensureActive()
                lastModeRequestMs = System.currentTimeMillis()
            }
            fetchModeRoutes(router, profile, from, to, courseDeg)?.takeIf(accept)?.let { return it }
        }
        return null
    }

    private suspend fun fetchModeRoutes(router: ModeRouter, profile: RoutingProfile, from: LatLng, to: LatLng, courseDeg: Float?): List<Route>? {
        val startMs = System.currentTimeMillis()
        val url = router.url(from, to, courseDeg).toHttpUrl()
        val request = Request.Builder().url(url).header("User-Agent", de.dalang.nav.util.AppInfo.OPEN_DATA_USER_AGENT)
            .apply { router.headers.forEach { (k, v) -> header(k, v) } }
            // Zugangsdaten in der eingestellten Adresse (user:pass@): OkHttp schickt sie nicht von selbst mit
            .apply { if (url.username.isNotEmpty()) header("Authorization", Credentials.basic(url.username, url.password)) }
            .build()
        val call = modeClient.newCall(request)
        // Abbruch des Auftrags bricht auch die laufende Anfrage ab (statt sie bis zum Timeout hängen zu lassen)
        val body = suspendCancellableCoroutine<String?> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (!call.isCanceled()) CrashLogger.logError("RouteRepository", "${router.source} request failed", e)
                    cont.resume(null)
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    cont.resume(runCatching { response.use { it.body?.string() } }.getOrNull())
                }
            })
        }
        val routes = body?.let { runCatching { router.parse(it) }.getOrNull() }?.filter { it.geometry.size >= 2 }
            ?.map { simplifySteps(it, profile.mode.guidance.mergeStepsBelowM) }
        CrashLogger.log("RouteRepository: ${router.source} (${url.host}): ${routes?.size ?: "keine"} Route(n) in ${System.currentTimeMillis() - startMs} ms" +
            (routes?.firstOrNull()?.let { ", ${it.distance.toInt()} m, ${it.steps.size} Steps" } ?: ": ${body?.take(150)}"))
        TripRecorder.event("routeSource", router.source, routeSourceData(profile, url, routes?.size ?: 0))
        return routes?.takeIf { it.isNotEmpty() }
    }

    /** HERE-Route (gewählte Alternative / Umleitung) aufs OSM-Netz legen, Rückfall wie Hauptroute. */
    suspend fun snapToOsm(here: Route): Route = withContext(Dispatchers.IO) {
        if (here.geometry.size < 2) return@withContext here
        val (osm, plainOsrmBody) = matchHereToOsm(here)
        (osm ?: enrichRouteWithOsrmLanes(here, here.geometry.first(), here.geometry.last(), plainOsrmBody))
            .copy(alternatives = emptyList(), labels = here.labels)
    }

    /**
     * Legt die HERE-Strecke aufs OSM-Netz (Verfahren: [OsmRouteMatcher]). Liefert die OSM-Route mit
     * HERE-Dauer/Verkehr oder null (zu große Abweichung, OSRM-Fehler) — plus die Antwort der ersten,
     * via-freien OSRM-Anfrage, die der Fallback für die Spur-Anreicherung wiederverwendet (keine
     * Zusatzanfrage gegenüber früher).
     */
    internal suspend fun matchHereToOsm(here: Route, fetch: (String) -> String? = ::httpGet): Pair<Route?, String?> {
        if (here.geometry.size < 2) return null to null
        val hereCum = OsmRouteMatcher.cumulative(here.geometry)
        val actionsAlong = here.steps.map { hereCum[OsmRouteMatcher.nearestIndex(here.geometry, it.maneuver.location)] }
        var vias = emptyList<OsmRouteMatcher.Via>()
        // Stellen der HERE-Strecke, an denen OSRM keine Straße fand: dort bleibt OSM bei seinem eigenen Weg
        val toleratedAlong = mutableListOf<Double>()
        var plainBody: String? = null
        val startMs = System.currentTimeMillis()
        for (attempt in 0 until OsmRouteMatcher.MAX_REQUESTS) {
            if (attempt > 0 && System.currentTimeMillis() - startMs > OSM_MATCH_BUDGET_MS) {
                CrashLogger.log("RouteRepository: OSM-Anpassung Zeitbudget überschritten → HERE-Geometrie")
                return null to plainBody
            }
            if (attempt > 0) delay(1100)  // Demo-Server-Policy: max. 1 Anfrage/s
            val url = OsmRouteMatcher.osrmUrl(OSRM_BASE_URL, here.geometry, vias)
            var body = fetch(url)
            if (body == null && attempt == 0) {
                // Erste Anfrage ohne Antwort (Timeout): einmal sofort wiederholen, sonst HERE-Geometrie mit
                // englischen Instruktionen und ohne OSM-Spuren. Der Timeout selbst hält die 1-Anfrage/s-Policy ein.
                CrashLogger.log("RouteRepository: OSRM ohne Antwort nach ${System.currentTimeMillis() - startMs} ms — 1 Retry")
                body = fetch(url)
            }
            // "" = OSRM nicht erreichbar: Fallback holt keine Spuren nochmal (wieder bis 4 s)
            if (attempt == 0) plainBody = body ?: ""
            val noRoadAt = body?.let { OsmRouteMatcher.noSegmentIndex(it) }
            if (noRoadAt != null && noRoadAt in 1..vias.size) {
                toleratedAlong += vias[noRoadAt - 1].along
                vias = vias.filter { v -> toleratedAlong.none { kotlin.math.abs(it - v.along) <= OsmRouteMatcher.TOLERATED_AROUND_M } }
                CrashLogger.log("RouteRepository: OSM-Anpassung: Via $noRoadAt ohne passende Straße, Abschnitt hingenommen (${vias.size} Vias bleiben)")
                continue
            }
            val osm = body?.let { parseOsrmRoute(it) }
            if (osm == null || osm.geometry.size < 2) {
                CrashLogger.log("RouteRepository: OSM-Anpassung gescheitert (Anfrage ${attempt + 1}, ${vias.size} Vias): ${body?.take(150)} → HERE-Geometrie")
                TripRecorder.event("osmMatch", "fail", mapOf("attempt" to attempt + 1, "ms" to System.currentTimeMillis() - startMs, "noResponse" to (body == null)))
                return null to plainBody
            }
            val dev = OsmRouteMatcher.deviations(here.geometry, osm.geometry)
            val newVias = OsmRouteMatcher.viasForDeviations(here.geometry, dev, actionsAlong, toleratedAlong)
            if (newVias.isEmpty()) {
                val reason = OsmRouteMatcher.rejectReason(here, osm, toleratedAlong)
                if (reason != null) {
                    CrashLogger.log("RouteRepository: OSM-Anpassung verworfen ($reason, ${vias.size} Vias) → HERE-Geometrie")
                    return null to plainBody
                }
                TripRecorder.event("osmMatch", "ok", mapOf("attempt" to attempt + 1, "ms" to System.currentTimeMillis() - startMs, "vias" to vias.size))
                CrashLogger.log("RouteRepository: OSM-Anpassung ok nach ${attempt + 1} Anfrage(n), ${vias.size} Vias: " +
                    "${osm.geometry.size} Punkte, ${osm.steps.size} Steps, ${osm.distance.toInt()} m (HERE ${here.distance.toInt()} m)")
                return OsmRouteMatcher.merge(here, osm) to plainBody
            }
            vias = (vias + newVias).sortedBy { it.along }
            CrashLogger.log("RouteRepository: OSM weicht bis ${dev.max().toInt()} m von HERE ab → ${vias.size} Vias")
            if (vias.size > OsmRouteMatcher.MAX_VIAS) break
        }
        CrashLogger.log("RouteRepository: OSM-Anpassung nicht konvergiert (${vias.size} Vias) → HERE-Geometrie")
        return null to plainBody
    }

    /** GET, Body auch bei HTTP-Fehler (OSRM schickt dann JSON mit code/message). */
    private fun httpGet(url: String): String? = try {
        val request = Request.Builder().url(url).header("User-Agent", "DaLang Navigation App").build()
        osrmClient.newCall(request).execute().use { it.body?.string() }
    } catch (e: Exception) {
        CrashLogger.logError("RouteRepository", "OSRM request failed", e)
        null
    }

    /**
     * Reichert eine HERE-Route mit Lane-Daten von OSRM an.
     * HERE REST API liefert keine Lane-Daten, aber OSRM hat sie aus OSM turn:lanes Tags.
     */
    private suspend fun enrichRouteWithOsrmLanes(hereRoute: Route, from: LatLng, to: LatLng, osrmBody: String? = null): Route {
        try {
            // OSRM nur für Lane-Daten (Antwort aus matchHereToOsm wiederverwenden, sonst neu holen)
            val (osrmLanes, motorwaySegments) = osrmBody?.let { parseOsrmLaneData(it) } ?: getOsrmLaneData(from, to)
            if (osrmLanes.isEmpty() && motorwaySegments.isEmpty()) {
                CrashLogger.log("RouteRepository: No OSRM lane/road-class data available")
                return hereRoute
            }

            CrashLogger.log("RouteRepository: Enriching HERE route with ${osrmLanes.size} OSRM lane infos, ${motorwaySegments.size} motorway steps")

            // Lane-Daten per Manöver-Nähe, Straßentyp per Geometrie-Nähe (Mitte des HERE-Steps
            // liegt auf einem OSRM-Motorway-Step) zuordnen.
            val enrichedSteps = hereRoute.steps.map { step ->
                val nearestLaneInfo = findNearestLaneInfo(step.maneuver.location, osrmLanes)
                val mid = step.geometry.getOrNull(step.geometry.size / 2)
                val onMotorway = mid?.let { m -> motorwaySegments.any { seg -> distanceToPolyline(m, seg) < 40.0 } }
                step.copy(laneInfo = nearestLaneInfo ?: step.laneInfo, isMotorway = onMotorway)
            }

            return hereRoute.copy(steps = enrichedSteps)
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "Failed to enrich with OSRM lanes", e)
            return hereRoute
        }
    }

    /**
     * Holt nur Lane-Daten von OSRM (ohne die Route selbst zu verwenden)
     */
    private fun getOsrmLaneData(from: LatLng, to: LatLng): Pair<List<Pair<LatLng, LaneInfo>>, List<List<LatLng>>> {
        try {
            val url = "$OSRM_BASE_URL/route/v1/driving/${from.lng},${from.lat};${to.lng},${to.lat}" +
                    "?overview=false&geometries=geojson&steps=true"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "DaLang Navigation App")
                .build()

            val response = osrmClient.newCall(request).execute()
            val body = response.body?.string() ?: return emptyList<Pair<LatLng, LaneInfo>>() to emptyList()

            return parseOsrmLaneData(body)
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "OSRM lane fetch failed", e)
            return emptyList<Pair<LatLng, LaneInfo>>() to emptyList()
        }
    }

    /**
     * Parst nur die Lane-Daten aus OSRM Response (Location + LaneInfo Paare)
     */
    internal fun parseOsrmLaneData(json: String): Pair<List<Pair<LatLng, LaneInfo>>, List<List<LatLng>>> {
        val result = mutableListOf<Pair<LatLng, LaneInfo>>()
        val motorway = mutableListOf<List<LatLng>>()
        try {
            val obj = JSONObject(json)
            if (obj.getString("code") != "Ok") return result to motorway

            val routes = obj.getJSONArray("routes")
            if (routes.length() == 0) return result to motorway

            val route = routes.getJSONObject(0)
            val legs = route.getJSONArray("legs")

            for (legIdx in 0 until legs.length()) {
                val leg = legs.getJSONObject(legIdx)
                val steps = leg.getJSONArray("steps")

                for (stepIdx in 0 until steps.length()) {
                    val step = steps.getJSONObject(stepIdx)
                    if (isOsrmMotorwayStep(step)) {
                        step.optJSONObject("geometry")?.optJSONArray("coordinates")?.let { c ->
                            motorway.add((0 until c.length()).map { i ->
                                c.getJSONArray(i).let { LatLng(it.getDouble(1), it.getDouble(0)) }
                            })
                        }
                    }
                    // Spuren ALLER Intersections mit ihrem Ort sammeln (OSRM: lanes gelten für genau
                    // diese Kreuzung). Vorher: nur letzte Intersection, abgelegt unter dem Step-START
                    // -> Spuren landeten beim falschen Manöver.
                    val ints = step.optJSONArray("intersections") ?: continue
                    for (k in 0 until ints.length()) {
                        val inter = ints.getJSONObject(k)
                        val info = parseIntersectionLanes(inter) ?: continue
                        val loc = inter.getJSONArray("location").let { LatLng(it.getDouble(1), it.getDouble(0)) }
                        result.add(loc to info)
                    }
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "Parse OSRM lane data failed", e)
        }
        return result to motorway
    }

    /** OSRM-Car-Profil markiert motorway/motorway_link (OSM highway=*) in intersections[0].classes. */
    private fun isOsrmMotorwayStep(step: JSONObject): Boolean =
        step.optJSONArray("intersections")?.optJSONObject(0)?.let { isOsrmMotorwayIntersection(it) } ?: false

    /** classes = Klassen der Straße, die die Kreuzung verlässt (OSRM-Doku Intersection). */
    private fun isOsrmMotorwayIntersection(intersection: JSONObject): Boolean {
        val classes = intersection.optJSONArray("classes") ?: return false
        return (0 until classes.length()).any { classes.optString(it) == "motorway" }
    }

    private fun distanceToPolyline(p: LatLng, line: List<LatLng>): Double {
        if (line.size == 1) return p.distanceTo(line[0])
        return line.zipWithNext().minOfOrNull { (a, b) ->
            val dx = b.lng - a.lng; val dy = b.lat - a.lat
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq < 1e-12) 0.0 else (((p.lng - a.lng) * dx + (p.lat - a.lat) * dy) / lenSq).coerceIn(0.0, 1.0)
            p.distanceTo(LatLng(a.lat + t * dy, a.lng + t * dx))
        } ?: Double.MAX_VALUE
    }

    /**
     * Findet die nächste Lane-Info für eine gegebene Location (max 100m Abstand)
     */
    private fun findNearestLaneInfo(location: LatLng, laneData: List<Pair<LatLng, LaneInfo>>): LaneInfo? {
        val maxDistance = 100.0 // Meter
        return laneData
            .map { (loc, info) -> loc.distanceTo(location) to info }
            .filter { it.first < maxDistance }
            .minByOrNull { it.first }
            ?.second
    }

    /**
     * Holt Route mit Alternativen von HERE.
     * Gibt Pair zurück: (Hauptroute, Liste von Alternativ-Routen)
     */
    private suspend fun getRouteFromHereWithAlternatives(from: LatLng, to: LatLng, courseDeg: Float? = null): Pair<Route, List<Route>>? {
        try {
            val apiKey = HereConfig.getApiKey()

            // HERE Routing v8 API mit alternatives=3
            val url = "${HereConfig.ROUTING_BASE_URL}/routes" +
                    "?origin=${hereOrigin(from, courseDeg)}" +
                    "&destination=${to.lat},${to.lng}" +
                    "&transportMode=car" +
                    "&alternatives=3" +
                    "&return=polyline,actions,instructions,summary,typicalDuration,turnByTurnActions,routeLabels" +
                    "&spans=names,length,duration,speedLimit,maxSpeed,dynamicSpeedInfo" +
                    "&apiKey=$apiKey"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "DaLang Navigation App")
                .build()

            val response = client.newCall(request).execute()
            val body = response.body?.string()

            if (!response.isSuccessful || body == null) {
                CrashLogger.logError("RouteRepository", "HERE API error: ${response.code} - ${response.message}")
                return null
            }

            HereConfig.incrementUsage()

            return parseHereRoutesWithAlternatives(body, from)?.also { (main, alts) -> TripRecorder.hereRoutes(from, to, courseDeg, listOf(main) + alts) }
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "HERE routing with alternatives failed", e)
            return null
        }
    }

    /**
     * Parst HERE Response mit mehreren Routen.
     */
    internal fun parseHereRoutesWithAlternatives(json: String, origin: LatLng): Pair<Route, List<Route>>? {
        try {
            val obj = JSONObject(json)
            if (!obj.has("routes")) return null

            val routes = obj.getJSONArray("routes")
            if (routes.length() == 0) return null

            // Erste Route ist die Hauptroute
            val mainRoute = parseHereRouteFromJson(routes.getJSONObject(0), origin) ?: return null

            // Restliche Routen sind Alternativen
            val alternatives = mutableListOf<Route>()
            for (i in 1 until routes.length()) {
                val altRoute = parseHereRouteFromJson(routes.getJSONObject(i), origin)
                if (altRoute != null) {
                    alternatives.add(altRoute)
                }
            }

            CrashLogger.log("RouteRepository: Parsed ${alternatives.size} alternative routes")
            return mainRoute to alternatives
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "parseHereRoutesWithAlternatives failed", e)
            return null
        }
    }

    /** Vorschau-Alternativen gegenüber der (OSM-)Hauptroute, Filter in Metern: [RouteAlternatives.filterPreview]. */
    internal fun processAlternatives(mainRoute: Route, alternatives: List<Route>): List<AlternativeRoute> =
        RouteAlternatives.filterPreview(mainRoute, alternatives).also {
            CrashLogger.log("RouteRepository: ${it.size} alternatives after filter (raw=${alternatives.size})")
        }

    private suspend fun getRouteFromHere(from: LatLng, to: LatLng): Route? {
        val result = getRouteFromHereWithAlternatives(from, to)
        return result?.first
    }

    private fun parseHereRoute(json: String, origin: LatLng): Route? {
        try {
            val obj = JSONObject(json)

            // Check for error response
            if (obj.has("error")) {
                val error = obj.optString("error", "unknown")
                val errorDesc = obj.optString("error_description", "no description")
                CrashLogger.logError("RouteRepository", "HERE API error: $error - $errorDesc")
                return null
            }

            if (!obj.has("routes")) {
                CrashLogger.logError("RouteRepository", "HERE response has no 'routes' field")
                return null
            }

            val routes = obj.getJSONArray("routes")
            if (routes.length() == 0) {
                CrashLogger.logError("RouteRepository", "HERE returned 0 routes")
                return null
            }

            return parseHereRouteFromJson(routes.getJSONObject(0), origin)
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "Parse HERE route failed: ${e.javaClass.simpleName}: ${e.message}", e)
            return null
        }
    }

    /**
     * Parst ein einzelnes Route-Objekt aus HERE JSON.
     */
    private fun parseHereRouteFromJson(route: JSONObject, origin: LatLng): Route? {
        try {
            val sections = route.getJSONArray("sections")
            if (sections.length() == 0) {
                CrashLogger.logError("RouteRepository", "HERE route has 0 sections")
                return null
            }

            val section = sections.getJSONObject(0)
            val summary = section.getJSONObject("summary")

            val distance = summary.getDouble("length")
            val duration = summary.getDouble("duration").toDouble()
            val typicalDuration = summary.optDouble("typicalDuration", duration)

            // Geometrie dekodieren (HERE Flexible Polyline)
            val polyline = section.getString("polyline")
            val geometry = FlexiblePolyline.decode(polyline)

            CrashLogger.log("RouteRepository: HERE route with ${geometry.size} points")

            // Actions/Instructions parsen
            val steps = mutableListOf<RouteStep>()
            val actions = section.optJSONArray("actions")
            val roads = hereRoadNames(section, actions?.length() ?: 0)

            if (actions != null) {
                for (i in 0 until actions.length()) {
                    val action = actions.getJSONObject(i)
                    val actionType = action.getString("action")
                    // Straßenname statt englischer HERE-Instruktion ("Turn right onto …" verwirft toGermanInstruction),
                    // damit auch ohne OSM-Abgleich "Rechts abbiegen auf <Straße>" kommt
                    val instruction = roads[i] ?: action.optString("instruction", "")
                    val actionDuration = action.optDouble("duration", 0.0)
                    val actionLength = action.optDouble("length", 0.0)

                    // Position aus offset ermitteln
                    val offset = action.optInt("offset", 0)
                    val location = if (offset < geometry.size) geometry[offset] else geometry.firstOrNull() ?: continue

                    // HERE action types zu OSRM-kompatiblen Typen mappen
                    val (maneuverType, modifier) = mapHereAction(actionType, action.optString("direction", ""))

                    // Kreisverkehr-Ausfahrt extrahieren (HERE liefert "roundaboutExitNumber")
                    val exitNumber = if (actionType in listOf("roundaboutEnter", "roundaboutExit")) {
                        action.optInt("roundaboutExitNumber", 0).takeIf { it > 0 }
                    } else null

                    // Geometrie-Segment fuer diesen Schritt
                    val nextOffset = if (i < actions.length() - 1) {
                        actions.getJSONObject(i + 1).optInt("offset", geometry.size)
                    } else {
                        geometry.size
                    }
                    val stepGeometry = geometry.subList(
                        offset.coerceIn(0, geometry.size),
                        nextOffset.coerceIn(0, geometry.size)
                    )

                    steps.add(
                        RouteStep(
                            instruction = instruction,
                            distance = actionLength,
                            duration = actionDuration,
                            maneuver = Maneuver(
                                type = maneuverType,
                                modifier = modifier,
                                location = location,
                                exit = exitNumber
                            ),
                            geometry = stepGeometry,
                            laneInfo = null  // Lane guidance nur im HERE SDK verfügbar, nicht REST API
                        )
                    )
                }
            }

            // Falls keine Actions, einen generischen Schritt erstellen
            if (steps.isEmpty() && geometry.isNotEmpty()) {
                steps.add(
                    RouteStep(
                        instruction = "Route folgen",
                        distance = distance,
                        duration = duration,
                        maneuver = Maneuver(
                            type = "depart",
                            modifier = null,
                            location = geometry.first()
                        ),
                        geometry = geometry
                    )
                )
            }

            // Traffic-Segmente aus spans parsen
            val trafficSegments = parseTrafficSpans(section, geometry.lastIndex)

            // routeLabels (Routen-Ebene): [{label_type, name: {value, language}}], max. 2 je Route
            val labels = route.optJSONArray("routeLabels")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val l = arr.optJSONObject(i) ?: return@mapNotNull null
                    (l.optJSONObject("name") ?: l.optJSONObject("routeNumber"))?.optString("value")?.takeIf { it.isNotBlank() }
                }
            } ?: emptyList()

            return Route(
                distance = distance,
                duration = duration,
                geometry = geometry,
                steps = steps,
                hasTrafficData = trafficSegments.isNotEmpty(),
                typicalDuration = typicalDuration,
                trafficSegments = trafficSegments,
                labels = labels
            )
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "Parse HERE route failed: ${e.javaClass.simpleName}: ${e.message}", e)
            return null
        }
    }

    /**
     * Straßenname je Eintrag von `actions` aus `turnByTurnActions` (return=turnByTurnActions): nextRoad.name bzw. .number
     * ([{value, language}], beste Sprache zuerst — https://docs.here.com/routing/docs/routing-v8-action), bei arrive currentRoad.
     * Zuordnung über offset, sonst über den Index bei gleicher Länge; null = keiner.
     */
    internal fun hereRoadNames(section: JSONObject, n: Int): List<String?> {
        val tbt = section.optJSONArray("turnByTurnActions") ?: return List(n) { null }
        val actions = section.optJSONArray("actions")
        fun first(arr: org.json.JSONArray?) = arr?.optJSONObject(0)?.optString("value")?.takeIf { it.isNotBlank() }
        fun name(o: JSONObject) = (o.optJSONObject("nextRoad") ?: o.optJSONObject("currentRoad").takeIf { o.optString("action") == "arrive" })
            ?.let { first(it.optJSONArray("name")) ?: first(it.optJSONArray("number")) }
        val entries = (0 until tbt.length()).mapNotNull { tbt.optJSONObject(it) }
        val byOffset = entries.filter { it.has("offset") }.associate { it.optInt("offset") to name(it) }
        return List(n) { i ->
            val a = actions?.optJSONObject(i)
            a?.takeIf { it.has("offset") }?.let { byOffset[it.optInt("offset")] }
                ?: entries.getOrNull(i)?.takeIf { entries.size == n }?.let { name(it) }
        }
    }

    private fun mapHereAction(action: String, direction: String): Pair<String, String?> {
        return when (action) {
            "depart" -> "depart" to null
            "arrive" -> "arrive" to null
            "turn" -> when (direction) {
                "left" -> "turn" to "left"
                "slightlyLeft" -> "turn" to "slight left"
                "sharpLeft" -> "turn" to "sharp left"
                "right" -> "turn" to "right"
                "slightlyRight" -> "turn" to "slight right"
                "sharpRight" -> "turn" to "sharp right"
                "uTurnLeft", "uTurnRight" -> "turn" to "uturn"
                else -> "turn" to direction
            }
            "uTurn" -> "turn" to "uturn"  // falls HERE die Wende als eigene Action liefert
            "continue" -> "continue" to null
            "roundaboutEnter" -> "roundabout" to null
            "roundaboutExit" -> "exit roundabout" to null
            "ramp" -> "on ramp" to direction
            // HERE "keep" = Spur halten an Kreuz/Gabelung, "exit" = Ausfahrt. Bisher unbekannt ->
            // modifier null -> als irrelevant übersprungen: keine Ansage an Autobahnkreuzen/Ausfahrten.
            "keep" -> "fork" to when (direction) { "left" -> "left"; "right" -> "right"; else -> null }
            "exit" -> "off ramp" to when (direction) { "left" -> "slight left"; else -> "slight right" }
            "merge" -> "merge" to direction
            "highway" -> "new name" to null
            else -> action to null
        }
    }

    /**
     * Parst Traffic-Segmente aus HERE spans.
     * HERE liefert dynamicSpeedInfo mit trafficSpeed, baseSpeed, jamFactor etc.
     */
    private fun parseTrafficSpans(section: JSONObject, lastIndex: Int): List<TrafficSegment> {
        val segments = mutableListOf<TrafficSegment>()
        try {
            val spans = section.optJSONArray("spans") ?: return emptyList()

            for (i in 0 until spans.length()) {
                val span = spans.getJSONObject(i)
                val offset = span.optInt("offset", 0)

                // Nächsten Span-Offset ermitteln oder Ende der Geometrie
                val nextOffset = if (i < spans.length() - 1) {
                    spans.getJSONObject(i + 1).optInt("offset", offset + 1)
                } else {
                    lastIndex.coerceAtLeast(offset + 1)  // der letzte Span reicht bis ans Ende der Linie
                }

                // dynamicSpeedInfo enthält Traffic-Daten
                val dynamicSpeed = span.optJSONObject("dynamicSpeedInfo")
                if (dynamicSpeed != null) {
                    val trafficSpeed = dynamicSpeed.optDouble("trafficSpeed", -1.0)
                    val baseSpeed = dynamicSpeed.optDouble("baseSpeed", -1.0)
                    val jamFactor = dynamicSpeed.optDouble("jamFactor", -1.0)

                    val level = when {
                        jamFactor >= 0 -> jamFactorToLevel(jamFactor)
                        trafficSpeed > 0 && baseSpeed > 0 -> speedRatioToLevel(trafficSpeed / baseSpeed)
                        else -> TrafficLevel.GREEN  // Default: frei
                    }

                    // Fahrzeit aus dem Tempo mit Verkehr, Zeitverlust gegenüber dem Tempo ohne: beides aus derselben
                    // Angabe wie die Einstufung, damit Farbe, Breite und Minuten zusammenpassen
                    val lengthM = span.optDouble("length", 0.0)
                    val durationS = if (trafficSpeed > 0) lengthM / trafficSpeed else span.optDouble("duration", 0.0)
                    val delayS = if (trafficSpeed > 0 && baseSpeed > 0) (durationS - lengthM / baseSpeed).coerceAtLeast(0.0) else 0.0
                    segments.add(TrafficSegment(offset, nextOffset, level, durationS, delayS))
                }
            }

            // Benachbarte Segmente mit gleicher Farbe zusammenfassen
            return mergeTrafficSegments(segments)
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "parseTrafficSpans failed", e)
            return emptyList()
        }
    }

    private fun jamFactorToLevel(jamFactor: Double): TrafficLevel {
        return when {
            jamFactor <= 3.0 -> TrafficLevel.GREEN   // Frei fließend
            jamFactor <= 6.0 -> TrafficLevel.YELLOW  // Leicht verlangsamt
            jamFactor <= 8.0 -> TrafficLevel.ORANGE  // Zähfließend
            else -> TrafficLevel.RED                  // Stau
        }
    }

    private fun speedRatioToLevel(ratio: Double): TrafficLevel {
        return when {
            ratio >= 0.8 -> TrafficLevel.GREEN   // >= 80% der Normalgeschwindigkeit
            ratio >= 0.5 -> TrafficLevel.YELLOW  // 50-80%
            ratio >= 0.25 -> TrafficLevel.ORANGE // 25-50%
            else -> TrafficLevel.RED              // < 25%
        }
    }

    private fun mergeTrafficSegments(segments: List<TrafficSegment>): List<TrafficSegment> {
        if (segments.isEmpty()) return emptyList()

        val merged = mutableListOf<TrafficSegment>()
        var current = segments.first()

        for (i in 1 until segments.size) {
            val next = segments[i]
            if (next.level == current.level && next.startIndex == current.endIndex) {
                // Zusammenfassen
                current = current.copy(endIndex = next.endIndex, durationS = current.durationS + next.durationS, delayS = current.delayS + next.delayS)
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)

        return merged
    }

    /**
     * HERE-Origin mit Fahrtrichtung: ohne Kurs plant HERE beim Recalc gern ab der Gegenrichtung (die neue Route
     * beginnt dann mit einer Wende). HERE Routing v8: `origin=lat,lng;course=<int>`,
     * "angle counted clockwise, 0 is north and 90 is east" — https://docs.here.com/routing/docs/routing-v8-gps-waypoints
     * (Recalc-Beispiel mit course: https://docs.here.com/routing/docs/routing-v8-adjust-route-after-deviation).
     */
    internal fun hereOrigin(from: LatLng, courseDeg: Float?): String =
        "${from.lat},${from.lng}" + (courseDeg?.let { ";course=${Math.round(it).mod(360)}" } ?: "")

    /**
     * OSRM-Fallback analog: `bearings={value},{range};…` je Koordinate, "integer 0 .. 360,integer 0 .. 180",
     * leeres Element = Default (Ziel) — https://project-osrm.org/docs/v5.24.0/api/#general-options
     */
    internal fun osrmRouteUrl(from: LatLng, to: LatLng, courseDeg: Float?): String =
        "$OSRM_BASE_URL/route/v1/driving/${from.lng},${from.lat};${to.lng},${to.lat}" +
            "?overview=full&geometries=geojson&steps=true&annotations=true" +
            (courseDeg?.let { "&bearings=${Math.round(it).mod(360)},$OSRM_BEARING_RANGE_DEG;" } ?: "")

    private suspend fun getRouteFromOsrm(from: LatLng, to: LatLng, courseDeg: Float? = null): Route? {
        try {
            val url = osrmRouteUrl(from, to, courseDeg)

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "DaLang Navigation App")
                .build()

            val response = client.newCall(request).execute()
            val body = response.body?.string() ?: return null

            return parseOsrmRoute(body)
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "OSRM routing failed", e)
            return null
        }
    }

    internal fun parseOsrmRoute(json: String): Route? = parseOsrmRoutes(json, 1)?.firstOrNull()

    /** Bis zu [max] Routen der Antwort (mit alternatives=true mehrere: FOSSGIS Rad/Fuß); null = Fehlerantwort oder keine Route. */
    internal fun parseOsrmRoutes(json: String, max: Int = Int.MAX_VALUE): List<Route>? {
        try {
            val obj = JSONObject(json)
            if (obj.getString("code") != "Ok") return null

            val routes = obj.getJSONArray("routes")
            if (routes.length() == 0) return null

            val hasClasses = json.contains("\"classes\"")
            return (0 until minOf(routes.length(), max)).map { parseOsrmRouteObject(routes.getJSONObject(it), hasClasses) }
        } catch (e: Exception) {
            CrashLogger.logError("RouteRepository", "Parse OSRM route failed", e)
            return null
        }
    }

    private fun parseOsrmRouteObject(route: JSONObject, hasClasses: Boolean): Route {
            val distance = route.getDouble("distance")
            val duration = route.getDouble("duration")

            // Geometrie parsen
            val geometryObj = route.getJSONObject("geometry")
            val coordinates = geometryObj.getJSONArray("coordinates")
            val geometry = mutableListOf<LatLng>()
            for (i in 0 until coordinates.length()) {
                val coord = coordinates.getJSONArray(i)
                geometry.add(LatLng(coord.getDouble(1), coord.getDouble(0)))
            }

            // Schritte parsen. router.project-osrm.org liefert (Stand 2026-11) überhaupt keine
            // intersection-classes → Straßentyp dann unbekannt (null) statt "keine Autobahn".
            val legs = route.getJSONArray("legs")
            val steps = mutableListOf<RouteStep>()

            for (legIdx in 0 until legs.length()) {
                val leg = legs.getJSONObject(legIdx)
                val legSteps = leg.getJSONArray("steps")

                var lanesForNextManeuver: LaneInfo? = null  // Lanes kurz vor dem Step-Ende gelten fürs nächste Manöver
                for (stepIdx in 0 until legSteps.length()) {
                    val (parts, carry) = parseOsrmStep(legSteps.getJSONObject(stepIdx), lanesForNextManeuver, hasClasses)
                    steps += parts
                    lanesForNextManeuver = carry
                }
            }

            return Route(
                distance = distance,
                duration = duration,
                geometry = geometry,
                steps = preferLanesForNext(steps),
                hasTrafficData = false
            )
    }

    /** Spuren an EINER OSRM-Intersection (gelten laut OSRM-Doku für genau diese Kreuzung). */
    private fun parseIntersectionLanes(intersection: JSONObject): LaneInfo? {
        val lanesArray = intersection.optJSONArray("lanes") ?: return null
        if (lanesArray.length() == 0) return null
        val lanes = mutableListOf<Lane>()
        var recommendedIndex = -1
        for (j in 0 until lanesArray.length()) {
            val laneObj = lanesArray.getJSONObject(j)
            val isValid = laneObj.optBoolean("valid", false)
            // indications: ALLE Richtungen pro Spur, z.B. ["straight", "right"]
            val indications = laneObj.optJSONArray("indications")
            val directions = if (indications != null && indications.length() > 0) {
                (0 until indications.length()).map { idx -> mapOsrmLaneDirection(indications.getString(idx)) }
            } else {
                listOf("straight")
            }
            if (isValid && recommendedIndex == -1) recommendedIndex = j
            lanes.add(Lane(directions = directions, isRecommended = isValid))
        }
        return LaneInfo(lanes = lanes, recommendedLaneIndex = recommendedIndex)
    }

    /**
     * Ein OSRM-Step → ein oder mehrere RouteSteps. OSRM unterdrückt "geradeaus weiter" an
     * Spuraufteilungen (Autobahnkreuz, Gabelung) — dort fehlt sonst die
     * Spuranzeige. Solche Intersections werden zu eigenen "fork"-Steps mit ihren Spuren.
     * Rückgabe: (Steps, Spuren der letzten Spur-Kreuzung <= 200 m vor Step-Ende fürs nächste Manöver).
     */
    private fun parseOsrmStep(step: JSONObject, lanesBefore: LaneInfo?, hasClasses: Boolean): Pair<List<RouteStep>, LaneInfo?> {
        val maneuverObj = step.getJSONObject("maneuver")
        val rawType = maneuverObj.getString("type")
        val (type, modifier) = normalizeOsrmManeuver(rawType, maneuverObj.optString("modifier", null))
        // Kreisverkehr-Ausfahrt extrahieren (OSRM liefert "exit" bei roundabout/rotary)
        val exitNumber = if (rawType in listOf("roundabout", "rotary", "exit roundabout", "exit rotary")) {
            maneuverObj.optInt("exit", 0).takeIf { it > 0 }
        } else null
        val geometry = step.getJSONObject("geometry").getJSONArray("coordinates").let { c ->
            (0 until c.length()).map { c.getJSONArray(it).toLatLng() }
        }
        val ints = step.optJSONArray("intersections")
        val inter = (0 until (ints?.length() ?: 0)).map { ints!!.getJSONObject(it) }
        val name = step.optString("name", "")
        val ref = step.optString("ref", "")
        fun motorway(i: JSONObject?) = if (hasClasses) i?.let { isOsrmMotorwayIntersection(it) } ?: false else null

        // Spuraufteilungen innerhalb des Steps (k >= 1; k = 0 ist das Manöver selbst)
        data class Split(val k: Int, val loc: LatLng, val lanes: LaneInfo, val side: String, val geomIdx: Int)
        val splits = mutableListOf<Split>()
        var searchFrom = 0
        for (k in 1 until inter.size) {
            val lanes = parseIntersectionLanes(inter[k]) ?: continue
            val side = laneForkSide(lanes) ?: continue
            val loc = inter[k].getJSONArray("location").toLatLng()
            // gleiche Aufteilung an direkt aufeinanderfolgenden Knoten nur einmal
            val prev = splits.lastOrNull()
            if (prev != null && prev.lanes.lanes.size == lanes.lanes.size && prev.loc.distanceTo(loc) < 150.0) continue
            val gi = (searchFrom until geometry.size).minByOrNull { geometry[it].distanceTo(loc) } ?: continue
            if (gi == 0 || gi >= geometry.size - 1) continue
            searchFrom = gi
            splits += Split(k, loc, lanes, side, gi)
        }

        val cuts = listOf(0) + splits.map { it.geomIdx } + listOf(geometry.size - 1)
        val cum = OsmRouteMatcher.cumulative(geometry)
        val total = cum.lastOrNull() ?: 0.0
        val stepDistance = step.getDouble("distance")
        val stepDuration = step.getDouble("duration")
        val parts = (0 until cuts.size - 1).map { p ->
            val share = if (total > 0) (cum[cuts[p + 1]] - cum[cuts[p]]) / total else if (p == 0) 1.0 else 0.0
            val partGeom = geometry.subList(cuts[p], cuts[p + 1] + 1)
            if (p == 0) {
                RouteStep(
                    instruction = name,
                    distance = stepDistance * share,
                    duration = stepDuration * share,
                    maneuver = Maneuver(type, modifier, maneuverObj.getJSONArray("location").toLatLng(), exitNumber),
                    geometry = partGeom,
                    // Lane-Info aus intersections[0] = Kreuzung des Manövers (OSM turn:lanes)
                    laneInfo = inter.firstOrNull()?.let { parseIntersectionLanes(it) } ?: lanesBefore,
                    isMotorway = motorway(inter.firstOrNull()),
                    sign = signLine(ref, step.optString("destinations", ""), name),
                    ref = roadRef(ref, step.optString("destinations", ""))
                )
            } else {
                val s = splits[p - 1]
                CrashLogger.log("RouteRepository: Spuraufteilung als fork ${s.side} auf '$name' @ ${s.loc.lat},${s.loc.lng}: " +
                    s.lanes.lanes.joinToString("|") { it.directions.joinToString("+") + if (it.isRecommended) "*" else "" })
                RouteStep(
                    instruction = name,
                    distance = stepDistance * share,
                    duration = stepDuration * share,
                    maneuver = Maneuver("fork", s.side, s.loc),
                    geometry = partGeom,
                    laneInfo = s.lanes,
                    isMotorway = motorway(inter[s.k]),
                    sign = signLine(ref, "", name),  // man bleibt auf derselben Straße: nur deren Nummer
                    ref = roadRef(ref, "")
                )
            }
        }

        // Nur Zwischenkreuzungen (nicht das eigene Manöver: sonst erschienen z. B. Ausfahrt-Spuren
        // nochmal am Rampenende) und nur aussagekräftige Spuren (nicht alle empfohlen: sonst
        // lauter Geradeaus-Spuren vor einem Rechtsabbiegen)
        val end = geometry.lastOrNull()
        val carry = (inter.size - 1 downTo 1)
            .firstNotNullOfOrNull { k -> parseIntersectionLanes(inter[k])?.let { inter[k] to it } }
            ?.takeIf { (i, lanes) ->
                lanes.lanes.any { !it.isRecommended } &&
                    end != null && i.getJSONArray("location").toLatLng().distanceTo(end) <= 200.0
            }
            ?.second
        return parts to carry
    }

    /**
     * Spuren, an denen sich die Fahrbahn aufteilt (>= 2 nicht empfohlene Spuren, die nur geradeaus/
     * leicht abzweigen — keine Abbiegespuren einer Stadtkreuzung) und die empfohlenen Spuren
     * zusammenhängend links oder rechts liegen → "left"/"right" (wie HERE "keep"), sonst null.
     */
    private fun laneForkSide(info: LaneInfo): String? {
        val rec = info.lanes.map { it.isRecommended }
        val notRec = info.lanes.filter { !it.isRecommended }
        if (notRec.size < 2 || notRec.size == info.lanes.size) return null
        if (notRec.any { lane -> lane.directions.any { it !in setOf("straight", "slightLeft", "slightRight") } }) return null
        val first = rec.indexOf(true)
        val last = rec.lastIndexOf(true)
        if ((first..last).any { !rec[it] }) return null
        return when {
            first == 0 -> "left"
            last == rec.lastIndex -> "right"
            else -> null
        }
    }

    /**
     * OSRM-Manöver auf die Typen abbilden, die NavigationState/NavigationPanel kennen
     * (dort aus der HERE-Zeit: fork nur left/right, "end of road"/"continue left" unbekannt).
     */
    private fun normalizeOsrmManeuver(type: String, modifier: String?): Pair<String, String?> = when {
        type == "fork" -> "fork" to when {
            modifier?.contains("left") == true -> "left"
            modifier?.contains("right") == true -> "right"
            else -> modifier
        }
        // "roundabout turn" = Mini-Kreisel, laut OSRM-Doku wie normales Abbiegen zu behandeln
        type == "end of road" || type == "roundabout turn" -> "turn" to modifier
        // "turn straight" = geradeaus über Kreuzung mit Namenswechsel — kein "Abbiegen" ansagen
        type == "turn" && modifier == "straight" -> "continue" to modifier
        // "continue" mit echter Richtung = abbiegen, um auf derselben Straße zu bleiben
        type == "continue" && modifier != null && modifier != "straight" && !modifier.startsWith("slight") -> "turn" to modifier
        else -> type to modifier
    }

    private fun org.json.JSONArray.toLatLng() = LatLng(getDouble(1), getDouble(0))

    /**
     * Konvertiert OSRM Lane-Richtungen zu unseren internen Namen
     */
    private fun mapOsrmLaneDirection(osrmDirection: String): String {
        // OSRM liefert laut Doku und real "slight right", "sharp left" (Leerzeichen) — die alten
        // Schlüssel mit "_" griffen nie, NavigationPanel zeigte dafür das Geradeaus-Icon.
        return when (osrmDirection.replace(' ', '_')) {
            "left" -> "left"
            "slight_left" -> "slightLeft"
            "sharp_left" -> "sharpLeft"
            "right" -> "right"
            "slight_right" -> "slightRight"
            "sharp_right" -> "sharpRight"
            "straight" -> "straight"
            "uturn" -> "uTurn"
            "merge_to_left" -> "mergeLeft"
            "merge_to_right" -> "mergeRight"
            "none" -> "straight"  // Keine Markierung = geradeaus
            else -> osrmDirection
        }
    }

    companion object {
        private const val OSRM_BASE_URL = "https://router.project-osrm.org"
        private const val OSM_MATCH_BUDGET_MS = 5_000L  // danach sofort HERE-Geometrie zeigen
        private const val OSRM_BEARING_RANGE_DEG = 60     // Kurs ± so viel: Kurve/Kreuzung, GPS-Kursrauschen
        // Rad/Fuß-Vorschau: Alternative ab 300 m abweichendem Stück (= kleinstes Segment, das divergingSegments kennt;
        // die 1 km der Auto-Vorschau erreicht eine Stadtstrecke nie) und auch, wenn sie gleich am Start abzweigt.
        private const val SLOW_MIN_DIVERGING_M = 300.0
        private const val MODE_REQUEST_GAP_MS = 1_100L
    }
}
