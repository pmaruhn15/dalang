package de.dalang.nav.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import de.dalang.nav.util.CrashLogger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Achsen für [SensorManager.remapCoordinateSystem] je Display-Rotation (Surface.ROTATION_*), damit der Azimut zur
 * Oberkante des BILDSCHIRMS gehört und nicht zur Oberkante des Geräts — im Querformat zeigte der Kompass sonst 90°
 * daneben. Tabelle aus der Android-Doku zu remapCoordinateSystem ("mechanical compass when rotation is ROTATION_90").
 */
internal fun headingAxes(displayRotation: Int): Pair<Int, Int> = when (displayRotation) {
    Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
    Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
    Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
    else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
}

/** Ab dieser Neigung (Handy aufrecht vor sich gehalten) gilt die Blickrichtung der Rückseite statt der Oberkante. */
internal const val STEEP_PITCH_DEG = 60.0

/**
 * Glättung für den Kompass: gleitender Mittelwert auf dem Kreis (kein Sprung bei 359° → 1°) und Hysterese — gemeldet
 * wird erst, wenn sich der geglättete Wert um [stepDeg] vom zuletzt gemeldeten entfernt hat. Vorher wurde roh auf 5°
 * gerundet: an einer Rundungsgrenze flatterte die Karte zwischen zwei Werten.
 * [alpha] 0,15 bei ~16 Hz (SENSOR_DELAY_UI) ≈ 0,4 s Zeitkonstante.
 */
class HeadingFilter(private val alpha: Double = 0.15, private val stepDeg: Double = 4.0) {
    private var x = Double.NaN
    private var y = 0.0
    private var reported = Double.NaN

    /** @return neuer Kompasswert (0..360) oder null, solange er innerhalb der Hysterese liegt. */
    fun update(headingDeg: Float): Float? {
        val r = Math.toRadians(headingDeg.toDouble())
        if (x.isNaN()) { x = cos(r); y = sin(r) } else { x += alpha * (cos(r) - x); y += alpha * (sin(r) - y) }
        val h = (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        val d = abs(h - reported) % 360.0
        if (!reported.isNaN() && (if (d > 180) 360 - d else d) < stepDeg) return null
        reported = h
        return h.toFloat()
    }
}

/**
 * Abgleich des Kompasses mit dem GPS-Kurs beim Gehen: Wer zügig geht und dabei aufs Handy schaut, bewegt sich in
 * Blickrichtung. Weicht der Kompass dabei beständig und deutlich ab (Magnetfeld gestört, Sensor nicht kalibriert),
 * wird die Abweichung gemerkt und abgezogen — auch danach im Stehen, sonst spränge die Karte bei jedem Halt zurück.
 * Kleine Abweichungen bleiben unangetastet: so genau hält niemand das Handy in Gehrichtung.
 */
class HeadingCourseOffset(private val alpha: Double = 0.15) {
    private var x = 0.0
    private var y = 0.0

    /**
     * Gemerkte Abweichung in Grad (−180..180); 0, solange sie klein ist oder die Messungen sich widersprechen.
     * Ändert sich nur in Stufen ([STEP_DEG]) und mit Abstand zwischen An- und Abschalten: das Kursrauschen einzelner
     * Fixes soll die Karte nicht im Sekundentakt nachdrehen.
     */
    var offsetDeg = 0.0
        private set

    /** Ein Fix beim Gehen: Kurs über Grund und Kompass im selben Moment. Außerhalb des Gehtempos ohne Wirkung. */
    fun learn(courseDeg: Float, speedMs: Float, compassDeg: Float) {
        if (speedMs < MIN_SPEED_MS || speedMs > MAX_SPEED_MS) return
        val d = Math.toRadians((courseDeg - compassDeg).toDouble())
        x += alpha * (cos(d) - x)
        y += alpha * (sin(d) - y)
        val consistency = hypot(x, y)
        val o = Math.toDegrees(atan2(y, x))
        val active = offsetDeg != 0.0
        offsetDeg = when {
            consistency < MIN_CONSISTENCY -> if (active && consistency >= MIN_CONSISTENCY - 0.15) offsetDeg else 0.0
            abs(o) < if (active) MIN_OFFSET_DEG - 10.0 else MIN_OFFSET_DEG -> 0.0
            active && abs(o - offsetDeg).let { if (it > 180) 360 - it else it } < STEP_DEG -> offsetDeg
            else -> o
        }
    }

    fun corrected(compassDeg: Float): Float = (((compassDeg + offsetDeg) % 360.0 + 360.0) % 360.0).toFloat()

    companion object {
        const val MIN_SPEED_MS = 1.0f       // darunter ist der GPS-Kurs Rauschen
        const val MAX_SPEED_MS = 3.0f       // darüber sitzt man in einem Fahrzeug: Blickrichtung beliebig
        const val MIN_CONSISTENCY = 0.6     // Länge des gemittelten Zeigers: erreicht nach einigen gleichlautenden Fixes
        const val MIN_OFFSET_DEG = 30.0
        const val STEP_DEG = 15.0
    }
}

/**
 * Wird das Handy so gehalten, dass man aufs Display schaut? Anteil der Display-Normalen nach oben ([upZ], 1 = flach
 * mit dem Display nach oben). In der Tasche steht es hochkant oder liegt mit dem Display nach unten — sein Kompass
 * sagt dann nichts über die Blickrichtung.
 */
internal fun isViewingPosture(upZ: Float): Boolean = upZ > 0.3f

class HeadingProvider(private val context: Context) {

    /** Zuletzt gemessene Haltung ([isViewingPosture]); false, solange der Kompass nicht läuft. */
    @Volatile
    var viewingPosture = false
        private set

    private val sensorManager: SensorManager? = try {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    } catch (e: Exception) {
        CrashLogger.logError("HeadingProvider", "Failed to get SensorManager", e)
        null
    }

    private val displayManager = try {
        context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    } catch (e: Exception) {
        null
    }
    private val remapped = FloatArray(9)
    private val upright = FloatArray(9)
    private val orientation = FloatArray(3)

    /**
     * Blickrichtung (° ab Nord) aus der Rotationsmatrix des Geräts: auf die Display-Rotation umgerechnet ([headingAxes]);
     * steil gehalten (Neigung > [STEEP_PITCH_DEG], Handy aufrecht vor sich) die Richtung der Rückseite — die Oberkante
     * zeigt dann nach oben und ihr Azimut springt. Nur vom Sensor-Thread aufgerufen (gemeinsame Puffer).
     */
    private fun azimuth(deviceRotation: FloatArray): Float {
        val (axisX, axisY) = headingAxes(displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0)
        SensorManager.remapCoordinateSystem(deviceRotation, axisX, axisY, remapped)
        SensorManager.getOrientation(remapped, orientation)
        if (abs(Math.toDegrees(orientation[1].toDouble())) > STEEP_PITCH_DEG) {
            SensorManager.remapCoordinateSystem(remapped, SensorManager.AXIS_X, SensorManager.AXIS_Z, upright)
            SensorManager.getOrientation(upright, orientation)
        }
        return ((Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0).toFloat()
    }

    /** Geglätteter Kompass ([HeadingFilter]); liefert nur bei spürbarer Änderung einen neuen Wert. */
    fun headingUpdates(): Flow<Float> = callbackFlow {
        val manager = sensorManager
        if (manager == null) {
            CrashLogger.logError("HeadingProvider", "SensorManager is null")
            close()
            return@callbackFlow
        }

        val rotationVectorSensor = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        if (rotationVectorSensor == null) {
            CrashLogger.log("HeadingProvider: No rotation vector sensor, trying accelerometer/magnetometer")
            // Fallback to accelerometer and magnetometer
            startAccelMagHeading(manager, this)
            return@callbackFlow
        }

        val rotationMatrix = FloatArray(9)
        val filter = HeadingFilter()

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                try {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    viewingPosture = isViewingPosture(rotationMatrix[8])
                    filter.update(azimuth(rotationMatrix))?.let { trySend(it) }
                } catch (e: Exception) {
                    CrashLogger.logError("HeadingProvider", "Rotation sensor processing failed", e)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                CrashLogger.log("HeadingProvider: Kompass-Genauigkeit $accuracy (0 unzuverlässig … 3 hoch)")
            }
        }

        manager.registerListener(listener, rotationVectorSensor, SensorManager.SENSOR_DELAY_UI)

        awaitClose {
            manager.unregisterListener(listener)
            viewingPosture = false
        }
    }

    private fun startAccelMagHeading(
        manager: SensorManager,
        scope: kotlinx.coroutines.channels.ProducerScope<Float>
    ) {
        val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnetometer = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

        if (accelerometer == null || magnetometer == null) {
            CrashLogger.logError("HeadingProvider", "No compass sensors available")
            scope.close()
            return
        }

        val gravity = FloatArray(3)
        val geomagnetic = FloatArray(3)
        val rotationMatrix = FloatArray(9)
        val filter = HeadingFilter()

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                try {
                    when (event.sensor.type) {
                        Sensor.TYPE_ACCELEROMETER -> {
                            System.arraycopy(event.values, 0, gravity, 0, 3)
                        }
                        Sensor.TYPE_MAGNETIC_FIELD -> {
                            System.arraycopy(event.values, 0, geomagnetic, 0, 3)
                        }
                    }

                    if (SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) {
                        viewingPosture = isViewingPosture(rotationMatrix[8])
                        filter.update(azimuth(rotationMatrix))?.let { scope.trySend(it) }
                    }
                } catch (e: Exception) {
                    CrashLogger.logError("HeadingProvider", "Accel/Mag sensor processing failed", e)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        manager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_UI)
        manager.registerListener(listener, magnetometer, SensorManager.SENSOR_DELAY_UI)

        scope.invokeOnClose {
            manager.unregisterListener(listener)
            viewingPosture = false
        }
    }
}
