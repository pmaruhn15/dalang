package de.dalang.nav.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import de.dalang.nav.navigation.BikeProfile
import de.dalang.nav.navigation.VALHALLA_BASE_URL
import de.dalang.nav.navigation.normalizeValhallaBaseUrl
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Kraftstofftyp für die Preisanzeige
 */
enum class FuelType(val displayName: String) {
    DIESEL("Diesel"),
    SUPER("Super")
}

/**
 * Theme-Modus: Auto (Helligkeitssensor), Hell, Dunkel, System
 */
enum class ThemeMode(val displayName: String) {
    AUTO("Auto (Sensor)"),
    LIGHT("Hell"),
    DARK("Dunkel"),
    SYSTEM("System")
}

/**
 * API Usage Info für Fortschrittsanzeige
 */
data class ApiUsageInfo(
    val apiName: String,
    val used: Int,
    val limit: Int,
    val periodType: PeriodType,
    val periodStart: String,  // z.B. "Dezember 2025"
    val status: UsageStatus
) {
    val remaining: Int get() = (limit - used).coerceAtLeast(0)
    val percentage: Float get() = if (limit > 0) (used.toFloat() / limit * 100) else 0f
}

enum class PeriodType {
    MONTHLY,
    DAILY
}

enum class UsageStatus {
    OK,         // < 80%
    WARNING,    // 80-99%
    BLOCKED     // >= 100%
}

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    /**
     * Geheimnisse (API-Keys, Zugangsdaten, Adressen mit Token: [SECRET_KEYS]) in einer eigenen Datei, die vom
     * Cloud-Backup und von der Geräte-Übertragung ausgenommen ist (res/xml/data_extraction_rules.xml,
     * full_backup_content.xml). Alles andere bleibt in [prefs] und wird gesichert.
     */
    private val secrets: SharedPreferences = context.getSharedPreferences(SECRETS_NAME, Context.MODE_PRIVATE)

    /**
     * Die Benachrichtigungs-Berechtigung (Android 13+) wurde auf diesem Gerät schon angefragt: kein zweites Mal von selbst
     * (MainActivity, [de.dalang.nav.navigation.askNotificationPermission]). Liegt bei den Geheimnissen, weil die Datei
     * gerätelokal ist: die Berechtigung wandert nicht mit dem Backup aufs neue Gerät, also darf es die Merkhilfe auch nicht.
     */
    var notificationPermissionAsked: Boolean
        get() = secrets.getBoolean("notification_permission_asked", false)
        set(value) = secrets.edit { putBoolean("notification_permission_asked", value) }

    init {
        // Update von einer Version, die alles in einer Datei hatte: vorhandene Werte (HERE-Key!) umziehen
        migrateSecrets(prefs, secrets)
    }

    var hereApiKey: String
        get() = secrets.getString(KEY_HERE_API_KEY, "") ?: ""
        set(value) = secrets.edit { putString(KEY_HERE_API_KEY, value) }

    // Toggle ob HERE API genutzt werden soll (unabhängig vom Key)
    var hereApiEnabled: Boolean
        get() = prefs.getBoolean(KEY_HERE_API_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_HERE_API_ENABLED, value) }

    var voiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_VOICE_ENABLED, value) }

    /** Zuletzt gewähltes Verkehrsmittel (Name von TravelMode), null = noch keins gewählt. */
    var lastTravelMode: String?
        get() = prefs.getString(KEY_LAST_TRAVEL_MODE, null)
        set(value) = prefs.edit { putString(KEY_LAST_TRAVEL_MODE, value) }

    // Piper TTS (hochwertige Offline-Stimme) aktivieren/deaktivieren
    /** Override fuer den Debug-Upload-Link (leer = BuildConfig-Default). */
    var debugUploadUrl: String
        get() = secrets.getString("debug_upload_url", "") ?: ""
        set(value) = secrets.edit { putString("debug_upload_url", value.trim()) }

    var testerName: String
        get() = prefs.getString("tester_name", null)?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
        set(value) = prefs.edit { putString("tester_name", value.trim()) }

    var bikeProfile: BikeProfile
        get() = BikeProfile.restore(prefs.getString("bike_profile", null))
        set(value) = prefs.edit { putString("bike_profile", value.name) }

    /**
     * Routing-Server (Valhalla) für Rad und Fuß, geprüft und ohne Pfad ([normalizeValhallaBaseUrl]); Standard FOSSGIS.
     * Ungültiges oder null setzt auf den Standard zurück. Kann Zugangsdaten enthalten: nie loggen (nur urlHost).
     */
    var valhallaBaseUrl: String
        get() = normalizeValhallaBaseUrl(secrets.getString("valhalla_base_url", null)) ?: VALHALLA_BASE_URL
        set(value) = secrets.edit {
            val url = normalizeValhallaBaseUrl(value)?.takeIf { it != VALHALLA_BASE_URL }
            if (url == null) remove("valhalla_base_url") else putString("valhalla_base_url", url)
        }

    /** Fortschrittsband der Fahrt nach Fahrzeit statt nach Strecke: ein Stau ist dann so breit, wie er dauert. */
    var progressByTime: Boolean
        get() = prefs.getBoolean("progress_by_time", true)
        set(value) = prefs.edit { putBoolean("progress_by_time", value) }

    /**
     * ÖPNV: Echtzeit-Overlay (Ausfälle, Verspätungen, Gleise) aus zusätzlichen Quellen (transit/RealtimeOverlay).
     * Hauptschalter; aus = nur Transitous. Darunter je Anbieter ein Schalter bzw. bei der DB die Zugangsdaten.
     */
    var transitRealtimeEnabled: Boolean
        get() = prefs.getBoolean("transit_realtime_enabled", true)
        set(value) = prefs.edit { putBoolean("transit_realtime_enabled", value) }

    /** MVG (München), inoffizielle Schnittstelle der Web-Auskunft. */
    var transitRealtimeMvg: Boolean
        get() = prefs.getBoolean("transit_realtime_mvg", true)
        set(value) = prefs.edit { putBoolean("transit_realtime_mvg", value) }

    /** VAG (Nürnberg/Fürth), offene PULS-API. */
    var transitRealtimeVag: Boolean
        get() = prefs.getBoolean("transit_realtime_vag", true)
        set(value) = prefs.edit { putBoolean("transit_realtime_vag", value) }

    /**
     * Zugangsdaten des Nutzers für den DB API Marketplace (Baustein OpenBoards); leer = Anbieter DB inaktiv, keine
     * Anfrage an die DB. Nur hier gespeichert ([secrets], nicht im Backup) — nie loggen, nie in Debug-Report oder
     * Fahrtenschreiber schreiben.
     */
    var dbClientId: String
        get() = secrets.getString("db_client_id", "") ?: ""
        set(value) = secrets.edit { putString("db_client_id", value.trim()) }

    var dbApiKey: String
        get() = secrets.getString("db_api_key", "") ?: ""
        set(value) = secrets.edit { putString("db_api_key", value.trim()) }

    /** Fahrtenschreiber: Fahrten aufzeichnen und (im WLAN) hochladen. Aus = keine Aufzeichnung. */
    var tripUploadEnabled: Boolean
        get() = prefs.getBoolean("trip_upload_enabled", true)
        set(value) = prefs.edit { putBoolean("trip_upload_enabled", value) }

    // Auto-Update-Check: letzter erfolgreicher Check, "Später"-Zeitpunkt + Version
    var lastUpdateCheckMs: Long
        get() = prefs.getLong("update_last_check_ms", 0L)
        set(value) = prefs.edit { putLong("update_last_check_ms", value) }

    var updateLaterVersionCode: Int
        get() = prefs.getInt("update_later_version_code", 0)
        set(value) = prefs.edit { putInt("update_later_version_code", value) }

    var updateLaterAtMs: Long
        get() = prefs.getLong("update_later_at_ms", 0L)
        set(value) = prefs.edit { putLong("update_later_at_ms", value) }

    var piperTtsEnabled: Boolean
        get() = prefs.getBoolean(KEY_PIPER_TTS_ENABLED, true)
        // Nutzerwahl im Drawer hebt eine Auto-Deaktivierung (PiperCrashGuard) auf
        set(value) = prefs.edit { putBoolean(KEY_PIPER_TTS_ENABLED, value); remove(KEY_PIPER_AUTO_DISABLED_VERSION) }

    /** versionCode, deren native Piper-Init gerade läuft (-1 = keine). commit = synchron, überlebt nativen Absturz. */
    var piperInitInProgressVersion: Int
        get() = prefs.getInt(KEY_PIPER_INIT_IN_PROGRESS, -1)
        set(value) = prefs.edit(commit = true) { putInt(KEY_PIPER_INIT_IN_PROGRESS, value) }

    /** versionCode, in der Piper nach Absturz automatisch deaktiviert wurde (-1 = nie). */
    var piperAutoDisabledVersion: Int
        get() = prefs.getInt(KEY_PIPER_AUTO_DISABLED_VERSION, -1)
        set(value) = prefs.edit(commit = true) { putInt(KEY_PIPER_AUTO_DISABLED_VERSION, value) }

    // Kraftstofftyp für Preisanzeige (Diesel oder Super)
    var preferredFuelType: FuelType
        get() {
            val stored = prefs.getString(KEY_FUEL_TYPE, FuelType.DIESEL.name) ?: FuelType.DIESEL.name
            return try {
                FuelType.valueOf(stored)
            } catch (e: Exception) {
                FuelType.DIESEL
            }
        }
        set(value) = prefs.edit { putString(KEY_FUEL_TYPE, value.name) }

    // Fahrzeug-Reichweite in km (für Tankstellen-Filterung)
    var vehicleRangeKm: Int
        get() = prefs.getInt(KEY_VEHICLE_RANGE_KM, 0) // 0 = nicht gesetzt/unbegrenzt
        set(value) = prefs.edit { putInt(KEY_VEHICLE_RANGE_KM, value) }

    // Theme-Modus (Auto/Hell/Dunkel/System)
    var themeMode: ThemeMode
        get() {
            val stored = prefs.getString(KEY_THEME_MODE, ThemeMode.AUTO.name) ?: ThemeMode.AUTO.name
            return try {
                ThemeMode.valueOf(stored)
            } catch (e: Exception) {
                ThemeMode.AUTO
            }
        }
        set(value) = prefs.edit { putString(KEY_THEME_MODE, value.name) }

    // Helligkeits-Schwellwert für Auto-Modus (Lux). Unter diesem Wert = Dark Mode
    var darkThresholdLux: Float
        get() = prefs.getFloat(KEY_DARK_THRESHOLD_LUX, 10f)  // 10 Lux = sehr dunkel
        set(value) = prefs.edit { putFloat(KEY_DARK_THRESHOLD_LUX, value) }

    // MapTiler API Key für Karten-Tiles
    var mapTilerApiKey: String
        get() = secrets.getString(KEY_MAPTILER_API_KEY, "") ?: ""
        set(value) = secrets.edit { putString(KEY_MAPTILER_API_KEY, value) }

    fun hasMapTilerApiKey(): Boolean = mapTilerApiKey.isNotBlank()

    // HERE API - Monatliches Limit (Free Tier: 250.000/Monat)
    var hereMonthlyLimit: Int
        get() = prefs.getInt(KEY_HERE_MONTHLY_LIMIT, DEFAULT_HERE_MONTHLY_LIMIT)
        set(value) = prefs.edit { putInt(KEY_HERE_MONTHLY_LIMIT, value) }

    // HERE ist "konfiguriert" wenn Key vorhanden UND aktiviert
    fun isHereConfigured(): Boolean = hereApiKey.isNotBlank() && hereApiEnabled

    // Nur prüfen ob Key vorhanden ist (für UI Anzeige)
    fun hasHereApiKey(): Boolean = hereApiKey.isNotBlank()

    // ========== HERE API Usage Tracking (Monatlich) ==========

    private fun getCurrentMonthKey(): String {
        val dateFormat = SimpleDateFormat("yyyy-MM", Locale.US)
        return dateFormat.format(Date())
    }

    private fun getCurrentMonthName(): String {
        val dateFormat = SimpleDateFormat("MMMM yyyy", Locale.GERMANY)
        return dateFormat.format(Date())
    }

    fun getHereMonthlyUsage(): Int {
        val monthKey = getCurrentMonthKey()
        val storedMonth = prefs.getString(KEY_HERE_USAGE_MONTH, "") ?: ""

        // Reset counter if it's a new month
        if (storedMonth != monthKey) {
            prefs.edit {
                putString(KEY_HERE_USAGE_MONTH, monthKey)
                putInt(KEY_HERE_USAGE_COUNT, 0)
            }
            return 0
        }

        return prefs.getInt(KEY_HERE_USAGE_COUNT, 0)
    }

    fun incrementHereUsage(): Int {
        val monthKey = getCurrentMonthKey()
        val storedMonth = prefs.getString(KEY_HERE_USAGE_MONTH, "") ?: ""

        val currentCount = if (storedMonth != monthKey) {
            // New month, reset counter
            0
        } else {
            prefs.getInt(KEY_HERE_USAGE_COUNT, 0)
        }

        val newCount = currentCount + 1
        prefs.edit {
            putString(KEY_HERE_USAGE_MONTH, monthKey)
            putInt(KEY_HERE_USAGE_COUNT, newCount)
        }

        return newCount
    }

    fun canMakeHereRequest(): Boolean {
        return getHereMonthlyUsage() < hereMonthlyLimit
    }

    fun getHereUsageInfo(): ApiUsageInfo {
        val used = getHereMonthlyUsage()
        val limit = hereMonthlyLimit
        val status = when {
            used >= limit -> UsageStatus.BLOCKED
            used >= (limit * 0.8).toInt() -> UsageStatus.WARNING
            else -> UsageStatus.OK
        }

        return ApiUsageInfo(
            apiName = "HERE Routing",
            used = used,
            limit = limit,
            periodType = PeriodType.MONTHLY,
            periodStart = getCurrentMonthName(),
            status = status
        )
    }

    // ========== HERE Fuel Prices API Usage Tracking (Monatlich, separates Limit) ==========

    // Fuel Prices API - Monatliches Limit (Free Tier: 100/Monat)
    var fuelPricesMonthlyLimit: Int
        get() = prefs.getInt(KEY_FUEL_PRICES_MONTHLY_LIMIT, DEFAULT_FUEL_PRICES_MONTHLY_LIMIT)
        set(value) = prefs.edit { putInt(KEY_FUEL_PRICES_MONTHLY_LIMIT, value) }

    fun getFuelPricesMonthlyUsage(): Int {
        val monthKey = getCurrentMonthKey()
        val storedMonth = prefs.getString(KEY_FUEL_PRICES_USAGE_MONTH, "") ?: ""

        // Reset counter if it's a new month
        if (storedMonth != monthKey) {
            prefs.edit {
                putString(KEY_FUEL_PRICES_USAGE_MONTH, monthKey)
                putInt(KEY_FUEL_PRICES_USAGE_COUNT, 0)
            }
            return 0
        }

        return prefs.getInt(KEY_FUEL_PRICES_USAGE_COUNT, 0)
    }

    fun incrementFuelPricesUsage(): Int {
        val monthKey = getCurrentMonthKey()
        val storedMonth = prefs.getString(KEY_FUEL_PRICES_USAGE_MONTH, "") ?: ""

        val currentCount = if (storedMonth != monthKey) {
            // New month, reset counter
            0
        } else {
            prefs.getInt(KEY_FUEL_PRICES_USAGE_COUNT, 0)
        }

        val newCount = currentCount + 1
        prefs.edit {
            putString(KEY_FUEL_PRICES_USAGE_MONTH, monthKey)
            putInt(KEY_FUEL_PRICES_USAGE_COUNT, newCount)
        }

        return newCount
    }

    fun canMakeFuelPricesRequest(): Boolean {
        return getFuelPricesMonthlyUsage() < fuelPricesMonthlyLimit
    }

    fun getFuelPricesUsageInfo(): ApiUsageInfo {
        val used = getFuelPricesMonthlyUsage()
        val limit = fuelPricesMonthlyLimit
        val status = when {
            used >= limit -> UsageStatus.BLOCKED
            used >= (limit * 0.8).toInt() -> UsageStatus.WARNING
            else -> UsageStatus.OK
        }

        return ApiUsageInfo(
            apiName = "HERE Fuel Prices",
            used = used,
            limit = limit,
            periodType = PeriodType.MONTHLY,
            periodStart = getCurrentMonthName(),
            status = status
        )
    }

    // ========== Legacy methods for backward compatibility ==========

    @Deprecated("Use getHereMonthlyUsage() instead")
    fun getTodayUsage(): Int = getHereMonthlyUsage()

    @Deprecated("Use incrementHereUsage() instead")
    fun incrementUsage(): Int = incrementHereUsage()

    @Deprecated("Use canMakeHereRequest() instead")
    fun canMakeRequest(): Boolean = canMakeHereRequest()

    @Deprecated("Use hereMonthlyLimit instead")
    var dailyLimit: Int
        get() = hereMonthlyLimit
        set(value) { hereMonthlyLimit = value }

    @Deprecated("Not used anymore")
    var warningThreshold: Int
        get() = (hereMonthlyLimit * 0.8).toInt()
        set(_) { /* ignored */ }

    fun getRemainingRequests(): Int {
        return (hereMonthlyLimit - getHereMonthlyUsage()).coerceAtLeast(0)
    }

    fun getUsageStatus(): UsageStatus {
        return getHereUsageInfo().status
    }

    // ========== Alle API Usage Infos ==========

    fun getAllApiUsageInfos(): List<ApiUsageInfo> {
        val list = mutableListOf<ApiUsageInfo>()

        // HERE nur anzeigen wenn konfiguriert
        if (isHereConfigured()) {
            list.add(getHereUsageInfo())
            list.add(getFuelPricesUsageInfo())
        }

        return list
    }

    // ========== POI Layer Visibility ==========

    var showPoiRestaurants: Boolean
        get() = prefs.getBoolean(KEY_POI_RESTAURANTS, false)
        set(value) = prefs.edit { putBoolean(KEY_POI_RESTAURANTS, value) }

    var showPoiCafes: Boolean
        get() = prefs.getBoolean(KEY_POI_CAFES, false)
        set(value) = prefs.edit { putBoolean(KEY_POI_CAFES, value) }

    var showPoiSupermarkets: Boolean
        get() = prefs.getBoolean(KEY_POI_SUPERMARKETS, false)
        set(value) = prefs.edit { putBoolean(KEY_POI_SUPERMARKETS, value) }

    var showPoiSwimming: Boolean
        get() = prefs.getBoolean(KEY_POI_SWIMMING, false)
        set(value) = prefs.edit { putBoolean(KEY_POI_SWIMMING, value) }

    var showPoiParking: Boolean
        get() = prefs.getBoolean(KEY_POI_PARKING, false)
        set(value) = prefs.edit { putBoolean(KEY_POI_PARKING, value) }

    var showPoiHotels: Boolean
        get() = prefs.getBoolean(KEY_POI_HOTELS, false)
        set(value) = prefs.edit { putBoolean(KEY_POI_HOTELS, value) }

    /**
     * POI-Einstellungen als Map für MapView
     */
    fun getPoiVisibility(): Map<String, Boolean> = mapOf(
        "restaurant" to showPoiRestaurants,
        "cafe" to showPoiCafes,
        "supermarket" to showPoiSupermarkets,
        "swimming_pool" to showPoiSwimming,
        "parking" to showPoiParking,
        "hotel" to showPoiHotels
    )

    companion object {
        private const val PREFS_NAME = "dalang_settings"
        /** Dateiname ohne „.xml“; derselbe Name steht in res/xml/data_extraction_rules.xml und full_backup_content.xml. */
        const val SECRETS_NAME = "dalang_secrets"
        /** Alles, was nicht ins Backup darf: HERE- und MapTiler-Key, DB-Zugangsdaten, Server-/Upload-Adressen (können Token tragen). */
        internal val SECRET_KEYS get() = listOf(KEY_HERE_API_KEY, KEY_MAPTILER_API_KEY, "db_client_id", "db_api_key", "valhalla_base_url", "debug_upload_url")

        /**
         * Zieht die Geheimnisse aus der allgemeinen Datei [from] in [to] um: erst dort festschreiben (commit), dann in
         * [from] löschen — bricht die App dazwischen ab, wiederholt der nächste Start den Umzug. Ein Wert, der in [to]
         * schon steht, gewinnt (er ist neuer).
         */
        internal fun migrateSecrets(from: SharedPreferences, to: SharedPreferences) {
            val found = SECRET_KEYS.filter { from.contains(it) }
            if (found.isEmpty()) return
            val copy = to.edit()
            for (k in found) if (!to.contains(k)) from.getString(k, null)?.let { copy.putString(k, it) }
            if (!copy.commit()) return
            from.edit().also { e -> found.forEach { e.remove(it) } }.apply()
        }
        private const val KEY_HERE_API_KEY = "here_api_key"
        private const val KEY_HERE_API_ENABLED = "here_api_enabled"
        private const val KEY_VOICE_ENABLED = "voice_enabled"
        private const val KEY_LAST_TRAVEL_MODE = "last_travel_mode"
        private const val KEY_PIPER_TTS_ENABLED = "piper_tts_enabled"
        private const val KEY_PIPER_INIT_IN_PROGRESS = "piper_init_in_progress"
        private const val KEY_PIPER_AUTO_DISABLED_VERSION = "piper_auto_disabled_version"
        private const val KEY_FUEL_TYPE = "preferred_fuel_type"
        private const val KEY_VEHICLE_RANGE_KM = "vehicle_range_km"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_DARK_THRESHOLD_LUX = "dark_threshold_lux"
        private const val KEY_MAPTILER_API_KEY = "maptiler_api_key"

        // HERE Usage Tracking (monatlich)
        private const val KEY_HERE_MONTHLY_LIMIT = "here_monthly_limit"
        private const val KEY_HERE_USAGE_MONTH = "here_usage_month"
        private const val KEY_HERE_USAGE_COUNT = "here_usage_count"

        // HERE Fuel Prices Usage Tracking (monatlich, separates Limit)
        private const val KEY_FUEL_PRICES_MONTHLY_LIMIT = "fuel_prices_monthly_limit"
        private const val KEY_FUEL_PRICES_USAGE_MONTH = "fuel_prices_usage_month"
        private const val KEY_FUEL_PRICES_USAGE_COUNT = "fuel_prices_usage_count"

        // POI Layer Visibility
        private const val KEY_POI_RESTAURANTS = "poi_restaurants"
        private const val KEY_POI_CAFES = "poi_cafes"
        private const val KEY_POI_SUPERMARKETS = "poi_supermarkets"
        private const val KEY_POI_SWIMMING = "poi_swimming"
        private const val KEY_POI_PARKING = "poi_parking"
        private const val KEY_POI_HOTELS = "poi_hotels"

        // HERE Free Tier: 250.000 Transaktionen/Monat
        const val DEFAULT_HERE_MONTHLY_LIMIT = 250_000

        // HERE Fuel Prices Free Tier: 100 Transaktionen/Monat
        const val DEFAULT_FUEL_PRICES_MONTHLY_LIMIT = 100
    }
}
