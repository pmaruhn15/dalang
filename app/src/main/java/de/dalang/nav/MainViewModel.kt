package de.dalang.nav

import de.dalang.nav.config.HereConfig
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.location.Location
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.dalang.nav.location.BrightnessProvider
import de.dalang.nav.location.HeadingProvider
import de.dalang.nav.location.LocationProvider
import de.dalang.nav.location.LocationSmoother
import de.dalang.nav.navigation.tunnel.TUNNEL_ESTIMATOR_ACTIVE
import de.dalang.nav.navigation.tunnel.TunnelNav
import de.dalang.nav.navigation.*
import de.dalang.nav.search.SearchRepository
import de.dalang.nav.search.SearchResult
import de.dalang.nav.search.StreetContext
import de.dalang.nav.settings.SettingsRepository
import de.dalang.nav.settings.ThemeMode
import de.dalang.nav.transit.DbCredentials
import de.dalang.nav.transit.DbRealtimeProvider
import de.dalang.nav.transit.MvgRealtimeProvider
import de.dalang.nav.transit.RealtimeOverlay
import de.dalang.nav.transit.TransitController
import de.dalang.nav.transit.TransitEffects
import de.dalang.nav.transit.TransitFix
import de.dalang.nav.transit.TransitPhase
import de.dalang.nav.transit.TransitRepository
import de.dalang.nav.transit.VagRealtimeProvider
import de.dalang.nav.util.CrashLogger
import de.dalang.nav.util.GpsTrackLogger
import de.dalang.nav.util.TripRecorder
import de.dalang.nav.util.TripFormat
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import java.time.Instant

class MainViewModel(application: Application) : AndroidViewModel(application) {

    // Coroutine Exception Handler für alle Coroutines
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashLogger.logError("MainViewModel", "Coroutine exception", throwable)
    }

    private val locationProvider: LocationProvider? = try {
        LocationProvider(application)
    } catch (e: Exception) {
        CrashLogger.logError("MainViewModel", "LocationProvider init failed", e)
        null
    }

    private val headingProvider: HeadingProvider? = try {
        HeadingProvider(application)
    } catch (e: Exception) {
        CrashLogger.logError("MainViewModel", "HeadingProvider init failed", e)
        null
    }

    private val brightnessProvider: BrightnessProvider? = try {
        BrightnessProvider(application)
    } catch (e: Exception) {
        CrashLogger.logError("MainViewModel", "BrightnessProvider init failed", e)
        null
    }

    private val settingsRepo = SettingsRepository(application)
    private val searchRepository: SearchRepository = SearchRepository()
    private val routeRepository: RouteRepository = RouteRepository(valhallaBaseUrl = { settingsRepo.valhallaBaseUrl })
    private val locationSmoother = LocationSmoother()
    // Fortschritt entlang der aktuellen Route; neu angelegt, sobald sich die Route ändert.
    private var progress: RouteProgress? = null
    /** [Tunnel-Schätzer] IMU-Schätzung für GPS-Ausfälle; läuft nur während der (Auto-)Navigation. */
    private val tunnelNav = TunnelNav(application)
    private var deadReckoningJob: Job? = null
    private var recalcJob: Job? = null
    private var progressLogTick = 0
    /** Letzter Fix (roh, auch lastKnownLocation): Alter/Genauigkeit für den Routen-Start, Kurs für Recalc. */
    private var lastFix: Location? = null
    /** Letzter Fix in Fahrt, mit verlässlichem Kurs. */
    private var lastCourseFix: Location? = null

    private val _currentLocation = MutableStateFlow<LatLng?>(null)
    /** Kalman-geglättete Position (nicht roh). */
    val currentLocation: StateFlow<LatLng?> = _currentLocation.asStateFlow()

    /** Letzter GPS-Fix ungefiltert (vor Kalman/Ausreißerfilter), z. B. für "Position (roh)" im Debug-Snapshot. */
    private val _rawLocation = MutableStateFlow<LatLng?>(null)
    val rawLocation: StateFlow<LatLng?> = _rawLocation.asStateFlow()

    // Angezeigte Position (geglättet + auf Route gematcht während Navigation)
    private val _displayLocation = MutableStateFlow<LatLng?>(null)
    val displayLocation: StateFlow<LatLng?> = _displayLocation.asStateFlow()

    // Distanz zur Route in Metern (für UI-Anzeige wenn off-route)
    private val _distanceToRoute = MutableStateFlow(0.0)
    val distanceToRoute: StateFlow<Double> = _distanceToRoute.asStateFlow()

    private val _heading = MutableStateFlow(0f)
    val heading: StateFlow<Float> = _heading.asStateFlow()
    /** Kompass, wie ihn der Sensor meldet; [heading] ist beim Gehen am GPS-Kurs abgeglichen ([HeadingCourseOffset]). */
    var compassRaw = 0f
        private set
    private val courseOffset = de.dalang.nav.location.HeadingCourseOffset()
    val compassOffsetDeg: Double get() = courseOffset.offsetDeg
    private var loggedCompassOffsetDeg = 0.0

    private val _speed = MutableStateFlow(0f)  // m/s
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _bearing = MutableStateFlow(0f)  // GPS bearing (Fahrtrichtung)
    val bearing: StateFlow<Float> = _bearing.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _navigationState = MutableStateFlow(NavigationState())
    val navigationState: StateFlow<NavigationState> = _navigationState.asStateFlow()

    private val _voiceEnabled = MutableStateFlow(true)
    val voiceEnabled: StateFlow<Boolean> = _voiceEnabled.asStateFlow()

    // Fuer Fehlermeldungen an die UI
    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    // Fuer kurze Info-Meldungen (auto-dismiss)
    private val _infoMessage = MutableStateFlow<String?>(null)
    val infoMessage: StateFlow<String?> = _infoMessage.asStateFlow()

    // Für Recalculating Banner
    private val _isRecalculatingRoute = MutableStateFlow(false)
    val isRecalculatingRoute: StateFlow<Boolean> = _isRecalculatingRoute.asStateFlow()

    // Theme: null = System-Default verwenden (kein Override)
    private val _isDarkOverride = MutableStateFlow<Boolean?>(null)
    val isDarkOverride: StateFlow<Boolean?> = _isDarkOverride.asStateFlow()

    private val _themeMode = MutableStateFlow(settingsRepo.themeMode)
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    // Aktuelle Helligkeit in Lux (für Debug)
    private val _currentLux = MutableStateFlow(0f)
    val currentLux: StateFlow<Float> = _currentLux.asStateFlow()

    private var brightnessJob: Job? = null

    // Das zuletzt gewählte Verkehrsmittel gilt auch nach einem Neustart der App: wer meist mit einem anderen als dem Auto
    // unterwegs ist, löste sonst bei jeder Zielwahl erst eine Auto-Route aus
    private val _travelMode = MutableStateFlow(TravelMode.selectable.firstOrNull { it.name == settingsRepo.lastTravelMode } ?: TravelMode.CAR)
    /**
     * Verkehrsmittel der Routenauswahl; während der Navigation fest ([setTravelMode]). Das zuletzt gewählte bleibt über
     * einen Neustart hinweg. Ein vergessener Fuß-/Rad-Modus führte die nächste Autofahrt ohne HERE, Spuren und
     * Tunnel-Schätzung — dagegen steht [ImplausibleSpeedWatch].
     */
    val travelMode: StateFlow<TravelMode> = _travelMode.asStateFlow()
    private val isCar get() = _travelMode.value == TravelMode.CAR
    private val guidance get() = _travelMode.value.guidance
    /** Routing-Dienst des Modus; ÖPNV routet hier nicht (dort nur die Auto-Voreinstellung als Platzhalter). */
    private val routingProfile get() = RoutingProfile.of(_travelMode.value, settingsRepo.bikeProfile) ?: RoutingProfile.CAR
    /** Ziel der laufenden Auswahl (Berechnung, Warten auf GPS/Netz oder Vorschau): ein Moduswechsel rechnet dafür neu. */
    private var routeTarget: Pair<LatLng, String>? = null
    /** Läuft während einer Fuß-/Rad-Führung: Hinweis, wenn das Tempo nicht zum Modus passt. */
    private var speedWatch: ImplausibleSpeedWatch? = null
    /** Gescheiterte Neuberechnungen in Folge ([recalcCooldownMs]). */
    private var recalcFailures = 0

    /**
     * Fuß-Modus, je Führung: Gehrichtung aus der Bewegung über die Neuberechnungen hinweg ([MovementCourse]) und die
     * Routenwahl ohne Schleife ([WalkReroute]). [beeline] = gerade gezeigte Luftlinie statt einer Route.
     */
    private class WalkNav {
        val course = Guidance.WALK.progress.newMovementCourse()
        val reroute = WalkReroute()
        var beeline: Route? = null
        var newRouteSaidMs = 0L
    }
    private var walkNav: WalkNav? = null
    /** [walkNav] nur im Fuß-Modus: ein Rest aus einer früheren Fuß-Führung darf Auto und Rad nie beeinflussen. */
    private val walkGuide: WalkNav? get() = walkNav?.takeIf { _travelMode.value == TravelMode.WALK }
    // Cooldown um nicht zu oft neu zu berechnen
    private var lastRecalculationTime = 0L

    // Fuer Map-Klick Navigation
    private val _clickedLocation = MutableStateFlow<LatLng?>(null)
    val clickedLocation: StateFlow<LatLng?> = _clickedLocation.asStateFlow()

    private val _clickedLocationAddress = MutableStateFlow<String?>(null)
    val clickedLocationAddress: StateFlow<String?> = _clickedLocationAddress.asStateFlow()

    private var navigationService: NavigationService? = null
    /** Erste Ansage einer Fahrt, fällig, bevor der Dienst verbunden war: er spricht sie, sobald er da ist. */
    private var pendingStartSpeech: String? = null
    private var locationJob: Job? = null
    private var headingJob: Job? = null
    private var searchJob: Job? = null
    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            CrashLogger.log("MainViewModel: Service connected")
            try {
                val binder = service as? NavigationService.LocalBinder
                navigationService = binder?.getService()
                navigationService?.voiceEnabled = _voiceEnabled.value
                serviceBound = true
                pendingStartSpeech?.let { navigationService?.speak(it) }
                pendingStartSpeech = null
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "onServiceConnected failed", e)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            CrashLogger.log("MainViewModel: Service disconnected")
            navigationService = null
            serviceBound = false
        }
    }

    init {
        CrashLogger.log("MainViewModel initialized")
        // Theme-Mode beim Start setzen
        when (settingsRepo.themeMode) {
            ThemeMode.LIGHT -> _isDarkOverride.value = false
            ThemeMode.DARK -> _isDarkOverride.value = true
            ThemeMode.SYSTEM -> _isDarkOverride.value = null
            ThemeMode.AUTO -> {
                // Wird vom BrightnessSensor gesetzt, initial null (System)
                _isDarkOverride.value = null
            }
        }
        startBrightnessSensor()
    }

    /**
     * Startet den Helligkeitssensor für Auto-Dark-Mode.
     * Bei ThemeMode.AUTO wird dark mode nur bei <= 10 Lux aktiviert (sehr dunkel).
     *
     * Verwendet gleitenden Durchschnitt und Debounce um Flackern zu vermeiden.
     * - Erste Messung: Sofort anwenden
     * - Danach: 5-Sekunden gleitender Durchschnitt mit 3-Sekunden Debounce
     */
    private fun startBrightnessSensor() {
        val provider = brightnessProvider ?: return
        if (!provider.isAvailable) {
            CrashLogger.log("MainViewModel: No light sensor, using system theme")
            return
        }

        brightnessJob?.cancel()
        brightnessJob = viewModelScope.launch(exceptionHandler) {
            var currentlyDark: Boolean? = null  // null = noch nicht initialisiert
            var lastSwitchTime = 0L
            val minSwitchInterval = 10_000L  // Mindestens 10 Sekunden zwischen Wechseln

            // Gleitender Durchschnitt der letzten Messungen
            val luxHistory = ArrayDeque<Float>(10)
            val maxHistorySize = 10  // ~5 Sekunden bei 2 Messungen/Sekunde

            provider.brightnessUpdates()
                .catch { e ->
                    CrashLogger.logError("MainViewModel", "Brightness updates error", e)
                }
                .collect { lux ->
                    _currentLux.value = lux
                    val threshold = settingsRepo.darkThresholdLux
                    // Aufhellen erst bei deutlich mehr Licht als die Schwelle: unter Straßenlaternen schwankt die Messung
                    // um ein Mehrfaches, die Karte wechselte sonst nachts im Gehen ständig den Stil
                    val hysteresis = maxOf(15f, threshold * 4)
                    val now = System.currentTimeMillis()

                    // Lux-Historie aktualisieren
                    luxHistory.addLast(lux)
                    if (luxHistory.size > maxHistorySize) {
                        luxHistory.removeFirst()
                    }

                    // Durchschnitt berechnen
                    val avgLux = luxHistory.average().toFloat()

                    // ERSTE Messung: Sofort anwenden (kein Debounce)
                    if (currentlyDark == null) {
                        currentlyDark = avgLux < threshold + hysteresis  // im Zwischenbereich (Dämmerung, Laternenlicht) dunkel beginnen
                        if (_themeMode.value == ThemeMode.AUTO) {
                            _isDarkOverride.value = currentlyDark
                            CrashLogger.log("MainViewModel: Auto theme initial -> ${if (currentlyDark!!) "DARK" else "LIGHT"} (${avgLux.toInt()} lux avg)")
                        }
                        lastSwitchTime = now
                        return@collect
                    }

                    // Berechne ob Wechsel gewünscht ist (mit Hysterese)
                    val shouldBeDark = if (currentlyDark!!) {
                        // Aktuell dunkel -> erst bei threshold + hysteresis aufhellen
                        avgLux < threshold + hysteresis
                    } else {
                        // Aktuell hell -> erst bei threshold abdunkeln
                        avgLux < threshold
                    }

                    // Wechsel nur wenn:
                    // 1. Tatsächlich ein Wechsel nötig ist
                    // 2. Mindestens minSwitchInterval seit letztem Wechsel vergangen
                    if (shouldBeDark != currentlyDark && (now - lastSwitchTime) >= minSwitchInterval) {
                        currentlyDark = shouldBeDark
                        lastSwitchTime = now
                        if (_themeMode.value == ThemeMode.AUTO) {
                            _isDarkOverride.value = shouldBeDark
                            CrashLogger.log("MainViewModel: Auto theme -> ${if (shouldBeDark) "DARK" else "LIGHT"} (${avgLux.toInt()} lux avg)")
                        }
                    }
                }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        settingsRepo.themeMode = mode

        when (mode) {
            ThemeMode.AUTO -> {
                // Sofort basierend auf aktuellem Lux-Wert entscheiden
                val threshold = settingsRepo.darkThresholdLux
                _isDarkOverride.value = _currentLux.value < threshold
            }
            ThemeMode.LIGHT -> _isDarkOverride.value = false
            ThemeMode.DARK -> _isDarkOverride.value = true
            ThemeMode.SYSTEM -> _isDarkOverride.value = null  // System entscheidet
        }
        CrashLogger.log("MainViewModel: Theme mode set to $mode")
    }

    private fun bindNavigationService() {
        if (serviceBound) return
        try {
            CrashLogger.log("MainViewModel: Binding navigation service")
            val intent = Intent(getApplication(), NavigationService::class.java)
            getApplication<Application>().bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "bindNavigationService failed", e)
        }
    }

    fun startLocationUpdates() {
        CrashLogger.log("MainViewModel: startLocationUpdates")

        val provider = locationProvider
        if (provider == null) {
            CrashLogger.logError("MainViewModel", "LocationProvider is null")
            return
        }

        if (!LocationProvider.hasLocationPermission(getApplication())) {
            CrashLogger.log("MainViewModel: No location permission")
            return
        }

        // Läuft schon (Rückkehr in den Vordergrund während Navigation oder Begleitung): nicht ab- und wieder anmelden —
        // das hielte den Empfänger an, und der nächste Fix käme erst Sekunden später. Die Anmeldung besteht auch bei
        // abgeschaltetem GPS und liefert, sobald es eingeschaltet wird.
        if (locationJob?.isActive == true) {
            if (uiVisible && headingJob?.isActive != true) startHeadingUpdates()
            return
        }
        locationJob?.cancel()
        locationJob = viewModelScope.launch(exceptionHandler) {
            try {
                // Letzte bekannte Position
                // Nur Kartenposition/Suche; Routing wartet auf einen frischen Fix (routingOrigin)
                provider.getLastKnownLocation()?.let { location ->
                    CrashLogger.log("MainViewModel: Got last known location (${LocationProvider.ageMs(location) / 1000}s alt)")
                    _currentLocation.value = LatLng(location.latitude, location.longitude)
                    _rawLocation.value = _currentLocation.value
                    lastFix = location
                }

                // Live-Updates (GPS only - Network Provider liefert nur Cell-Tower-Mist mit 9km Ungenauigkeit)
                provider.locationUpdates(locationIntervalMs, useNetworkProvider = false)
                    .catch { e ->
                        CrashLogger.logError("MainViewModel", "Location updates error", e)
                    }
                    .collect { location ->
                        try {
                            TripRecorder.location(location)  // Fahrtenschreiber: jeder Fix, vor allen Filtern
                            lastFix = location
                            if (location.hasBearing() && location.hasSpeed() && location.speed > RouteProgress.MIN_HEADING_SPEED_MS) lastCourseFix = location
                            val raw = LatLng(location.latitude, location.longitude)
                            _rawLocation.value = raw
                            val now = System.currentTimeMillis()
                            val accuracy = if (location.hasAccuracy()) location.accuracy else null
                            val good = accuracy == null || accuracy <= RouteProgress.GOOD_FIX_ACCURACY_M
                            val p = currentProgress()
                            // Während Tunnel-Schätzung: schlechte Fixes (wegdriftende Chip-Positionen) ignorieren
                            if (p?.estimating == true && !good) {
                                p.update(LatLng(location.latitude, location.longitude), null,
                                    if (location.hasSpeed()) location.speed else null, accuracy, now)
                                TripRecorder.progress(p, location.elapsedRealtimeNanos)
                                return@collect
                            }
                            if (p != null && good && p.lastGoodFixMs > 0 && now - p.lastGoodFixMs > RouteProgress.GPS_LOSS_MS) {
                                // GPS zurück nach Ausfall: Kalman-Zustand stammt von der Tunneleinfahrt —
                                // neu starten, sonst landet die erste Position zwischen Ein- und Ausfahrt.
                                locationSmoother.reset()
                            }

                            // Speed und Bearing extrahieren (vor dem Smoothing)
                            if (location.hasSpeed()) {
                                _speed.value = location.speed
                            }
                            if (speedWatch?.update(if (location.hasSpeed()) location.speed else null, now) == true) hintImplausibleSpeed()
                            if (location.hasBearing()) {
                                _bearing.value = location.bearing
                            }
                            // Zu Fuß mit Blick aufs Handy: Kompass am Kurs abgleichen
                            if (good && location.hasBearing() && location.hasSpeed() && headingProvider?.viewingPosture == true &&
                                (_travelMode.value == TravelMode.WALK || transit.state.value.walk != null)) {
                                courseOffset.learn(location.bearing, location.speed, compassRaw)
                                val offset = courseOffset.offsetDeg
                                if (kotlin.math.abs(offset - loggedCompassOffsetDeg) >= 15.0) {
                                    CrashLogger.log("MainViewModel: Kompass weicht ${offset.toInt()}° vom Kurs ab (abgeglichen)")
                                    loggedCompassOffsetDeg = offset
                                }
                                _heading.value = courseOffset.corrected(compassRaw)
                            }

                            // Debug-GPX: roher Fix (auch vom Kalman verworfene Ausreißer) — geglättet sah man die GPS-Fehler nicht
                            GpsTrackLogger.logPosition(
                                location = raw,
                                speed = location.speed,
                                bearing = location.bearing,
                                accuracy = location.accuracy
                            )

                            // Position durch Kalman-Filter glätten
                            val smoothedLocation = locationSmoother.process(location)
                            // ÖPNV (nur mit Ziel im ÖPNV-Modus wirksam): die Begleitung bekommt JEDEN Fix roh — der Glätter
                            // verwirft Sprünge > 250 km/h (im ICE fast alles), ungenaue Fixes und den ersten nach dem Tunnel.
                            // Geglättet (oder null) nur für die Fußweg-Führung; die Anzeige-Position bleibt geglättet.
                            transit.onFix(TransitFix(raw, accuracy, if (location.hasSpeed()) location.speed else null, Instant.now()), smoothedLocation)
                            if (smoothedLocation == null) {
                                // Position wurde als Ausreißer gefiltert
                                return@collect
                            }

                            _currentLocation.value = smoothedLocation

                            if (p != null) {
                                p.update(
                                    smoothedLocation,
                                    if (location.hasBearing()) location.bearing else null,
                                    if (location.hasSpeed()) location.speed else null,
                                    accuracy, now
                                )
                                TripRecorder.progress(p, location.elapsedRealtimeNanos)
                                tunnelNav.onFix(location, good, p)  // [Tunnel-Schätzer] Einspeisung GPS
                                // Anzeige auf die Route snappen, solange sie nah genug ist
                                _displayLocation.value = p.position?.takeIf { p.matched && p.lateralM <= 30 } ?: smoothedLocation
                                _distanceToRoute.value = p.lateralM
                                updateNavigation(smoothedLocation, p, estimated = false)
                            } else {
                                _displayLocation.value = smoothedLocation
                                _distanceToRoute.value = 0.0
                            }
                        } catch (e: Exception) {
                            CrashLogger.logError("MainViewModel", "Location collect failed", e)
                        }
                    }
            } catch (e: CancellationException) {
                throw e  // onPause/Neustart der Updates bricht den Job ab: kein Fehler
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "startLocationUpdates failed", e)
            }
        }

        // Kompass nur mit sichtbarer Karte (er dreht nur Karte und Pfeil): im Hintergrund liefe der Sensor sonst mit dem
        // Wake-Lock der ÖPNV-Begleitung stundenlang mit, und jeder Wechsel des Standort-Takts startete ihn neu
        if (uiVisible) startHeadingUpdates()
    }

    private fun startHeadingUpdates() {
        val provider = headingProvider ?: return

        headingJob?.cancel()
        headingJob = viewModelScope.launch(exceptionHandler) {
            try {
                provider.headingUpdates()
                    .catch { e ->
                        CrashLogger.logError("MainViewModel", "Heading updates error", e)
                    }
                    .collect { heading ->
                        compassRaw = heading
                        _heading.value = courseOffset.corrected(heading)
                    }
            } catch (e: CancellationException) {
                throw e  // onPause/Neustart der Updates bricht den Job ab: kein Fehler
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "startHeadingUpdates failed", e)
            }
        }
    }

    fun stopLocationUpdates() {
        CrashLogger.log("MainViewModel: stopLocationUpdates")
        locationJob?.cancel()
        headingJob?.cancel()
    }

    /** Gewählte Straße, solange der Nutzer die Hausnummer tippt (siehe [StreetContext]). */
    private var streetContext: StreetContext? = null

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        val street = streetContext?.takeIf { it.covers(query) }
        streetContext = street

        val location = _currentLocation.value
        val number = street?.houseNumberIn(query)
        when {
            street == null ->
                if (query.length >= 3) launchSearch { searchRepository.search(query, location?.lat, location?.lng) }
                else _searchResults.value = emptyList()
            number == "" -> {
                _isSearching.value = false
                _searchResults.value = street.withAddresses(null)
            }
            number != null -> launchSearch {
                street.withAddresses(searchRepository.searchHouseNumber(street, number, location?.lat, location?.lng))
            }
            else -> launchSearch {
                listOf(street.streetOnly) + searchRepository.search(query, location?.lat, location?.lng)
            }
        }
    }

    private fun launchSearch(search: suspend () -> List<SearchResult>) {
        searchJob = viewModelScope.launch(exceptionHandler) {
            delay(300) // Debounce
            _isSearching.value = true
            try {
                _searchResults.value = search()
            } catch (e: CancellationException) {
                throw e // nicht die Ergebnisse der neueren Suche mit emptyList() überschreiben
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "search failed", e)
                _searchResults.value = emptyList()
            } finally {
                _isSearching.value = false
            }
        }
    }

    /**
     * Tipp auf einen Suchtreffer. Straße (ohne aktiven Kontext) → Feld wird „<Straße> “, Hausnummer tippen;
     * sonst navigieren. @return true = Ziel gewählt (Suche schließen), false = weiter tippen.
     */
    fun onSearchResultClick(result: SearchResult): Boolean {
        val street = streetContext
        if (street == null) {
            StreetContext.of(result)?.let {
                streetContext = it
                updateSearchQuery("${it.street} ")
                return false
            }
        }
        streetContext = null
        selectDestination(street?.target(result) ?: result)
        return true
    }

    fun clearSearch() {
        streetContext = null
        searchJob?.cancel()
        _searchQuery.value = ""
        _searchResults.value = emptyList()
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun clearInfoMessage() {
        _infoMessage.value = null
    }

    /**
     * Routen-Start: nur ein frischer, plausibel genauer Fix — sonst null (= "Warte auf GPS", Retry wartet).
     * Nicht _currentLocation: die kann aus getLastKnownLocation stammen und veraltet sein.
     */
    private fun routingOrigin(): LatLng? = lastFix
        ?.takeIf { LocationProvider.isFreshFix(LocationProvider.ageMs(it), if (it.hasAccuracy()) it.accuracy else null) }
        ?.let { LatLng(it.latitude, it.longitude) }

    /** Letzte bekannte Position, auch alt, aber genau genug — Start der Vorschau, wenn kein frischer Fix kommt. */
    private fun lastKnownOrigin(): LatLng? = lastFix
        ?.takeIf { !it.hasAccuracy() || it.accuracy <= LocationProvider.MAX_FIX_ACCURACY_M }
        ?.let { LatLng(it.latitude, it.longitude) }

    /**
     * Kurs für den Routen-Start: der GPS-Kurs in Fahrt (darunter ist er Rauschen). Im Stand gilt mit dem Auto der zuletzt
     * gefahrene weiter — es wendet nicht auf der Stelle —, aber nur für einen kurzen Halt am selben Ort. Sonst null.
     */
    private fun routingCourse(): Float? {
        val fix = lastFix ?: return null
        val driven = lastCourseFix ?: return null
        val holds = if (driven === fix) LocationProvider.ageMs(fix) <= 5_000
            else routingProfile.mode == TravelMode.CAR && LocationProvider.ageMs(driven) <= RouteProgress.STANDING_COURSE_MS &&
                fix.distanceTo(driven) <= RouteProgress.STANDING_COURSE_RADIUS_M
        return driven.bearing.takeIf { holds }
    }

    fun selectDestination(result: SearchResult) {
        CrashLogger.log("MainViewModel: selectDestination: ${result.displayName}")
        // Namen mit Komma (Haltestellen wie „Ort, Haltestelle“) nicht abschneiden
        requestRoute(LatLng(result.lat, result.lon), result.title)
    }

    /**
     * Tipp auf den Umschalter Auto | Rad | ÖPNV | Zu Fuß ([modeSwitchAction]): Modus merken und, wenn ein Ziel gewählt
     * ist, die Route dafür im neuen Modus berechnen (Ladeanzeige, abbrechbar). [requestRoute] bricht die laufende
     * Berechnung des alten Modus ab — ihr Ergebnis kommt nicht mehr an. Während der Navigation ohne Wirkung.
     */
    fun setTravelMode(mode: TravelMode) {
        val busy = _navigationState.value.isNavigating || transit.state.value.companion  // ÖPNV-Begleitung zählt wie Navigation
        val action = modeSwitchAction(_travelMode.value, mode, busy, routeTarget != null)
        if (action == ModeSwitch.IGNORE) return
        CrashLogger.log("MainViewModel: Modus ${_travelMode.value} -> $mode ($action)")
        _travelMode.value = mode
        settingsRepo.lastTravelMode = mode.name
        if (action == ModeSwitch.RECALCULATE) recalculateForTarget()
    }

    /** Rad-Profil in den Einstellungen umgestellt: eine offene Rad-Vorschau/-Berechnung gilt dem neuen Profil. */
    fun onBikeProfileChanged() {
        if (bikeProfileChangeRecalculates(_travelMode.value, _navigationState.value.isNavigating, routeTarget != null)) recalculateForTarget()
    }

    /** Gewähltes Ziel mit den aktuellen Einstellungen neu berechnen (Ladeanzeige statt der alten Vorschau). */
    private fun recalculateForTarget() {
        val (to, name) = routeTarget ?: return
        startJob?.cancel()  // Start mit gewählter Alternative der alten Vorschau
        _navigationState.update { it.copy(route = null, destination = to, destinationName = name, isRecalculating = true) }
        requestRoute(to, name)
    }

    private val _routeLoading = MutableStateFlow<RouteLoading?>(null)
    /**
     * Ladeanzeige (mit Umschalter und ✕): gesetzt, solange ein Ziel gewählt und noch keine Route da ist — auch nach
     * einem Fehlschlag, während der Retry läuft (vorher blieb dann nur die Suchmaske, ohne Weg zurück zu Auto).
     */
    val routeLoading: StateFlow<RouteLoading?> = _routeLoading.asStateFlow()

    private fun showRouteLoading(lastAttemptFailed: Boolean = false) {
        _routeLoading.value = RouteLoading.of(routingOrigin() != null, lastAttemptFailed)
    }

    /** Route zum Ziel im aktuellen Modus berechnen; ersetzt eine laufende Berechnung und einen wartenden Retry. */
    private fun requestRoute(to: LatLng, displayName: String) {
        transit.close("neues Ziel")  // ÖPNV-Suche/-Begleitung des vorigen Ziels bzw. Modus endet (vor routeTarget: setzt es zurück)
        // Vorhandenen Retry abbrechen — neue Destination ersetzt die alte.
        pendingRetryJob?.cancel()
        pendingRetryJob = null
        routeJob?.cancel()
        routeTarget = to to displayName
        if (_travelMode.value == TravelMode.TRANSIT) {
            // ÖPNV (siehe TRANSIT_ENABLED): Ziel steht im State, keine Route — Suche und alles Weitere im TransitController
            // frischer Zustand: Restweg, Schritt usw. einer früheren Auto-/Rad-/Fuß-Vorschau gelten hier nicht (Debug-Report)
            _navigationState.update { NavigationState(destination = to, destinationName = displayName) }
            _routeLoading.value = null
            transit.open(to, displayName)
            clearSearch()
            return
        }

        showRouteLoading()
        routeJob = viewModelScope.launch(exceptionHandler) {
            try {
                _navigationState.update { it.copy(isRecalculating = true) }

                val from = routingOrigin()
                val route = if (from != null) routeRepository.getRoute(from, to, routingCourse(), routingProfile) else null

                if (route != null) {
                    CrashLogger.log("MainViewModel: Route found with ${route.steps.size} steps")
                    routeFetchedAtMs = System.currentTimeMillis()
                    _navigationState.update {
                        it.copy(
                            route = route,
                            destination = to,
                            destinationName = displayName,
                            isRecalculating = false,
                            approximateStart = false,
                            totalDistanceRemaining = route.distance,
                            totalTimeRemaining = route.duration
                        )
                    }
                    if (!route.hasTrafficData && isCar) {
                        _infoMessage.value = "Route ohne Verkehrsdaten (OSRM)"
                    }
                } else {
                    // Destination trotzdem merken — entweder fehlt GPS (z.B. Tiefgarage)
                    // oder Netz war kurzzeitig weg. Retry-Coroutine erledigt es sobald beides da ist.
                    CrashLogger.logError("MainViewModel", "No route found — starting pending retry")
                    _errorMessage.value = if (from == null) {
                        "Warte auf GPS — Route wird automatisch geladen"
                    } else {
                        "Keine Verbindung — Route wird automatisch wiederholt"
                    }
                    _navigationState.update {
                        it.copy(
                            destination = to,
                            destinationName = displayName,
                            // Warten auf GPS: Ladeanzeige (mit ✕) stehen lassen, bis der Retry die Route bringt
                            isRecalculating = from == null
                        )
                    }
                    showRouteLoading(lastAttemptFailed = true)
                    startPendingRouteRetry(to, displayName, waitForGps = from == null)
                }

                clearSearch()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e  // clearRoute/neues Ziel: abgebrochen, nicht als Fehler behandeln
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "selectDestination failed", e)
                _errorMessage.value = "Fehler: ${e.message}"
                _navigationState.update {
                    it.copy(
                        destination = to,
                        destinationName = displayName,
                        isRecalculating = false
                    )
                }
                showRouteLoading(lastAttemptFailed = true)
                startPendingRouteRetry(to, displayName, waitForGps = routingOrigin() == null)
            }
        }
    }

    private var pendingRetryJob: Job? = null
    /** Laufende Routenberechnung nach Zielauswahl — [clearRoute] bricht sie ab. */
    private var routeJob: Job? = null
    /** Wann die Vorschau-Route berechnet wurde (Start prüft, ob sie noch passt: [staleStartReason]). 0 = unbekannt. */
    private var routeFetchedAtMs = 0L
    /** Start mit veralteter Vorschau-Route: neue Route wird geholt, bis dahin (höchstens 10 s) keine Ansagen. */
    private var startRefreshUntilMs = 0L
    private val startRefreshPending get() = System.currentTimeMillis() < startRefreshUntilMs

    /**
     * @param waitForGps kein frischer Fix: sekündlich prüfen und sofort routen, sobald einer da ist. Kommt
     * [TransitController.GPS_WAIT_MS] lang keiner (im Gebäude üblich), rechnet die Vorschau ab der letzten bekannten
     * Position und sagt das dazu; der erste frische Fix bestätigt oder ersetzt sie ([confirmApproximateStart]).
     */
    private fun startPendingRouteRetry(destination: LatLng, destinationName: String, waitForGps: Boolean = false) {
        pendingRetryJob?.cancel()
        pendingRetryJob = viewModelScope.launch(exceptionHandler) {
            var attempt = 0
            // Netzfehler: erster Retry nach 5 s, danach alle 30 s (Netz-Reconnect)
            var waitMs = if (waitForGps) 1_000L else 5_000L
            var gpsWaitedMs = 0L
            while (coroutineContext.isActive && _navigationState.value.route == null) {
                delay(waitMs)

                if (_navigationState.value.destination != destination) {
                    // User hat ein anderes Ziel gewählt — Retry wegwerfen.
                    return@launch
                }
                val fresh = routingOrigin()
                if (fresh == null) gpsWaitedMs += waitMs
                val from = fresh ?: lastKnownOrigin().takeIf { gpsWaitedMs >= TransitController.GPS_WAIT_MS }
                if (from == null) {
                    waitMs = 1_000L  // auf den ersten frischen Fix warten (zählt nicht als Versuch)
                    _routeLoading.value = RouteLoading.WAITING_FOR_GPS
                    continue
                }
                attempt++
                waitMs = 30_000L
                _routeLoading.value = RouteLoading.CALCULATING
                CrashLogger.log("MainViewModel: pending route retry #$attempt" +
                    if (fresh == null) " ab letzter bekannter Position (${gpsWaitedMs / 1000} s ohne frischen Fix)" else "")
                val route = try {
                    routeRepository.getRoute(from, destination, routingCourse(), routingProfile)
                } catch (e: Exception) {
                    CrashLogger.logError("MainViewModel", "pending retry #$attempt failed", e)
                    null
                }
                if (route != null) {
                    routeFetchedAtMs = System.currentTimeMillis()
                    _navigationState.update {
                        it.copy(
                            route = route,
                            destination = destination,
                            destinationName = destinationName,
                            isRecalculating = false,
                            approximateStart = fresh == null,
                            totalDistanceRemaining = route.distance,
                            totalTimeRemaining = route.duration
                        )
                    }
                    if (fresh != null) _infoMessage.value = "Route geladen (nach $attempt. Versuch)"
                    CrashLogger.log("MainViewModel: pending route retry succeeded after $attempt attempts")
                    if (fresh == null) confirmApproximateStart(route, from, destination, destinationName)
                    return@launch
                }
                _routeLoading.value = RouteLoading.NO_CONNECTION
            }
        }
    }

    /**
     * Vorschau ab der letzten bekannten Position [from]: der erste frische Fix bestätigt sie — steht man woanders
     * (gleiche Schwelle wie die Prüfung beim Start), wird sie von dort neu berechnet. Endet mit der Vorschau.
     */
    private suspend fun confirmApproximateStart(route: Route, from: LatLng, destination: LatLng, destinationName: String) {
        while (true) {
            delay(1_000L)
            val st = _navigationState.value
            if (st.route !== route || st.isNavigating) return
            val d = (routingOrigin() ?: continue).distanceTo(from)
            CrashLogger.log("MainViewModel: frischer Fix ${d.toInt()} m vom ungefähren Start")
            if (d > STALE_START_DIST_M) requestRoute(destination, destinationName)
            else _navigationState.update { it.copy(approximateStart = false) }
            return
        }
    }

    /** Dev-Einstieg per adb: Ziel setzen und Navigation starten, sobald die Route da ist. */
    fun startNavigationTo(lat: Double, lng: Double, name: String) {
        CrashLogger.log("MainViewModel: startNavigationTo $name ($lat,$lng)")
        selectDestination(SearchResult(displayName = name, lat = lat, lon = lng, type = "adb"))
        viewModelScope.launch(exceptionHandler) {
            _navigationState.first { it.route != null && it.destination == LatLng(lat, lng) }
            startNavigation()
        }
    }

    fun startNavigation() {
        CrashLogger.log("MainViewModel: startNavigation")
        if (startWithSelectedRoute()) return
        try {
            val state = _navigationState.value
            if (state.route == null) {
                CrashLogger.logError("MainViewModel", "No route for navigation")
                return
            }

            // GPS Track Session starten
            GpsTrackLogger.startSession()

            // Lane-Info des ersten Steps loggen falls vorhanden
            state.route.steps.firstOrNull()?.laneInfo?.let { laneInfo ->
                if (laneInfo.lanes.isNotEmpty()) {
                    _currentLocation.value?.let { loc ->
                        GpsTrackLogger.logLaneInfo(loc, laneInfo, "Start")
                    }
                }
            }

            // Service binden falls noch nicht geschehen
            bindNavigationService()

            _navigationState.update {
                it.copy(
                    isNavigating = true,
                    currentStepIndex = 0,
                    hasArrived = false
                )
            }

            speedWatch = guidance.implausibleSpeedMs?.let { ImplausibleSpeedWatch(it) }

            // Fahrtenschreiber (vor der ersten Ansage, damit sie mitgeschrieben wird)
            TripRecorder.start(getApplication(), state.route, state.destination, state.destinationName, _travelMode.value.key,
                settingsRepo.bikeProfile.name.takeIf { _travelMode.value == TravelMode.BIKE })
            // [Tunnel-Schätzer] nur im Auto-Modus (Sensoren, Einspeisung und Schätzung hängen an diesem Start)
            if (isCar) tunnelNav.start()

            // Service starten
            try {
                val intent = Intent(getApplication(), NavigationService::class.java).apply {
                    action = NavigationService.ACTION_START
                }
                getApplication<Application>().startForegroundService(intent)
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "startForegroundService failed", e)
            }

            // Vorschau-Route veraltet bzw. passt nicht zu Position/Fahrtrichtung: sofort mit Kurs neu berechnen.
            // Navigation läuft schon mit der alten (UI reagiert), Ansagen erst auf der neuen — sonst Voransagen einer Route,
            // auf der man nicht ist, bzw. viele Sekunden ohne Match und Recalc.
            val fix = lastFix
            val origin = routingOrigin()
            val staleReason = if (isCar) staleStartReason(
                state.route, System.currentTimeMillis() - routeFetchedAtMs, origin,
                fix?.takeIf { it.hasSpeed() }?.speed,
                fix?.takeIf { it.hasBearing() && LocationProvider.ageMs(it) <= 5_000 }?.bearing
            ) else {
                // Rad/Fuß: ohne Verkehr altert die Route nicht, und der Request kennt keinen Kurs — neu nur, wenn man
                // nicht mehr am Routenanfang steht (gleiche 30 m wie im Auto)
                staleStartReason(state.route, 0, origin, null, null)
            }
            if (staleReason != null && origin != null && state.destination != null) {
                refreshRouteAtStart(state.route, state.destination, staleReason)
            } else {
                // Erste Ansage
                state.route.steps.firstOrNull()?.let { step -> speakInstruction(step) }
            }

            // Nur Auto: "schnellere Route"/Stau kommt aus HERE-Verkehrsdaten; Koppelnavigation ist für Tunnel in Fahrt
            // gebaut (Rad/Fuß: bei GPS-Ausfall bleibt die Position stehen statt mit dem letzten Tempo weiterzulaufen)
            if (isCar) {
                // Proaktives Rerouting starten (prüft alle 3 Min ob schnellere Route verfügbar)
                startProactiveRerouting()
                startDeadReckoning()
            }
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "startNavigation failed", e)
        }
    }

    /**
     * Vorschau auflösen: gewählte Route (Alternative vorher aufs OSM-Netz gelegt, damit Spuren/Manöver
     * stimmen) ohne Alternativen starten — sonst blieben die Vorschau-Linien während der Fahrt stehen.
     * true = Start wird hier erledigt (ggf. asynchron).
     */
    private fun startWithSelectedRoute(): Boolean {
        val preview = _navigationState.value.route ?: return false
        if (preview.alternatives.isEmpty()) return false
        val index = _selectedRouteIndex.value.coerceIn(0, preview.alternatives.size)
        val chosen = preview.alternatives.getOrNull(index - 1)
        if (chosen == null) {
            _navigationState.update { it.copy(route = preview.copy(alternatives = emptyList())) }
            startNavigation()
            onAlternativesAtStart(preview, 0)
            return true
        }
        if (!isCar) {
            // Rad/Fuß: die Alternative ist schon eine fertige Route des Dienstes (kein OSM-Abgleich)
            val route = chosen.route.copy(alternatives = emptyList())
            _navigationState.update { it.copy(route = route, totalDistanceRemaining = route.distance, totalTimeRemaining = route.duration) }
            startNavigation()
            onAlternativesAtStart(preview, index)
            return true
        }
        if (startJob?.isActive == true) return true
        startJob = viewModelScope.launch(exceptionHandler) {
            _navigationState.update { it.copy(isRecalculating = true) }
            val route = routeRepository.snapToOsm(chosen.route)
            if (_navigationState.value.route !== preview) {  // inzwischen neues Ziel / abgebrochen
                _navigationState.update { it.copy(isRecalculating = false) }
                return@launch
            }
            _navigationState.update {
                it.copy(route = route, isRecalculating = false, totalDistanceRemaining = route.distance, totalTimeRemaining = route.duration)
            }
            startNavigation()
            onAlternativesAtStart(preview, index)
        }
        return true
    }
    private var startJob: Job? = null

    /**
     * Route beim Start neu holen und nahtlos ersetzen. Gewählte Variante bleibt: aus HERE-Haupt + Alternativen die der
     * gestarteten Route ähnlichste (Längenanteil im 40-m-Korridor), dann aufs OSM-Netz. Keine Via-Punkte: mit Vias liefert HERE
     * mehrere Sections, der Parser liest nur die erste. Ohne HERE (OSRM) gibt es keine Alternativen: normale Route.
     * Rad/Fuß: Haupt + Alternativen kommen vom Dienst des Modus und sind schon fertige Routen.
     * Läuft als [recalcJob]: ein Off-Route bis dahin startet keinen zweiten Request.
     */
    private fun refreshRouteAtStart(started: Route, destination: LatLng, reason: String) {
        CrashLogger.log("MainViewModel: Start-Route neu berechnen ($reason)")
        TripRecorder.event("startCheck", reason, mapOf("action" to "refresh"))
        // Deadline statt Flag: bei schlechtem Netz kann der Abruf lange dauern — nach 10 s wieder Ansagen (alte Route)
        startRefreshUntilMs = System.currentTimeMillis() + 10_000L
        recalcJob?.cancel()
        recalcJob = viewModelScope.launch(exceptionHandler) {
            var fresh: Route? = null
            try {
                val from = routingOrigin() ?: return@launch
                val course = routingCourse()
                val car = isCar
                val candidates = if (car) routeRepository.getRouteCandidates(from, destination, course)
                    else routeRepository.getModeRoutes(from, destination, routingProfile, course)
                fresh = if (candidates == null && (!car || HereConfig.isConfigured() && HereConfig.canMakeRequest())) {
                    null  // HERE bzw. Rad-/Fuß-Dienst gescheitert (Netz): nicht nochmal fragen, alte Route behalten
                } else if (candidates.isNullOrEmpty()) {
                    routeRepository.getRoute(from, destination, course, routingProfile)?.copy(alternatives = emptyList())
                } else {
                    val shares = withContext(Dispatchers.Default) {
                        candidates.map { RouteAlternatives.shareWithin(it.geometry, listOf(started.geometry)) }
                    }
                    val i = shares.indices.maxByOrNull { shares[it] } ?: 0
                    CrashLogger.log("MainViewModel: Start-Route: Kandidat $i von ${candidates.size} " +
                        "(Anteil auf gestarteter Route ${shares.map { (it * 100).toInt() }} %)")
                    if (car) routeRepository.snapToOsm(candidates[i]) else candidates[i]
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "refreshRouteAtStart failed", e)
            } finally {
                // Nur der eigene Job gibt die Sperre frei (Stop + schneller Neustart: der alte Job darf die neue nicht aufheben)
                if (recalcJob === coroutineContext[Job]) startRefreshUntilMs = 0L
                val st = _navigationState.value
                val route = fresh
                if (route != null && st.isNavigating && st.route === started) {
                    TripRecorder.routeActivated("startRefresh", route)
                    _navigationState.update {
                        it.copy(route = route, currentStepIndex = 0, totalDistanceRemaining = route.distance,
                            totalTimeRemaining = route.duration, offRoute = false, wrongWay = false)
                    }
                    route.steps.firstOrNull()?.let { speakInstruction(it) }
                } else if (st.isNavigating) {
                    CrashLogger.log("MainViewModel: Start-Route nicht ersetzt (${if (route == null) "keine Route" else "Route inzwischen geändert"})")
                    TripRecorder.event("startCheck", null, mapOf("action" to if (route == null) "failed" else "superseded"))
                    if (st.route === started) started.steps.firstOrNull()?.let { speakInstruction(it) }
                }
            }
        }
    }

    fun stopNavigation() {
        pendingStartSpeech = null
        CrashLogger.log("MainViewModel: stopNavigation")
        try {
            // Proaktives Rerouting stoppen (vor TripRecorder.stop: sonst ginge das "expired"-Event verloren)
            stopProactiveRerouting()

            tunnelNav.stop()  // [Tunnel-Schätzer]
            TripRecorder.stop()

            // Pending Route-Retry stoppen — User hat aufgegeben.
            pendingRetryJob?.cancel()
            pendingRetryJob = null

            // GPS Track Session stoppen
            GpsTrackLogger.stopSession()

            _navigationState.update {
                NavigationState()
            }

            deadReckoningJob?.cancel()
            deadReckoningJob = null
            progress = null
            walkNav = null
            routeTarget = null
            _routeLoading.value = null
            speedWatch = null
            recalcFailures = 0
            recalcJob?.cancel()
            startRefreshUntilMs = 0L
            announced.clear()
            wrongWayAnnounced = null

            locationSmoother.reset()
            _distanceToRoute.value = 0.0

            val intent = Intent(getApplication(), NavigationService::class.java).apply {
                action = NavigationService.ACTION_STOP
            }
            getApplication<Application>().startService(intent)
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "stopNavigation failed", e)
        }
    }

    /**
     * Exportiert den GPS-Track als GPX-Datei für Debugging.
     * Gibt den Dateipfad zurück oder null bei Fehler.
     */
    fun exportGpsTrack(): File? {
        return try {
            GpsTrackLogger.exportToGpx(getApplication())
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "exportGpsTrack failed", e)
            null
        }
    }

    /**
     * Gibt eine Debug-Zusammenfassung des GPS-Tracks zurück
     */
    fun getGpsTrackDebugSummary(): String {
        return GpsTrackLogger.getDebugSummary()
    }

    fun clearRoute() {
        CrashLogger.log("MainViewModel: clearRoute")
        transit.close()  // ÖPNV: Suche abbrechen bzw. Begleitung beenden
        routeJob?.cancel()
        pendingRetryJob?.cancel()
        routeTarget = null
        _routeLoading.value = null
        _navigationState.update { NavigationState() }
    }

    /**
     * Fügt einen Zwischenstopp zur aktuellen Route hinzu.
     * Berechnet neue Route: Aktueller Standort -> Waypoint -> Ursprüngliches Ziel
     */
    fun addWaypoint(waypointLocation: LatLng, waypointName: String, waypointType: WaypointType) {
        CrashLogger.log("MainViewModel: addWaypoint '$waypointName' (${waypointType}) to ${waypointLocation.lat},${waypointLocation.lng}")
        viewModelScope.launch {
            try {
                val current = routingOrigin()
                val state = _navigationState.value
                val destination = state.destination

                if (current == null || destination == null) {
                    CrashLogger.logError("MainViewModel", "Cannot add waypoint: missing current location or destination")
                    return@launch
                }

                _navigationState.update { it.copy(isRecalculating = true) }

                // Route vom aktuellen Standort zum Waypoint
                val routeToWaypoint = routeRepository.getRoute(current, waypointLocation, routingCourse(), routingProfile)

                // Route vom Waypoint zum ursprünglichen Ziel — Abstand wegen OSRM-Rate-Limit (1 req/s)
                delay(1100)
                val routeToDestination = routeRepository.getRoute(waypointLocation, destination, profile = routingProfile)

                if (routeToWaypoint != null && routeToDestination != null) {
                    // Kombinierte Route erstellen
                    val combinedGeometry = routeToWaypoint.geometry + routeToDestination.geometry
                    val combinedSteps = routeToWaypoint.steps + routeToDestination.steps
                    val combinedDistance = routeToWaypoint.distance + routeToDestination.distance
                    val combinedDuration = routeToWaypoint.duration + routeToDestination.duration

                    val combinedRoute = Route(
                        geometry = combinedGeometry,
                        distance = combinedDistance,
                        duration = combinedDuration,
                        steps = combinedSteps
                    )

                    CrashLogger.log("MainViewModel: Combined route with waypoint - ${combinedSteps.size} steps, ${combinedDistance}m")
                    TripRecorder.routeActivated("waypoint", combinedRoute)

                    _navigationState.update {
                        it.copy(
                            route = combinedRoute,
                            currentStepIndex = 0,
                            isRecalculating = false,
                            // Waypoint-Daten setzen
                            waypoint = waypointLocation,
                            waypointName = waypointName,
                            waypointType = waypointType,
                            distanceToWaypoint = routeToWaypoint.distance,
                            timeToWaypoint = routeToWaypoint.duration,
                            // Gesamtdistanz/-zeit zum Hauptziel aktualisieren
                            totalDistanceRemaining = combinedDistance,
                            totalTimeRemaining = combinedDuration
                        )
                    }

                    // Keine Sofort-Ansage nach Neuberechnung (sonst "Los geht's" bei jedem
                    // Verfahren). Die Distanz-Voransagen greifen beim nächsten
                    // GPS-Update, falls das erste Manöver schon in Reichweite liegt.
                } else {
                    CrashLogger.logError("MainViewModel", "Failed to calculate route with waypoint")
                    _navigationState.update { it.copy(isRecalculating = false) }
                }
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "addWaypoint failed", e)
                _navigationState.update { it.copy(isRecalculating = false) }
            }
        }
    }

    /**
     * Entfernt das aktuelle Zwischenziel und berechnet Route direkt zum Hauptziel
     */
    fun clearWaypoint() {
        val state = _navigationState.value
        val destination = state.destination ?: return
        val current = routingOrigin() ?: return
        val course = routingCourse()

        CrashLogger.log("MainViewModel: clearWaypoint")

        viewModelScope.launch {
            try {
                _navigationState.update { it.copy(isRecalculating = true) }

                val route = routeRepository.getRoute(current, destination, course, routingProfile)
                if (route != null) {
                    TripRecorder.routeActivated("waypoint", route)
                    _navigationState.update {
                        it.copy(
                            route = route,
                            currentStepIndex = 0,
                            isRecalculating = false,
                            waypoint = null,
                            waypointName = null,
                            waypointType = null,
                            distanceToWaypoint = 0.0,
                            timeToWaypoint = 0.0,
                            totalDistanceRemaining = route.distance,
                            totalTimeRemaining = route.duration
                        )
                    }
                } else {
                    _navigationState.update { it.copy(isRecalculating = false) }
                }
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "clearWaypoint failed", e)
                _navigationState.update { it.copy(isRecalculating = false) }
            }
        }
    }

    /** Progress zur aktuellen Route; bei Routenwechsel (Neuberechnung, schnellere Route, Alternative, Waypoint) neu. */
    private fun currentProgress(): RouteProgress? {
        val state = _navigationState.value
        val route = state.route ?: return null
        if (!state.isNavigating) return null
        progress?.takeIf { it.route === route }?.let { return it }
        // Voransagen der neuen Route, deren Manöver identisch sind, nicht wiederholen
        val maneuvers = route.steps.map { it.maneuver.location }.toSet()
        announced.retainAll { it.first in maneuvers }
        CrashLogger.log("MainViewModel: neue Route im RouteProgress (${route.steps.size} Steps, ${route.geometry.size} Punkte)")
        val walk = if (_travelMode.value == TravelMode.WALK) walkNav ?: WalkNav().also { walkNav = it } else null
        return RouteProgress(route, guidance.progress, walk?.course ?: guidance.progress.newMovementCourse()) { CrashLogger.log("RouteProgress: $it") }
            .also { progress = it }
    }

    /**
     * 1-Hz-Takt während Navigation: bei GPS-Ausfall (Tunnel) schiebt RouteProgress die Position
     * entlang der Route weiter; Anzeige, Step-Advance und Voransagen laufen darüber weiter.
     */
    private fun startDeadReckoning() {
        deadReckoningJob?.cancel()
        deadReckoningJob = viewModelScope.launch(exceptionHandler) {
            while (isActive) {
                delay(1000)
                try {
                    if (locationJob?.isActive != true) continue
                    val p = currentProgress() ?: continue
                    // [Tunnel-Schätzer] null = nicht gesund. Im Schatten-Modus (TUNNEL_ESTIMATOR_ACTIVE = false) bekommt
                    // RouteProgress die Schätzung nicht — die Lage kommt vom bisherigen Verfahren, TunnelNav protokolliert beide.
                    val tunnel = tunnelNav.estimate()
                    val moved = p.deadReckon(System.currentTimeMillis(), tunnel.takeIf { TUNNEL_ESTIMATOR_ACTIVE })
                    tunnelNav.onDeadReckon(p, tunnel, moved)
                    if (!moved) continue
                    TripRecorder.progress(p)
                    val pos = p.position ?: continue
                    _displayLocation.value = pos
                    _distanceToRoute.value = 0.0
                    _bearing.value = p.bearingDeg
                    _speed.value = p.drSpeedMs.toFloat()
                    updateNavigation(pos, p, estimated = true)
                } catch (e: Exception) {
                    CrashLogger.logError("MainViewModel", "deadReckoning tick failed", e)
                }
            }
        }
    }

    /** Einmaliger Hinweis (Ansage + Anzeige), kein automatisches Umschalten: die Führung kann gewollt sein (Rad im Zug). */
    private fun hintImplausibleSpeed() {
        val text = "Du bist im ${if (_travelMode.value == TravelMode.WALK) "Fuß" else "Rad"}-Modus unterwegs"
        CrashLogger.log("MainViewModel: $text (${(_speed.value * 3.6).toInt()} km/h)")
        TripRecorder.event("modeSpeedHint", text, mapOf("speed" to _speed.value))
        _infoMessage.value = text
        navigationService?.speak(text)
    }

    /** Für den Debug-Report: was RouteProgress gerade denkt. */
    fun progressDebug(): String = progress?.debugLine() ?: "RouteProgress: -"

    /** Für den Debug-Report: Modus, Rad-Profil und die Voransage-Schwellen des aktuellen Abschnitts. */
    fun modeDebug(): String {
        // ÖPNV routet hier nicht: Profil und Voransagen des Platzhalters (Auto) wären irreführend
        if (_travelMode.value == TravelMode.TRANSIT) return "Modus: ${TravelMode.TRANSIT.label}, Fußwege über ${urlHost(settingsRepo.valhallaBaseUrl)}"
        val th = guidance.announceM ?: announceDistancesM(_navigationState.value.currentStep)
        return "Modus: ${_travelMode.value.label}" + (if (_travelMode.value == TravelMode.BIKE) " (${settingsRepo.bikeProfile.label})" else "") +
            ", Routing ${routingProfile.name}" + (if (isCar) "" else " über ${urlHost(settingsRepo.valhallaBaseUrl)}") + ", Voransagen $th"
    }

    /**
     * @param estimated Position stammt aus der Tunnel-Schätzung: kein Rerouting, keine Ankunft.
     */
    private fun updateNavigation(location: LatLng, p: RouteProgress, estimated: Boolean) {
        try {
            val state = _navigationState.value
            val route = state.route ?: return
            if (p.route !== route) return

            // Zu Fuß auf der Luftlinie ([WalkReroute]): ruhig bleiben — Rest zeigen, ankommen, seltener nach einer Route fragen
            if (!estimated && walkGuide?.beeline === route) {
                if (checkArrival(location, state, p)) return
                val toDest = state.destination?.let(location::distanceTo) ?: p.remainingM
                _navigationState.update {
                    it.copy(distanceToNextStep = toDest, totalDistanceRemaining = toDest, totalTimeRemaining = toDest / 1.4, wrongWay = false, offRoute = false)
                }
                val now = System.currentTimeMillis()
                if (now - lastRecalculationTime > WalkReroute.BEELINE_RETRY_MS) {
                    lastRecalculationTime = now
                    recalculateRoute(location)
                }
                return
            }

            if (!startRefreshPending) announceWrongWay(p)
            if (!estimated && p.offRoute) {
                // Panel: "Route wird neu berechnet" (bzw. weiter "Bitte wenden") statt des Manövers der alten Route
                _navigationState.update { it.copy(offRoute = true, wrongWay = p.wrongWay) }
                val now = System.currentTimeMillis()
                if (now - lastRecalculationTime > recalcCooldownMs(recalcFailures, _travelMode.value)) {
                    CrashLogger.log("MainViewModel: Off-route (${p.debugLine()}), recalculating...")
                    lastRecalculationTime = now
                    discardOffer("off-route")
                    recalculateRoute(location)
                }
                return
            }

            // Ankunft nur entlang der Route — Luftlinie zum Routenende/Hauspunkt trifft auch
            // die Gegenfahrbahn oder einen früheren Teil der Route.
            if (!estimated && checkArrival(location, state, p)) return

            val stepIndex = p.stepIndex
            if (stepIndex != state.currentStepIndex) {
                route.steps.getOrNull(stepIndex)?.let { passed ->
                    passed.laneInfo?.takeIf { it.lanes.isNotEmpty() }?.let {
                        GpsTrackLogger.logLaneInfo(location, it, passed.instruction.ifBlank { "Step $stepIndex" })
                    }
                }
                route.steps.getOrNull(stepIndex + 1)?.let { updateServiceNotification(it, p.distanceToStep(stepIndex + 1)) }
            }

            // Zwischenziel: inneres "arrive" der kombinierten Route entlang der Straße; ohne ein solches Luftlinie
            var waypoint = state.waypoint
            val waypointStep = route.steps.indices.firstOrNull { isInnerStop(route.steps, it) && route.steps[it].maneuver.type == "arrive" }
            val waypointReached = waypointStep?.let { p.matched && p.distanceToStep(it) <= RouteProgress.ARRIVAL_REMAINING_M }
                ?: (waypoint != null && location.distanceTo(waypoint) < 50)
            if (!estimated && waypoint != null && waypointReached) {
                CrashLogger.log("MainViewModel: Arrived at waypoint ${state.waypointName}")
                navigationService?.speakNow("Zwischenziel erreicht: ${state.waypointName}")
                waypoint = null
            }
            val waypointDistance = waypoint?.let { location.distanceTo(it) } ?: 0.0
            val waypointSpeed = _speed.value.coerceAtLeast(10f)  // grobe Schätzung, mind. 36 km/h

            val newState = state.copy(
                currentStepIndex = stepIndex,
                distanceToNextStep = p.distanceToStep(stepIndex + 1),
                totalDistanceRemaining = p.remainingM,
                totalTimeRemaining = p.remainingTimeS() * trafficFactor,  // Verkehrs-Update gleicher Strecke
                waypoint = waypoint,
                waypointName = if (waypoint == null) null else state.waypointName,
                waypointType = if (waypoint == null) null else state.waypointType,
                distanceToWaypoint = waypointDistance,
                timeToWaypoint = waypointDistance / waypointSpeed,
                wrongWay = p.wrongWay,
                offRoute = false
            )
            _navigationState.update { newState }

            // Keine Voransagen auf einer Route, auf der man (noch) nicht ist
            // bzw. in die man falsch herum fährt
            // bzw. solange beim Start die neue Route noch kommt
            // bzw. zu Fuß quer/gegen eine Route läuft, die hinter einem beginnt ([followsRoute])
            if (!startRefreshPending && !p.wrongWay && (estimated || p.matched) && followsRoute(walkGuide?.course?.courseDeg, p.bearingDeg)) {
                announceNextManeuver(newState, p)
            }

            if (++progressLogTick % 5 == 0) CrashLogger.log(p.debugLine())
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "updateNavigation failed", e)
        }
    }

    /** Distanz-Voransage für das nächste relevante Manöver ([dueAnnouncement], Schwellen je Modus). */
    private fun announceNextManeuver(state: NavigationState, p: RouteProgress) {
        val steps = state.route?.steps ?: return
        val a = dueAnnouncement(steps, state.currentStepIndex, p::distanceToStep, announced, guidance) ?: return
        CrashLogger.log("MainViewModel: Voransage Step ${a.step} (${steps[a.step].maneuver.type}) bei ${a.distanceM.toInt()}m entlang Route" +
            (if (a.then.isEmpty()) "" else ", dann ${a.then}"))
        try {
            navigationService?.speak(a.text)
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "speakDistance failed", e)
        }
    }

    /** Letzte "Bitte wenden"-Ansage: Progress (Strecke zählt je Route), Zeit, dessen wrongWayM. null = keine offen. */
    private var wrongWayAnnounced: Triple<RouteProgress, Long, Double>? = null

    /**
     * Falschfahrt: "Bitte wenden, wenn möglich" sofort, dann höchstens alle 60 s / 500 m ([wrongWayAnnounceDue]).
     * Gilt über eine Neuberechnung hinweg weiter; zurückgesetzt erst, wenn man wieder richtig herum fährt.
     */
    private fun announceWrongWay(p: RouteProgress) {
        val last = wrongWayAnnounced
        if (!p.wrongWay) {
            if (last != null && p.matched) {
                wrongWayAnnounced = null
                // Zurück auf der Route, evtl. vor schon angesagten Manövern: deren noch ausstehende Schwellen freigeben
                val steps = p.route.steps
                reopenAnnouncements(announced, (p.stepIndex + 1 until steps.size).associate { steps[it].maneuver.location to p.distanceToStep(it) })
            }
            return
        }
        // "Bitte wenden" ersetzt ein laufendes Umleitungs-Angebot; still, kein "Umleitung entfällt" hinterher
        discardOffer("Falschfahrt", announce = false)
        val now = System.currentTimeMillis()
        val sinceM = if (last?.first === p) p.wrongWayM - last.third else p.wrongWayM
        if (!wrongWayAnnounceDue(last?.let { now - it.second }, sinceM)) return
        wrongWayAnnounced = Triple(p, now, p.wrongWayM)
        CrashLogger.log("MainViewModel: Falschfahrt-Ansage (${p.debugLine()})")
        navigationService?.speak("Bitte wenden, wenn möglich")
    }

    /** Ziel erreicht ([hasArrived], Schwellen je Modus in [Guidance]). */
    private fun checkArrival(location: LatLng, state: NavigationState, p: RouteProgress): Boolean {
        val destination = state.destination ?: return false
        if (state.waypoint != null) return false  // erst Zwischenziel
        val toDest = location.distanceTo(destination)
        if (!hasArrived(p, toDest, guidance)) return false
        CrashLogger.log("MainViewModel: Arrived (toDest=${toDest.toInt()}m) — ${p.debugLine()}")
        TripRecorder.event("arrive", "Ziel erreicht", mapOf("toDest" to toDest, "remaining" to p.remainingM, "s" to p.s))
        _navigationState.update { it.copy(hasArrived = true, isNavigating = false) }
        navigationService?.speakNow("Ziel erreicht. $ARRIVAL_THANKS")
        stopNavigation()
        return true
    }

    /**
     * Neuberechnung der Route vom aktuellen Standort zum Ziel
     */
    private fun recalculateRoute(currentLocation: LatLng) {
        val destination = _navigationState.value.destination ?: return
        // getRoute dauert mit HERE + OSM-Matching oft > Cooldown: parallele Recalcs = OSRM 429,
        // HERE-Kontingent, und die zuletzt fertige (evtl. ältere Position) gewinnt.
        if (recalcJob?.isActive == true) {
            CrashLogger.log("MainViewModel: Recalc läuft schon — übersprungen")
            return
        }

        recalcJob = viewModelScope.launch(exceptionHandler) {
            try {
                _isRecalculatingRoute.value = true
                TripRecorder.event("recalcStart", null, mapOf("lat" to currentLocation.lat, "lng" to currentLocation.lng))
                CrashLogger.log("MainViewModel: Recalculating route to destination...")

                // Mit Fahrtrichtung: sonst beginnt die neue Route oft mit einer Wende.
                // Zu Fuß die Gehrichtung aus der Bewegung, und die Wahl trifft WalkReroute: Route in Gehrichtung, sonst
                // einmal der Weg zurück, danach die Luftlinie statt immer neuer Wege zurück
                val walk = walkGuide
                val course = if (walk != null) walk.course.recentCourseDeg?.toFloat() else routingCourse()
                CrashLogger.log("MainViewModel: Recalc mit Kurs ${course?.toInt() ?: "-"}")
                val walkRoutes = walk?.let { routeRepository.getWalkRoutes(currentLocation, destination, course) }
                val walkChoice = walkRoutes?.let { walk.reroute.choose(it, course, System.currentTimeMillis()) }
                val beeline = walkRoutes != null && walkChoice == null
                // Alternativen während der Fahrt nicht speichern/zeichnen (nur Umleitungs-Angebot)
                val full = when {
                    walk == null -> routeRepository.getRoute(currentLocation, destination, course, routingProfile)
                    beeline -> beelineRoute(currentLocation, destination)
                    else -> walkChoice
                }
                // Fürs Log behalten (Auswertung: welche Varianten HERE beim Recalc hatte), dann verwerfen
                full?.takeIf { it.alternatives.isNotEmpty() && _navigationState.value.isNavigating }?.let { recordAlternatives(it, "recalc") }
                val route = full?.copy(alternatives = emptyList())
                if (route != null && _navigationState.value.isNavigating) {
                    CrashLogger.log("MainViewModel: New route calculated with ${route.steps.size} steps")
                    TripRecorder.routeActivated(if (beeline) "recalcBeeline" else "recalc", route)
                    walk?.beeline = route.takeIf { beeline }
                    recalcFailures = 0
                    TripRecorder.event("recalcDone", null, mapOf("ok" to true, "steps" to route.steps.size, "distance" to route.distance,
                        "course" to course, "candidates" to walkRoutes?.size, "beeline" to beeline))
                    // Zu Fuß einmal Bescheid sagen (höchstens jede Minute); führt die Route zurück, sagt das "Bitte wenden"
                    val nowMs = System.currentTimeMillis()
                    if (walk != null && !beeline && (course == null || route.startsAlong(course)) && nowMs - walk.newRouteSaidMs >= 60_000L) {
                        walk.newRouteSaidMs = nowMs
                        navigationService?.speak("Neue Route")
                    }
                    // Benachrichtigung: sonst bliebe das Manöver der alten Route stehen, bis sich der Schritt ändert
                    if (walk != null) {
                        if (beeline) navigationService?.updateNotification("Luftlinie zum Ziel", route.distance.formatDistance())
                        else route.steps.getOrNull(1)?.let { updateServiceNotification(it, route.steps[0].distance) }
                    }
                    _navigationState.update {
                        it.copy(
                            route = route,
                            currentStepIndex = 0,
                            totalDistanceRemaining = route.distance,
                            totalTimeRemaining = route.duration,
                            offRoute = false,
                            wrongWay = false
                        )
                    }

                    // Keine Sofort-Ansage nach Neuberechnung (sonst "Los geht's" bei jedem
                    // Verfahren). Die Distanz-Voransagen greifen beim nächsten
                    // GPS-Update, falls das erste Manöver schon in Reichweite liegt.
                } else {
                    TripRecorder.event("recalcDone", null, mapOf("ok" to false))
                    CrashLogger.logError("MainViewModel", "Route recalculation failed")
                    recalcFailed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "recalculateRoute failed", e)
                recalcFailed()
            } finally {
                _isRecalculatingRoute.value = false
            }
        }
    }

    /** Rad/Fuß: Pause wächst und zählt ab jetzt (ein Versuch dauert ohne Netz bis 17 s). Auto: unverändert 5 s ab Beginn. */
    private fun recalcFailed() {
        recalcFailures++
        if (!isCar) lastRecalculationTime = System.currentTimeMillis()
    }

    // --- Routenvorschau: 0 = Hauptroute, i = route.alternatives[i - 1]. Alle Routen bleiben erhalten. ---
    private val _selectedRouteIndex = MutableStateFlow(0)
    val selectedRouteIndex: StateFlow<Int> = _selectedRouteIndex.asStateFlow()

    /** Vorschau-Linien; Geometrie-Vergleich im Hintergrund statt in der Composition. */
    val previewLines: StateFlow<List<PreviewLine>> = combine(_navigationState, _selectedRouteIndex) { st, sel ->
        Triple(st.route, st.isNavigating, sel)
    }.distinctUntilChanged { a, b -> a.first === b.first && a.second == b.second && a.third == b.third }
        .map { (route, navigating, sel) ->
            if (route == null || navigating || route.alternatives.isEmpty()) emptyList()
            else withContext(Dispatchers.Default) { de.dalang.nav.navigation.previewLines(route, sel) }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Tipp auf Linie, Badge oder Routenkarte: nur Auswahl, kein Umbau der Route (Zurückwählen geht immer). */
    fun selectAlternativeRoute(index: Int) {
        val route = _navigationState.value.route ?: return
        if (_navigationState.value.isNavigating || index !in 0..route.alternatives.size) return
        CrashLogger.log("MainViewModel: Vorschau-Route $index gewählt")
        _selectedRouteIndex.value = index
    }

    /**
     * Hook für den Fahrtenschreiber (Event "alternatives"): Vorschau beim Start — [preview] enthält
     * Hauptroute + Alternativen, [chosenIndex] wie [selectedRouteIndex]. Aufruf NACH TripRecorder.start.
     */
    private fun onAlternativesAtStart(preview: Route, chosenIndex: Int) {
        CrashLogger.log("MainViewModel: Start mit Vorschau-Route $chosenIndex von ${preview.alternatives.size + 1}")
        recordAlternatives(preview, null)
        TripRecorder.event("alternativeChosen", null, mapOf("index" to chosenIndex))
    }

    /** Event "alternatives" zu [main].alternatives ([reason] null = Start-Vorschau, "recalc"). */
    private fun recordAlternatives(main: Route, reason: String?) {
        val all = listOf(main) + main.alternatives.map { it.route }
        TripRecorder.recordAlternatives(main.alternatives.map { a ->
            TripFormat.AltInfo(
                durationS = a.route.duration, distanceM = a.route.distance, deltaS = a.durationDifference,
                divergeLenM = a.segments.sumOf { it.lengthM }, divergeAtM = a.segments.firstOrNull()?.baseStartS ?: 0.0,
                label = runCatching { RouteAlternatives.viaLabel(a.route, all - a.route) }.getOrNull(),
                geometry = a.segments.flatMap { it.geometry }
            )
        }, reason)
    }

    /** Jedes neue Route-Objekt (neues Ziel, Start, Neuberechnung, Umleitung, Ende): abhängigen Zustand verwerfen. */
    private fun onRouteObjectChanged(route: Route?) {
        if (route != null) _routeLoading.value = null
        _selectedRouteIndex.value = 0
        trafficFactor = 1.0
        announcedJamDelayS = 0.0
        discardOffer(if (route == null) "Route weg" else "Route geändert")
    }

    init {
        viewModelScope.launch(exceptionHandler) {
            var last: Route? = null
            _navigationState.collect { st ->
                if (st.route !== last) { last = st.route; onRouteObjectChanged(st.route) }
            }
        }
    }

    // --- Proaktiver Check + Umleitungs-Angebot („automatisch mit Veto“) ---
    private var proactiveReroutingJob: Job? = null
    private var rerouteRetryJob: Job? = null
    private var offerJob: Job? = null
    private var offerSnap: Deferred<Route>? = null
    private var checkRunning = false
    private val FASTER_ROUTE_CHECK_INTERVAL_MS = 3 * 60 * 1000L  // Alle 3 Minuten
    private val rerouteMemory = RerouteMemory()
    /** ETA-Korrektur aus dem letzten Verkehrs-Update (gleiche Strecke): HERE-Restzeit / Step-Restzeit. */
    private var trafficFactor = 1.0

    private val _rerouteOffer = MutableStateFlow<RerouteOffer?>(null)
    val rerouteOffer: StateFlow<RerouteOffer?> = _rerouteOffer.asStateFlow()

    /**
     * Fahrtenschreiber-Hook (Events "rerouteCheck"): ein Aufruf je Check (decision none/etaUpdate/
     * offered) und je Angebots-Ausgang (accepted/vetoed/expired, gleiches [RerouteCheck.atMs]).
     */
    private fun onRerouteCheck(c: RerouteCheck, label: String? = null) {
        CrashLogger.log("MainViewModel: rerouteCheck $c")
        // Felder wie TripFormat.rerouteCheckData, plus Herkunft/Grund für die Auswertung
        TripRecorder.event("rerouteCheck", null, mapOf(
            "candidateS" to c.tCandidate, "currentRemainingS" to c.tCurrent, "sameRoute" to c.sameRoute,
            "divergeAheadM" to c.divergeAheadM, "decision" to c.decision, "label" to label,
            "savingS" to c.savingS, "currentSource" to c.currentSource, "reason" to c.reason
        ))
    }

    // Stau-Ansage: Verzögerung = HERE-Restzeit − geplante Restzeit derselben Strecke (keine Wanduhr → Pausen egal)
    private var announcedJamDelayS = 0.0
    private var lastJamAnnounceMs: Long? = null

    /** Stau auf der eigenen Route ohne bessere Alternative: ab +10 min, höchstens 1x je 15 min. */
    private fun announceJamIfDelayed(now: Long, tCurrentS: Double, plannedRestS: Double) {
        val delayS = tCurrentS - plannedRestS
        if (!RouteAlternatives.shouldAnnounceJam(delayS, announcedJamDelayS, lastJamAnnounceMs, now)) return
        CrashLogger.log("MainViewModel: Stau-Ansage, +${(delayS / 60).toInt()} min")
        lastJamAnnounceMs = now
        announcedJamDelayS = delayS  // nächste Ansage erst bei weiteren +10 min
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now + (tCurrentS * 1000).toLong() }
        val hhmm = spokenTime(cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE))
        navigationService?.speak("Stau auf der Route. Ankunft jetzt $hhmm.")
    }

    private fun startProactiveRerouting() {
        proactiveReroutingJob?.cancel()
        rerouteMemory.clear()
        trafficFactor = 1.0
        lastJamAnnounceMs = null
        announcedJamDelayS = 0.0
        proactiveReroutingJob = viewModelScope.launch(exceptionHandler) {
            while (coroutineContext.isActive) {
                delay(FASTER_ROUTE_CHECK_INTERVAL_MS)
                checkForFasterRoute()
            }
        }
    }

    private fun stopProactiveRerouting() {
        proactiveReroutingJob?.cancel()
        proactiveReroutingJob = null
        rerouteRetryJob?.cancel()
        discardOffer("Navigation beendet", announce = false)
    }

    private suspend fun checkForFasterRoute() {
        if (checkRunning || !isCar) return  // HERE-Verkehr: nur Auto
        val state = _navigationState.value
        val route = state.route ?: return
        if (!state.isNavigating || _rerouteOffer.value != null) return
        val p = progress?.takeIf { it.route === route } ?: return
        // Im Tunnel ist _currentLocation die Einfahrt — eine Route von dort begänne hinter uns.
        if (p.estimating || recalcJob?.isActive == true) return
        // Falschfahrt/ohne Match: s steht still, Restroute und Abzweig wären falsch
        if (p.wrongWay || !p.matched) return
        // Zwischenziel: HERE-Route direkt zum Ziel würde es überspringen
        if (state.waypoint != null) return
        if (p.remainingM < 3_000 || state.totalTimeRemaining < 5 * 60) return
        // Nur ab frischem Fix (nach erschöpfter Schätzung wäre _currentLocation veraltet)
        val from = routingOrigin() ?: return
        val destination = state.destination ?: return
        // Bezug VOR dem Request merken: Restroute und Abzweig-Lage beziehen sich auf die Request-Position
        val s0 = p.s
        val stepRest = p.remainingTimeS()
        val factor = trafficFactor

        checkRunning = true
        try {
            CrashLogger.log("MainViewModel: Checking for faster route...")
            // Mit Fahrtrichtung, sonst schlägt HERE Wende-Kandidaten vor
            val candidates = routeRepository.getRouteCandidates(from, destination, routingCourse()) ?: return
            if (_navigationState.value.route !== route) return  // inzwischen neu berechnet
            if (p.estimating) { CrashLogger.log("MainViewModel: Faster-Check verworfen (Tunnel)"); return }
            val now = System.currentTimeMillis()
            val speed = _speed.value.toDouble()
            // Geometrie-Vergleiche (10k-Punkte-Routen: Handy 1–2 s) nicht im Main-Thread
            val (rest, d) = withContext(Dispatchers.Default) {
                val rest = RouteAlternatives.restGeometry(route.geometry, s0)
                rest to RouteAlternatives.decideReroute(rest, stepRest * factor, candidates, speed, rerouteMemory, now)
            }
            if (_navigationState.value.route !== route || p.estimating || p.wrongWay) return
            val check = RerouteCheck.of(now, d)
            when (d.action) {
                RerouteAction.TRAFFIC_UPDATE -> {
                    onRerouteCheck(check)
                    // gleiche Strecke, neuer Verkehr: nur ETA still anpassen, keine Ansage
                    if (stepRest > 0 && d.tCurrent != null) trafficFactor = d.tCurrent / stepRest
                    // Restzeit derselben Strecke ab s0 nach Plan vs. jetzt laut HERE
                    if (d.currentFromSameResponse && d.tCurrent != null) announceJamIfDelayed(now, d.tCurrent, stepRest)
                }
                RerouteAction.OFFER -> offerReroute(d, rest, s0, check, route)
                RerouteAction.NONE -> onRerouteCheck(check)
            }
            if (d.retrySoon) {
                rerouteRetryJob?.cancel()
                rerouteRetryJob = viewModelScope.launch(exceptionHandler) { delay(60_000); checkForFasterRoute() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "checkForFasterRoute failed", e)
        } finally {
            checkRunning = false
        }
    }

    private suspend fun offerReroute(d: RerouteDecision, rest: List<LatLng>, s0: Double, check: RerouteCheck, checkRoute: Route) {
        val cand = d.candidate ?: return
        val saving = d.savingS ?: return
        val geom = d.candidateGeometry ?: cand.geometry
        val segments = withContext(Dispatchers.Default) { RouteAlternatives.divergingSegments(rest, geom) }
        val route = _navigationState.value.route
        // Recalc kann während der Default-Rechnung fertig werden -> Angebot passte nicht
        // mehr zur Route (divergeS/rest alt). Auch nicht anbieten, solange ein Recalc läuft.
        if (route !== checkRoute || recalcJob?.isActive == true) {
            CrashLogger.log("MainViewModel: Angebot verworfen (Route geändert/Recalc läuft)")
            return
        }
        val now = System.currentTimeMillis()
        val label = RouteAlternatives.viaLabel(cand, listOfNotNull(d.current))
        val offer = RerouteOffer(
            route = cand,
            segments = segments,
            savingS = saving,
            label = label,
            divergeS = s0 + (d.divergeAheadM ?: 0.0),  // gleicher Bezug wie divergeAheadM (Restroute ab s0)
            createdMs = now,
            deadlineMs = now + RouteAlternatives.OFFER_COUNTDOWN_MS,
            restGeometry = rest
        )
        offerCheck = check
        onRerouteCheck(check, label)
        _rerouteOffer.value = offer
        // OSM-Anpassung parallel zum Countdown (sonst nach Ablauf bis ~7 s Verzug vor dem Abzweig)
        offerSnap?.cancel()
        offerSnap = viewModelScope.async(exceptionHandler) { routeRepository.snapToOsm(cand) }
        val minutes = Math.round(saving / 60.0)
        val via = label?.let { " über $it" } ?: ""
        // speak (Queue) statt speakNow: keine laufende Manöveransage abbrechen
        navigationService?.speak("Schnellere Route$via, $minutes Minuten schneller. Wird in 10 Sekunden übernommen.")
        offerJob?.cancel()
        offerJob = viewModelScope.launch(exceptionHandler) {
            while (System.currentTimeMillis() < offer.deadlineMs) {
                delay(1000)
                val p = progress?.takeIf { it.route === route }
                val reason = p?.let { offer.discardReason(it.s, _speed.value.toDouble(), it.estimating, System.currentTimeMillis(), it.wrongWay) }
                if (reason != null) { discardOffer(reason, announce = p?.wrongWay != true); return@launch }
            }
            if (_rerouteOffer.value === offer) acceptOffer(offer)
        }
    }
    private var offerCheck: RerouteCheck? = null

    /** Kein Tipp innerhalb des Countdowns: (parallel) aufs OSM-Netz gelegten Kandidaten übernehmen. */
    private suspend fun acceptOffer(offer: RerouteOffer) {
        val route = _navigationState.value.route
        val osm = try { offerSnap?.await() } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: offer.route
        val p = progress?.takeIf { it.route === route }
        val now = System.currentTimeMillis()
        val reason = when {
            _rerouteOffer.value !== offer -> return  // inzwischen verworfen/abgelehnt
            !_navigationState.value.isNavigating || _navigationState.value.route !== route -> "Route inzwischen geändert"
            recalcJob?.isActive == true -> "Neuberechnung läuft"
            p == null -> "kein Fortschritt"
            else -> offer.discardReason(p.s, _speed.value.toDouble(), p.estimating, now, p.wrongWay)
        }
        if (reason != null) { discardOffer(reason, announce = p?.wrongWay != true); return }
        _rerouteOffer.value = null
        rerouteMemory.switched(offer.restGeometry, offer.savingS, now)
        offerCheck?.let { onRerouteCheck(it.copy(decision = "accepted", reason = "Countdown abgelaufen"), offer.label) }
        CrashLogger.log("MainViewModel: Umleitung übernommen (−${(offer.savingS / 60).toInt()} min)")
        TripRecorder.routeActivated("faster", osm)
        _navigationState.update {
            it.copy(route = osm, currentStepIndex = 0, totalDistanceRemaining = osm.distance, totalTimeRemaining = osm.duration)
        }
    }

    /** Großer Button „Alte Route behalten“. */
    fun keepCurrentRoute() {
        val offer = _rerouteOffer.value ?: return
        offerJob?.cancel()
        offerSnap?.cancel()
        _rerouteOffer.value = null
        rerouteMemory.vetoed(offer.route.geometry, offer.savingS, System.currentTimeMillis())
        offerCheck?.let { onRerouteCheck(it.copy(decision = "vetoed", reason = "Nutzer"), offer.label) }
        navigationService?.speak("Route bleibt")
    }

    /**
     * Angebot ohne Übernahme verwerfen (Off-Route, Neuberechnung, Tunnel, Abzweig zu nah, Ende).
     * Die Ansage hat „wird übernommen“ versprochen → kurz zurücknehmen ([announce]).
     */
    private fun discardOffer(reason: String, announce: Boolean = true) {
        val offer = _rerouteOffer.value ?: return
        offerJob?.cancel()
        offerSnap?.cancel()
        _rerouteOffer.value = null
        CrashLogger.log("MainViewModel: Umleitungs-Angebot verworfen ($reason, −${(offer.savingS / 60).toInt()} min)")
        offerCheck?.let { onRerouteCheck(it.copy(decision = "expired", reason = reason), offer.label) }
        if (announce) navigationService?.speak("Umleitung entfällt")
    }

    private fun speakInstruction(step: RouteStep) {
        try {
            // Nur relevante Manöver ansagen (keine "Geradeaus fahren" etc.)
            if (!step.isRelevantManeuver()) {
                CrashLogger.log("MainViewModel: Skipping non-relevant instruction: ${step.maneuver.type}")
                return
            }
            // gesprochen beginnt die Fahrt mit Ziel, Ankunftszeit und dem Ruf; die Anzeige behält den deutschen Text
            val instruction = if (step.maneuver.type == "depart") {
                val state = _navigationState.value
                val arrival = java.util.Calendar.getInstance().apply { add(java.util.Calendar.SECOND, state.totalTimeRemaining.toInt()) }
                startAnnouncement(state.destinationName, spokenTime(arrival.get(java.util.Calendar.HOUR_OF_DAY), arrival.get(java.util.Calendar.MINUTE)))
            } else step.toGermanInstruction()
            // der Dienst startet mit der Fahrt und ist bei ihrer ersten Ansage oft noch nicht verbunden
            navigationService?.speak(instruction) ?: run { pendingStartSpeech = instruction }
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "speakInstruction failed", e)
        }
    }

    /** Bereits gesprochene Voransagen: (Manöver-Ort, Schwelle). */
    private val announced = mutableSetOf<Pair<LatLng, Int>>()

    private fun updateServiceNotification(step: RouteStep, distance: Double) {
        try {
            navigationService?.updateNotification(
                step.toGermanInstruction(),
                distance.formatDistance()
            )
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "updateServiceNotification failed", e)
        }
    }

    fun setVoiceEnabled(enabled: Boolean) {
        _voiceEnabled.value = enabled
        navigationService?.voiceEnabled = enabled
    }

    // Map-Klick Handling
    fun onMapClicked(location: LatLng) {
        CrashLogger.log("MainViewModel: Map clicked at ${location.lat}, ${location.lng}")
        _clickedLocation.value = location
        _clickedLocationAddress.value = "Lade Adresse..."

        // Reverse Geocoding im Hintergrund
        viewModelScope.launch(exceptionHandler) {
            try {
                val address = searchRepository.reverseGeocode(location.lat, location.lng)
                _clickedLocationAddress.value = address ?: "Unbekannte Adresse"
            } catch (e: Exception) {
                _clickedLocationAddress.value = "Adresse nicht gefunden"
            }
        }
    }

    fun dismissMapClick() {
        _clickedLocation.value = null
        _clickedLocationAddress.value = null
    }

    fun navigateToClickedLocation() {
        val location = _clickedLocation.value ?: return
        CrashLogger.log("MainViewModel: Navigating to clicked location")

        // Ablauf wie Suchtreffer: frischer Start-Fix, sonst "Warte auf GPS" + automatischer Retry.
        // Als routeJob, damit ✕ (clearRoute) auch das Reverse-Geocoding abbricht.
        routeJob?.cancel()
        // Altes Ziel (gescheiterte Berechnung) vergessen: ein Modus-Tipp während der Adresssuche rechnete sonst dafür neu
        routeTarget = null
        pendingRetryJob?.cancel()
        _routeLoading.value = RouteLoading.CALCULATING
        routeJob = viewModelScope.launch(exceptionHandler) {
            _navigationState.update { it.copy(isRecalculating = true) }
            _clickedLocation.value = null
            val name = try {
                searchRepository.reverseGeocode(location.lat, location.lng)?.split(",")?.firstOrNull()?.trim()
            } catch (e: Exception) {
                CrashLogger.logError("MainViewModel", "navigateToClickedLocation reverseGeocode failed", e)
                null
            } ?: "Ziel"
            selectDestination(SearchResult(displayName = name, lat = location.lat, lon = location.lng, type = "map"))
        }
    }

    /** Karte sichtbar (Activity im Vordergrund)? Von MainActivity.onResume/onPause. */
    private var uiVisible = true
    /** Abstand der GPS-Fixes; eine Änderung wirkt auf die laufende Anmeldung ([LocationProvider.locationUpdates]), ohne Lücke. */
    private val locationIntervalMs = MutableStateFlow(1000L)

    fun onUiVisible(visible: Boolean) {
        uiVisible = visible
        if (visible) locationIntervalMs.value = 1000L  // onResume startet danach den Kompass (und, falls nötig, die Standort-Updates)
        else headingJob?.cancel()
    }

    /**
     * ÖPNV-Begleitung im Hintergrund (Bildschirm aus): beim Warten an der Haltestelle und während der Fahrt reicht ein
     * Fix alle [TRANSIT_IDLE_FIX_INTERVAL_MS] — Einstieg, passierte Halte und Ausstieg erkennt TransitProgress damit
     * weiter (Fixes gelten 15 s als frisch). Zu Fuß (Abbiege-Ansagen) und mit sichtbarer Karte bleibt es bei 1 s.
     * Auto/Rad/Fuß: immer 1 s.
     */
    private fun updateLocationRate() {
        val phase = transit.state.value.guidance?.phase
        val want = if (!uiVisible && (phase == TransitPhase.WAIT || phase == TransitPhase.RIDE)) TRANSIT_IDLE_FIX_INTERVAL_MS else 1000L
        if (want == locationIntervalMs.value) return
        CrashLogger.log("MainViewModel: Standort-Takt ${locationIntervalMs.value} -> $want ms ($phase)")
        locationIntervalMs.value = want
    }
    /** Stellschraube (nicht am Gerät vermessen): Abstand der GPS-Fixes in Warte-/Fahrphasen der Begleitung bei Bildschirm aus. */
    private val TRANSIT_IDLE_FIX_INTERVAL_MS = 5_000L

    // --- ÖPNV. Zustand und Ablauf (Suche, Auswahl, Begleitung, Neuplanung) liegen im TransitController; hier nur die
    // Android-Seite: Vordergrund-Dienst mit Sprachausgabe und Benachrichtigung, Fahrtenschreiber, 1-s-Takt. ---
    private var transitTicker: Job? = null
    /** Ansagen/Benachrichtigung, bevor der Dienst gebunden ist (bindService antwortet erst nach dem Start der Begleitung). */
    private val transitSpeech = ArrayDeque<Pair<String, Boolean>>()
    private var transitNote: Pair<String, String>? = null

    private fun flushTransitOutput() {
        val service = navigationService ?: return
        while (transitSpeech.isNotEmpty()) transitSpeech.removeFirst().let { (text, urgent) -> if (urgent) service.speakNow(text) else service.speak(text) }
        // bleibt stehen, bis der Dienst im Vordergrund ist (ACTION_START kommt nach dem ersten Takt an) — der Takt versucht es wieder
        if (transitNote?.let { service.updateNotification(it.first, it.second) } == true) transitNote = null
    }

    /** Eigene Funktion: der Initialisierer von [transit] darf sich nicht selbst nennen. Ein Fehler in einem Takt beendet die Begleitung nicht. */
    private fun transitTick() = try {
        transit.tick()
        updateLocationRate()
    } catch (e: Exception) {
        CrashLogger.logError("MainViewModel", "ÖPNV-Takt fehlgeschlagen", e)
    }

    /** ÖPNV-Modus: [requestRoute] öffnet ihn mit dem Ziel, [clearRoute] und jeder andere Modus schließen ihn; die Oberfläche bedient ihn direkt. */
    val transit: TransitController = TransitController(
        scope = viewModelScope + exceptionHandler,
        repo = TransitRepository(),
        // Rangfolge: für die Eisenbahn zuerst die DB (wenn Zugangsdaten eingetragen sind), sonst der Verbund
        overlay = RealtimeOverlay(listOf(
            DbRealtimeProvider { DbCredentials.of(settingsRepo.dbClientId, settingsRepo.dbApiKey) },
            MvgRealtimeProvider { settingsRepo.transitRealtimeMvg },
            VagRealtimeProvider { settingsRepo.transitRealtimeVag }
        )) { settingsRepo.transitRealtimeEnabled },
        walkRouter = routeRepository::getWalkRoutes,
        origin = ::routingOrigin,
        // ohne frischen Fix (U-Bahn-Station) sucht der ÖPNV nach 10 s ab hier; Auto/Rad/Fuß warten weiter auf GPS
        lastKnown = { lastFix?.let { LatLng(it.latitude, it.longitude) } ?: _currentLocation.value },
        fx = object : TransitEffects {
            override fun speak(text: String, urgent: Boolean) { transitSpeech.addLast(text to urgent); flushTransitOutput() }
            override fun notify(title: String, text: String) { transitNote = title to text; flushTransitOutput() }
            override fun record(type: String, text: String?, data: Map<String, Any?>) = TripRecorder.event(type, text, data)

            override fun companionStarted(destination: LatLng, destinationName: String?) {
                CrashLogger.log("MainViewModel: ÖPNV-Begleitung startet")
                bindNavigationService()
                TripRecorder.start(getApplication(), null, destination, destinationName, TravelMode.TRANSIT.key)
                try {
                    getApplication<Application>().startForegroundService(Intent(getApplication(), NavigationService::class.java).apply {
                        action = NavigationService.ACTION_START
                        putExtra(NavigationService.EXTRA_TITLE, "ÖPNV-Begleitung")
                        putExtra(NavigationService.EXTRA_WAKE_LOCK, true)  // Takt und Auffrischung laufen auch ohne GPS-Fixes weiter
                    })
                } catch (e: Exception) {
                    CrashLogger.logError("MainViewModel", "startForegroundService (ÖPNV) failed", e)
                }
                transitTicker?.cancel()
                transitTicker = viewModelScope.launch(exceptionHandler) {
                    while (isActive) { delay(1000); flushTransitOutput(); transitTick() }
                }
            }

            override fun companionEnded(reason: String) {
                CrashLogger.log("MainViewModel: ÖPNV-Begleitung beendet ($reason)")
                transitTicker?.cancel()
                flushTransitOutput()  // „Ziel erreicht“
                transitSpeech.clear()
                transitNote = null
                TripRecorder.stop(reason = reason)
                locationIntervalMs.value = 1000L
                if (!uiVisible) stopLocationUpdates()  // im Hintergrund zu Ende gegangen: kein GPS mehr, bis die App wieder sichtbar ist (onResume)
                routeTarget = null
                _navigationState.update { NavigationState() }
                try {
                    getApplication<Application>().startService(Intent(getApplication(), NavigationService::class.java).apply { action = NavigationService.ACTION_STOP })
                } catch (e: Exception) {
                    CrashLogger.logError("MainViewModel", "stop service (ÖPNV) failed", e)
                }
            }
        }
    )

    override fun onCleared() {
        CrashLogger.log("MainViewModel: onCleared")
        super.onCleared()
        tunnelNav.stop()  // [Tunnel-Schätzer]
        TripRecorder.stop(incomplete = true, reason = "vmCleared")
        transit.close("vmCleared")
        try {
            stopLocationUpdates()
            if (serviceBound) {
                try {
                    getApplication<Application>().unbindService(serviceConnection)
                    serviceBound = false
                } catch (e: Exception) {
                    CrashLogger.logError("MainViewModel", "unbindService failed", e)
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("MainViewModel", "onCleared failed", e)
        }
    }
}
