package de.dalang.nav.navigation.tunnel

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import de.dalang.nav.navigation.RouteProgress
import de.dalang.nav.util.CrashLogger
import de.dalang.nav.util.TripRecorder

/**
 * Android-Seite des Tunnel-Schätzers: Sensor-Einspeisung, GPS-Einspeisung und Fahrtenschreiber-Events.
 * Läuft nur zwischen [start] und [stop] (Navigation im Auto-Modus) — außerhalb sind keine Sensoren registriert.
 *
 * Sensoren: Zeichnet der Fahrtenschreiber auf, liest der Schätzer dessen Listener mit ([TripRecorder.imuTap], gleiche
 * 50 Hz / 5 Hz). Sonst ein eigener Listener mit denselben Raten auf eigenem Thread.
 *
 * Events (events.ndjson): `tunnelCal` bei jedem Wechsel des Kalibrierzustands und je GPS-Ausfall `tunnelStart`,
 * `tunnelFrozen`, `tunnelGiveUp`, `tunnelResult` bzw. `tunnelMissed` aus [TunnelShadow] — beide Schätzungen (bisheriges Verfahren und
 * Schätzer) gegen die Wahrheit, auch im Schatten-Modus ([TUNNEL_ESTIMATOR_ACTIVE] = false).
 * Nichts hier darf die Navigation stören: alle Aufrufe fangen Exceptions.
 */
class TunnelNav(private val app: Context) {

    private companion object {
        const val IMU_PERIOD_US = 20_000   // 50 Hz, wie der Fahrtenschreiber
        const val PRE_PERIOD_US = 200_000  // 5 Hz
    }

    @Volatile private var est: TunnelEstimator? = null
    private var thread: HandlerThread? = null
    private var sm: SensorManager? = null
    private var tapped = false
    private var lastProgress: RouteProgress? = null
    private var lastCalibrated: Boolean? = null
    private var lastCalEventNs = 0L

    /** Laufender GPS-Ausfall (Main-Thread). */
    private val shadow = TunnelShadow()

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val v = e.values
            feed(e.sensor.type, e.timestamp, v[0], if (v.size > 1) v[1] else 0f, if (v.size > 2) v[2] else 0f)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun feed(type: Int, tNs: Long, x: Float, y: Float, z: Float) {
        val e = est ?: return
        try {
            when (type) {
                Sensor.TYPE_ACCELEROMETER -> e.onAccel(tNs, x, y, z)
                Sensor.TYPE_GYROSCOPE -> e.onGyro(tNs, x, y, z)
                Sensor.TYPE_PRESSURE -> e.onPressure(tNs, x)
            }
        } catch (ex: Exception) {
            CrashLogger.logError("TunnelNav", "feed", ex)
            est = null
        }
    }

    /** Beim Navigationsstart, NACH [TripRecorder.start]. */
    fun start() {
        stop()
        try {
            val m = app.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            // Ohne Barometer und Beschleunigungsmesser gibt es nie eine Schätzung: gar nicht erst Sensoren belegen
            if (m.getDefaultSensor(Sensor.TYPE_PRESSURE) == null || m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) == null) {
                CrashLogger.log("TunnelNav: kein Barometer/Beschleunigungsmesser — Schätzer bleibt aus")
                TripRecorder.event("tunnelCal", "keine Sensoren", mapOf("calibrated" to false, "sensors" to false))
                return
            }
            // Im Schatten-Modus nützt der Schätzer nur dem Fahrtenschreiber: ohne Aufzeichnung keine 50-Hz-Sensorlast
            if (!TUNNEL_ESTIMATOR_ACTIVE && !TripRecorder.recording) {
                CrashLogger.log("TunnelNav: Schatten-Modus ohne Fahrtenschreiber — Schätzer bleibt aus")
                return
            }
            est = TunnelEstimator()
            if (TripRecorder.recording) {
                TripRecorder.imuTap = ::feed
                tapped = true
            } else {
                val t = HandlerThread("TunnelImu").apply { start() }
                val h = Handler(t.looper)
                m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { m.registerListener(listener, it, IMU_PERIOD_US, h) }
                m.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { m.registerListener(listener, it, IMU_PERIOD_US, h) }
                m.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { m.registerListener(listener, it, PRE_PERIOD_US, h) }
                sm = m
                thread = t
            }
            CrashLogger.log("TunnelNav: gestartet (${if (tapped) "Sensoren vom Fahrtenschreiber" else "eigener Sensor-Listener"})")
        } catch (e: Exception) {
            CrashLogger.logError("TunnelNav", "start", e)
            stop()
        }
    }

    fun stop() {
        try {
            // offenes Ergebnis eines laufenden Ausfalls noch schreiben (der Fahrtenschreiber stoppt erst danach)
            shadow.abort(System.currentTimeMillis(), "Navigation beendet")?.let { record(it, est) }
            if (tapped) TripRecorder.imuTap = null
            tapped = false
            sm?.unregisterListener(listener)
            sm = null
            thread?.quitSafely()
            thread = null
        } catch (e: Exception) {
            CrashLogger.logError("TunnelNav", "stop", e)
        }
        est = null
        lastProgress = null
        lastCalibrated = null
    }

    /** Gesunde Schätzung für jetzt oder null. Ob RouteProgress sie bekommt, entscheidet [TUNNEL_ESTIMATOR_ACTIVE]. */
    fun estimate(): TunnelEstimate? = try {
        est?.estimate(SystemClock.elapsedRealtimeNanos())
    } catch (e: Exception) {
        CrashLogger.logError("TunnelNav", "estimate", e)
        null
    }

    /** Nach jedem [RouteProgress.update] mit einem Fix. Nur gute Fixes stützen den Schätzer. */
    fun onFix(location: Location, good: Boolean, p: RouteProgress) {
        val e = est ?: return
        try {
            if (p !== lastProgress) {
                // Neuberechnung mitten im Ausfall: dessen Ergebnis jetzt schreiben, bevor die Lage neu beginnt
                shadow.abort(System.currentTimeMillis(), "Route gewechselt")?.let { record(it, e) }
                e.resetPosition()
                lastProgress = p
            }
            // Schätzung zur Fixzeit, bevor dieser Fix sie stützt: der Vergleichswert für tunnelResult
            val atFix = e.estimate(location.elapsedRealtimeNanos)
            val speed = if (location.hasSpeed()) location.speed.toDouble() else Double.NaN
            if (good) {
                e.onFix(
                    location.elapsedRealtimeNanos, speed,
                    if (p.matched && !p.estimating) p.s else Double.NaN,
                    if (location.hasBearing()) location.bearing.toDouble() else Double.NaN
                )
            }
            val cal = e.calibrated
            // höchstens alle 10 s (der Selbsttest kann an der Schwelle pendeln)
            if (cal != lastCalibrated && location.elapsedRealtimeNanos - lastCalEventNs > 10_000_000_000L) {
                lastCalibrated = cal
                lastCalEventNs = location.elapsedRealtimeNanos
                TripRecorder.event("tunnelCal", if (cal) "kalibriert" else "nicht kalibriert", calData(e))
            }
            shadow.onFix(System.currentTimeMillis(), good, p, atFix, speed, if (location.hasAccuracy()) location.accuracy else null,
                location.hasBearing() && speed >= RouteProgress.MIN_HEADING_SPEED_MS)?.let { record(it, e) }
        } catch (ex: Exception) {
            CrashLogger.logError("TunnelNav", "onFix", ex)
        }
    }

    /**
     * Nach JEDEM 1-Hz-Takt von [RouteProgress.deadReckon]; [moved] = dessen Rückgabe. [tunnel] = Schätzung des Schätzers
     * zu diesem Takt — auch im Schatten-Modus, in dem RouteProgress sie nicht bekommen hat.
     */
    fun onDeadReckon(p: RouteProgress, tunnel: TunnelEstimate?, moved: Boolean) {
        val e = est ?: return
        try {
            val reason = if (tunnel == null) e.healthReason(SystemClock.elapsedRealtimeNanos()) else null
            for (ev in shadow.onTick(System.currentTimeMillis(), p, moved, tunnel, reason, e.frozenReason)) record(ev, e)
        } catch (ex: Exception) {
            CrashLogger.logError("TunnelNav", "onDeadReckon", ex)
        }
    }

    private fun record(ev: TunnelShadow.Event, e: TunnelEstimator?) {
        TripRecorder.event(ev.type, ev.text, ev.data + (e?.let { mapOf("stillS" to it.coastStillS, "activeS" to it.coastActiveS) + calData(it) } ?: emptyMap()))
        CrashLogger.log("TunnelNav: ${ev.type} ${ev.text ?: ""} ${ev.data}")
    }

    private fun calData(e: TunnelEstimator): Map<String, Any?> = mapOf(
        "calibrated" to e.calibrated, "scale" to e.calScale, "excitation" to e.calExcitation,
        "resRms" to e.residualRms, "calFixes" to e.calFixes, "bias" to e.bias, "gain" to e.gain, "remounts" to e.remounts, "falseStill" to e.falseStillCount,
        "stillThr" to e.stillThreshold, "sigmaV" to e.sigmaV,
        "tilts" to e.tiltEvents, "longEvents" to e.longEvents, "baroSteps" to e.baroSteps, "remountReason" to e.remountReason,
        "axis" to e.forwardAxis?.joinToString(",") { "%.3f".format(java.util.Locale.ROOT, it) }
    )
}
