package de.dalang.nav

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import kotlinx.coroutines.launch
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalFocusManager
import androidx.activity.compose.BackHandler
import de.dalang.nav.destinations.DestinationsRepository
import de.dalang.nav.destinations.FavoriteType
import de.dalang.nav.destinations.SavedDestination
import de.dalang.nav.navigation.BackAction
import de.dalang.nav.navigation.askNotificationPermission
import de.dalang.nav.navigation.LatLng
import de.dalang.nav.navigation.backAction
import de.dalang.nav.navigation.Poi
import de.dalang.nav.navigation.PoiRepository
import de.dalang.nav.navigation.PoiType
import de.dalang.nav.navigation.WaypointType
import de.dalang.nav.navigation.BikeProfile
import de.dalang.nav.navigation.RouteLoading
import de.dalang.nav.navigation.VALHALLA_BASE_URL
import de.dalang.nav.navigation.normalizeValhallaBaseUrl
import de.dalang.nav.navigation.TravelMode
import de.dalang.nav.search.SearchResult
import de.dalang.nav.settings.FuelType
import de.dalang.nav.settings.SettingsRepository
import de.dalang.nav.settings.ThemeMode
import de.dalang.nav.ui.components.FavoriteAddressDialog
import de.dalang.nav.ui.components.HereSettingsDialog
import de.dalang.nav.ui.components.MapObstruction
import de.dalang.nav.ui.components.MapPanel
import de.dalang.nav.ui.components.ManeuverBanner
import de.dalang.nav.ui.components.MapViewComposable
import de.dalang.nav.ui.components.NavCameraState
import de.dalang.nav.ui.components.NavigationPanel
import de.dalang.nav.ui.components.OfflineMapsDialog
import de.dalang.nav.ui.components.PoiSelectionDialog
import de.dalang.nav.ui.components.RecentDestinationsDropdown
import de.dalang.nav.ui.components.RouteLoadingPanel
import de.dalang.nav.ui.components.SearchBar
import de.dalang.nav.ui.components.routePanelAlignment
import de.dalang.nav.ui.components.AppDialog
import de.dalang.nav.ui.components.UpdateDialog
import de.dalang.nav.update.StartupUpdate
import de.dalang.nav.update.UpdatePolicy
import de.dalang.nav.update.UpdateStatus
import de.dalang.nav.ui.theme.DaLangTheme
import de.dalang.nav.util.CrashLogger
import de.dalang.nav.transit.TransitPhase
import de.dalang.nav.ui.transit.RealtimeSettingsDialog
import de.dalang.nav.ui.transit.TRANSITOUS_SOURCES_URL
import de.dalang.nav.ui.transit.TransitPanel
import de.dalang.nav.ui.transit.mapItinerary
import de.dalang.nav.util.DebugReporter
import de.dalang.nav.util.DebugUpload
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Stop

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val locationPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        CrashLogger.log("MainActivity: Location permission result received")
        try {
            when {
                permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true -> {
                    CrashLogger.log("MainActivity: Fine location granted")
                    viewModel.startLocationUpdates()
                }
                permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true -> {
                    CrashLogger.log("MainActivity: Coarse location granted")
                    viewModel.startLocationUpdates()
                }
                else -> {
                    CrashLogger.log("MainActivity: Location permission denied")
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "Permission callback failed", e)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogger.log("MainActivity: onCreate")

        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "setDecorFitsSystemWindows failed", e)
        }

        try {
            checkLocationPermission()
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "checkLocationPermission failed", e)
        }

        // Dev: adb shell am start -S -n de.dalang.nav/.MainActivity --ed lat <lat> --ed lng <lng> --es name "Ziel"
        intent?.takeIf { savedInstanceState == null && it.hasExtra("lat") && it.hasExtra("lng") }?.let {
            viewModel.startNavigationTo(
                it.getDoubleExtra("lat", 0.0), it.getDoubleExtra("lng", 0.0),
                it.getStringExtra("name") ?: "Ziel"
            )
        }

        setContent {
            val isDarkOverride by viewModel.isDarkOverride.collectAsState()
            DaLangTheme(darkThemeOverride = isDarkOverride) {
                DaLangAppContent(viewModel = viewModel)
            }
        }
    }

    private fun checkLocationPermission() {
        CrashLogger.log("MainActivity: checkLocationPermission")
        try {
            when {
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED -> {
                    CrashLogger.log("MainActivity: Already have fine location permission")
                    viewModel.startLocationUpdates()
                }
                else -> {
                    CrashLogger.log("MainActivity: Requesting location permission")
                    locationPermissionRequest.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "checkLocationPermission failed", e)
        }
    }

    override fun onResume() {
        super.onResume()
        CrashLogger.log("MainActivity: onResume")
        try {
            viewModel.onUiVisible(true)
            if (hasLocationPermission()) {
                viewModel.startLocationUpdates()
            }
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "onResume failed", e)
        }
    }

    override fun onPause() {
        super.onPause()
        CrashLogger.log("MainActivity: onPause")
        try {
            viewModel.onUiVisible(false)  // ÖPNV-Begleitung: im Hintergrund seltener GPS in Warte-/Fahrphasen
            // Location updates weiterlaufen lassen wenn Navigation oder ÖPNV-Begleitung aktiv
            if (!viewModel.navigationState.value.isNavigating && !viewModel.transit.state.value.companion) {
                viewModel.stopLocationUpdates()
            }
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "onPause failed", e)
        }
    }

    private fun hasLocationPermission(): Boolean {
        return try {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            CrashLogger.logError("MainActivity", "hasLocationPermission check failed", e)
            false
        }
    }
}

/**
 * Drehen des Geräts: die Activity wird dabei nicht neu erzeugt (`configChanges` im Manifest) — Compose legt die Oberfläche
 * für die neue Lage neu aus, Karte, offene Dialoge und Eingaben bleiben, wie sie sind. So übersteht auch ein gerade
 * eingetippter Schlüssel (HERE, DB-Zugangsdaten, Upload-Adresse) die Drehung, ohne dass er dafür in den gesicherten
 * Instanz-Zustand geschrieben werden müsste: der wandert als Bundle zum System, wird dort über den Prozess hinaus
 * aufbewahrt und kann in Fehlerberichten des Geräts auftauchen. Dort hinein (`rememberSaveable`) kommen nur harmlose
 * Schalter wie „Dialog ist offen“, damit sie auch die übrigen Neustarts der Activity überstehen (Tag/Nacht-Wechsel,
 * Schriftgröße); Eingabefelder mit Geheimnissen bleiben bei `remember`.
 */
@Composable
fun DaLangAppContent(viewModel: MainViewModel) {
    val currentLocation by viewModel.currentLocation.collectAsState()
    val displayLocation by viewModel.displayLocation.collectAsState()
    val heading by viewModel.heading.collectAsState()
    val speed by viewModel.speed.collectAsState()
    val bearing by viewModel.bearing.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val searchResults by viewModel.searchResults.collectAsState()
    val isSearching by viewModel.isSearching.collectAsState()
    val navigationState by viewModel.navigationState.collectAsState()
    val clickedLocation by viewModel.clickedLocation.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val infoMessage by viewModel.infoMessage.collectAsState()
    val isRecalculatingRoute by viewModel.isRecalculatingRoute.collectAsState()
    val selectedRouteIndex by viewModel.selectedRouteIndex.collectAsState()
    val previewLines by viewModel.previewLines.collectAsState()
    val rerouteOffer by viewModel.rerouteOffer.collectAsState()
    val travelMode by viewModel.travelMode.collectAsState()
    val isDarkOverride by viewModel.isDarkOverride.collectAsState()
    // ÖPNV: eigener Zustand (TransitController); auf Fußwegen der Begleitung führt die Karte wie im Fuß-Modus
    val transitState by viewModel.transit.state.collectAsState()
    val transitWalk = transitState.walk
    // Karte: den Fußabschnitt, über den gerade die Fußroute führt, nicht doppelt zeichnen; passierte Zwischenhalte weg (mapItinerary)
    val transitGuidance = transitState.guidance
    // auf der Luftlinie (keine Fußroute, nur die Richtung) bleibt der Fußweg der Auskunft stehen
    val walkRouted = transitWalk != null && !transitWalk.beeline
    // nach dem Ausstieg schließt ein kurzer Verbinder den Halt an den Beginn der Fußroute an
    val walkStart = transitWalk?.route?.geometry?.firstOrNull()
    val transitOnMap = remember(transitState.shown, transitGuidance?.legIndex, transitGuidance?.nextStopIndex, transitGuidance?.phase, walkRouted, walkStart) {
        transitState.shown?.let { mapItinerary(it, transitGuidance, walkRouted, walkStart) }
    }

    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // Settings
    val settingsRepository = remember { SettingsRepository(context) }

    // Auto-Update beim Start (einmal pro Prozess, im Hintergrund, Fehler nur im Log)
    val startupUpdateRepo = remember { StartupUpdate.repository(context) }
    val startupUpdateStatus by startupUpdateRepo.status.collectAsState()
    var showStartupUpdate by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { StartupUpdate.checkOnce(context, settingsRepository) }
    LaunchedEffect(startupUpdateStatus, navigationState.isNavigating) {
        val st = startupUpdateStatus
        if (!showStartupUpdate && st is UpdateStatus.UpdateAvailable &&
            UpdatePolicy.shouldShow(
                st.info.versionCode,
                startupUpdateRepo.parseVersionCode(startupUpdateRepo.getCurrentVersion()),
                navigationState.isNavigating,
                settingsRepository.updateLaterVersionCode, settingsRepository.updateLaterAtMs,
                System.currentTimeMillis()
            )
        ) showStartupUpdate = true
    }
    if (showStartupUpdate) {
        UpdateDialog(
            repository = startupUpdateRepo,
            closeLabel = "Später",
            onDismiss = {
                showStartupUpdate = false
                (startupUpdateStatus as? UpdateStatus.UpdateAvailable)?.let {
                    settingsRepository.updateLaterVersionCode = it.info.versionCode
                    settingsRepository.updateLaterAtMs = System.currentTimeMillis()
                }
            }
        )
    }

    var preferredFuelType by remember { mutableStateOf(settingsRepository.preferredFuelType) }
    var vehicleRangeKm by remember { mutableStateOf(settingsRepository.vehicleRangeKm) }
    var progressByTime by remember { mutableStateOf(settingsRepository.progressByTime) }
    var poiSettingsVersion by remember { mutableIntStateOf(0) }  // Trigger für POI Layer Update

    // Destinations (Favoriten & letzte Ziele)
    val destinationsRepository = remember { DestinationsRepository(context) }
    var homeAddress by remember { mutableStateOf(destinationsRepository.getFavorite(FavoriteType.HOME)) }
    var workAddress by remember { mutableStateOf(destinationsRepository.getFavorite(FavoriteType.WORK)) }
    var recentDestinations by remember { mutableStateOf(destinationsRepository.getRecentDestinations()) }
    var isSearchFieldFocused by remember { mutableStateOf(false) }
    var showFavoriteDialog by rememberSaveable { mutableStateOf(false) }
    var editingFavoriteType by rememberSaveable { mutableStateOf<FavoriteType?>(null) }

    // Derived state: Dropdown zeigen wenn Suchfeld fokussiert UND leer UND nicht navigierend
    val showRecentDestinations by remember {
        derivedStateOf {
            isSearchFieldFocused && searchQuery.isEmpty() && !navigationState.isNavigating && !showFavoriteDialog
        }
    }

    // Routenberechnung nach Zielauswahl (vor der Vorschau). Name kommt erst mit der Route in den State → hier merken.
    // Ziel gewählt, noch keine Route — auch nach einem Fehlschlag, solange der Retry läuft (Umschalter und ✕ bleiben erreichbar)
    val routeLoading by viewModel.routeLoading.collectAsState()
    val isLoadingRoute = routeLoading != null && !navigationState.isNavigating && navigationState.route == null
    var loadingDestinationName by remember { mutableStateOf<String?>(null) }
    // clearRoute bricht die laufende Berechnung bzw. den GPS-Retry im ViewModel ab
    fun cancelRouteLoading() = viewModel.clearRoute()

    // Gemessene Größe der Panels und der ganzen Fläche: daraus, was die Karte verdeckt ist (Kamera-Rand) und wo der
    // Debug-Knopf Platz hat. Die Größe ändert sich nicht während der Ein-/Ausblend-Animation, nur mit dem Inhalt.
    // Je Panel-Art und Lage getrennt: Vorschau und Fahr-Panel teilen sich einen Platz, sind aber verschieden groß — das
    // Maß des einen darf nie für das andere gelten, auch nicht für den einen Bildaufbau des Wechsels.
    val panelSizes = remember { mutableStateMapOf<Pair<MapPanel, Boolean>, Pair<Int, Int>>() }
    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    var waypointSize by remember { mutableStateOf(IntSize.Zero) }
    var bannerSize by remember { mutableStateOf(IntSize.Zero) }

    // Callback wenn ein gespeichertes Ziel ausgewählt wird
    fun onSavedDestinationSelected(destination: SavedDestination) {
        isSearchFieldFocused = false
        keyboardController?.hide()
        loadingDestinationName = destination.name
        // Als SearchResult behandeln und Route berechnen
        viewModel.selectDestination(
            SearchResult(
                displayName = destination.name,
                lat = destination.lat,
                lon = destination.lng,
                type = "saved"
            )
        )
    }

    // POI Search State
    val poiRepository = remember { PoiRepository() }
    var showPoiDialog by remember { mutableStateOf(false) }
    var selectedPoiType by remember { mutableStateOf<PoiType?>(null) }
    var poiResults by remember { mutableStateOf<List<Poi>>(emptyList()) }
    var isSearchingPoi by remember { mutableStateOf(false) }

    // McDonald's Suche - zeigt Dialog wie bei Tankstellen
    fun searchMcDonalds() {
        val location = currentLocation ?: return
        val route = navigationState.route
        if (route != null && route.geometry.isNotEmpty()) {
            selectedPoiType = PoiType.MCDONALDS
            showPoiDialog = true
            isSearchingPoi = true
            poiResults = emptyList()
            scope.launch {
                poiResults = poiRepository.searchAlongRoute(PoiType.MCDONALDS, route.geometry, location)
                isSearchingPoi = false
            }
        }
    }

    // POI Suche starten - entlang der Route wenn vorhanden (für Tankstellen)
    fun searchPoi(type: PoiType) {
        val location = currentLocation ?: return
        selectedPoiType = type
        showPoiDialog = true
        isSearchingPoi = true
        poiResults = emptyList()

        scope.launch {
            val route = navigationState.route
            poiResults = if (route != null && route.geometry.isNotEmpty()) {
                // Suche entlang der Route
                poiRepository.searchAlongRoute(type, route.geometry, location)
            } else {
                // Fallback: Suche in der Nähe
                poiRepository.searchNearby(type, location)
            }
            isSearchingPoi = false
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }

    // Bildschirm anlassen während Navigation und ÖPNV-Begleitung — dort in jeder Phase bis zur Ankunft
    // (TransitUiState.keepScreenOn). Als Flag des Fensters, nicht an einer einzelnen View: es gilt, solange die App
    // sichtbar ist, gleich was gerade darüber liegt (Menü, Dialog). Hinter dem Sperrbildschirm wirkt es nicht: wer den
    // Bildschirm einschaltet, ohne zu entsperren, bekommt die Abschaltzeit des Systems. Jeder Wechsel steht im App-Log.
    val keepScreenOn = navigationState.isNavigating || transitState.keepScreenOn
    DisposableEffect(keepScreenOn) {
        val window = (context as? android.app.Activity)?.window
        if (keepScreenOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CrashLogger.log("MainActivity: Bildschirm anlassen: ${if (keepScreenOn) "ja" else "nein"}")
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // POI-Marker und McDonald's-Übersicht ausblenden wenn Navigation startet
    // Außerdem: Ziel als letztes Ziel speichern
    LaunchedEffect(navigationState.isNavigating, transitState.companion, navigationState.destination, navigationState.destinationName) {
        if ((navigationState.isNavigating || transitState.companion) && navigationState.destination != null) {
            selectedPoiType = null
            poiResults = emptyList()
            isSearchFieldFocused = false

            // Ziel als letztes Ziel speichern
            val destName = navigationState.destinationName
            if (!destName.isNullOrBlank()) {
                val savedDest = SavedDestination(
                    name = destName,
                    lat = navigationState.destination!!.lat,
                    lng = navigationState.destination!!.lng
                )
                destinationsRepository.addRecentDestination(savedDest)
                recentDestinations = destinationsRepository.getRecentDestinations()
                CrashLogger.log("MainActivity: Saved destination to recent: $destName")
            }
        }
    }

    // Fehler als Snackbar anzeigen
    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            snackbarHostState.showSnackbar(
                message = it,
                duration = SnackbarDuration.Long
            )
            viewModel.clearError()
        }
    }

    // Info-Meldung kurz anzeigen (auto-dismiss)
    LaunchedEffect(infoMessage) {
        infoMessage?.let {
            snackbarHostState.showSnackbar(
                message = it,
                duration = SnackbarDuration.Short
            )
            viewModel.clearInfoMessage()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        snackbarHost = {
            // während der Fahrt über der Fahrt-Anzeige: sonst verdeckt eine Meldung Ankunft und Restzeit
            val side = routePanelAlignment(isNavigating = false) == Alignment.BottomStart
            val barPx = panelSizes[MapPanel.DRIVE to side]?.second?.takeIf { navigationState.isNavigating }
            SnackbarHost(
                snackbarHostState,
                if (barPx != null) Modifier.padding(bottom = with(LocalDensity.current) { barPx.toDp() })
                else Modifier.navigationBarsPadding()
            )
        },
        // Edge-to-edge: Karte und Panels bis an den Bildschirmrand; Abstand zu Status-/Navigationsleiste
        // halten die Elemente selbst (statusBarsPadding bzw. navigationBars-Padding in den Panels).
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { paddingValues ->
    Box(modifier = Modifier.fillMaxSize().padding(paddingValues).onSizeChanged { rootSize = it }) {
        // Was das gerade sichtbare Panel von der Karte verdeckt: unten seine Höhe, im Querformat als Spalte links seine
        // Breite (das Fahr-Panel bleibt auch dort unten). null = (noch) nichts gemessen, die Karte schätzt.
        val density = LocalDensity.current
        val sideColumn = routePanelAlignment(isNavigating = false) == Alignment.BottomStart
        val navPanel = if (navigationState.isNavigating) MapPanel.DRIVE else MapPanel.ROUTE_PREVIEW
        val shownPanel = when {
            transitState.open -> MapPanel.TRANSIT
            navigationState.route != null -> navPanel
            isLoadingRoute -> MapPanel.LOADING
            else -> null
        }
        // Oben steht während der Fahrt die Manöver-Anzeige, im Hochformat über die ganze Breite: sie verdeckt die Karte
        // wie die Statusleiste, und was sonst oben rechts sitzt (Zwischenziel, Debug-Knopf), rückt um ihre Höhe nach unten
        val statusBarPx = WindowInsets.statusBars.getTop(density)
        val topDropPx = if (navigationState.isNavigating && !sideColumn) (bannerSize.height - statusBarPx).coerceAtLeast(0) else 0
        val obstruction = MapObstruction.ofShown(statusBarPx + topDropPx, shownPanel, sideColumn, panelSizes)
        fun measured(panel: MapPanel): (IntSize) -> Unit = { panelSizes[panel to sideColumn] = it.width to it.height }
        // Debug-Knopf nach oben, sobald das Panel bis an ihn heranreicht (vor der ersten Messung: ÖPNV-Vorschau im Hochformat)
        val fabOnTop = obstruction?.takeIf { rootSize.height > 0 }?.let { NavCameraState.fabOnTop(rootSize.height, it, density.density) }
            ?: (transitState.open && transitState.active == null && !sideColumn)
        // Oben rechts steht während der Fahrt auch die Zwischenziel-Anzeige: der Knopf rückt dann unter sie
        val waypointShown = navigationState.isNavigating && navigationState.waypoint != null
        val fabDropPx = if (fabOnTop) topDropPx + NavCameraState.fabDropPx(waypointShown, waypointSize.height, density.density) else 0

        // Karte im Hintergrund
        // displayLocation enthält geglättete + map-gematchte Position
        MapViewComposable(
            currentLocation = displayLocation ?: currentLocation,
            // Kompass nur zu Fuß an die Karte geben (geglättet mit Hysterese: HeadingFilter) — auch auf Fußwegen der ÖPNV-Begleitung
            heading = if (travelMode == TravelMode.WALK || transitWalk != null) heading else 0f,
            travelMode = if (transitWalk != null) TravelMode.WALK else travelMode,
            speed = speed,
            bearing = bearing,
            distanceToNextManeuver = transitWalk?.distanceToNextM ?: navigationState.distanceToNextStep,
            // nach dem Ende der Begleitung (nur die Ankunftsanzeige steht noch) kein Ziel-Marker mehr
            destination = navigationState.destination.takeIf { !transitState.finished },
            route = transitWalk?.route ?: navigationState.route,
            isNavigating = navigationState.isNavigating || transitWalk != null,
            routeRemainingM = navigationState.totalDistanceRemaining.takeIf { navigationState.isNavigating && transitWalk == null },
            transitItinerary = transitOnMap,
            // Kamera-Ausschnitt: unten Platz fürs Panel lassen (Querformat-Vorschau: Spalte links, unten frei)
            transitPanelFraction = if (sideColumn) 0.1f else if (transitState.active != null) 0.35f else 0.65f,
            obstruction = obstruction,
            fabOnTop = fabOnTop,
            fabDropPx = fabDropPx,
            // am Ziel bleibt die Kamera, wo man steht — kein Schwenk zurück auf die ganze Verbindung
            transitFit = transitGuidance?.phase != TransitPhase.ARRIVED,
            pois = emptyList(),  // POIs werden nicht mehr auf der Karte angezeigt
            selectedPoiType = null,
            preferredFuelType = preferredFuelType,
            vehicleRangeKm = vehicleRangeKm,
            showPoiOverview = false,
            poiSettingsVersion = poiSettingsVersion,
            onMapClick = { location ->
                // Wenn Dropdown offen: nur schließen, nicht navigieren
                if (showRecentDestinations) {
                    isSearchFieldFocused = false
                } else if (!navigationState.isNavigating && navigationState.route == null && !transitState.open) {
                    // Nur reagieren wenn keine Navigation aktiv und keine Route geplant
                    viewModel.onMapClicked(location)
                }
            },
            onPoiClick = null,  // POIs werden jetzt über Dialog ausgewählt
            onAlternativeRouteClick = { index ->
                viewModel.selectAlternativeRoute(index)
            },
            previewLines = previewLines,
            rerouteOffer = rerouteOffer,
            isDarkThemeOverride = isDarkOverride,
            modifier = Modifier.fillMaxSize()
        )

        // Neuberechnung in Fahrt: Hinweis nur im Navigationspanel ("Route wird neu berechnet"), kein zweites Banner

        // Waypoint Indicator - oben rechts (nur während Navigation mit aktivem Zwischenziel)
        AnimatedVisibility(
            visible = navigationState.isNavigating && navigationState.waypoint != null,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = if (topDropPx > 0) with(density) { topDropPx.toDp() } else 12.dp, end = 8.dp)
                .onSizeChanged { waypointSize = it }
        ) {
            WaypointIndicator(
                waypointType = navigationState.waypointType,
                waypointName = navigationState.waypointName,
                distanceKm = navigationState.distanceToWaypoint / 1000.0,
                timeMinutes = (navigationState.timeToWaypoint / 60.0).toInt(),
                onClearWaypoint = { viewModel.clearWaypoint() }
            )
        }

        // Nächstes Manöver oben (Hochformat über die ganze Breite, Querformat oben links)
        ManeuverBanner(
            state = navigationState,
            travelMode = travelMode,
            modifier = Modifier.align(Alignment.TopStart).onSizeChanged { bannerSize = it }
        )

        // Suchleiste oben mit Menu-Button (versteckt bei Navigation und Routenvorschau)
        if (!navigationState.isNavigating && navigationState.route == null && !isLoadingRoute && !transitState.open) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
            ) {
                SearchBar(
                    query = searchQuery,
                    onQueryChange = { query ->
                        viewModel.updateSearchQuery(query)
                        // showRecentDestinations wird automatisch durch derivedState aktualisiert
                    },
                    results = searchResults,
                    isSearching = isSearching,
                    onResultClick = { result ->
                        loadingDestinationName = result.title
                        viewModel.onSearchResultClick(result)
                    },
                    onClear = {
                        viewModel.clearSearch()
                        // showRecentDestinations wird automatisch durch derivedState aktualisiert
                    },
                    onMenuClick = { menuOpen = true },
                    onFocusChanged = { focused ->
                        isSearchFieldFocused = focused
                    },
                    modifier = Modifier
                )

                // Recent Destinations Dropdown
                RecentDestinationsDropdown(
                    isVisible = showRecentDestinations,
                    homeAddress = homeAddress,
                    workAddress = workAddress,
                    recentDestinations = recentDestinations,
                    onDestinationClick = { destination ->
                        onSavedDestinationSelected(destination)
                    },
                    onEditFavorite = { type ->
                        editingFavoriteType = type
                        showFavoriteDialog = true
                        // showRecentDestinations wird automatisch false durch showFavoriteDialog
                    },
                    onDeleteRecent = { destination ->
                        destinationsRepository.removeRecentDestination(destination)
                        recentDestinations = destinationsRepository.getRecentDestinations()
                    }
                )
            }
        }

        // Favorite Address Dialog
        if (showFavoriteDialog && editingFavoriteType != null) {
            FavoriteAddressDialog(
                favoriteType = editingFavoriteType!!,
                currentAddress = when (editingFavoriteType) {
                    FavoriteType.HOME -> homeAddress
                    FavoriteType.WORK -> workAddress
                    else -> null
                },
                currentLocation = currentLocation,
                onSave = { destination ->
                    destinationsRepository.setFavorite(editingFavoriteType!!, destination)
                    when (editingFavoriteType) {
                        FavoriteType.HOME -> homeAddress = destination
                        FavoriteType.WORK -> workAddress = destination
                        else -> {}
                    }
                },
                onDelete = {
                    destinationsRepository.setFavorite(editingFavoriteType!!, null)
                    when (editingFavoriteType) {
                        FavoriteType.HOME -> homeAddress = null
                        FavoriteType.WORK -> workAddress = null
                        else -> {}
                    }
                },
                onDismiss = {
                    showFavoriteDialog = false
                    editingFavoriteType = null
                    // showRecentDestinations wird automatisch durch derivedState aktualisiert
                }
            )
        }

        // Navigationspanel unten (inkl. POI-Buttons)
        NavigationPanel(
            state = navigationState,
            onStartNavigation = viewModel::startNavigation,
            onStopNavigation = {
                viewModel.stopNavigation()
                // POIs zurücksetzen wenn Navigation beendet wird
                selectedPoiType = null
                poiResults = emptyList()
            },
            onCancelRoute = { viewModel.clearRoute() },
            onMcDonaldsClick = { searchMcDonalds() },
            onGasStationClick = { searchPoi(PoiType.GAS_STATION) },
            isMcDonaldsLoading = isSearchingPoi && selectedPoiType == PoiType.MCDONALDS,
            selectedRouteIndex = selectedRouteIndex,
            onSelectRoute = viewModel::selectAlternativeRoute,
            rerouteOffer = rerouteOffer,
            onKeepRoute = viewModel::keepCurrentRoute,
            travelMode = travelMode,
            onSelectMode = { mode ->
                // Ladeanzeige danach mit dem Namen dieser Vorschau (Ziel kann auch per Karte/adb gewählt sein)
                navigationState.destinationName?.let { loadingDestinationName = it }
                viewModel.setTravelMode(mode)
            },
            progressByTime = progressByTime,
            // von der Fahrt-Anzeige verdeckt nur die Kapsel unten die Karte; die Vorschau misst sich als Ganzes
            onDriveBarSize = measured(MapPanel.DRIVE),
            modifier = Modifier
                .align(routePanelAlignment(navigationState.isNavigating))
                .onSizeChanged { if (!navigationState.isNavigating) measured(MapPanel.ROUTE_PREVIEW)(it) }
        )

        RouteLoadingPanel(
            visible = isLoadingRoute,
            destinationName = loadingDestinationName,
            onCancel = { cancelRouteLoading() },
            travelMode = travelMode,
            onSelectMode = viewModel::setTravelMode,
            status = (routeLoading ?: RouteLoading.CALCULATING).text,
            modifier = Modifier.align(routePanelAlignment(isNavigating = false)).onSizeChanged(measured(MapPanel.LOADING))
        )

        // ÖPNV: im Modus ÖPNV mit Ziel gibt es weder Route noch Ladeanzeige — Vorschau (Verbindungsliste) bzw. Begleit-Panel
        TransitPanel(
            state = transitState,
            controller = viewModel.transit,
            travelMode = travelMode,
            onSelectMode = { mode ->
                // wie in der Routenvorschau: die Ladeanzeige des neuen Modus nennt dieses Ziel
                navigationState.destinationName?.let { loadingDestinationName = it }
                viewModel.setTravelMode(mode)
            },
            onClose = viewModel::clearRoute,
            // Querformat: Vorschau und Begleit-Panel als Spalte links wie die Routenvorschau (die Karte bleibt sichtbar)
            modifier = Modifier.align(routePanelAlignment(isNavigating = false)).onSizeChanged(measured(MapPanel.TRANSIT))
        )

        // Zurück ([backAction]): Zeitleiste → Liste, Berechnung/Vorschau abbrechen, Suche schließen. Während Navigation und
        // ÖPNV-Begleitung in den Hintergrund — auf Android 10/11 beendete „Zurück“ sonst die Activity und damit die Führung.
        val searchOpen = isSearchFieldFocused || searchQuery.isNotEmpty() || searchResults.isNotEmpty()
        // auch die stehengebliebene Ankunftsanzeige (Begleitung beendet): „Zurück“ schließt sie wie die Vorschau
        val transitPreview = transitState.open && !transitState.companion
        val back = backAction(
            guiding = navigationState.isNavigating || transitState.companion, loadingRoute = isLoadingRoute,
            transitDetail = transitPreview && transitState.detail, preview = navigationState.route != null || transitPreview,
            searchOpen = searchOpen, drawerOpen = menuOpen
        )
        BackHandler(enabled = back != BackAction.SYSTEM) {
            when (back) {
                BackAction.CLOSE_DRAWER -> menuOpen = false
                BackAction.TO_BACKGROUND -> (context as? android.app.Activity)?.moveTaskToBack(true)
                BackAction.CANCEL_LOADING -> cancelRouteLoading()
                BackAction.CLOSE_TRANSIT_DETAIL -> viewModel.transit.closeDetail()
                BackAction.CLEAR_ROUTE -> viewModel.clearRoute()
                BackAction.CLOSE_SEARCH -> {
                    viewModel.clearSearch()
                    focusManager.clearFocus()
                    isSearchFieldFocused = false
                }
                BackAction.SYSTEM -> Unit
            }
        }

        // Debug-Button: Sprach-Bugreport während der Fahrt (siehe DebugReporter)
        fun startDebugReport() {
            val st = navigationState
            val snapshot = buildString {
                appendLine("=== DaLang Debug-Report ${java.util.Date()} ===")
                appendLine("Version: ${context.packageManager.getPackageInfo(context.packageName, 0).versionName}")
                appendLine("Position (roh): ${viewModel.rawLocation.value}")
                appendLine("Position (geglättet): $currentLocation")
                appendLine("Position (angezeigt): $displayLocation")
                appendLine("Speed: ${(speed * 3.6).toInt()} km/h, Bearing: $bearing, Heading: $heading (Kompass roh ${viewModel.compassRaw}, Abgleich ${viewModel.compassOffsetDeg.toInt()}°)")
                appendLine("Navigiert: ${st.isNavigating}, Ziel: ${st.destinationName} ${st.destination}")
                // Zeilen zur Route nur mit Route: im ÖPNV-Modus gibt es keine (dort führen die ÖPNV-Zeilen)
                if (st.route != null) {
                    appendLine("Step ${st.currentStepIndex}/${st.route.steps.size}: ${st.currentStep?.instruction} ${st.currentStep?.maneuver}")
                    appendLine("Nächstes relevantes: ${st.nextRelevantStep?.instruction} ${st.nextRelevantStep?.maneuver} in ${st.distanceToNextRelevantStep().toInt()} m")
                    appendLine("Lanes: ${st.nextRelevantStep?.laneInfo}")
                    appendLine("Straßentyp aktueller Step: motorway=${st.currentStep?.isMotorway}")
                }
                appendLine(viewModel.modeDebug())
                appendLine(viewModel.progressDebug())
                appendLine(viewModel.transit.debugText())
                if (st.route != null) {
                    appendLine("Rest: ${st.totalDistanceRemaining.toInt()} m / ${(st.totalTimeRemaining / 60).toInt()} min, Recalc: $isRecalculatingRoute")
                    appendLine("Waypoint: ${st.waypointName} ${st.waypoint}")
                }
            }
            if (!DebugReporter.start(context, snapshot)) {
                Toast.makeText(context, "Debug-Aufnahme fehlgeschlagen", Toast.LENGTH_SHORT).show()
            }
        }
        // Benachrichtigungs-Berechtigung ([askNotificationPermission]): nach dem Start der Führung, die läuft schon weiter
        var askNotifications by rememberSaveable { mutableStateOf(false) }
        val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            CrashLogger.log("Benachrichtigungs-Berechtigung: ${if (granted) "erteilt" else "abgelehnt"}")
        }
        val guiding = navigationState.isNavigating || transitState.companion
        LaunchedEffect(guiding) {
            if (guiding && askNotificationPermission(
                    android.os.Build.VERSION.SDK_INT, NotificationManagerCompat.from(context).areNotificationsEnabled(),
                    settingsRepository.notificationPermissionAsked
                )) askNotifications = true
        }
        if (askNotifications) {
            val answered = { askNotifications = false; settingsRepository.notificationPermissionAsked = true }
            AppDialog(
                title = "Benachrichtigung anzeigen?",
                onDismiss = answered,
                confirmLabel = "Erlauben",
                onConfirm = { answered(); notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) },
                dismissLabel = "Nicht jetzt"
            ) { Text("Zeigt die nächste Aktion auf dem Sperrbildschirm. Die Führung läuft auch ohne.") }
        }

        val micPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted -> if (granted) startDebugReport() }
        LargeFloatingActionButton(
            onClick = {
                when {
                    DebugReporter.isRecording -> DebugReporter.stop()
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED -> startDebugReport()
                    else -> micPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            containerColor = if (DebugReporter.isRecording) Color.Red else MaterialTheme.colorScheme.surface,
            modifier = Modifier
                // Reicht das Panel bis an die Bildschirmmitte (Verbindungsliste, aufgeklappte Zeitleiste, Vorschläge der
                // Neuplanung; Fahr-Panel im Querformat): Knopf nach oben — die Suchleiste ist dann weg
                .align(if (fabOnTop) Alignment.TopEnd else Alignment.CenterEnd)
                .then(if (fabOnTop) Modifier.statusBarsPadding().padding(top = 12.dp + with(density) { fabDropPx.toDp() }) else Modifier)
                .padding(end = 12.dp)
        ) {
            Icon(
                if (DebugReporter.isRecording) Icons.Filled.Stop else Icons.Filled.BugReport,
                contentDescription = "Debug-Report",
                modifier = Modifier.size(48.dp)
            )
        }

        // Map-Klick Dialog
        val clickedAddress by viewModel.clickedLocationAddress.collectAsState()
        if (clickedLocation != null) {
            MapClickDialog(
                address = clickedAddress,
                onNavigate = {
                    loadingDestinationName = clickedAddress?.split(",")?.firstOrNull()?.trim()
                    viewModel.navigateToClickedLocation()
                },
                onDismiss = { viewModel.dismissMapClick() }
            )
        }

        // POI Auswahl Dialog
        if (showPoiDialog && selectedPoiType != null) {
            PoiSelectionDialog(
                poiType = selectedPoiType!!,
                pois = poiResults,
                isLoading = isSearchingPoi,
                isAlongRoute = navigationState.route != null,
                preferredFuelType = preferredFuelType,
                onSelect = { poi ->
                    // POI als Zwischenziel zur Route hinzufügen
                    val waypointType = when (selectedPoiType) {
                        PoiType.MCDONALDS -> WaypointType.MCDONALDS
                        PoiType.GAS_STATION -> WaypointType.GAS_STATION
                        else -> WaypointType.GAS_STATION
                    }
                    viewModel.addWaypoint(
                        waypointLocation = LatLng(poi.lat, poi.lng),
                        waypointName = poi.name,
                        waypointType = waypointType
                    )
                    showPoiDialog = false
                    selectedPoiType = null
                    poiResults = emptyList()
                },
                onDismiss = {
                    showPoiDialog = false
                    // selectedPoiType bleibt erhalten, damit Marker auf der Karte bleiben
                }
            )
        }

    }
    }
    // Menü: ganzflächig über allem — ein schmaler Streifen am Rand ließe quer den größten Teil des Bildschirms ungenutzt
    AnimatedVisibility(visible = menuOpen, enter = slideInHorizontally { -it }, exit = slideOutHorizontally { -it }) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                DrawerContent(
                    onCloseDrawer = { menuOpen = false },
                    onBikeProfileChanged = viewModel::onBikeProfileChanged,
                    onSettingsChanged = {
                        // Settings aktualisieren
                        preferredFuelType = settingsRepository.preferredFuelType
                        vehicleRangeKm = settingsRepository.vehicleRangeKm
                        progressByTime = settingsRepository.progressByTime
                        poiSettingsVersion++  // POI Layer Update triggern
                        // Theme-Modus aktualisieren
                        viewModel.setThemeMode(settingsRepository.themeMode)
                    }
                )
            }
        }
    }
    }
}

@Composable
fun MapClickDialog(
    address: String?,
    onNavigate: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Hierhin navigieren?",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = address ?: "Lade Adresse...",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onDismiss,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.surface
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Abbrechen")
                }

                Button(
                    onClick = onNavigate,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.surface
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Route")
                }
            }
        }
    }
}

@Composable
fun DrawerContent(
    onCloseDrawer: () -> Unit,
    onSettingsChanged: () -> Unit = {},
    onBikeProfileChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val settingsRepository = remember { SettingsRepository(context) }
    val appVersion = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) {
            "1.0.0"
        }
    }

    var showHereSettings by rememberSaveable { mutableStateOf(false) }
    var showOfflineMaps by rememberSaveable { mutableStateOf(false) }
    var showDebugLog by rememberSaveable { mutableStateOf(false) }
    var showDebugUpload by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    var showUpdate by rememberSaveable { mutableStateOf(false) }
    var showPoiExpanded by rememberSaveable { mutableStateOf(false) }

    // POI Toggle States
    var showRestaurants by remember { mutableStateOf(settingsRepository.showPoiRestaurants) }
    var showCafes by remember { mutableStateOf(settingsRepository.showPoiCafes) }
    var showSupermarkets by remember { mutableStateOf(settingsRepository.showPoiSupermarkets) }
    var showSwimming by remember { mutableStateOf(settingsRepository.showPoiSwimming) }
    var showParking by remember { mutableStateOf(settingsRepository.showPoiParking) }
    var showHotels by remember { mutableStateOf(settingsRepository.showPoiHotels) }

    // Piper TTS Toggle State
    var piperTtsEnabled by remember { mutableStateOf(settingsRepository.piperTtsEnabled) }
    var progressByTime by remember { mutableStateOf(settingsRepository.progressByTime) }

    // Abschnitte des Menüs: je nach Breite stehen sie in einer bis drei Spalten nebeneinander
    val sections = listOf<@Composable ColumnScope.() -> Unit>({
        // POIs auf Karte
        NavigationDrawerItem(
            label = { Text("POIs auf Karte") },
            selected = showPoiExpanded,
            onClick = { showPoiExpanded = !showPoiExpanded },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // POI Toggles (expandierbar)
        AnimatedVisibility(visible = showPoiExpanded) {
            Column(
                modifier = Modifier
                    .padding(start = 16.dp)
                    .fillMaxWidth()
            ) {
                PoiToggleRow("Restaurants", showRestaurants) {
                    showRestaurants = it
                    settingsRepository.showPoiRestaurants = it
                    onSettingsChanged()
                }
                PoiToggleRow("Cafés", showCafes) {
                    showCafes = it
                    settingsRepository.showPoiCafes = it
                    onSettingsChanged()
                }
                PoiToggleRow("Supermärkte", showSupermarkets) {
                    showSupermarkets = it
                    settingsRepository.showPoiSupermarkets = it
                    onSettingsChanged()
                }
                PoiToggleRow("Schwimmbäder", showSwimming) {
                    showSwimming = it
                    settingsRepository.showPoiSwimming = it
                    onSettingsChanged()
                }
                PoiToggleRow("Parkplätze", showParking) {
                    showParking = it
                    settingsRepository.showPoiParking = it
                    onSettingsChanged()
                }
                PoiToggleRow("Hotels", showHotels) {
                    showHotels = it
                    settingsRepository.showPoiHotels = it
                    onSettingsChanged()
                }
            }
        }

    }, {
        // Theme-Modus Einstellung
        var currentThemeMode by remember { mutableStateOf(settingsRepository.themeMode) }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(
                text = "Erscheinungsbild",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            // 2x2 statt einer Reihe: 4 Chips passen nicht in 300 dp, "System" brach
            // buchstabenweise um
            ThemeMode.entries.chunked(2).forEach { rowModes ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    rowModes.forEach { mode ->
                        FilterChip(
                            selected = currentThemeMode == mode,
                            onClick = {
                                currentThemeMode = mode
                                settingsRepository.themeMode = mode
                                onSettingsChanged()
                            },
                            label = {
                                Text(
                                    text = when (mode) {
                                        ThemeMode.AUTO -> "Auto"
                                        ThemeMode.LIGHT -> "Hell"
                                        ThemeMode.DARK -> "Dunkel"
                                        ThemeMode.SYSTEM -> "System"
                                    },
                                    maxLines = 1,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

    }, {
        // Rad-Profil (wirkt ab der nächsten Routenberechnung im Modus Rad; eine offene Rad-Vorschau wird neu berechnet)
        var bikeProfile by remember { mutableStateOf(settingsRepository.bikeProfile) }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(
                text = "Rad-Route",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = if (bikeProfile == BikeProfile.BALANCED) "Radwege und ruhige Straßen bevorzugt" else "Kürzeste Fahrzeit, auch über Hauptstraßen",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            // Untereinander: „Ausgewogen“ passt im schmalen Drawer nicht in einen halben Chip
            Column(modifier = Modifier.fillMaxWidth()) {
                BikeProfile.entries.forEach { profile ->
                    FilterChip(
                        selected = bikeProfile == profile,
                        onClick = {
                            bikeProfile = profile
                            settingsRepository.bikeProfile = profile
                            CrashLogger.log("DrawerContent: Rad-Profil $profile")
                            onBikeProfileChanged()  // offene Rad-Vorschau neu berechnen
                        },
                        label = {
                            Text(
                                text = profile.label,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Routing-Server (Valhalla) für Rad und Fuß: wirkt ab der nächsten Routenberechnung, ohne Neustart.
        // Gültige Eingabe wird sofort übernommen; solange sie ungültig ist, gilt der Standard-Server.
        var routingServer by remember { mutableStateOf(settingsRepository.valhallaBaseUrl) }
        val routingServerValid = normalizeValhallaBaseUrl(routingServer) != null
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            OutlinedTextField(
                value = routingServer,
                onValueChange = {
                    routingServer = it
                    settingsRepository.valhallaBaseUrl = it  // ungültig = Standard
                },
                label = { Text("Routing-Server (Rad/Fuß)") },
                singleLine = true,
                isError = !routingServerValid,
                supportingText = {
                    Text(
                        if (routingServerValid) "Valhalla-Adresse, z. B. $VALHALLA_BASE_URL"
                        else "Ungültig (https://server, ohne Pfad) – es gilt der Standard-Server"
                    )
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri, autoCorrect = false
                ),
                modifier = Modifier.fillMaxWidth()
            )
            TextButton(
                onClick = {
                    routingServer = VALHALLA_BASE_URL
                    settingsRepository.valhallaBaseUrl = VALHALLA_BASE_URL
                },
                enabled = routingServer != VALHALLA_BASE_URL,
                modifier = Modifier.align(Alignment.End)
            ) { Text("Zurücksetzen") }
        }

    }, {
        // Piper TTS Toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {  // Abstand zum Schalter
                Text(
                    text = "Piper TTS",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Hochwertige Offline-Stimme",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = piperTtsEnabled,
                onCheckedChange = {
                    piperTtsEnabled = it
                    settingsRepository.piperTtsEnabled = it
                    CrashLogger.log("DrawerContent: Piper TTS ${if (it) "enabled" else "disabled"}")
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.primary,
                    checkedTrackColor = MaterialTheme.colorScheme.primaryContainer
                )
            )
        }

        // Maßstab des Fortschrittsbands in der Fahrt-Anzeige
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {  // Abstand zum Schalter
                Text(
                    text = "Fortschritt nach Fahrzeit",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Ein Stau ist so breit, wie er dauert. Aus: nach Strecke",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = progressByTime,
                onCheckedChange = {
                    progressByTime = it
                    settingsRepository.progressByTime = it
                    onSettingsChanged()
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.primary,
                    checkedTrackColor = MaterialTheme.colorScheme.primaryContainer
                )
            )
        }

    }, {
        // Benachrichtigungen aus (Berechtigung abgelehnt oder in den System-Einstellungen abgeschaltet): Hinweis mit Sprung
        // dorthin — von selbst fragt die App nur einmal ([askNotificationPermission])
        val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
        var notificationsOn by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
        DisposableEffect(lifecycleOwner) {
            val onResume = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) notificationsOn = NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
            lifecycleOwner.lifecycle.addObserver(onResume)
            onDispose { lifecycleOwner.lifecycle.removeObserver(onResume) }
        }
        if (!notificationsOn) NavigationDrawerItem(
            label = { Text("Benachrichtigungen sind aus: Navigation und Begleitung erscheinen nicht auf dem Sperrbildschirm. Tippen zum Einschalten.") },
            selected = false,
            onClick = {
                runCatching {
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
            },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // ÖPNV-Echtzeit: Hauptschalter, Anbieter (MVG, VAG) und DB-Zugangsdaten in einem eigenen Dialog
        var showTransitRealtime by rememberSaveable { mutableStateOf(false) }
        NavigationDrawerItem(
            label = { Text("ÖPNV-Echtzeit") },
            selected = false,
            onClick = { showTransitRealtime = true },
            modifier = Modifier.padding(vertical = 4.dp)
        )
        if (showTransitRealtime) RealtimeSettingsDialog(settingsRepository) { showTransitRealtime = false }

        // HERE API
        NavigationDrawerItem(
            label = { Text("HERE API") },
            selected = false,
            onClick = {
                showHereSettings = true
            },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // Offline Karten
        NavigationDrawerItem(
            label = { Text("Offline Karten") },
            selected = false,
            onClick = {
                CrashLogger.log("DrawerContent: Offline Karten clicked")
                showOfflineMaps = true
            },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // Debug Log
        NavigationDrawerItem(
            label = { Text("Debug Log") },
            selected = false,
            onClick = {
                CrashLogger.log("DrawerContent: Debug Log clicked")
                showDebugLog = true
            },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // Debug-Upload
        NavigationDrawerItem(
            label = { Text("Debug-Upload (${DebugUpload.pending + DebugUpload.pendingTrips} warten)") },
            selected = false,
            onClick = { showDebugUpload = true },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // App aktualisieren
        NavigationDrawerItem(
            label = { Text("App aktualisieren") },
            selected = false,
            onClick = {
                CrashLogger.log("DrawerContent: App aktualisieren clicked")
                showUpdate = true
            },
            modifier = Modifier.padding(vertical = 4.dp)
        )

    }, {
        // Über
        NavigationDrawerItem(
            label = { Text("Über") },
            selected = false,
            onClick = {
                showAbout = true
            },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // Version
        Text(
            text = "Version $appVersion",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp)
        )
    })

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // so viele Spalten, wie in der Breite eines schmalen Menüs nebeneinander passen
        val columns = (maxWidth / 300.dp).toInt().coerceIn(1, 3)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "DaLang",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Navigation",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // ganzflächig bleibt daneben nichts frei, auf das man zum Schließen tippen könnte
                IconButton(onClick = onCloseDrawer) {
                    Icon(Icons.Filled.Close, contentDescription = "Menü schließen")
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            HorizontalDivider()

            Spacer(modifier = Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                sections.chunked((sections.size + columns - 1) / columns).forEach { group ->
                    Column(modifier = Modifier.weight(1f)) {
                        group.forEachIndexed { i, section ->
                            if (i > 0) HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            section(this)
                        }
                    }
                }
            }
        }
    }

    // HERE Settings Dialog
    if (showHereSettings) {
        HereSettingsDialog(
            onDismiss = { showHereSettings = false },
            onSave = { onSettingsChanged() }
        )
    }

    // Offline Maps Dialog
    if (showOfflineMaps) {
        OfflineMapsDialog(
            onDismiss = { showOfflineMaps = false }
        )
    }

    if (showDebugUpload) {
        var url by remember { mutableStateOf(settingsRepository.debugUploadUrl) }
        var tester by remember { mutableStateOf(settingsRepository.testerName) }
        var tripUpload by remember { mutableStateOf(settingsRepository.tripUploadEnabled) }
        AppDialog(
            title = "Debug-Upload",
            onDismiss = { showDebugUpload = false },
            confirmLabel = "Speichern",
            onConfirm = {
                settingsRepository.debugUploadUrl = url
                settingsRepository.testerName = tester
                settingsRepository.tripUploadEnabled = tripUpload
                DebugUpload.flush(silent = false)
                showDebugUpload = false
            }
        ) {
                Column {
                    OutlinedTextField(tester, { tester = it }, label = { Text("Tester-Name") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(url, { url = it }, singleLine = true,
                        label = { Text("Link-Override (leer = Standard)") })
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(tripUpload, { tripUpload = it })
                        Spacer(Modifier.width(8.dp))
                        Text("Fahrten automatisch hochladen (nur WLAN)", style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("${DebugUpload.pending} Reports, ${DebugUpload.pendingTrips} Fahrten warten",
                        style = MaterialTheme.typography.bodySmall)
                }
        }
    }

    // Debug Log Dialog
    if (showDebugLog) {
        DebugLogDialog(
            onDismiss = { showDebugLog = false }
        )
    }

    // Über Dialog
    if (showAbout) {
        Dialog(onDismissRequest = { showAbout = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .verticalScroll(rememberScrollState())  // im Querformat ist der Dialog höher als der Bildschirm
                    .padding(20.dp)
            ) {
                Text(
                    text = "Über DaLang",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "DaLang ist eine minimalistische Navigations-App.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Verwendete Dienste:",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "• MapLibre GL - Kartenansicht\n• OpenFreeMap - Kartendaten\n• OpenStreetMap - Kartendaten\n• Photon - Adresssuche\n• OSRM - Routing\n• Valhalla und OSRM (FOSSGIS e.V.) - Rad- und Fußrouten\n• Transitous (MOTIS) - ÖPNV-Fahrpläne und Verbindungen\n• MVG, VAG Nürnberg (CC-BY 4.0), Deutsche Bahn - ÖPNV-Echtzeit (optional, abschaltbar)\n• HERE - Verkehrsdaten (optional)\n\nKarten- und Routendaten © OpenStreetMap-Mitwirkende (ODbL).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // FOSSGIS verlangt für seine Routing-Server einen "fix the map"-Link
                val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                Text(
                    text = "Fehler in der Karte melden: openstreetmap.org/fixthemap",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                    modifier = Modifier
                        .clickable { runCatching { uriHandler.openUri("https://www.openstreetmap.org/fixthemap") } }
                        .padding(vertical = 8.dp)
                )

                // Pflicht laut transitous.org/api: Link auf die Fahrplan-Datenquellen
                Text(
                    text = "ÖPNV-Datenquellen: transitous.org/sources",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                    modifier = Modifier
                        .clickable { runCatching { uriHandler.openUri(TRANSITOUS_SOURCES_URL) } }
                        .padding(vertical = 8.dp)
                )

                // Geheimnisse sind vom Backup ausgenommen (res/xml/data_extraction_rules.xml)
                Text(
                    text = "Gerätewechsel: Einstellungen und gespeicherte Ziele kommen aus dem Backup zurück. Schlüssel " +
                        "und Zugangsdaten (HERE, Deutsche Bahn) werden nicht gesichert und müssen auf dem neuen Gerät neu eingegeben werden.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp)
                )

                Spacer(modifier = Modifier.height(16.dp))

                Button(
                    onClick = { showAbout = false },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.surface
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Schließen")
                }
            }
        }
    }

    // Update Dialog
    if (showUpdate) {
        UpdateDialog(
            onDismiss = { showUpdate = false }
        )
    }
}

@Composable
fun PoiToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.primary,
                checkedTrackColor = MaterialTheme.colorScheme.primaryContainer
            )
        )
    }
}

@Composable
fun DebugLogDialog(
    onDismiss: () -> Unit
) {
    val debugLog = remember { CrashLogger.getLastCrashLog() }
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(16.dp)
        ) {
            Text(
                text = "Debug Log",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Vollständiges Protokoll aller App-Ereignisse:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(8.dp)
            ) {
                Text(
                    text = debugLog ?: "Keine Logs vorhanden",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            val buttonContainerColor = MaterialTheme.colorScheme.onSurface
            val buttonContentColor = MaterialTheme.colorScheme.surface
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        debugLog?.let {
                            clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(it))
                            copied = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = buttonContainerColor,
                        contentColor = buttonContentColor
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (copied) "Kopiert!" else "Log kopieren")
                }

                Button(
                    onClick = {
                        CrashLogger.clearLog()
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = buttonContainerColor,
                        contentColor = buttonContentColor
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Log leeren")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(
                    containerColor = buttonContainerColor,
                    contentColor = buttonContentColor
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Schließen")
            }
        }
    }
}

@Composable
fun WaypointIndicator(
    waypointType: WaypointType?,
    waypointName: String?,
    distanceKm: Double,
    timeMinutes: Int,
    onClearWaypoint: () -> Unit
) {
    val bgColor = MaterialTheme.colorScheme.surface
    val fgColor = MaterialTheme.colorScheme.onSurface

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .clickable { onClearWaypoint() }
            .padding(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Icon je nach Typ
            when (waypointType) {
                WaypointType.MCDONALDS -> {
                    Image(
                        painter = painterResource(id = R.drawable.ic_mcdonalds),
                        contentDescription = "McDonald's",
                        modifier = Modifier.size(24.dp),
                        colorFilter = ColorFilter.tint(fgColor)
                    )
                }
                WaypointType.GAS_STATION -> {
                    Image(
                        painter = painterResource(id = R.drawable.ic_gas_station),
                        contentDescription = "Tankstelle",
                        modifier = Modifier.size(24.dp),
                        colorFilter = ColorFilter.tint(fgColor)
                    )
                }
                else -> {}
            }

            Column {
                // Distanz und Zeit
                Text(
                    text = if (distanceKm >= 1.0) {
                        String.format("%.1f km", distanceKm)
                    } else {
                        String.format("%d m", (distanceKm * 1000).toInt())
                    },
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    color = fgColor
                )
                Text(
                    text = if (timeMinutes >= 60) {
                        "${timeMinutes / 60} Std. ${timeMinutes % 60} Min."
                    } else {
                        "$timeMinutes Min."
                    },
                    fontSize = 12.sp,
                    color = fgColor.copy(alpha = 0.7f)
                )
            }

            // X zum Schließen
            Text(
                text = "✕",
                fontSize = 14.sp,
                color = fgColor.copy(alpha = 0.5f),
                modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}
