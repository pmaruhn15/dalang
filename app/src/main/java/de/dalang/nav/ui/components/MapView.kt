package de.dalang.nav.ui.components

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.view.animation.LinearInterpolator
import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import de.dalang.nav.R
import de.dalang.nav.navigation.LatLng
import de.dalang.nav.navigation.OsmRouteMatcher
import de.dalang.nav.navigation.Poi
import de.dalang.nav.navigation.PoiType
import de.dalang.nav.navigation.PreviewLine
import de.dalang.nav.navigation.Route
import de.dalang.nav.navigation.RouteAlternatives
import de.dalang.nav.navigation.RouteProgress
import de.dalang.nav.navigation.RerouteOffer
import de.dalang.nav.navigation.TrafficLevel
import de.dalang.nav.navigation.TrafficSegment
import de.dalang.nav.navigation.TravelMode
import de.dalang.nav.navigation.alongLine
import de.dalang.nav.navigation.lineBearing
import de.dalang.nav.navigation.passedLine
import de.dalang.nav.navigation.routeAlongM
import de.dalang.nav.settings.FuelType
import de.dalang.nav.settings.SettingsRepository
import de.dalang.nav.transit.TransitItinerary
import de.dalang.nav.ui.theme.MapColors
import de.dalang.nav.ui.transit.TransitMapLayers
import de.dalang.nav.util.CrashLogger
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.light.Position
import org.maplibre.android.style.sources.GeoJsonSource

// OpenFreeMap styles (kostenlos, kein API Key)
private const val OPENFREEMAP_LIGHT = "https://tiles.openfreemap.org/styles/positron"
/** Abstand zwischen Wiederholungen desselben Straßennamens entlang der Straße (Stil-Vorgabe: ein Viertel davon). */
private const val ROAD_LABEL_SPACING_PX = 1000f
/** Rundung der Gebäudeecken und Dicke der Dachschicht der Gebäudekörper, in Metern. */
private const val BUILDING_CORNER_M = 2f
private const val BUILDING_ROOF_M = 0.5f
/** Ebenen der Stile mit Straßennamen und Nummernschildern (Anfang der Ebenen-Id). */
private val ROAD_LABEL_LAYERS = listOf("highway-name", "highway_name", "highway-shield", "road_shield")
// Custom dark style aus Assets (mit ausgeblendeten Einbahnstraßen-Pfeilen und Gehwegen)
private const val CUSTOM_DARK_STYLE = "asset://map_style_dark.json"

// MapTiler styles (mit API Key)
private fun mapTilerStyle(style: String, apiKey: String) =
    "https://api.maptiler.com/maps/$style/style.json?key=$apiKey"

@Composable
fun MapViewComposable(
    currentLocation: LatLng?,
    heading: Float = 0f,
    speed: Float = 0f,  // m/s
    bearing: Float = 0f,  // GPS bearing
    distanceToNextManeuver: Double = Double.MAX_VALUE,
    destination: LatLng?,
    route: Route?,
    isNavigating: Boolean,
    pois: List<Poi> = emptyList(),
    selectedPoiType: PoiType? = null,
    preferredFuelType: FuelType = FuelType.DIESEL,
    vehicleRangeKm: Int = 0,
    showPoiOverview: Boolean = false,  // Zeigt POI-Übersicht mit Zoom auf Route
    poiSettingsVersion: Int = 0,  // Trigger für POI Layer Visibility Update
    onMapClick: ((LatLng) -> Unit)? = null,
    onPoiClick: ((Poi) -> Unit)? = null,  // Callback wenn POI-Marker geklickt wird
    onAlternativeRouteClick: ((Int) -> Unit)? = null,  // Vorschau: Route gewählt (0 = Haupt, i = alternatives[i-1])
    previewLines: List<PreviewLine> = emptyList(),  // im ViewModel vorberechnet (Hintergrund-Thread)
    rerouteOffer: RerouteOffer? = null,  // Umleitungs-Angebot während der Fahrt (grün)
    isDarkThemeOverride: Boolean? = null,  // null = System entscheidet
    travelMode: TravelMode = TravelMode.CAR,  // Kamera der Fahransicht; zu Fuß kommt die Blickrichtung aus [heading] (Kompass)
    transitItinerary: TransitItinerary? = null,  // ÖPNV: gewählte (Vorschau) bzw. begleitete Verbindung, null = keine
    transitPanelFraction: Float = 0.65f,  // so viel der Kartenhöhe verdeckt das ÖPNV-Panel unten (Kamera-Ausschnitt der Verbindung)
    obstruction: MapObstruction? = null,  // gemessen, was Statusleiste und Panel von der Karte verdecken; null = hier geschätzt
    fabOnTop: Boolean = false,  // der Debug-Knopf sitzt oben rechts (Platz des Kompass-Knopfs: NavCameraState.compassMargins)
    fabDropPx: Int = 0,  // … und ist um so viel nach unten gerückt (Zwischenziel-Anzeige darüber)
    transitFit: Boolean = true,  // false: die Kamera nicht (wieder) auf die ganze Verbindung einpassen (am Ziel)
    routeRemainingM: Double? = null,  // Fahrt: so weit ist es auf [route] noch bis zum Ziel (gefahrener Teil der Linie); null = keine
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    // Was die Karte verdeckt (sie liegt randlos unter Statusleiste und Panels) — für Kamera-Rand und Kompass-Knopf
    val density = LocalDensity.current
    val statusBarPx = WindowInsets.statusBars.getTop(density)
    val navBarPx = WindowInsets.navigationBars.getBottom(density)
    val safeStartPx = WindowInsets.safeDrawing.getLeft(density, LocalLayoutDirection.current)
    val safeEndPx = WindowInsets.safeDrawing.getRight(density, LocalLayoutDirection.current)
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val dpPx = density.density
    // Gemessen von MainActivity ([obstruction]); bis das Panel vermessen ist, geschätzt (ÖPNV: Spalte 360 dp im
    // Querformat, sonst transitPanelFraction; Fahr-Panel ~200 dp)
    fun obstructed(viewH: Int): MapObstruction = obstruction ?: MapObstruction.estimated(
        statusBarPx, navBarPx, safeStartPx, viewH, dpPx, transitItinerary != null, transitPanelFraction, landscape, isNavigating)
    val lifecycleOwner = LocalLifecycleOwner.current
    val isDarkTheme = isDarkThemeOverride ?: isSystemInDarkTheme()

    // MapTiler API Key aus Settings
    val settingsRepository = remember { SettingsRepository(context) }
    val mapTilerKey = remember { settingsRepository.mapTilerApiKey }

    var mapView by remember { mutableStateOf<MapView?>(null) }
    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var isMapReady by remember { mutableStateOf(false) }
    var hasCenteredOnLocation by remember { mutableStateOf(false) }
    // Fahransicht / freier Modus / Mitführen nach Navigationsende (kein Compose-State: im update-Lambda geschrieben)
    val camState = remember { NavCameraState() }
    val gestureListenerAdded = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // Tickt im freien Modus, damit der Rückkehr-Timer auch ohne GPS-Update greift
    var cameraTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(isNavigating) {
        while (isNavigating) {
            kotlinx.coroutines.delay(1000)
            if (camState.isFree) cameraTick++
        }
    }
    var styleVersion by remember { mutableIntStateOf(0) }

    // Gefahrener Teil der Route (graue Linie) und, in der Führung, wo die Fahrt auf ihrer Linie steht (Meter ab Start).
    // Eine Luftlinie ist kein Weg, auf dem man etwas zurücklegt.
    val passed = remember(route) {
        route?.geometry?.takeIf { it.size >= 2 && !route.beeline }?.let { PassedTrack(it, OsmRouteMatcher.cumulative(it)) }
    }
    val routeAlong = if (route != null && passed != null && isNavigating && routeRemainingM != null)
        routeAlongM(route, passed.cum.last(), routeRemainingM) else null
    val passedNow by rememberUpdatedState(if (passed != null && routeAlong != null) passed to routeAlong else null)

    // Letzte verlässliche Fahrtrichtung (ab 5 km/h) — hält den Pfeil an der Ampel ruhig. Sie gilt für einen kurzen Halt:
    // danach ist offen, wie man steht. Dann zählt die Richtung der Route am Standort, ohne Führung bleibt der Pfeil.
    var lastKnownBearing by remember { mutableStateOf<Float?>(null) }
    var lastCourseAtMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(speed, bearing) {
        if (speed > 1.39f) {
            lastKnownBearing = bearing
            lastCourseAtMs = android.os.SystemClock.elapsedRealtime()
        }
    }
    val shownPose = remember { ShownPose() }
    // Zu Fuß drehen Karte und Pfeil nach dem Kompass (geglättet: HeadingFilter), so wie man das Handy hält — die Route
    // richtet nur die Position aus. Zöge sie auch die Drehung an sich, sähe man vom Drehen des Handys nichts.
    val compass = travelMode == TravelMode.WALK
    val effectiveRotation = if (compass) heading else if (speed > 1.39f) bearing
        else lastKnownBearing?.takeIf { android.os.SystemClock.elapsedRealtime() - lastCourseAtMs <= RouteProgress.STANDING_COURSE_MS }
            ?: routeAlong?.let { lineBearing(passed!!.line, passed.cum, it) } ?: shownPose.rotation

    // Ego-Pose für Marker UND Kamera: pro Fix eine Animation auf die Prognose (Fix + v·Δt, wenn möglich
    // entlang der Route) statt auf den Fix selbst — sonst steht beides eine Fix-Periode hinter dem Auto.
    val fixPlan = remember(currentLocation) {
        currentLocation?.let { fix ->
            val now = android.os.SystemClock.uptimeMillis()
            val dt = MarkerPrediction.intervalMs(shownPose.lastFixAtMs, now)
            shownPose.lastFixAtMs = now
            MarkerPrediction.plan(shownPose.pos, fix, speed, bearing, effectiveRotation, dt, route?.geometry, now, rotation = heading.takeIf { compass })
        }
    }
    // Zu Fuß dreht der Kompass auch zwischen den Fixes (sonst hinge die Karte bis zu 1 s hinter dem Handy)
    val turnedFor = remember { arrayOfNulls<MarkerPrediction.Plan>(1) }
    val posePlan = remember(fixPlan, if (compass) heading else 0f) {
        if (!compass || fixPlan == null || turnedFor[0] !== fixPlan) fixPlan.also { turnedFor[0] = it }
        else fixPlan.turned(shownPose.pos, heading, android.os.SystemClock.uptimeMillis())
    }

    // Stabilisierter Zoom-Level: nur ändern wenn signifikante Differenz (> 0.3)
    // Verhindert Flackern der Straßennamen-Labels durch Micro-Zoom-Änderungen
    var stableZoom by remember { mutableStateOf(16.0) }

    // Aktuelle Werte für den Map-Click-Listener.
    // Why: addOnMapClickListener wird einmalig beim Map-Setup registriert und
    // würde sonst die initialen (null) Werte von route/pois/Callbacks für immer
    // einfangen — Klicks auf Alternativrouten oder POIs würden ins Leere gehen.
    val currentPois by rememberUpdatedState(pois)
    // Vorschau: alle Routen, nur abweichende Teile (gegenüber der gewählten), Badge-Punkte
    // Nur gültig, solange sie zur angezeigten Route gehören (Berechnung läuft asynchron nach)
    val previewLines = previewLines.takeIf { !isNavigating && it.firstOrNull()?.route === route } ?: emptyList()
    val currentPreviewLines by rememberUpdatedState(previewLines)
    val currentIsNavigating by rememberUpdatedState(isNavigating)

    // Ausschnitt einpassen (Routenvorschau bzw. ÖPNV-Verbindung) — und mit welchem Panel-Maß das zuletzt geschah
    val fittedWith = remember { arrayOfNulls<MapObstruction>(1) }
    fun fitPreview(map: MapLibreMap, shown: Route) {
        try {
            val points = previewLines.flatMap { it.route.geometry }.ifEmpty { shown.geometry }
                .filter { it.lat >= -90 && it.lat <= 90 && it.lng >= -180 && it.lng <= 180 }
            if (points.size < 2) return
            val bounds = LatLngBounds.Builder()
            points.forEach { bounds.include(org.maplibre.android.geometry.LatLng(it.lat, it.lng)) }
            fittedWith[0] = obstruction
            // gemessenes Panel: in die freie Karte einpassen (Querformat: rechts neben die Spalte); sonst gleichmäßiger Rand
            val pad = obstruction?.let { NavCameraState.fitPadding(mapView?.width ?: 0, mapView?.height ?: 0, it, 100) }
                ?: intArrayOf(100, 100, 100, 100)
            // Norden oben, ohne Neigung: nach einer Fahrt steht die Kamera geneigt in Fahrtrichtung, und darin passt der
            // Ausschnitt nicht
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), 0.0, 0.0, pad[0], pad[1], pad[2], pad[3]), 1000)
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "Camera bounds animation failed", e)
        }
    }
    fun fitTransit(map: MapLibreMap, itinerary: TransitItinerary) {
        // wie fitPreview: nur gültige Koordinaten, und ein Fehler der Karte beendet nicht die App
        try {
            val points = itinerary.legs.flatMap { it.geometry }
                .filter { it.lat >= -90 && it.lat <= 90 && it.lng >= -180 && it.lng <= 180 }
            if (points.size < 2) return
            val bounds = LatLngBounds.Builder()
            points.forEach { bounds.include(org.maplibre.android.geometry.LatLng(it.lat, it.lng)) }
            // in die freie Karte: unten bzw. links (Querformat) Platz für das Panel, oben für die Statusleiste
            val w = mapView?.width ?: 0
            val h = mapView?.height ?: 0
            fittedWith[0] = obstruction
            val pad = NavCameraState.fitPadding(w, h, obstructed(h), (32 * dpPx).toInt()) ?: intArrayOf(100, 100, 100, 100)
            // Norden oben, ohne Neigung (nach der Fußweg-Führung steht die Kamera geneigt in Blickrichtung)
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), 0.0, 0.0, pad[0], pad[1], pad[2], pad[3]), 1000)
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "Transit bounds animation failed", e)
        }
    }
    val currentOnAlternativeRouteClick by rememberUpdatedState(onAlternativeRouteClick)
    val currentOnPoiClick by rememberUpdatedState(onPoiClick)
    val currentOnMapClick by rememberUpdatedState(onMapClick)

    // Style-Konfiguration: MapTiler wenn Key vorhanden, sonst OpenFreeMap
    val styleUrl = if (mapTilerKey.isNotBlank()) {
        if (isDarkTheme) {
            mapTilerStyle("streets-v2-dark", mapTilerKey)
        } else {
            mapTilerStyle("streets-v2-light", mapTilerKey)
        }
    } else {
        // OpenFreeMap (kostenlos) - Light von URL, Dark aus Custom Asset
        if (isDarkTheme) CUSTOM_DARK_STYLE else OPENFREEMAP_LIGHT
    }

    AndroidView(
        factory = { ctx ->
            CrashLogger.log("MapView: Creating MapView")
            MapView(ctx).also { view ->
                mapView = view
                try {
                    view.getMapAsync { map ->
                        CrashLogger.log("MapView: Map async ready")
                        mapLibreMap = map

                        try {
                            // Style laden: Immer von URL (OpenFreeMap oder MapTiler)
                            CrashLogger.log("MapView: Loading style from URL: $styleUrl")
                            val styleBuilder = Style.Builder().fromUri(styleUrl)

                            map.setStyle(styleBuilder) { style ->
                                CrashLogger.log("MapView: Style loaded with ${style.sources.size} sources, ${style.layers.size} layers")
                                style.sources.forEach { source ->
                                    CrashLogger.log("MapView: Source: ${source.id}, type: ${source.javaClass.simpleName}")
                                    // Versuche mehr Details über die Source zu loggen
                                    try {
                                        val attribution = source.attribution
                                        if (!attribution.isNullOrBlank()) {
                                            CrashLogger.log("MapView: Source ${source.id} attribution: $attribution")
                                        }
                                    } catch (e: Exception) {
                                        CrashLogger.log("MapView: Could not get source details: ${e.message}")
                                    }
                                }

                                try {
                                    map.uiSettings.apply {
                                        isCompassEnabled = true
                                        isRotateGesturesEnabled = true
                                        isZoomGesturesEnabled = true
                                        isTiltGesturesEnabled = false
                                        isAttributionEnabled = false
                                        isLogoEnabled = false
                                    }

                                    // Initiale Kameraposition (Deutschland)
                                    val initialPosition = currentLocation?.let {
                                        org.maplibre.android.geometry.LatLng(it.lat, it.lng)
                                    } ?: org.maplibre.android.geometry.LatLng(51.1657, 10.4515)

                                    map.cameraPosition = CameraPosition.Builder()
                                        .target(initialPosition)
                                        .zoom(if (currentLocation != null) 15.0 else 5.0)
                                        .build()

                                    // Klick-Handler fuer Kartenklicks (inkl. POI-Erkennung)
                                    map.addOnMapClickListener { point ->
                                        val lines = currentPreviewLines
                                        val altClick = currentOnAlternativeRouteClick
                                        CrashLogger.log("MapView: Map clicked at ${point.latitude}, ${point.longitude} (previewRoutes=${lines.size}, navigating=$currentIsNavigating)")

                                        // Prüfe ob in der Nähe eines POI geklickt wurde (distanzbasiert)
                                        if (currentPois.isNotEmpty()) {
                                            val clickedLatLng = LatLng(point.latitude, point.longitude)
                                            val nearestPoi = currentPois.minByOrNull { poi ->
                                                clickedLatLng.distanceTo(LatLng(poi.lat, poi.lng))
                                            }
                                            if (nearestPoi != null) {
                                                val distanceToPoi = clickedLatLng.distanceTo(LatLng(nearestPoi.lat, nearestPoi.lng))
                                                // Bei aktuellem Zoom-Level: ca. 500m Toleranz für Klick auf POI
                                                val zoomLevel = map.cameraPosition.zoom
                                                val clickTolerance = when {
                                                    zoomLevel >= 15 -> 100.0   // Nah dran: 100m
                                                    zoomLevel >= 12 -> 300.0   // Mittel: 300m
                                                    zoomLevel >= 10 -> 500.0   // Weit weg: 500m
                                                    else -> 1000.0             // Sehr weit: 1km
                                                }
                                                if (distanceToPoi < clickTolerance) {
                                                    CrashLogger.log("MapView: POI clicked: ${nearestPoi.name} (distance: ${distanceToPoi.toInt()}m, zoom: $zoomLevel)")
                                                    currentOnPoiClick?.invoke(nearestPoi)
                                                    return@addOnMapClickListener true
                                                }
                                            }
                                        }

                                        // Vorschau: Tipp auf graue Linie oder Badge wählt die Route
                                        if (!currentIsNavigating && lines.isNotEmpty() && altClick != null) {
                                            val hit = findClickedPreviewRoute(LatLng(point.latitude, point.longitude), lines, map.cameraPosition.zoom)
                                            if (hit != null) {
                                                CrashLogger.log("MapView: Vorschau-Route $hit geklickt")
                                                altClick.invoke(hit)
                                                return@addOnMapClickListener true
                                            }
                                        }

                                        currentOnMapClick?.invoke(LatLng(point.latitude, point.longitude))
                                        true
                                    }

                                    isMapReady = true
                                } catch (e: Exception) {
                                    CrashLogger.logError("MapView", "Style setup failed", e)
                                }
                            }
                        } catch (e: Exception) {
                            CrashLogger.logError("MapView", "setStyle failed", e)
                        }
                    }
                } catch (e: Exception) {
                    CrashLogger.logError("MapView", "getMapAsync failed", e)
                }
            }
        },
        update = { _ ->
            try {
                val map = mapLibreMap
                if (map != null && isMapReady) {
                    if (gestureListenerAdded.compareAndSet(false, true)) {
                        map.addOnCameraMoveStartedListener { reason ->
                            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                                // Freier Modus: laufende Folge-/Übergangs-Animation sofort stoppen
                                if (currentIsNavigating) map.cancelTransitions()
                                camState.onGesture(android.os.SystemClock.uptimeMillis())
                            }
                        }
                        map.addOnCameraMoveListener { camState.onCameraMove(android.os.SystemClock.uptimeMillis()) }
                    }
                    cameraTick  // Lesen = Recompose-Abhängigkeit für den Rückkehr-Timer
                    // ÖPNV-Verbindung zählt wie eine Route: kein Mitführen nach Navigationsende (die Kamera zeigt die Verbindung)
                    camState.onUpdate(isNavigating, route != null || transitItinerary != null)
                    // Kamera auf aktuelle Position zentrieren (nur beim ersten Mal oder bei Navigation)
                    if (currentLocation != null && posePlan != null) {
                        val now = android.os.SystemClock.uptimeMillis()
                        // Kamera läuft synchron mit dem Marker auf dasselbe Ziel (Position + Bearing)
                        val followMs = posePlan.remainingMs(now).toInt()
                        if (isNavigating) {
                            val pos = org.maplibre.android.geometry.LatLng(posePlan.end.lat, posePlan.end.lng)
                            // Dynamischer Zoom basierend auf Geschwindigkeit und Distanz zum nächsten Manöver
                            val dynamicZoom = if (travelMode == TravelMode.WALK) NavCameraState.WALK_ZOOM
                                else calculateDynamicZoom(speed, distanceToNextManeuver)

                            // Zoom nur aktualisieren wenn Differenz > 0.3 (verhindert Flackern)
                            if (kotlin.math.abs(dynamicZoom - stableZoom) > 0.3) {
                                stableZoom = dynamicZoom
                            }

                            if (camState.follow(now, map.cameraPosition.zoom, distanceToNextManeuver, speed)) {
                                val w = mapView?.width ?: 0
                                val h = mapView?.height ?: 0
                                val update = CameraUpdateFactory.newCameraPosition(
                                    CameraPosition.Builder()
                                        .target(pos)
                                        .zoom(stableZoom)
                                        .bearing(posePlan.bearing.toDouble())  // Karte in Fahrtrichtung, = Marker-Rotation
                                        .tilt(NavCameraState.tiltDeg(travelMode))  // Auto/Rad: starker Tilt für die 3D-Ansicht
                                        // Pfeil in die freie Karte über dem Panel — immer ausdrücklich (followPadding)
                                        .padding(NavCameraState.followPadding(w, h, obstructed(h), travelMode == TravelMode.WALK, (64 * dpPx).toInt()))
                                        .build()
                                )
                                if (camState.snapPending) {
                                    // Start / Rückkehr: einmal kurz und zügig statt der 1-s-Folge-Animation,
                                    // die bei jedem Update neu startet und so nur langsam heranschleicht
                                    camState.snapPending = false
                                    val ms = NavCameraState.snapDurationMs(
                                        map.cameraPosition.target?.distanceTo(pos) ?: Double.MAX_VALUE
                                    )
                                    if (ms == 0) map.moveCamera(update) else map.easeCamera(update, ms, true)
                                    camState.snapUntilMs = now + ms
                                } else if (now >= camState.snapUntilMs) {
                                    // Linear bis zum nächsten Fix (= Marker-Animation): Updates gehen nahtlos ineinander über.
                                    // Gesten brechen das ab (cancelTransitions im Listener) und schalten in den freien Modus.
                                    if (followMs == 0) map.moveCamera(update) else map.easeCamera(update, followMs, false)
                                }
                            }
                        } else if (camState.followAfterNav && route == null) {
                            // Nach "Ziel erreicht" weiter mitfahren (Parkplatzsuche), bis der
                            // Nutzer die Karte selbst bewegt — sonst fährt der Marker aus dem Bild.
                            // ohne Panel wieder ohne Rand (sonst bliebe der der Fahransicht stehen)
                            val update = CameraUpdateFactory.newCameraPosition(
                                CameraPosition.Builder()
                                    .target(org.maplibre.android.geometry.LatLng(posePlan.end.lat, posePlan.end.lng))
                                    .padding(0.0, 0.0, 0.0, 0.0)
                                    .build()
                            )
                            if (followMs == 0) map.moveCamera(update) else map.easeCamera(update, followMs, false)
                        } else if (!hasCenteredOnLocation) {
                            // Einmalig auf Standort zentrieren beim App-Start
                            val pos = org.maplibre.android.geometry.LatLng(
                                currentLocation.lat,
                                currentLocation.lng
                            )
                            // Weiter Sprung (z.B. von der Deutschland-Ansicht) direkt, sonst kurz animiert
                            val update = CameraUpdateFactory.newCameraPosition(
                                CameraPosition.Builder()
                                    .target(pos)
                                    .zoom(15.0)
                                    .padding(0.0, 0.0, 0.0, 0.0)
                                    .build()
                            )
                            val ms = NavCameraState.snapDurationMs(
                                map.cameraPosition.target?.distanceTo(pos) ?: Double.MAX_VALUE
                            )
                            if (ms == 0) map.moveCamera(update) else map.animateCamera(update, ms)
                            hasCenteredOnLocation = true
                        }
                    }
                }
            } catch (e: Exception) {
                CrashLogger.logError("MapView", "Update failed", e)
            }
        },
        modifier = modifier
    )

    // Lifecycle-Management
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            try {
                val view = mapView ?: return@LifecycleEventObserver
                when (event) {
                    Lifecycle.Event.ON_START -> view.onStart()
                    Lifecycle.Event.ON_RESUME -> view.onResume()
                    Lifecycle.Event.ON_PAUSE -> view.onPause()
                    Lifecycle.Event.ON_STOP -> view.onStop()
                    Lifecycle.Event.ON_DESTROY -> view.onDestroy()
                    else -> {}
                }
            } catch (e: Exception) {
                CrashLogger.logError("MapView", "Lifecycle event failed: $event", e)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            try {
                lifecycleOwner.lifecycle.removeObserver(observer)
            } catch (e: Exception) {
                CrashLogger.logError("MapView", "Remove observer failed", e)
            }
        }
    }

    // Kompass-Knopf: mit dem Standardrand läge er bei randloser Darstellung unter der Statusleiste und wäre nicht
    // zu treffen. Fester Platz am rechten Rand unter Statusleiste und Suchleiste (bzw. Debug-Knopf/Zwischenziel
    // oben rechts) und über dem Debug-Knopf in Bildschirmmitte; rechts neben Notch/Navigationsleiste des Querformats.
    // Wo der Debug-Knopf dort liegt (oben rechts, oder bei wenig Höhe bis an den Kompass heran), rückt er links neben ihn.
    val screenHeightPx = (LocalConfiguration.current.screenHeightDp * dpPx).toInt()
    LaunchedEffect(isMapReady, statusBarPx, safeEndPx, screenHeightPx, fabOnTop, fabDropPx, isNavigating) {
        if (!isMapReady) return@LaunchedEffect
        val (top, end) = NavCameraState.compassMargins(statusBarPx, safeEndPx, dpPx, screenHeightPx, fabOnTop, fabDropPx)
        mapLibreMap?.uiSettings?.setCompassMargins(0, top, end, 0)
        // Während der Führung kein Kompass-Knopf: die Karte folgt dort der Fahrt- bzw. Blickrichtung und spränge nach
        // dem Tippen gleich wieder zurück
        mapLibreMap?.uiSettings?.isCompassEnabled = !isNavigating
    }

    // Style-Wechsel bei Änderung (Theme oder Settings)
    LaunchedEffect(styleUrl, isMapReady) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        try {
            CrashLogger.log("MapView: Switching to style $styleUrl")
            val styleBuilder = Style.Builder().fromUri(styleUrl)

            map.setStyle(styleBuilder) { _ ->
                CrashLogger.log("MapView: Style switched successfully")
                styleVersion++  // Trigger redraw of markers
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "Style switch failed", e)
        }
    }

    // POI Layer Visibility basierend auf Settings
    LaunchedEffect(isMapReady, styleVersion, poiSettingsVersion) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        try {
            map.getStyle { style ->
                // Straßennamen und Nummernschilder entlang der Linie seltener wiederholen: der Stil setzt sie so dicht, dass
                // derselbe Name beim Fahren mehrfach im Bild steht
                style.layers.filter { layer -> ROAD_LABEL_LAYERS.any { layer.id.startsWith(it) } }
                    .forEach { it.setProperties(PropertyFactory.symbolSpacing(ROAD_LABEL_SPACING_PX)) }
                add3dBuildings(style, isDarkTheme)
                val visibility = settingsRepository.getPoiVisibility()

                // Restaurant Layer
                style.getLayer("poi_restaurant")?.setProperties(
                    PropertyFactory.visibility(
                        if (visibility["restaurant"] == true) Property.VISIBLE else Property.NONE
                    )
                )

                // Café Layer
                style.getLayer("poi_cafe")?.setProperties(
                    PropertyFactory.visibility(
                        if (visibility["cafe"] == true) Property.VISIBLE else Property.NONE
                    )
                )

                // Supermarket Layer
                style.getLayer("poi_supermarket")?.setProperties(
                    PropertyFactory.visibility(
                        if (visibility["supermarket"] == true) Property.VISIBLE else Property.NONE
                    )
                )

                // Swimming Pool Layer
                style.getLayer("poi_swimming")?.setProperties(
                    PropertyFactory.visibility(
                        if (visibility["swimming_pool"] == true) Property.VISIBLE else Property.NONE
                    )
                )

                // Parking Layer
                style.getLayer("poi_parking")?.setProperties(
                    PropertyFactory.visibility(
                        if (visibility["parking"] == true) Property.VISIBLE else Property.NONE
                    )
                )

                // Hotel Layer
                style.getLayer("poi_hotel")?.setProperties(
                    PropertyFactory.visibility(
                        if (visibility["hotel"] == true) Property.VISIBLE else Property.NONE
                    )
                )

                CrashLogger.log("MapView: POI layer visibility updated")
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "POI visibility update failed", e)
        }
    }

    // Ego-Marker Animation State
    var markerAnimator by remember { mutableStateOf<ValueAnimator?>(null) }
    var isMarkerSetup by remember { mutableStateOf(false) }

    // Standort-Marker Setup (nur einmal beim Theme-Wechsel)
    LaunchedEffect(isMapReady, styleVersion, isDarkTheme) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        try {
            map.getStyle { style ->
                try {
                    // Vorherigen Marker entfernen
                    try {
                        style.removeLayer("location-layer")
                        style.removeSource("location-source")
                        style.removeImage("position-arrow")
                    } catch (e: Exception) {
                        // Layer/Image existiert nicht
                    }

                    // Icon mit theme-abhängiger Farbe erstellen
                    style.addImage("position-arrow", positionArrowBitmap(dpPx, isDarkTheme))

                    // Initiale Position (wird durch Animation aktualisiert)
                    val initialLocation = currentLocation ?: LatLng(51.1657, 10.4515)
                    val geoJson = """
                        {
                            "type": "Feature",
                            "geometry": {
                                "type": "Point",
                                "coordinates": [${initialLocation.lng}, ${initialLocation.lat}]
                            }
                        }
                    """.trimIndent()

                    val source = GeoJsonSource("location-source", geoJson)
                    style.addSource(source)

                    val locationLayer = SymbolLayer("location-layer", "location-source").apply {
                        setProperties(
                            PropertyFactory.iconImage("position-arrow"),
                            PropertyFactory.iconSize(1.2f),
                            PropertyFactory.iconRotate(effectiveRotation),
                            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                            PropertyFactory.iconAllowOverlap(true),
                            PropertyFactory.iconIgnorePlacement(true)
                        )
                    }
                    style.addLayer(locationLayer)

                    isMarkerSetup = true
                    shownPose.pos = initialLocation
                    shownPose.rotation = effectiveRotation

                } catch (e: Exception) {
                    CrashLogger.logError("MapView", "Location marker setup failed", e)
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "getStyle failed for location setup", e)
        }
    }

    // Flüssige Animation bei neuer GPS-Position: von der angezeigten Pose auf die Prognose (posePlan),
    // gleiche Dauer wie die Kamera-Folge-Animation
    LaunchedEffect(posePlan, isMarkerSetup) {
        if (!isMapReady || !isMarkerSetup) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        val plan = posePlan ?: return@LaunchedEffect

        // Laufende Animation abbrechen
        markerAnimator?.cancel()

        // Rotation interpolieren (kürzesten Weg)
        val startRotation = shownPose.rotation
        var rotationDiff = plan.bearing - startRotation
        if (rotationDiff > 180) rotationDiff -= 360
        else if (rotationDiff < -180) rotationDiff += 360

        markerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = plan.remainingMs(android.os.SystemClock.uptimeMillis())
            interpolator = LinearInterpolator()

            addUpdateListener { animator ->
                val fraction = animator.animatedValue as Float

                // Position linear interpolieren
                val interpLat = plan.start.lat + (plan.end.lat - plan.start.lat) * fraction
                val interpLng = plan.start.lng + (plan.end.lng - plan.start.lng) * fraction

                // Rotation interpolieren
                var interpRotation = startRotation + rotationDiff * fraction
                while (interpRotation < 0) interpRotation += 360
                while (interpRotation >= 360) interpRotation -= 360

                shownPose.pos = LatLng(interpLat, interpLng)
                shownPose.rotation = interpRotation

                // GeoJSON Source aktualisieren für flüssige Bewegung
                try {
                    map.getStyle { style ->
                        val source = style.getSourceAs<GeoJsonSource>("location-source")
                        source?.setGeoJson("""
                            {
                                "type": "Feature",
                                "geometry": {
                                    "type": "Point",
                                    "coordinates": [$interpLng, $interpLat]
                                }
                            }
                        """.trimIndent())

                        // Rotation des Layers aktualisieren
                        style.getLayer("location-layer")?.setProperties(
                            PropertyFactory.iconRotate(interpRotation)
                        )
                        // der gefahrene Teil der Route endet dort, wo der Pfeil gerade steht
                        passedNow?.let { (track, nearM) -> showPassed(style, track, nearM, LatLng(interpLat, interpLng), isDarkTheme) }
                    }
                } catch (e: Exception) {
                    // Ignore animation frame errors
                }
            }

            start()
        }
    }

    // Cleanup bei Dispose
    DisposableEffect(Unit) {
        onDispose {
            markerAnimator?.cancel()
            markerAnimator = null
        }
    }

    // Route zeichnen (mit Traffic-Farben wenn verfügbar)
    LaunchedEffect(route, isNavigating, previewLines, rerouteOffer, isMapReady, styleVersion, isDarkTheme) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        try {
            map.getStyle { style ->
                try {
                    // Vorhandene Route und Traffic-Layer entfernen; der gefahrene Teil kommt danach wieder obenauf
                    removePassed(style)
                    try {
                        style.removeLayer("route-layer")
                        style.removeSource("route-source")
                        // Traffic-Segmente entfernen
                        for (level in listOf("green", "yellow", "orange", "red")) {
                            try {
                                style.removeLayer("traffic-layer-$level")
                                style.removeSource("traffic-source-$level")
                            } catch (e: Exception) { /* ignorieren */ }
                        }
                    } catch (e: Exception) {
                        // Layer existiert nicht
                    }
                    // Immer, auch ohne neue Alternativen / ohne Route (sonst blieben graue Linien stehen)
                    removeAlternativeLayers(style)

                    // Vorschau: gewählte Route kräftig (evtl. eine Alternative), andere nur abweichend grau
                    val shown = previewLines.firstOrNull { it.selected }?.route ?: route
                    if (shown != null && shown.geometry.isNotEmpty()) {
                        val route = shown
                        // Traffic-Segmente zeichnen wenn vorhanden
                        if (route.trafficSegments.isNotEmpty()) {
                            drawTrafficRoute(style, route, isDarkTheme)
                            CrashLogger.log("MapView: Route drawn with ${route.geometry.size} points and ${route.trafficSegments.size} traffic segments")
                        } else {
                            // Fallback: Einfarbige Route
                            val coordinatesJson = route.geometry.joinToString(",") { pt ->
                                "[${pt.lng},${pt.lat}]"
                            }
                            val geoJson = """
                                {
                                    "type": "Feature",
                                    "geometry": {
                                        "type": "LineString",
                                        "coordinates": [$coordinatesJson]
                                    }
                                }
                            """.trimIndent()

                            val source = GeoJsonSource("route-source", geoJson)
                            style.addSource(source)

                            val lineLayer = LineLayer("route-layer", "route-source").apply {
                                setProperties(
                                    PropertyFactory.lineColor(MapColors.routeColor(isDarkTheme)),
                                    PropertyFactory.lineWidth(6f),
                                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                                )
                                // Luftlinie zum Ziel (zu Fuß ohne Route): gestrichelt — sie ist kein Weg
                                if (route.beeline) setProperties(PropertyFactory.lineDasharray(arrayOf(1.5f, 2f)))
                            }
                            style.addLayer(lineLayer)
                            CrashLogger.log("MapView: Route drawn with ${route.geometry.size} points (no traffic data)")
                        }

                        // Vorschau: andere Routen nur abweichend grau + Badges; Fahrt: keine grauen Linien, nur Angebot (grün)
                        if (previewLines.isNotEmpty()) drawPreviewLines(style, previewLines, isDarkTheme)
                        if (isNavigating && rerouteOffer != null) drawRerouteOffer(style, rerouteOffer, isDarkTheme)
                        if (isNavigating && passed != null && passed.line === route.geometry) showPassed(style, passed, routeAlong, shownPose.pos, isDarkTheme, create = true)

                        // Location-Layer nach oben bringen (über Route)
                        bringLocationLayerToTop(style, shownPose.rotation)

                        // Kamera auf Route zentrieren
                        if (!isNavigating && route.geometry.size >= 2) fitPreview(map, route)
                    }
                } catch (e: Exception) {
                    CrashLogger.logError("MapView", "Route drawing failed", e)
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "getStyle failed in LaunchedEffect", e)
        }
    }

    // ÖPNV-Verbindung: Fahrten in Linienfarbe, Fußwege gestrichelt, Ein-/Ausstiege (TransitMapLayers); null räumt ab.
    // Nach der Route gezeichnet (liegt darüber), nach einem Stilwechsel neu (styleVersion).
    var fittedTransit by remember { mutableStateOf<TransitItinerary?>(null) }
    LaunchedEffect(transitItinerary, isNavigating, transitFit, isMapReady, styleVersion, isDarkTheme) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        try {
            map.getStyle { style ->
                try {
                    if (transitItinerary == null) {
                        TransitMapLayers.clear(style)
                        // der Ausschnitt der Verbindung ließ Platz fürs Panel: ohne sie wieder ohne Rand
                        if (fittedTransit != null && !isNavigating) map.easeCamera(CameraUpdateFactory.paddingTo(0.0, 0.0, 0.0, 0.0), 300)
                        fittedTransit = null
                        return@getStyle
                    }
                    TransitMapLayers.show(style, transitItinerary, isDarkTheme)
                    bringLocationLayerToTop(style, shownPose.rotation)
                    // Kamera auf die Verbindung: bei einer anderen Verbindung (nicht bei jeder Live-Auffrischung) und nach
                    // einem Fußweg der Begleitung — nicht, während die Fußweg-Führung die Kamera mitführt
                    if (isNavigating) fittedTransit = null
                    val last = fittedTransit
                    // am Ziel ([transitFit] = false) bleibt die Kamera, wo sie nach dem Fußweg steht
                    if (!isNavigating && transitFit && transitItinerary.legs.sumOf { it.geometry.size } >= 2 &&
                        (last == null || last.startTime != transitItinerary.startTime || !last.sameConnectionAs(transitItinerary))) {
                        fittedTransit = transitItinerary
                        fitTransit(map, transitItinerary)
                    }
                } catch (e: Exception) {
                    CrashLogger.logError("MapView", "Transit layers failed", e)
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "getStyle failed for transit", e)
        }
    }

    // Das Panel wird erst nach Route bzw. Verbindung vermessen und ändert seine Größe (Liste geladen, Zeitleiste auf/zu,
    // Hoch-/Querformat): den Ausschnitt dann neu in die freie Karte einpassen — nur bei deutlicher Änderung, eine Zeile
    // mehr im Panel verschiebt die Karte nicht. Die Fahransicht liest das Maß ohnehin bei jedem Schritt (followPadding).
    LaunchedEffect(obstruction, isMapReady) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!isMapReady || isNavigating || obstruction == null || !obstruction.differsFrom(fittedWith[0], (48 * dpPx).toInt())) return@LaunchedEffect
        if (route != null && route.geometry.size >= 2) fitPreview(map, route)
        else if (transitItinerary != null && transitFit && fittedTransit != null) fitTransit(map, transitItinerary)
    }

    // Ziel-Marker zeichnen - Farbe passt sich an Theme an
    val destinationMarkerColor = if (isDarkTheme) Color.WHITE else Color.BLACK
    LaunchedEffect(destination, isMapReady, styleVersion, isDarkTheme) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        try {
            map.getStyle { style ->
                try {
                    // Vorherigen Ziel-Marker entfernen (immer, da Farbe sich ändern kann)
                    try {
                        style.removeLayer("destination-layer")
                        style.removeSource("destination-source")
                        style.removeImage("destination-marker")
                    } catch (e: Exception) {
                        // Layer/Image existiert nicht
                    }

                    if (destination != null) {
                        // Icon mit theme-abhängiger Farbe erstellen
                        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_destination_marker)?.mutate()
                        if (drawable != null) {
                            drawable.setTint(destinationMarkerColor)
                            val bitmap = Bitmap.createBitmap(
                                drawable.intrinsicWidth,
                                drawable.intrinsicHeight,
                                Bitmap.Config.ARGB_8888
                            )
                            val canvas = Canvas(bitmap)
                            drawable.setBounds(0, 0, canvas.width, canvas.height)
                            drawable.draw(canvas)
                            style.addImage("destination-marker", bitmap)
                        }

                        val geoJson = """
                            {
                                "type": "Feature",
                                "geometry": {
                                    "type": "Point",
                                    "coordinates": [${destination.lng}, ${destination.lat}]
                                }
                            }
                        """.trimIndent()

                        val source = GeoJsonSource("destination-source", geoJson)
                        style.addSource(source)

                        val destLayer = SymbolLayer("destination-layer", "destination-source").apply {
                            setProperties(
                                PropertyFactory.iconImage("destination-marker"),
                                PropertyFactory.iconSize(1.0f),
                                PropertyFactory.iconAllowOverlap(true),
                                PropertyFactory.iconIgnorePlacement(true),
                                PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM)
                            )
                        }
                        style.addLayer(destLayer)
                        // Bei Ankunft liegt der Ziel-Marker auf der eigenen Position -> Ego-Marker wieder nach oben
                        bringLocationLayerToTop(style, shownPose.rotation)
                    }
                } catch (e: Exception) {
                    CrashLogger.logError("MapView", "Destination marker failed", e)
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "getStyle failed for destination", e)
        }
    }

    // POI Marker zeichnen (mit Preisen für Tankstellen)
    LaunchedEffect(pois, selectedPoiType, preferredFuelType, vehicleRangeKm, isMapReady, styleVersion) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        try {
            map.getStyle { style ->
                try {
                    // Vorherige POI-Marker entfernen
                    try {
                        style.removeLayer("poi-layer")
                        style.removeLayer("poi-cheapest-layer")
                        style.removeSource("poi-source")
                        style.removeSource("poi-cheapest-source")
                    } catch (e: Exception) {
                        // Layer existiert nicht
                    }

                    if (pois.isNotEmpty() && selectedPoiType != null) {
                        // Filter POIs nach Reichweite (wenn gesetzt)
                        val filteredPois = if (vehicleRangeKm > 0) {
                            pois.filter { it.distanceKm <= vehicleRangeKm }
                        } else {
                            pois
                        }

                        if (filteredPois.isEmpty()) {
                            CrashLogger.log("MapView: No POIs within range")
                            return@getStyle
                        }

                        // Günstigste Tankstelle finden (nur für Tankstellen)
                        val cheapestPoi = if (selectedPoiType == PoiType.GAS_STATION) {
                            filteredPois.filter { poi ->
                                poi.fuelPrices?.getPriceForType(preferredFuelType) != null
                            }.minByOrNull { poi ->
                                poi.fuelPrices?.getPriceForType(preferredFuelType) ?: Double.MAX_VALUE
                            }
                        } else null

                        // Icon zum Style hinzufügen
                        val iconName = when (selectedPoiType) {
                            PoiType.GAS_STATION -> "poi-gas-station"
                            PoiType.MCDONALDS -> "poi-mcdonalds"
                        }
                        val drawableRes = when (selectedPoiType) {
                            PoiType.GAS_STATION -> R.drawable.ic_gas_station
                            PoiType.MCDONALDS -> R.drawable.ic_mcdonalds
                        }

                        if (style.getImage(iconName) == null) {
                            val drawable = ContextCompat.getDrawable(context, drawableRes)
                            if (drawable != null) {
                                val bitmap = Bitmap.createBitmap(
                                    drawable.intrinsicWidth,
                                    drawable.intrinsicHeight,
                                    Bitmap.Config.ARGB_8888
                                )
                                val canvas = Canvas(bitmap)
                                drawable.setBounds(0, 0, canvas.width, canvas.height)
                                drawable.draw(canvas)
                                style.addImage(iconName, bitmap)
                            }
                        }

                        // Preis-Label Icons für Tankstellen erstellen
                        if (selectedPoiType == PoiType.GAS_STATION) {
                            filteredPois.forEachIndexed { index, poi ->
                                val price = poi.fuelPrices?.getPriceForType(preferredFuelType)
                                if (price != null) {
                                    val isCheapest = poi == cheapestPoi
                                    val priceIconName = "price-label-$index"
                                    val priceBitmap = createPriceLabelBitmap(price, isCheapest, isDarkTheme)
                                    style.addImage(priceIconName, priceBitmap)
                                }
                            }
                        }

                        // Zeit-Label Icons für McDonald's erstellen
                        if (selectedPoiType == PoiType.MCDONALDS) {
                            filteredPois.forEachIndexed { index, poi ->
                                val mcLabelName = "mc-label-$index"
                                val mcBitmap = createMcDonaldsLabelBitmap(
                                    poi.estimatedArrivalMinutes,
                                    poi.detourMinutes,
                                    isDarkTheme
                                )
                                style.addImage(mcLabelName, mcBitmap)
                            }
                        }

                        // Normale POIs (nicht die günstigste)
                        val normalPois = if (cheapestPoi != null) {
                            filteredPois.filter { it != cheapestPoi }
                        } else {
                            filteredPois
                        }

                        if (normalPois.isNotEmpty()) {
                            // POIs als FeatureCollection mit Preis-/Zeit-Infos
                            val features = normalPois.mapIndexed { index, poi ->
                                val poiIconName = when {
                                    selectedPoiType == PoiType.GAS_STATION &&
                                        poi.fuelPrices?.getPriceForType(preferredFuelType) != null -> {
                                        "price-label-${filteredPois.indexOf(poi)}"
                                    }
                                    selectedPoiType == PoiType.MCDONALDS -> {
                                        "mc-label-${filteredPois.indexOf(poi)}"
                                    }
                                    else -> iconName
                                }
                                """{"type":"Feature","id":$index,"geometry":{"type":"Point","coordinates":[${poi.lng},${poi.lat}]},"properties":{"name":"${poi.name.replace("\"", "\\\"")}", "icon":"$poiIconName"}}"""
                            }.joinToString(",")
                            val geoJson = """{"type":"FeatureCollection","features":[$features]}"""

                            val source = GeoJsonSource("poi-source", geoJson)
                            style.addSource(source)

                            val poiLayer = SymbolLayer("poi-layer", "poi-source").apply {
                                setProperties(
                                    PropertyFactory.iconImage("{icon}"),
                                    PropertyFactory.iconSize(1.0f),
                                    PropertyFactory.iconAllowOverlap(true),
                                    PropertyFactory.iconIgnorePlacement(true),
                                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_CENTER)
                                )
                            }
                            style.addLayer(poiLayer)
                        }

                        // Günstigste Tankstelle separat (obendrauf)
                        if (cheapestPoi != null) {
                            val cheapestIndex = filteredPois.indexOf(cheapestPoi)
                            val priceIconName = "price-label-$cheapestIndex"
                            val geoJson = """{"type":"Feature","geometry":{"type":"Point","coordinates":[${cheapestPoi.lng},${cheapestPoi.lat}]},"properties":{"icon":"$priceIconName"}}"""

                            val source = GeoJsonSource("poi-cheapest-source", geoJson)
                            style.addSource(source)

                            val cheapestLayer = SymbolLayer("poi-cheapest-layer", "poi-cheapest-source").apply {
                                setProperties(
                                    PropertyFactory.iconImage("{icon}"),
                                    PropertyFactory.iconSize(1.2f),  // Etwas größer
                                    PropertyFactory.iconAllowOverlap(true),
                                    PropertyFactory.iconIgnorePlacement(true),
                                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_CENTER)
                                )
                            }
                            style.addLayer(cheapestLayer)
                        }

                        bringLocationLayerToTop(style, shownPose.rotation)
                        CrashLogger.log("MapView: Drew ${filteredPois.size} POI markers, cheapest: ${cheapestPoi?.name}")

                        // Kamera auf Route + POIs zoomen (wenn nicht navigierend)
                        if (!isNavigating && route != null && route.geometry.isNotEmpty()) {
                            try {
                                val bounds = LatLngBounds.Builder()
                                var validPoints = 0

                                // Route-Punkte hinzufügen
                                route.geometry.forEach { point ->
                                    if (point.lat >= -90 && point.lat <= 90 &&
                                        point.lng >= -180 && point.lng <= 180) {
                                        bounds.include(
                                            org.maplibre.android.geometry.LatLng(point.lat, point.lng)
                                        )
                                        validPoints++
                                    }
                                }

                                // POI-Punkte hinzufügen
                                filteredPois.forEach { poi ->
                                    if (poi.lat >= -90 && poi.lat <= 90 &&
                                        poi.lng >= -180 && poi.lng <= 180) {
                                        bounds.include(
                                            org.maplibre.android.geometry.LatLng(poi.lat, poi.lng)
                                        )
                                        validPoints++
                                    }
                                }

                                if (validPoints >= 2) {
                                    map.animateCamera(
                                        CameraUpdateFactory.newLatLngBounds(
                                            bounds.build(),
                                            80  // Padding
                                        ),
                                        1000
                                    )
                                }
                            } catch (e: Exception) {
                                CrashLogger.logError("MapView", "POI camera bounds animation failed", e)
                            }
                        }
                    }
                } catch (e: Exception) {
                    CrashLogger.logError("MapView", "POI markers failed", e)
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MapView", "getStyle failed for POIs", e)
        }
    }

    // Track previous overview state for detecting toggle off
    var wasShowingOverview by remember { mutableStateOf(false) }

    // Zoom auf Route wenn POI-Übersicht aktiv ist, oder zurück zum Fahrzeug wenn deaktiviert
    LaunchedEffect(showPoiOverview, isMapReady, route, pois.size, currentLocation, bearing) {
        if (!isMapReady) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect

        if (showPoiOverview && route != null && route.geometry.isNotEmpty()) {
            // POI-Übersicht aktiv: Zoom auf gesamte Route, Nord-ausgerichtet
            wasShowingOverview = true
            try {
                val bounds = LatLngBounds.Builder()
                var validPoints = 0

                route.geometry.forEach { point ->
                    if (point.lat >= -90 && point.lat <= 90 &&
                        point.lng >= -180 && point.lng <= 180) {
                        bounds.include(
                            org.maplibre.android.geometry.LatLng(point.lat, point.lng)
                        )
                        validPoints++
                    }
                }

                // POIs auch einbeziehen
                pois.forEach { poi ->
                    if (poi.lat >= -90 && poi.lat <= 90 &&
                        poi.lng >= -180 && poi.lng <= 180) {
                        bounds.include(
                            org.maplibre.android.geometry.LatLng(poi.lat, poi.lng)
                        )
                        validPoints++
                    }
                }

                if (validPoints >= 2) {
                    // Erst auf Bounds zoomen
                    map.animateCamera(
                        CameraUpdateFactory.newLatLngBounds(
                            bounds.build(),
                            100  // Padding
                        ),
                        400
                    )
                    // Kurz warten, dann Bearing auf Nord setzen
                    kotlinx.coroutines.delay(450)
                    map.animateCamera(
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder(map.cameraPosition)
                                .bearing(0.0)  // Nord
                                .tilt(0.0)     // Kein Tilt
                                .build()
                        ),
                        300
                    )
                    CrashLogger.log("MapView: Zoomed to route overview (north-facing)")
                }
            } catch (e: Exception) {
                CrashLogger.logError("MapView", "POI overview zoom failed", e)
            }
        } else if (!showPoiOverview && wasShowingOverview && currentLocation != null) {
            // POI-Übersicht wurde deaktiviert: Zurück zum Fahrzeug mit Fahrtrichtung
            wasShowingOverview = false
            try {
                val pos = org.maplibre.android.geometry.LatLng(
                    currentLocation.lat,
                    currentLocation.lng
                )
                map.animateCamera(
                    CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder()
                            .target(pos)
                            .zoom(16.0)
                            .bearing(bearing.toDouble())  // Fahrtrichtung
                            .tilt(60.0)  // Navigation-Tilt
                            .build()
                    ),
                    500
                )
                CrashLogger.log("MapView: Zoomed back to vehicle (driving direction)")
            } catch (e: Exception) {
                CrashLogger.logError("MapView", "Zoom back to vehicle failed", e)
            }
        }
    }
}

/**
 * Erstellt ein Bitmap mit McDonald's Zeit-Label für die Karte
 * Zeigt Ankunftszeit und Umwegzeit - Farben passen sich an Light/Dark Mode an
 */
private fun createMcDonaldsLabelBitmap(arrivalMinutes: Int, detourMinutes: Int, isDarkTheme: Boolean): Bitmap {
    val arrivalText = "${arrivalMinutes}min"
    val detourText = "+${detourMinutes}min"

    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 32f
        typeface = Typeface.DEFAULT_BOLD
        color = MapColors.labelText(isDarkTheme)
    }

    val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f
        typeface = Typeface.DEFAULT
        color = MapColors.labelSecondaryText(isDarkTheme)
    }

    val arrivalBounds = Rect()
    val detourBounds = Rect()
    paint.getTextBounds(arrivalText, 0, arrivalText.length, arrivalBounds)
    smallPaint.getTextBounds(detourText, 0, detourText.length, detourBounds)

    val padding = 12
    val spacing = 4
    val width = maxOf(arrivalBounds.width(), detourBounds.width()) + padding * 2
    val height = arrivalBounds.height() + detourBounds.height() + spacing + padding * 2

    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)

    // Hintergrund
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MapColors.labelBackground(isDarkTheme)
        style = Paint.Style.FILL
    }
    canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 8f, 8f, bgPaint)

    // Rand
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MapColors.labelBorder(isDarkTheme)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    canvas.drawRoundRect(1f, 1f, width.toFloat() - 1f, height.toFloat() - 1f, 8f, 8f, borderPaint)

    // Ankunftszeit
    canvas.drawText(
        arrivalText,
        (width - arrivalBounds.width()) / 2f,
        padding.toFloat() + arrivalBounds.height(),
        paint
    )

    // Umwegzeit (kleiner)
    canvas.drawText(
        detourText,
        (width - detourBounds.width()) / 2f,
        padding.toFloat() + arrivalBounds.height() + spacing + detourBounds.height(),
        smallPaint
    )

    return bitmap
}

/**
 * Erstellt ein Bitmap mit Preis-Label für die Karte
 * Farben passen sich an Light/Dark Mode an (außer grün für günstigste)
 */
private fun createPriceLabelBitmap(price: Double, isCheapest: Boolean, isDarkTheme: Boolean): Bitmap {
    val priceText = String.format("%.2f€", price)

    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 36f
        typeface = Typeface.DEFAULT_BOLD
        // Bei günstigster immer weiß (auf grünem Hintergrund), sonst theme-aware
        color = if (isCheapest) Color.WHITE else MapColors.labelText(isDarkTheme)
    }

    val textBounds = Rect()
    paint.getTextBounds(priceText, 0, priceText.length, textBounds)

    val padding = 16
    val width = textBounds.width() + padding * 2
    val height = textBounds.height() + padding * 2

    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)

    // Hintergrund (grün für günstigste, sonst theme-aware)
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isCheapest) Color.parseColor("#4CAF50") else MapColors.labelBackground(isDarkTheme)
        style = Paint.Style.FILL
    }
    canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 8f, 8f, bgPaint)

    // Rand
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MapColors.labelBorder(isDarkTheme)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    canvas.drawRoundRect(1f, 1f, width.toFloat() - 1f, height.toFloat() - 1f, 8f, 8f, borderPaint)

    // Text
    canvas.drawText(
        priceText,
        padding.toFloat(),
        height.toFloat() - padding,
        paint
    )

    return bitmap
}

/** Badge an einer Route: Dauer groß, darunter [sub] („+7 min“). Gewählte Route invertiert, Angebot mit [bg]. */
private fun createRouteBadgeBitmap(main: String, sub: String?, selected: Boolean, isDarkTheme: Boolean, bg: Int? = null): Bitmap {
    val fg = if (bg != null) Color.WHITE else if (selected) MapColors.labelBackground(isDarkTheme) else MapColors.labelText(isDarkTheme)
    val back = bg ?: if (selected) MapColors.labelText(isDarkTheme) else MapColors.labelBackground(isDarkTheme)
    val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 34f; typeface = Typeface.DEFAULT_BOLD; color = fg }
    val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; typeface = Typeface.DEFAULT; color = fg }
    val bb = Rect().also { big.getTextBounds(main, 0, main.length, it) }
    val sb = Rect().also { if (sub != null) small.getTextBounds(sub, 0, sub.length, it) }
    val pad = 12
    val gap = if (sub != null) 6 else 0
    val width = maxOf(bb.width(), sb.width()) + pad * 2
    val height = bb.height() + sb.height() + gap + pad * 2
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 10f, 10f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = back; style = Paint.Style.FILL })
    canvas.drawRoundRect(1f, 1f, width - 1f, height - 1f, 10f, 10f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MapColors.labelBorder(isDarkTheme); style = Paint.Style.STROKE; strokeWidth = 2f })
    canvas.drawText(main, (width - bb.width()) / 2f - bb.left, pad.toFloat() - bb.top, big)
    if (sub != null) canvas.drawText(sub, (width - sb.width()) / 2f - sb.left, (pad + bb.height() + gap - sb.top).toFloat(), small)
    return bitmap
}

/** Index der getippten (nicht gewählten) Vorschau-Route: nahe ihrer grauen Linie oder ihres Badges. */
private fun findClickedPreviewRoute(click: LatLng, lines: List<PreviewLine>, zoomLevel: Double): Int? {
    val tol = when {
        zoomLevel >= 15 -> 120.0
        zoomLevel >= 13 -> 250.0
        zoomLevel >= 11 -> 500.0
        else -> 1000.0
    }
    val selected = lines.firstOrNull { it.selected } ?: return null
    val dSel = minDistanceToRoute(click, selected.route.geometry)
    return lines.filter { !it.selected }.map { l ->
        val dLine = l.segments.minOfOrNull { minDistanceToRoute(click, it) } ?: Double.MAX_VALUE
        val dBadge = l.badgePoint?.let { click.distanceTo(it) } ?: Double.MAX_VALUE
        l.index to minOf(dLine, dBadge)
    }.filter { (_, d) -> d < tol && d < dSel }.minByOrNull { it.second }?.first
}

/**
 * Minimale Distanz von Punkt zu Polyline — gemessen zu Liniensegmenten,
 * nicht nur zu Vertices (sonst werden Klicks zwischen weit auseinander
 * liegenden Vertices auf langen Geraden fälschlich verworfen).
 */
private fun minDistanceToRoute(point: LatLng, geometry: List<LatLng>): Double {
    if (geometry.isEmpty()) return Double.MAX_VALUE
    if (geometry.size == 1) return point.distanceTo(geometry[0])

    var minDist = Double.MAX_VALUE
    for (i in 0 until geometry.size - 1) {
        val dist = pointToSegmentDistance(point, geometry[i], geometry[i + 1])
        if (dist < minDist) {
            minDist = dist
        }
    }
    return minDist
}

/**
 * Distanz von Punkt p zum Segment a-b.
 * Projektion wird euklidisch in lat/lng-Space berechnet (für kurze Segmente
 * < 1km ausreichend genau), die finale Distanz aber per Haversine.
 */
private fun pointToSegmentDistance(p: LatLng, a: LatLng, b: LatLng): Double {
    val dx = b.lng - a.lng
    val dy = b.lat - a.lat
    val lenSq = dx * dx + dy * dy
    if (lenSq < 1e-12) return p.distanceTo(a)

    val t = (((p.lng - a.lng) * dx + (p.lat - a.lat) * dy) / lenSq).coerceIn(0.0, 1.0)
    val projected = LatLng(a.lat + t * dy, a.lng + t * dx)
    return p.distanceTo(projected)
}

/**
 * Berechnet dynamischen Zoom basierend auf Geschwindigkeit und Distanz zum nächsten Manöver
 * - Bei niedriger Geschwindigkeit (Stadt): Zoom 17-18
 * - Bei hoher Geschwindigkeit (Autobahn): Zoom 14-15
 * - Näher am Manöver: mehr reinzoomen
 */
private fun calculateDynamicZoom(speedMs: Float, distanceToManeuver: Double): Double {
    // Geschwindigkeitsbasierter Zoom (m/s -> km/h: *3.6)
    val speedKmh = speedMs * 3.6f
    val speedZoom = when {
        speedKmh < 20 -> 18.0    // Langsam/Stehend: sehr nah
        speedKmh < 50 -> 17.0    // Stadt: nah
        speedKmh < 80 -> 16.0    // Landstraße: mittel
        speedKmh < 120 -> 15.0   // Autobahn: weiter weg
        else -> 14.0             // Schnell: weit weg
    }

    // Distanzbasierter Zoom-Bonus (näher am Manöver = mehr reinzoomen)
    val distanceBonus = when {
        distanceToManeuver < 100 -> 1.5   // Unter 100m: deutlich näher
        distanceToManeuver < 300 -> 1.0   // Unter 300m: näher
        distanceToManeuver < 500 -> 0.5   // Unter 500m: leicht näher
        else -> 0.0
    }

    // Kombination: Basis-Zoom + Distanz-Bonus, max 18.5
    return (speedZoom + distanceBonus).coerceIn(14.0, 18.5)
}

/**
 * Positionspfeil in der Farbe der Route, mit feinem Rand in der Gegenfarbe und weichem Schatten: so hebt er sich von
 * der Routenlinie ab, auf der er liegt. Der Pfeil (48 dp) sitzt mittig im Bild, ringsum Platz für Rand und Schatten.
 */
private fun positionArrowBitmap(dpPx: Float, isDarkTheme: Boolean): Bitmap {
    val pad = 8f
    fun px(dp: Float) = (dp + pad) * dpPx
    val bitmap = Bitmap.createBitmap((64 * dpPx).toInt(), (64 * dpPx).toInt(), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val arrow = android.graphics.Path().apply {
        moveTo(px(24f), px(4f)); lineTo(px(40f), px(40f)); lineTo(px(24f), px(32f)); lineTo(px(8f), px(40f)); close()
    }
    // die Strichbreite rundet die Ecken
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL_AND_STROKE; strokeJoin = Paint.Join.ROUND }
    paint.color = if (isDarkTheme) Color.rgb(17, 17, 17) else Color.WHITE
    paint.strokeWidth = 8.5f * dpPx
    paint.setShadowLayer(2.5f * dpPx, 0f, 0f, Color.argb(if (isDarkTheme) 178 else 102, 0, 0, 0))
    canvas.drawPath(arrow, paint)
    paint.clearShadowLayer()
    paint.color = MapColors.routeColor(isDarkTheme)
    paint.strokeWidth = 4f * dpPx
    canvas.drawPath(arrow, paint)
    return bitmap
}

/** Ab so vielen Punkten im wachsenden Stück des gefahrenen Teils rückt das feste nach. */
private const val PASSED_NEAR_POINTS = 200
/** Erst ab so vielen Metern Unterschied wird das wachsende Stück neu gesetzt — der Pfeil verdeckt, was dazwischen liegt. */
private const val PASSED_STEP_M = 3.0
private val PASSED_PARTS = listOf("far", "near")

/**
 * Stand der grauen Linie über dem gefahrenen Teil der Route [line] ([cum] = Meter ab Start je Punkt): bis Punkt [far]
 * liegt sie fest, dahinter wächst sie bis [alongM] Meter nach dem Start.
 */
private class PassedTrack(val line: List<LatLng>, val cum: DoubleArray) {
    var far = 0
    var alongM = 0.0
}

private fun removePassed(style: Style) {
    PASSED_PARTS.forEach {
        style.removeLayer("passed-$it-layer")
        style.removeSource("passed-$it-source")
    }
}

/**
 * Legt den gefahrenen Teil der Route grau über ihre Linie, bis dorthin, wo der Pfeil ([pos]) auf ihr steht — gesucht
 * um [nearM] herum, den Stand der Fahrt in Metern ab Start; fehlt eins von beiden, bleibt die Linie, wie sie ist. In
 * zwei Stücken: das hintere liegt fest und rückt nur nach, wenn das vordere lang wird — so bleibt klein, was laufend neu
 * gesetzt wird. [create] legt die Ebenen zuoberst an (der Positionspfeil gehört danach wieder darüber); ohne sie ändert
 * sich nur, was schon liegt.
 */
private fun showPassed(style: Style, track: PassedTrack, nearM: Double?, pos: LatLng?, isDarkTheme: Boolean, create: Boolean = false) {
    try {
        val line = track.line
        val cum = track.cum
        val alongM = if (nearM != null && pos != null) alongLine(line, cum, pos, nearM) else track.alongM
        if (!create && kotlin.math.abs(alongM - track.alongM) < PASSED_STEP_M) return
        val created = style.getSource("passed-far-source") == null
        if (created && !create) return
        track.alongM = alongM
        var near = passedLine(line, cum, track.alongM, track.far)
        val moved = near.size > PASSED_NEAR_POINTS
        if (moved) {
            track.far += near.size - 2  // der letzte Punkt der Linie vor dem Standort
            near = passedLine(line, cum, track.alongM, track.far)
        }
        if (created) PASSED_PARTS.forEach {
            style.addSource(GeoJsonSource("passed-$it-source", multiLineGeoJson(emptyList())))
            // etwas breiter als die Route, damit auch die Verkehrsfarbe darunter verschwindet
            style.addLayer(LineLayer("passed-$it-layer", "passed-$it-source").withProperties(
                PropertyFactory.lineColor(MapColors.altLine(isDarkTheme)), PropertyFactory.lineWidth(7f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
        }
        if (created || moved) style.getSourceAs<GeoJsonSource>("passed-far-source")?.setGeoJson(multiLineGeoJson(listOf(line.subList(0, track.far + 1))))
        style.getSourceAs<GeoJsonSource>("passed-near-source")?.setGeoJson(multiLineGeoJson(listOf(near)))
    } catch (e: Exception) {
        CrashLogger.logError("MapView", "showPassed failed", e)
    }
}

/**
 * Gebäude als Körper aus Milchglas in ihrer Höhe: durchscheinende Wände, das Dach als helle Fläche, Ecken gerundet, am
 * Boden ein heller Rand und ein weicher Schatten — nur nah herangezoomt, wo die geneigte Fahransicht sie zeigt. Über
 * den Straßen, damit ein Haus die Straße dahinter verdeckt, aber unter Beschriftungen und allem, was später dazukommt
 * (Route, Marker). Bringt der Stil schon Körper mit, bleibt er, wie er ist.
 */
private fun add3dBuildings(style: Style, isDarkTheme: Boolean) {
    try {
        if (style.layers.any { it is FillExtrusionLayer }) return
        val flats = style.layers.filterIsInstance<FillLayer>().filter { it.sourceLayer == "building" }
        val flat = flats.lastOrNull() ?: return
        val height = Expression.get("render_height")
        val ground = Expression.get("render_min_height")
        // Umrisse, deren Teile einzeln erfasst sind, zählen nicht doppelt
        val shown = Expression.not(Expression.has("hide_3d"))
        fun body(id: String, color: String, opacity: Float, base: Expression) =
            FillExtrusionLayer(id, flat.sourceId).withSourceLayer("building").withProperties(
                PropertyFactory.fillExtrusionColor(android.graphics.Color.parseColor(color)),
                PropertyFactory.fillExtrusionHeight(height),
                PropertyFactory.fillExtrusionBase(base),
                PropertyFactory.fillExtrusionOpacity(opacity),
                PropertyFactory.fillExtrusionRoundedCornerDistance(BUILDING_CORNER_M)).apply {
                setFilter(shown)
                minZoom = 15f
            }
        fun outline(id: String, color: String, opacity: Float, width: Expression) =
            LineLayer(id, flat.sourceId).withSourceLayer("building").withProperties(
                PropertyFactory.lineColor(android.graphics.Color.parseColor(color)),
                PropertyFactory.lineOpacity(opacity),
                PropertyFactory.lineWidth(width),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)).apply { minZoom = 15f }
        val walls = body("building-3d", if (isDarkTheme) "#8A93A3" else "#F2F6FA", if (isDarkTheme) 0.2f else 0.3f, ground)
        // das Dach ist nur die oberste Schicht des Körpers, heller und deutlicher als die Wände
        val roof = body("building-3d-roof", if (isDarkTheme) "#D5DCE8" else "#FFFFFF", if (isDarkTheme) 0.22f else 0.65f,
            Expression.max(ground, Expression.subtract(height, Expression.literal(BUILDING_ROOF_M))))
        val roads = style.layers.lastOrNull { (it as? LineLayer)?.sourceLayer == "transportation" }
        style.addLayerAbove(walls, (roads ?: flat).id)
        style.addLayerAbove(roof, walls.id)
        // weiches Licht, fest zum Bildschirm: die Seiten eines Körpers sind verschieden hell, und beim Drehen der Karte
        // bleibt die Schattenseite dieselbe
        style.light?.apply {
            anchor = Property.ANCHOR_VIEWPORT
            position = Position.fromPosition(1.5f, 250f, 35f)
            intensity = if (isDarkTheme) 0.35f else 0.4f
        }
        // Schatten am Boden: eine unscharfe Linie unter den Grundrissen, von der nur die äußere Hälfte sichtbar bleibt
        val shadowWidth = Expression.interpolate(Expression.exponential(2f), Expression.zoom(),
            Expression.stop(15, 3f), Expression.stop(18, 22f))
        style.addLayerBelow(outline("building-shadow", "#000000", if (isDarkTheme) 0.6f else 0.2f, shadowWidth)
            .withProperties(PropertyFactory.lineBlur(shadowWidth)), flats.first().id)
        // heller Rand am Boden, durch den Körper hindurch zu sehen
        style.addLayerAbove(outline("building-edge", if (isDarkTheme) "#C5CEDD" else "#FFFFFF", if (isDarkTheme) 0.3f else 0.95f,
            Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(15, 0.6f), Expression.stop(18, 2f)))
            .apply { setFilter(shown) }, flat.id)
        // der Grundriss darunter bekommt dieselbe Rundung, sonst schauen seine Ecken unter dem Körper hervor
        flats.forEach { it.setProperties(PropertyFactory.fillRoundedCornerDistance(BUILDING_CORNER_M)) }
    } catch (e: Exception) {
        CrashLogger.logError("MapView", "add3dBuildings failed", e)
    }
}

/**
 * Zeichnet die Route mit Traffic-Farben.
 * Erstellt separate LineLayer für jede Verkehrsstufe (grün/gelb/orange/rot).
 */
private fun drawTrafficRoute(style: Style, route: Route, isDarkTheme: Boolean) {
    // 1. Basis-Route als Outline (breiter, dunkel) zuerst zeichnen
    val coordinatesJson = route.geometry.joinToString(",") { pt ->
        "[${pt.lng},${pt.lat}]"
    }
    val baseGeoJson = """
        {
            "type": "Feature",
            "geometry": {
                "type": "LineString",
                "coordinates": [$coordinatesJson]
            }
        }
    """.trimIndent()

    val baseSource = GeoJsonSource("route-source", baseGeoJson)
    style.addSource(baseSource)

    // Hauptroute in normaler Farbe (Traffic-Segmente werden darüber gezeichnet)
    val baseLayer = LineLayer("route-layer", "route-source").apply {
        setProperties(
            PropertyFactory.lineColor(MapColors.routeColor(isDarkTheme)),
            PropertyFactory.lineWidth(6f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
        )
    }
    style.addLayer(baseLayer)

    // 2. Traffic-Segmente nach Level gruppieren und darüber zeichnen (nur echter Stau: orange/rot)
    val segmentsByLevel = route.trafficSegments
        .filter { it.level == TrafficLevel.ORANGE || it.level == TrafficLevel.RED }
        .groupBy { it.level }

    for ((level, segments) in segmentsByLevel) {
        val levelName = level.name.lowercase()
        val color = when (level) {
            TrafficLevel.GREEN -> continue
            TrafficLevel.YELLOW -> continue  // Leichte Verlangsamung nicht anzeigen
            TrafficLevel.ORANGE -> MapColors.TRAFFIC_ORANGE
            TrafficLevel.RED -> MapColors.TRAFFIC_RED
        }

        // MultiLineString aus allen Segmenten dieses Levels
        val lineStrings = segments.mapNotNull { segment ->
            val startIdx = segment.startIndex.coerceIn(0, route.geometry.size - 1)
            val endIdx = segment.endIndex.coerceIn(startIdx + 1, route.geometry.size)

            if (endIdx > startIdx && startIdx < route.geometry.size) {
                val points = route.geometry.subList(startIdx, endIdx.coerceAtMost(route.geometry.size))
                if (points.size >= 2) {
                    val coords = points.joinToString(",") { "[${it.lng},${it.lat}]" }
                    "[$coords]"
                } else null
            } else null
        }

        if (lineStrings.isNotEmpty()) {
            val geoJson = """
                {
                    "type": "Feature",
                    "geometry": {
                        "type": "MultiLineString",
                        "coordinates": [${lineStrings.joinToString(",")}]
                    }
                }
            """.trimIndent()

            val source = GeoJsonSource("traffic-source-$levelName", geoJson)
            style.addSource(source)

            val lineLayer = LineLayer("traffic-layer-$levelName", "traffic-source-$levelName").apply {
                setProperties(
                    PropertyFactory.lineColor(color),
                    PropertyFactory.lineWidth(5f),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                )
            }
            style.addLayer(lineLayer)
        }
    }
}

/**
 * Zeichnet alternative Routen.
 * - Route-Übersicht (nicht navigierend): Komplette Routen mit +X Min Badge in Mitte
 * - Während Navigation: Nur abweichende Teile mit Badge am Abzweigpunkt
 */
private val ALT_LAYERS = listOf("alt-badge-sel-layer", "alt-badge-layer", "alt-line-layer", "alt-casing-layer",
    "offer-badge-layer", "offer-line-layer", "offer-casing-layer")
private val ALT_SOURCES = listOf("alt-badge-sel-source", "alt-badge-source", "alt-line-source", "offer-badge-source", "offer-line-source")

/** Alle Alternativ-/Angebots-Layer weg — am Anfang jedes Route-Effekts, auch ohne Route. */
private fun removeAlternativeLayers(style: Style) {
    try {
        ALT_LAYERS.forEach { style.removeLayer(it) }
        ALT_SOURCES.forEach { style.removeSource(it) }
        (0 until 4).forEach { style.removeImage("alt-badge-$it") }
        style.removeImage("offer-badge")
    } catch (e: Exception) {
        CrashLogger.logError("MapView", "removeAlternativeLayers failed", e)
    }
}

private fun multiLineGeoJson(lines: List<List<LatLng>>): String =
    """{"type":"Feature","geometry":{"type":"MultiLineString","coordinates":[${
        lines.filter { it.size >= 2 }.joinToString(",") { l -> "[" + l.joinToString(",") { "[${it.lng},${it.lat}]" } + "]" }
    }]}}"""

private fun pointsGeoJson(points: List<Pair<LatLng, String>>): String =
    """{"type":"FeatureCollection","features":[${
        points.joinToString(",") { (p, icon) -> """{"type":"Feature","geometry":{"type":"Point","coordinates":[${p.lng},${p.lat}]},"properties":{"icon":"$icon"}}""" }
    }]}"""

/** Linie mit Kontur, unter der Hauptroute (Z: Alternativen < Hauptroute < Verkehr < Badges < Puck). */
private fun addCasedLine(style: Style, prefix: String, lines: List<List<LatLng>>, color: Int, casing: Int, width: Float) {
    if (lines.none { it.size >= 2 }) return
    style.addSource(GeoJsonSource("$prefix-line-source", multiLineGeoJson(lines)))
    val casingLayer = LineLayer("$prefix-casing-layer", "$prefix-line-source").withProperties(
        PropertyFactory.lineColor(casing), PropertyFactory.lineWidth(width + 3f),
        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND))
    val lineLayer = LineLayer("$prefix-line-layer", "$prefix-line-source").withProperties(
        PropertyFactory.lineColor(color), PropertyFactory.lineWidth(width),
        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND))
    if (style.getLayer("route-layer") != null) {
        style.addLayerBelow(casingLayer, "route-layer")
        style.addLayerAbove(lineLayer, "$prefix-casing-layer")
    } else {
        style.addLayer(casingLayer)
        style.addLayer(lineLayer)
    }
}

private fun addBadgeLayer(style: Style, id: String, points: List<Pair<LatLng, String>>, overlap: Boolean) {
    if (points.isEmpty()) return
    style.addSource(GeoJsonSource("$id-source", pointsGeoJson(points)))
    style.addLayer(SymbolLayer("$id-layer", "$id-source").withProperties(
        PropertyFactory.iconImage("{icon}"),
        PropertyFactory.iconAllowOverlap(overlap),
        PropertyFactory.iconIgnorePlacement(overlap)))
}

/**
 * Vorschau: andere Routen nur mit ihrem abweichenden Teil (hellgrau mit Kontur), Badges an jeder Route
 * (Dauer + Differenz zur schnellsten). Kollidierende Alternativ-Badges blendet MapLibre aus; der der
 * gewählten Route darf überlappen.
 */
private fun drawPreviewLines(style: Style, lines: List<PreviewLine>, isDarkTheme: Boolean) {
    addCasedLine(style, "alt", lines.filter { !it.selected }.flatMap { it.segments },
        MapColors.altLine(isDarkTheme), MapColors.altCasing(isDarkTheme), 5f)
    lines.forEach { l -> style.addImage("alt-badge-${l.index}", createRouteBadgeBitmap(l.badgeMain, l.badgeSub, l.selected, isDarkTheme)) }
    addBadgeLayer(style, "alt-badge", lines.filter { !it.selected }.mapNotNull { l -> l.badgePoint?.let { it to "alt-badge-${l.index}" } }, overlap = false)
    addBadgeLayer(style, "alt-badge-sel", lines.filter { it.selected }.mapNotNull { l -> l.badgePoint?.let { it to "alt-badge-${l.index}" } }, overlap = true)
    CrashLogger.log("MapView: Vorschau ${lines.size} Routen, gewählt ${lines.firstOrNull { it.selected }?.index}")
}

/** Umleitungs-Angebot: abweichender Teil grün, Badge „−N min“ in seiner Mitte. */
private fun drawRerouteOffer(style: Style, offer: RerouteOffer, isDarkTheme: Boolean) {
    val segs = offer.segments.map { it.geometry }
    addCasedLine(style, "offer", segs, MapColors.offerLine(isDarkTheme), MapColors.altCasing(isDarkTheme), 6f)
    val at = offer.segments.maxByOrNull { it.lengthM }?.geometry?.let { RouteAlternatives.midpoint(it) } ?: return
    val minutes = Math.round(offer.savingS / 60.0)
    style.addImage("offer-badge", createRouteBadgeBitmap("−$minutes min", null, false, isDarkTheme, MapColors.offerLine(isDarkTheme)))
    addBadgeLayer(style, "offer-badge", listOf(at to "offer-badge"), overlap = true)
    CrashLogger.log("MapView: Umleitungs-Angebot gezeichnet (${segs.size} Segmente)")
}

/**
 * Bringt den Location-Layer nach ganz oben (über alle anderen Layer).
 * Muss aufgerufen werden nachdem Route/Traffic gezeichnet wurden.
 *
 * Why: MapLibre detacht ein Layer-Objekt beim removeLayer; das gleiche
 * Objekt erneut via addLayer() anzuhängen failt silent. Daher wird der
 * Layer mit identischen Properties neu konstruiert.
 */
private fun bringLocationLayerToTop(style: Style, currentRotation: Float) {
    try {
        // Source muss existieren — sonst gibt es nichts wieder anzuhängen.
        if (style.getSource("location-source") == null) return

        if (style.getLayer("location-layer") != null) {
            style.removeLayer("location-layer")
        }

        val newLayer = SymbolLayer("location-layer", "location-source").apply {
            setProperties(
                PropertyFactory.iconImage("position-arrow"),
                PropertyFactory.iconSize(1.2f),
                PropertyFactory.iconRotate(currentRotation),
                PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true)
            )
        }
        style.addLayer(newLayer)
    } catch (e: Exception) {
        CrashLogger.logError("MapView", "bringLocationLayerToTop failed", e)
    }
}
