package de.dalang.nav.navigation

import de.dalang.nav.util.GeoUtils
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.abs

/** Was geroutet wird: Verkehrsmittel + (beim Rad) Profil. ÖPNV hat keines (eigene Datenschicht). */
enum class RoutingProfile(val mode: TravelMode) {
    CAR(TravelMode.CAR),
    BIKE_BALANCED(TravelMode.BIKE),
    BIKE_FASTEST(TravelMode.BIKE),
    WALK(TravelMode.WALK);

    companion object {
        fun of(mode: TravelMode, bike: BikeProfile): RoutingProfile? = when (mode) {
            TravelMode.CAR -> CAR
            TravelMode.BIKE -> if (bike == BikeProfile.FASTEST) BIKE_FASTEST else BIKE_BALANCED
            TravelMode.WALK -> WALK
            TravelMode.TRANSIT -> null
        }
    }
}

/**
 * Routing-Dienst eines Rad-/Fuß-Profils: baut die Anfrage (GET) und liest die Antwort. Kein HERE, kein OSM-Abgleich,
 * keine Verkehrsdaten — [RouteRepository] holt nur [url] und reicht den Body an [parse].
 */
interface ModeRouter {
    /** Kurzname für Log und Fahrtenschreiber (Event routeSource). */
    val source: String
    /** Zusätzliche Request-Header (neben dem User-Agent). */
    val headers: Map<String, String> get() = emptyMap()
    /** @param courseDeg Fahrtrichtung am Start oder null; nur Dienste/Profile, bei denen das sinnvoll ist, werten sie aus. */
    fun url(from: LatLng, to: LatLng, courseDeg: Float? = null): String
    /** Hauptroute zuerst, dann die Alternativen des Dienstes; null = keine Route / Fehlerantwort. */
    fun parse(body: String): List<Route>?
}

/**
 * OSRM-Instanz mit Rad-/Fußprofil (FOSSGIS), gleiches Antwortformat wie der Auto-OSRM: [parseOsrm] = Parser des Repositories.
 * [speedMs]: Dauer nicht vom Dienst übernehmen, sondern aus der Distanz rechnen — routed-bike bewertete (11/2026)
 * Radwege mit Autotempo.
 */
class OsrmModeRouter(
    override val source: String,
    private val baseUrl: String,
    private val parseOsrm: (String) -> List<Route>?,
    private val speedMs: Double? = null
) : ModeRouter {
    // Profil steckt bei FOSSGIS im Pfad (routed-bike/routed-foot); das Segment "driving" ist dort ohne Bedeutung.
    // Ohne Kurs: nur Rückfall (Rad) bzw. zu Fuß.
    override fun url(from: LatLng, to: LatLng, courseDeg: Float?) =
        "$baseUrl/route/v1/driving/${from.lng},${from.lat};${to.lng},${to.lat}?overview=full&geometries=geojson&steps=true&alternatives=true"

    override fun parse(body: String): List<Route>? {
        val routes = parseOsrm(body)
        if (speedMs == null) return routes
        return routes?.map { r -> r.copy(duration = r.distance / speedMs, steps = r.steps.map { it.copy(duration = it.distance / speedMs) }) }
    }
}

/**
 * Valhalla (FOSSGIS-Instanz) für Rad und Fuß. Mit `format=osrm` + `shape_format=geojson` antwortet Valhalla im
 * OSRM-Format — derselbe Parser, auch für die Alternativen (`alternates`) und für Fehler
 * (HTTP 400 mit `code` ≠ "Ok"). [costingOptions]: Inhalt von `costing_options.<costing>`,
 * https://valhalla.github.io/valhalla/api/turn-by-turn/api-reference/#bicycle-costing-options
 *
 * Rad in Fahrt: der Kurs geht als `heading` (+ `heading_tolerance` 60°) an den Startpunkt, damit eine Neuberechnung nicht
 * gegen die Fahrtrichtung beginnt. Gegen den Dienst geprüft (11/2026): mit einem Kurs entgegen der kürzesten Route
 * beginnt die Antwort in Kursrichtung und nimmt dafür den längeren Weg.
 *
 * Zu Fuß nur für die Neuberechnung bei stabiler Gehrichtung ([RouteRepository.getWalkRoutes], Kurs aus der Bewegung —
 * der GPS-Kurs taugt dort nicht). Mit `pedestrian` gilt dasselbe, und zwar für ALLE Routen der Antwort: sie beginnen
 * dann in dieser Richtung, der kürzere Weg zurück fehlt. Wirkungslos, wo der Dienst die Gegenrichtung für Fußgänger
 * gesperrt hält — die Antwort ist dann mit und ohne Kurs dieselbe; deshalb fragt [RouteRepository.getWalkRoutes]
 * dann einen zweiten Dienst.
 */
class ValhallaModeRouter(
    override val source: String,
    private val costing: String,
    private val costingOptions: Map<String, Any>,
    private val parseOsrm: (String) -> List<Route>?,
    /** Server ohne Pfad ([normalizeValhallaBaseUrl]); in den Einstellungen änderbar, Standard FOSSGIS. */
    private val baseUrl: String = VALHALLA_BASE_URL
) : ModeRouter {
    // Das Valhalla-README bittet App-Herausgeber um einen identifizierenden Header (github.com/valhalla/valhalla#demo-server)
    override val headers get() = mapOf("X-Client-Id" to "dalang")

    override fun url(from: LatLng, to: LatLng, courseDeg: Float?): String {
        val start = JSONObject().put("lat", from.lat).put("lon", from.lng)
        if (courseDeg != null) start.put("heading", Math.round(courseDeg).mod(360)).put("heading_tolerance", 60)
        val json = JSONObject()
            .put("locations", JSONArray().put(start).put(JSONObject().put("lat", to.lat).put("lon", to.lng)))
            .put("costing", costing)
            .put("costing_options", JSONObject().put(costing, JSONObject(costingOptions)))
            .put("format", "osrm").put("shape_format", "geojson")
            .put("banner_instructions", false).put("voice_instructions", false)
            .put("directions_options", JSONObject().put("language", "de-DE").put("units", "kilometers"))
            .put("alternates", 2)
        return "$baseUrl/route?json=" + URLEncoder.encode(json.toString(), "UTF-8")
    }

    override fun parse(body: String) = parseOsrm(body)
}

const val FOSSGIS_BASE_URL = "https://routing.openstreetmap.de"
const val VALHALLA_BASE_URL = "https://valhalla1.openstreetmap.de"

/**
 * Eingabe „Routing-Server (Rad/Fuß)“ prüfen: nur https, mit Hostname, ohne Pfad, Abfrage oder Anker (die App hängt
 * `/route` selbst an). Liefert die Basis-Adresse ohne Schrägstrich am Ende oder null = ungültig. Zugangsdaten
 * (`user:pass@`) bleiben erhalten — sie gehen als Basic-Auth an den Server und dürfen nie in Logs: dafür [urlHost].
 */
fun normalizeValhallaBaseUrl(input: String?): String? {
    val url = input?.trim()?.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.encodedPath != "/" || url.query != null || url.fragment != null) return null
    // Tippfehler wie "https://valhalla" (ohne Punkt) oder "https://.de" nicht annehmen; IP-Adressen schon
    if ('.' !in url.host && ':' !in url.host || url.host.startsWith(".") || url.host.endsWith(".")) return null
    return url.toString().trimEnd('/')
}

/** Nur der Hostname einer Adresse — das Einzige, was von einem eingestellten Server in Logs, Debug-Reports und Fahrtenschreiber steht. */
fun urlHost(url: String): String = url.toHttpUrlOrNull()?.host ?: "?"

/**
 * So weit entlang der Route entscheidet sich, ob sie in Gehrichtung beginnt ([startsAlong]): rund eine halbe Minute
 * Gehen — länger als ein Haken zum nächsten Weg oder über die Straße, kürzer als ein Häuserblock.
 */
const val START_ALONG_M = 50.0

/**
 * Beginnt die Route in Richtung [courseDeg]? Es zählt der Nettofortschritt über ihre ersten [START_ALONG_M] (Weg, nicht
 * Luftlinie): der Punkt dort liegt vom Start aus höchstens 90° neben der Gehrichtung. Die ersten Meter allein sagen das
 * nicht — eine Route kann ein kurzes Stück geradeaus beginnen und dann kehrtmachen, oder mit einem Haken beginnen und
 * doch nach vorn führen. Ohne Richtung (Route ohne Länge): ja.
 */
fun Route.startsAlong(courseDeg: Float): Boolean {
    val a = geometry.firstOrNull() ?: return true
    var left = START_ALONG_M
    var b = a
    for (p in geometry) {
        val seg = b.distanceTo(p)
        if (seg >= left && seg > 0) { b = LatLng(b.lat + (p.lat - b.lat) * left / seg, b.lng + (p.lng - b.lng) * left / seg); break }
        left -= seg
        b = p
    }
    if (a.distanceTo(b) < 0.5) return true
    val d = abs(GeoUtils.calculateBearing(a.lat, a.lng, b.lat, b.lng) - courseDeg) % 360
    return (if (d > 180) 360 - d else d) <= 90
}

/**
 * Folgt man der Route dort, wo die Führung einen auf ihr verortet ([RouteProgress.bearingDeg])? Nicht, wenn die stabile
 * Gehrichtung [courseDeg] quer oder entgegen liegt: eine Route, die hinter einem beginnt und gleich abbiegt, rastet auf
 * dem Querstück ein — ihre Abbiegungen sagt man dann nicht an. Ohne Gehrichtung (Stand, Ecke): ja.
 */
fun followsRoute(courseDeg: Double?, routeBearingDeg: Float): Boolean {
    val d = abs((courseDeg ?: return true) - routeBearingDeg) % 360
    return (if (d > 180) 360 - d else d) <= 60
}

/**
 * Zu Fuß neu berechnen, ohne im Kreis zu führen: kennt der Dienst den Weg nicht, den man geht, käme sonst
 * immer wieder eine neue Route zurück gegen die Gehrichtung. Je Führung (Fuß-Modus) bzw.
 * Fußweg (ÖPNV) eine Instanz; [choose] bekommt die Antwort von [RouteRepository.getWalkRoutes] und die stabile Gehrichtung
 * ([MovementCourse.courseDeg], null = keine: Stand, Ecke).
 *
 * - Beginnt die beste Route in Gehrichtung: sie. Ohne Gehrichtung auch — außer nach einer Rückführ-Route (dann null).
 * - Sonst die kürzeste, die in Gehrichtung beginnt, wenn sie höchstens [FORWARD_MAX_FACTOR] so lang ist — wer schon
 *   einmal an einer Rückführ-Route vorbeigelaufen ist, bekommt sie auch länger.
 * - Sonst führt alles zurück: die beste Route einmal übernehmen (wer eine Abzweigung verpasst hat, muss umdrehen).
 *   Läuft man weiter und die nächste Antwort führt wieder zurück, ohne kürzer zu sein: null — nichts übernehmen, die
 *   Führung zeigt die Luftlinie ([beelineRoute]) und fragt seltener nach.
 */
class WalkReroute {
    companion object {
        const val FORWARD_MAX_FACTOR = 1.3
        /** Um so viel muss eine weitere Rückführ-Route kürzer sein als die letzte (Rauschen der Startposition). */
        const val SHORTER_BY_M = 10.0
        // ponytail: fester Zeitraum statt "wieder auf einer Route gewesen" — reicht, solange Fußwege Minuten dauern
        const val MEMORY_MS = 180_000L
        /** Auf der Luftlinie so oft nach einer Route fragen (30 s ≈ 40 m Weg; je Anfrage bis zu drei Dienste). */
        const val BEELINE_RETRY_MS = 30_000L
    }

    /** Länge der letzten Antwort, die nur zurück führte, und wann sie kam; null = keine in den letzten [MEMORY_MS]. */
    private var lastBack: Pair<Double, Long>? = null

    fun choose(routes: List<Route>, courseDeg: Float?, nowMs: Long): Route? {
        val best = routes.first()
        val back = lastBack?.takeIf { nowMs - it.second <= MEMORY_MS }
        // Ohne Gehrichtung (Stand, um die Ecke) ist nichts zu beurteilen; nach einer Rückführ-Route dann abwarten,
        // statt sie wieder einzublenden
        if (courseDeg == null) return best.takeIf { back == null }
        val forward = if (best.startsAlong(courseDeg)) best else routes
            .filter { it.startsAlong(courseDeg) && (back != null || it.distance <= best.distance * FORWARD_MAX_FACTOR) }
            .minByOrNull { it.distance }
        if (forward != null) { lastBack = null; return forward }
        lastBack = best.distance to nowMs
        return best.takeIf { back == null || best.distance < back.first - SHORTER_BY_M }
    }
}

/** Luftlinie zum Ziel als Route (Start, Ziel): Anzeige, Restdistanz und Ankunft laufen weiter, Abbiegungen gibt es keine. */
fun beelineRoute(from: LatLng, to: LatLng): Route {
    val d = from.distanceTo(to)
    val t = d / 1.4  // Gehtempo ([Guidance])
    return Route(d, t, listOf(from, to), listOf(
        RouteStep("", d, t, Maneuver("depart", null, from), listOf(from, to)),
        RouteStep("", 0.0, 0.0, Maneuver("arrive", null, to), listOf(to))
    ), beeline = true)
}

/** Abbiegungen so dicht beieinander liegen in derselben Kreuzung/Querung (Fahrbahnbreite, unter dem GPS-Fehler). */
private const val SAME_JUNCTION_M = 7.0

private val MERGEABLE = setOf("turn", "continue", "new name", "fork", "merge", "notification", "on ramp", "off ramp", "end of road")

/**
 * Rad-/Fußroute für die Führung aufbereiten. Die Dienste liefern auf Plätzen, an Querungen und in Parks Ketten
 * winziger Schritte — einzeln angesagt
 * wäre das eine Ansage-Flut, die hinter der Position herläuft. Deshalb:
 *
 * - SANFTE Manöver (ohne Richtung, geradeaus, "leicht links/rechts": unter ~45°), die weniger als [minStepM]
 *   auseinanderliegen, werden zu EINEM am Ort des ersten zusammengelegt (Kette höchstens 2 × [minStepM] lang). Seine
 *   Richtung ist die Netto-Drehung über die Kette: leicht links + leicht rechts = geradeaus (keine Ansage).
 * - Echte Abbiegungen bleiben einzeln: "rechts, 14 m, links" ist an einer T-Einmündung eine Pflicht-Abbiegung und kein
 *   Geradeaus, "rechts, 14 m, rechts" kein Wenden. Dicht folgende sagt die Ketten-Ansage zusammen an
 *   ([chainedManeuvers]: "Gleich rechts abbiegen, dann links abbiegen"). Ausnahme: unter [SAME_JUNCTION_M] liegen sie
 *   in derselben Kreuzung (Weg quert versetzt) und werden nach Netto-Drehung zusammengelegt — nie zu "wenden". Ohne
 *   diese Ausnahme kämen dort mehrere Ansagen dicht hintereinander, einzelne erst kurz vor dem Manöver.
 * - Ein so kurzer erster Schritt schluckt ein folgendes sanftes Manöver; ein Abbiegen weniger als [minStepM] vor dem
 *   Ziel entfällt (dort gilt schon "Ziel erreicht").
 * - Auto-Vokabular raus: Auf-/Abfahrten werden zu Abbiegen, "Einfädeln" entfällt.
 *
 * Kreisverkehre und Start/Ziel bleiben unangetastet. Summe von Distanz/Dauer und die Geometrie bleiben erhalten.
 */
fun simplifySteps(route: Route, minStepM: Double): Route {
    val src = route.steps
    if (minStepM <= 0 || src.size < 2) return route
    val out = ArrayList<RouteStep>(src.size)
    var i = 0
    while (i < src.size) {
        val head = src[i].maneuver.type
        var j = i
        var span = 0.0
        if (head == "depart" && i == 0 || head in MERGEABLE) {
            // Sobald eine echte Abbiegung beteiligt ist, nur noch innerhalb derselben Kreuzung zusammenlegen
            var real = head in MERGEABLE && !gentle(src[i])
            while (j + 1 < src.size && src[j + 1].maneuver.type in MERGEABLE && span + src[j].distance <= 2 * minStepM) {
                real = real || !gentle(src[j + 1])
                if (src[j].distance >= (if (real) SAME_JUNCTION_M else minStepM)) break
                span += src[j].distance
                j++
            }
        }
        out += merged(src, i, j)
        i = j + 1
    }
    // Abbiegen direkt vor dem Ziel: dem Schritt davor zuschlagen
    val k = out.lastIndex - 1
    if (k >= 1 && out.last().maneuver.type == "arrive" && out[k].maneuver.type in setOf("turn", "continue") && out[k].distance < minStepM) {
        out[k - 1] = join(out[k - 1].maneuver, out[k - 1].instruction, listOf(out[k - 1], out[k]))
        out.removeAt(k)
    }
    return route.copy(steps = out)
}

/** Zusammenlegbar: kein Kreisverkehr/Start/Ziel und keine echte Abbiegung (die Dienste nennen Drehungen unter ~45° "slight"). */
private fun gentle(step: RouteStep): Boolean =
    step.maneuver.type in MERGEABLE && step.maneuver.modifier.let { it == null || it == "straight" || it.startsWith("slight") }

/** Schritte [i]..[j] als einer; Manöver = Netto-Drehung von vor [i] bis nach [j] (Start bleibt Start). */
private fun merged(src: List<RouteStep>, i: Int, j: Int): RouteStep {
    val first = src[i]
    val type = first.maneuver.type
    if (type == "depart" || type !in MERGEABLE) return if (j == i) first else join(first.maneuver, first.instruction, src.subList(i, j + 1))
    val turn = if (j > i) {
        val bearingIn = src.getOrNull(i - 1)?.geometry?.let { bearingOver(it.asReversed(), reversed = true) }
        val bearingOut = bearingOver(src[j].geometry, reversed = false)
        // ohne Geometrie keine Netto-Drehung: erstes Manöver der Kette gilt
        if (bearingIn == null || bearingOut == null) type to first.maneuver.modifier
        else turnFor(bearingOut - bearingIn, listOf("left", "right").firstOrNull { first.maneuver.modifier?.endsWith(it) == true })
    } else when (type) {
        "on ramp", "off ramp" -> if (first.maneuver.modifier.let { it == null || it == "straight" }) "continue" to "straight" else "turn" to first.maneuver.modifier
        "merge" -> "continue" to "straight"
        else -> return first
    }
    return join(Maneuver(turn.first, turn.second, first.maneuver.location), src[j].instruction, src.subList(i, j + 1))
}

private fun join(maneuver: Maneuver, name: String, parts: List<RouteStep>) = RouteStep(
    instruction = name,
    distance = parts.sumOf { it.distance },
    duration = parts.sumOf { it.duration },
    maneuver = maneuver,
    // Nahtpunkte nicht doppeln (jeder Step beginnt am Endpunkt des vorigen)
    geometry = parts.flatMapIndexed { n, s -> if (n > 0 && s.geometry.isNotEmpty()) s.geometry.drop(1) else s.geometry }
)

/**
 * Drehwinkel (+ = rechts) → Manöver wie vom OSRM-Parser; unter 25° kein Manöver. Bei einer Kehre (um 180° ist das
 * Vorzeichen Zufall) gilt die Seite des ersten Abbiegens [firstSide].
 */
private fun turnFor(deltaDeg: Double, firstSide: String?): Pair<String, String?> {
    val d = ((deltaDeg % 360) + 540) % 360 - 180
    val side = if (abs(d) > 150 && firstSide != null) firstSide else if (d < 0) "left" else "right"
    return when {
        abs(d) < 25 -> "continue" to "straight"
        abs(d) < 50 -> "turn" to "slight $side"
        abs(d) < 130 -> "turn" to side
        else -> "turn" to "sharp $side"  // nie "wenden": eine Kette sanfter Manöver ist höchstens eine enge Kurve
    }
}

/**
 * Richtung über die ersten ~20 m von [points] (bei [reversed]: Punkte laufen rückwärts, Ergebnis ist die
 * Laufrichtung der Route). null ohne zwei verschiedene Punkte.
 */
private fun bearingOver(points: List<LatLng>, reversed: Boolean): Double? {
    val a = points.firstOrNull() ?: return null
    val b = points.firstOrNull { a.distanceTo(it) >= 20.0 } ?: points.last()
    if (a.distanceTo(b) < 0.5) return null
    return if (reversed) GeoUtils.calculateBearing(b.lat, b.lng, a.lat, a.lng) else GeoUtils.calculateBearing(a.lat, a.lng, b.lat, b.lng)
}
