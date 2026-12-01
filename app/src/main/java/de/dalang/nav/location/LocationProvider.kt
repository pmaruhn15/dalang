package de.dalang.nav.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import de.dalang.nav.util.CrashLogger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class LocationProvider(private val context: Context) {

    private val locationManager: LocationManager? = try {
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    } catch (e: Exception) {
        CrashLogger.logError("LocationProvider", "Failed to get LocationManager", e)
        null
    }

    init {
        CrashLogger.log("LocationProvider: initialized, manager=${locationManager != null}")
    }

    val isLocationEnabled: Boolean
        get() = try {
            val gpsEnabled = locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
            val networkEnabled = locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
            CrashLogger.log("LocationProvider: GPS=$gpsEnabled, Network=$networkEnabled")
            gpsEnabled || networkEnabled
        } catch (e: Exception) {
            CrashLogger.logError("LocationProvider", "isLocationEnabled check failed", e)
            false
        }

    @SuppressLint("MissingPermission")
    fun getLastKnownLocation(): Location? {
        return try {
            val manager = locationManager
            if (manager == null) {
                CrashLogger.logError("LocationProvider", "LocationManager is null")
                return null
            }

            val gpsLocation = try {
                manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            } catch (e: Exception) {
                CrashLogger.logError("LocationProvider", "GPS location failed", e)
                null
            }

            val networkLocation = try {
                manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            } catch (e: Exception) {
                CrashLogger.logError("LocationProvider", "Network location failed", e)
                null
            }

            val location = gpsLocation ?: networkLocation
            if (location != null) {
                CrashLogger.log("LocationProvider: Got last known location: ${location.latitude}, ${location.longitude}")
            } else {
                CrashLogger.log("LocationProvider: No last known location available")
            }
            location
        } catch (e: Exception) {
            CrashLogger.logError("LocationProvider", "getLastKnownLocation failed", e)
            null
        }
    }

    @SuppressLint("MissingPermission")
    /** @param intervalMs Abstand der Fixes; eine Änderung wirkt auf die laufende Anmeldung, ohne Lücke */
    fun locationUpdates(intervalMs: StateFlow<Long>, useNetworkProvider: Boolean = true): Flow<Location> = callbackFlow {
        CrashLogger.log("LocationProvider: Starting location updates (network=$useNetworkProvider)")

        val manager = locationManager
        if (manager == null) {
            CrashLogger.logError("LocationProvider", "LocationManager is null, closing flow")
            close()
            return@callbackFlow
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                try {
                    trySend(location)
                } catch (e: Exception) {
                    CrashLogger.logError("LocationProvider", "trySend failed", e)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
                CrashLogger.log("LocationProvider: Status changed: $provider -> $status")
            }

            override fun onProviderEnabled(provider: String) {
                CrashLogger.log("LocationProvider: Provider enabled: $provider")
            }

            override fun onProviderDisabled(provider: String) {
                CrashLogger.log("LocationProvider: Provider disabled: $provider")
            }
        }

        fun request(ms: Long) {
          try {
            // GPS Provider für höchste Genauigkeit
            val gpsEnabled = try {
                manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            } catch (e: Exception) {
                CrashLogger.logError("LocationProvider", "GPS check failed", e)
                false
            }

            // Auch bei abgeschaltetem GPS anmelden: die Anmeldung bleibt bestehen und liefert, sobald es eingeschaltet
            // wird — mit dem dann gültigen Intervall, auch wenn es sich in der Zwischenzeit geändert hat.
            run {
                try {
                    CrashLogger.log("LocationProvider: Requesting GPS updates ($ms ms, GPS ${if (gpsEnabled) "an" else "aus"})")
                    // minDistance 0: auch im Stand jede Sekunde ein Fix. Sonst sieht eine rote Ampel
                    // für die Tunnel-Erkennung (RouteProgress.deadReckon) wie GPS-Ausfall aus.
                    manager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        ms,
                        0f,
                        listener,
                        Looper.getMainLooper()
                    )
                } catch (e: Exception) {
                    CrashLogger.logError("LocationProvider", "GPS requestLocationUpdates failed", e)
                }
            }

            // Network Provider als Fallback
            val networkEnabled = try {
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            } catch (e: Exception) {
                CrashLogger.logError("LocationProvider", "Network check failed", e)
                false
            }

            if (networkEnabled && useNetworkProvider) {
                try {
                    CrashLogger.log("LocationProvider: Requesting Network updates")
                    manager.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER,
                        ms,
                        5f,
                        listener,
                        Looper.getMainLooper()
                    )
                } catch (e: Exception) {
                    CrashLogger.logError("LocationProvider", "Network requestLocationUpdates failed", e)
                }
            } else if (!useNetworkProvider) {
                CrashLogger.log("LocationProvider: Network provider disabled (GPS-only mode)")
            }

            if (!gpsEnabled && !networkEnabled) {
                CrashLogger.logError("LocationProvider", "No location providers available")
            }
        } catch (e: Exception) {
            CrashLogger.logError("LocationProvider", "Location updates setup failed", e)
            close(e)
          }
        }

        // Erste Anmeldung und jeder Takt-Wechsel: dieselbe Anforderung mit neuem Intervall. Eine zweite Anforderung auf
        // denselben Listener ersetzt die erste, der Empfänger läuft dabei durch — ab- und wieder anmelden hielte ihn an,
        // und bis zum ersten Fix danach vergingen Sekunden.
        launch { intervalMs.collect { request(it) } }

        awaitClose {
            CrashLogger.log("LocationProvider: Stopping location updates")
            try {
                manager.removeUpdates(listener)
            } catch (e: Exception) {
                CrashLogger.logError("LocationProvider", "removeUpdates failed", e)
            }
        }
    }

    companion object {
        const val MAX_FIX_AGE_MS = 30_000L
        const val MAX_FIX_ACCURACY_M = 100f

        /**
         * Taugt der Fix als Routen-Start? getLastKnownLocation kann im GPS-only-Betrieb (Geräte ohne
         * Play Services) eine veraltete Position liefern.
         */
        fun isFreshFix(ageMs: Long, accuracyM: Float?): Boolean =
            ageMs in 0..MAX_FIX_AGE_MS && (accuracyM == null || accuracyM <= MAX_FIX_ACCURACY_M)

        /** Alter eines Fixes in ms (Monotonuhr, unabhängig von Uhrzeit-Korrekturen). */
        fun ageMs(location: Location): Long =
            (android.os.SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000

        fun hasLocationPermission(context: Context): Boolean {
            return try {
                val result = context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                CrashLogger.log("LocationProvider: hasLocationPermission=$result")
                result
            } catch (e: Exception) {
                CrashLogger.logError("LocationProvider", "hasLocationPermission check failed", e)
                false
            }
        }
    }
}
