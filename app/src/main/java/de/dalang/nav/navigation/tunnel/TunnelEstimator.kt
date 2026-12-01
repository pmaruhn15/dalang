package de.dalang.nav.navigation.tunnel

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Zentraler Schalter: false = Schatten-Modus. Der Schätzer läuft mit und wird protokolliert (Events `tunnel*`), die
 * Position im GPS-Ausfall kommt aber weiter vom bisherigen Verfahren (konstantes Tempo). true = RouteProgress folgt
 * im Ausfall dem Schätzer. Die Offline-Auswertung bewertet unabhängig davon immer den Schätzer.
 */
const val TUNNEL_ESTIMATOR_ACTIVE = false

/** Schätzung zum Abfragezeitpunkt: Lage [s] entlang der Route (m), Tempo [v] (m/s), 1-σ-Unsicherheit der Lage [sigmaS] (m). */
class TunnelEstimate(val s: Double, val v: Double, val sigmaS: Double)

/**
 * 1D-Schätzer entlang der Route für GPS-Ausfälle (Tunnel) aus der Smartphone-IMU. Reines Kotlin, keine Android-Abhängigkeit.
 *
 * Zustand [s, v, b]: Lage entlang der Route, Tempo, Bias der Längsbeschleunigung (Sensor-Bias + Nickfehler der Halterung).
 * Vorhersage: v̇ = (a_längs − b − g·sinθ) / k. a_längs = Beschleunigungsmesser projiziert auf die Fahrzeug-Längsachse im
 * Handy-Koordinatensystem; sinθ (Fahrbahnneigung) aus dem Barometer (dh/ds), im Stand und bei Schritttempo direkt aus
 * dem Beschleunigungsmesser; k = gelernte Skala gegen den Kabinendruck-Effekt (siehe [GAIN_DEFAULT]).
 * Korrektur, solange GPS da ist: Doppler-Tempo und Lage entlang der Route (vom Aufrufer, [onFix]).
 *
 * Laufende Kalibrierung mit GPS („kleines Modell, das während der Fahrt lernt"):
 *  - Oben-Richtung: langsamer Mittelwert des Beschleunigungsmessers.
 *  - Längsachse: Regression der horizontalen Beschleunigung gegen GPS-dv/dt (Bremsen/Anfahren) UND gegen v·Gierrate
 *    (Kurven, Querachse) — beide liefern denselben Winkel in der Horizontalebene, Halterung beliebig aber konstant.
 *  - Bias b über den Kalman-Filter, Skala k aus Tempoänderungen, Stillstands-Schwelle aus den Vibrationen bei GPS-Tempo 0.
 *  - Selbsttest: RMS von (GPS-dv/dt − IMU-Beschleunigung). Nur wenn der klein ist, gilt die Schätzung als gesund.
 * Umstecken/In-die-Hand-nehmen (Drehrate, Kippwinkel) verwirft die Kalibrierung.
 *
 * Im Ausfall (kein GPS-Tempo seit [COAST_AFTER_S]): die Längsbeschleunigung hat ein
 * Restrauschen (Halterung kriecht, Neigungsreste) — frei integriert ist das
 * nach kurzer Zeit mehr Fehler als „Tempo konstant". Deshalb zählt nur, was klar über dem Rauschen liegt ([CORE_MS2], Totzone):
 * Bremsen und Anfahren werden integriert, sonst bleibt das Tempo konstant (= heutige Lösung). Stillstand (Vibration unter
 * der gelernten Schwelle) setzt v = 0. Wächst die Tempo-Unsicherheit über [SIGMA_V_MAX], wird nichts mehr integriert
 * (konstantes Tempo, Stillstand zählt weiter). Sensorlücke oder Umstecken im Ausfall: [estimate] liefert null → der
 * Aufrufer rechnet wie bisher weiter. Ohne Barometer gibt es keine Schätzung (Rampen sähen aus wie Bremsen).
 *
 * Wächter gegen Fälle, in denen die Integration schlimmer wäre als konstantes Tempo (jeweils mit Grund, [frozenReason] /
 * [lostReason]): Nickdrehung der Halterung laut Drehratensensor, die das Barometer nicht erklärt; ein „Manöver", das
 * länger als [MAX_EVENT_S] über der Totzone bleibt (wird zurückgenommen); Querbeschleunigung passt nicht zu v·Gierrate
 * oder GPS-Kurs nicht zur integrierten Gierrate (Handy um die Hochachse gedreht); Vibration zeigt Fahrt, der Schätzer
 * steht; Drucksprünge jenseits der steilsten Straße werden aus der Höhe herausgerechnet. „Eingefroren" heißt: Tempo
 * konstant, Stillstand zählt weiter. „Verloren" heißt: [estimate] liefert null.
 *
 * Zeiten: Eingänge in ns (SensorEvent.timestamp / Location.elapsedRealtimeNanos, gleiche Uhr).
 * Intern rechnet der Filter [DELAY_S] hinter der Echtzeit, damit Beschleunigung und (träge) Barometer-Neigung
 * zeitgleich sind; [estimate] rechnet mit dem Tempo auf „jetzt" hoch. Folge: ein Bremsen wirkt erst nach [DELAY_S]
 * (die Schätzung läuft so lange mit dem alten Tempo weiter, bei starkem Bremsen einige zehn Meter; danach bleibt sie
 * stehen, bis die Wahrheit aufgeholt hat — der Aufrufer geht nie rückwärts).
 */
class TunnelEstimator : java.io.Serializable {

    companion object {
        private const val serialVersionUID = 1L
        const val G = 9.80665

        /** Raster der IMU-Mittelung. 0,25 s: fein genug für den GPS-Versatz, grob genug gegen Vibration (≥ 12 Werte bei 50 Hz). */
        const val BIN_NS = 250_000_000L
        const val BIN_S = 0.25
        /** GPS-Tempo hinkt der IMU hinterher (je nach Gerät einige Zehntelsekunden). */
        const val GPS_LAG_S = 0.5
        /**
         * Barometer-Neigung = Differenz zweier 1-s-Mittel der Höhe im Abstand [SLOPE_BINS] (6 s) → Mitte 3,5 s zurück.
         * 6 s statt 2 s: im Tunnel schwankt der Druck (Strahlventilatoren, Verwirbelung) im Sekundentakt;
         * über 2 s wären das spürbare Schein-Neigungen, über 6 s ein Drittel davon.
         */
        const val DELAY_BINS = 14
        const val DELAY_S = DELAY_BINS * BIN_S
        const val SLOPE_BINS = 24
        /** Unter diesem Tempo ist dh/ds zu verrauscht (0,1 m Höhenrauschen auf < 8 m Weg): Neigung halten. */
        const val V_SLOPE_MS = 4.0
        /** Steilste plausible Straße (12 %): begrenzt Druckstöße (Fenster, Lüftung, Portal). */
        const val MAX_SLOPE = 0.12
        const val BARO_MAX_AGE_S = 2.0

        /** Zeitkonstante der Oben-Richtung: mittelt Bremsen/Kurven weg, folgt langsamem Nachgeben der Halterung. */
        const val TAU_UP_S = 100.0
        /** Drehrate, die im Auto in der Halterung nicht vorkommt (in der Hand liegt sie um ein Vielfaches höher). */
        const val GYRO_HANDLING_RADS = 3.0
        /** Kippwinkel 1-s-Mittel gegen Oben-Richtung: 20° ≈ 0,36 g, so lange hält keine Bremsung an. */
        const val TILT_DEG = 20.0
        const val TILT_S = 4.0

        /** Gedächtnis der Achsen-Regression in GPS-Fixes (30 min). */
        const val CAL_N = 1800.0
        /** Mindest-Anregung Σ(dv/dt)² + Σ(v·ω)² in (m/s²)²: Achswinkel dann auf wenige Grad genau (≈ 1–2 Brems-/Abbiegevorgänge). */
        const val CAL_MIN_EXCITATION = 20.0
        /** Fix-Paare jenseits dessen, was ein Auto kann (Drehrate 1 rad/s ≈ 57°/s, 6 m/s² ≈ Vollbremsung), zählen nicht. */
        const val CAL_MAX_GYRO_RADS = 1.0
        const val CAL_MAX_ACC_MS2 = 6.0
        /** Regressions-Steigung soll 1 sein; GPS-Rauschen im Regressor drückt sie etwas. */
        const val CAL_SCALE_MIN = 0.5
        const val CAL_SCALE_MAX = 1.3
        /** Selbsttest: RMS (GPS-dv/dt − IMU) über [RES_N] Fixes; in der Halterung klein, in der Hand deutlich größer. */
        const val RES_MAX_MS2 = 0.35
        const val RES_N = 60.0
        const val CAL_MIN_FIXES = 60

        /** Prozessrauschen Tempo: Sekunden-Residuum der Beschleunigung 0,15 m/s². */
        const val Q_V = 0.15 * 0.15
        /** Bias-Drift: 0,05 m/s² je Minute (Halterung/Neigungsreste) → der Filter folgt mit ~20 s. */
        const val Q_B = 0.05 * 0.05 / 60.0
        const val P_B0 = 0.3 * 0.3
        /**
         * GPS-Tempo: Rauschen des Doppler-Tempos, dazu Reserve für den Zeitversatz
         * beim Beschleunigen. Bewusst klein: das Niveau des Tempos kommt vom GPS, die IMU liefert nur die Änderungen —
         * ein größerer Wert ließe eine Scheinbremsung an der Tunnelrampe das Einfahrtempo unter das GPS ziehen.
         */
        const val R_V = 0.2 * 0.2
        const val R_S = 10.0 * 10.0
        const val R_ZUPT = 0.1 * 0.1
        /** Lage-Sprung (neue Route, Wiederfinden nach Tunnel): neu aufsetzen statt korrigieren. */
        const val POS_GATE_M = 50.0
        const val B_MAX = 1.0

        /** Ausfall-Modus so lange nach dem letzten verarbeiteten GPS-Tempo. */
        const val COAST_AFTER_S = 1.5
        /** Totzone der (über 2,25 s gemittelten) Beschleunigung im Ausfall: ~3 σ des Restrauschens; Fahrmanöver liegen bei 0,5–3 m/s². */
        const val CORE_MS2 = 0.3
        /** Glättung für die Totzone: Mittel über ± so viele Raster-Intervalle um den integrierten Wert (2,25 s, ohne Verzug). */
        const val CORE_HALF_BINS = 4
        /** Ab dieser Tempo-Unsicherheit (≈ 2 min ohne GPS und ohne Stillstand) wird nicht mehr integriert. */
        const val SIGMA_V_MAX = 6.0
        const val V_MAX = 70.0
        /** Obergrenze im Ausfall: 1,3 × Einfahrtempo, mindestens 100 km/h (Tunnel-Limits). */
        const val COAST_V_FACTOR = 1.3
        const val COAST_V_MIN_CAP = 28.0

        /** Stillstand: Vibration (Streuung über 1 s) unter Faktor × gelerntem Stand-Niveau, über [ZUPT_S]. */
        const val ZUPT_FACTOR = 1.6
        const val ZUPT_S = 3.0
        /** Vor dem ersten gelernten Stand: sehr vorsichtige feste Schwellen (deutlich unter dem Niveau in Fahrt). */
        const val ZUPT_ACC0 = 0.10
        const val ZUPT_GYR0 = 0.010
        const val ZUPT_MIN_LEARN = 5
        /** Stand-Schwelle höchstens dieser Anteil des typischen Fahr-Niveaus. */
        const val ZUPT_MOVING_SHARE = 0.4
        const val STILL_SPEED_MS = 0.1
        const val MOVING_SPEED_MS = 3.0

        /**
         * Skala der (neigungsbereinigten) Beschleunigung gegen GPS: der Kabinendruck fällt mit dem Tempo, das Barometer
         * meldet beim Beschleunigen eine Scheinsteigung. Die Skala liegt deshalb etwas unter 1, ohne Barometer-Neigung bei 1.
         * Gelernt aus Tempoänderungen über [GAIN_FIXES] Fixes, sobald Σ(Δv)² ≥ [GAIN_MIN_EXCITATION] (m/s)².
         */
        const val GAIN_DEFAULT = 0.9
        const val GAIN_MIN = 0.75
        const val GAIN_MAX = 1.1
        const val GAIN_FIXES = 10
        const val GAIN_MIN_EXCITATION = 300.0

        /** Kalibrier-Fixpaare unter diesem Tempo zählen nicht (Rangieren, Rückwärtsfahrt: das GPS-Tempo hat kein Vorzeichen). */
        const val CAL_MIN_SPEED_MS = 3.0

        // --- Wächter ---
        /**
         * Nickdrehung der Halterung: Drehraten-Integral um die Querachse plus Fahrbahnneigung (Barometer) ist bei starrer
         * Halterung konstant. Weicht die Summe über [PITCH_HOLD_S] um mehr als 3° (= 0,5 m/s² Scheinbeschleunigung) von
         * ihrem gleitenden Mittel ([PITCH_BASE_TAU_S]) ab, hat sich die Halterung gedreht. Kürzere Ausschläge sind Kuppen
         * und Wannen: der Drehratensensor sieht sie sofort, die Barometer-Neigung ist über 6 s verschmiert.
         */
        const val PITCH_MAX_DEG = 3.0
        const val PITCH_HOLD_S = 7.0
        const val PITCH_BASE_TAU_S = 30.0
        /**
         * Länger bleibt kein Fahrmanöver ununterbrochen über der Totzone; eine langsam gekippte Halterung schon. Das
         * „Manöver" wird dann zurückgenommen (Tempo und Weg) und das Tempo eingefroren — schlimmstenfalls (echtes langes
         * Manöver) ist das das bisherige Verhalten. Deutlich kürzer wäre zu kurz: normales Anfahren im Verkehr dauert länger.
         */
        const val MAX_EVENT_S = 30.0
        const val EVENT_GAP_S = 1.0
        /**
         * Querbeschleunigung (gemessen quer zur Längsachse) gegen v·Gierrate: Abweichung über 0,8 m/s² + 25 % (Wanken,
         * Überhöhung bis 7 %) für [LAT_S] heißt, die Längsachse stimmt nicht mehr (Handy um die Hochachse gedreht).
         */
        const val LAT_MAX_MS2 = 0.8
        const val LAT_REL = 0.25
        const val LAT_S = 2.5
        /**
         * GPS-Kurs gegen integrierte Gierrate (ab [COURSE_MIN_SPEED_MS]): zweimal > 35° = gedreht. Der Bezug ist höchstens
         * [COURSE_MAX_AGE_S] alt: die Gierrate wird ohne Bias-Abzug integriert (der gelernte Mittelwert enthielte echte
         * Kurven), 60 s × 0,003 rad/s Rest-Bias sind 10° — weit unter der Schwelle; eine Ampelphase bleibt abgedeckt.
         */
        const val COURSE_MAX_DEG = 35.0
        const val COURSE_MIN_SPEED_MS = 5.0
        const val COURSE_MAX_AGE_S = 60.0
        private const val COURSE_KEEP = 12
        /**
         * Vibration wie in Fahrt (über dem geometrischen Mittel aus Stand- und Fahr-Niveau), der Schätzer aber unter
         * [CREEP_V_MS]: sanftes Anfahren unter der Totzone oder falscher Stillstand. Nach [DELAY_S] + [CREEP_S] verloren.
         */
        const val CREEP_V_MS = 2.0
        const val CREEP_S = 5.0
        /**
         * Drucksprung: Höhenänderung über 1 s jenseits der steilsten Straße ([MAX_SLOPE]) + Reserve fürs Rauschen. An
         * Brücken/Unterführungen kommen solche Sprünge vor, fast immer als Puls, der wieder zurückgeht. Solange der Sprung im
         * Neigungs-Fenster liegt, wird die Neigung gehalten; danach liegen beide Fenster-Enden auf demselben Druckniveau.
         * (Den Überschuss aus der Höhe zu rechnen macht aus Pulsen bleibende Stufen.)
         */
        const val BARO_STEP_BINS = 2
        const val BARO_STEP_RESERVE_M = 0.8

        /** Längere Lücke im Beschleunigungsmesser: im Ausfall ist das Tempo danach unbekannt. */
        const val MAX_GAP_S = 1.0
        private const val KEEP_BINS = 40

        /** Nur für die Empfindlichkeits-Prüfung in Tests (sonst nie ändern): wirksame Werte von [R_V] und [CORE_MS2]. */
        @JvmStatic @Volatile internal var tuneRV = R_V
        @JvmStatic @Volatile internal var tuneCore = CORE_MS2
    }

    // --- Filterzustand [s, v, b] und Kovarianz (zeilenweise 3×3) ---
    private val x = DoubleArray(3)
    private val p = doubleArrayOf(1e6, 0.0, 0.0, 0.0, 25.0, 0.0, 0.0, 0.0, P_B0)
    private var posValid = false

    // --- offenes Raster-Intervall ---
    private var binIdx = Long.MIN_VALUE
    private var lastBinIdx = Long.MIN_VALUE
    private var accN = 0
    private val accSum = DoubleArray(3)
    private var accSq = 0.0
    private var gyrN = 0
    private val gyrSum = DoubleArray(3)
    private var gyrSq = 0.0
    private var gyrMax = 0.0
    private var lastAccNs = Long.MIN_VALUE

    /**
     * Abgeschlossene Intervalle: [t, ax, ay, az, wx, wy, wz, Σ|a|², nA, Σ|w|², nW, (frei), Nickwinkel-Integral (rad),
     * Höhe (Mittel; NaN = kein Wert), Gierwinkel-Integral (rad)].
     */
    private val bins = ArrayList<DoubleArray>()
    /** Beschleunigung längs (neigungsbereinigt, ohne Bias) zur wahren Zeit: [t − DELAY, a]. */
    private val aHist = ArrayList<DoubleArray>()
    /** GPS-Fixes, die auf den verzögerten Filter warten: [t, Tempo (NaN = keins/verarbeitet), s]. */
    private val pending = ArrayList<DoubleArray>()

    // --- Barometer ---
    private var preSum = 0.0
    private var preN = 0
    private var lastPreNs = Long.MIN_VALUE
    /** Bis dahin liegt ein Drucksprung im Neigungs-Fenster: Neigung halten. */
    private var baroHoldUntil = Double.NEGATIVE_INFINITY
    /** Neigung laut Barometer (nur in Fahrt gültig, [slopeLive]) und Fahrbahnneigung, wie sie in die Vorhersage geht. */
    private var sinBaro = 0.0
    private var slopeLive = false
    private var sinRoad = 0.0

    // --- Halterung ---
    private var up: DoubleArray? = null
    private var upAge = 0.0
    private var tiltS = 0.0
    private var cn = 0.0
    private val cA = DoubleArray(3)
    private var cDv = 0.0
    private var cVw = 0.0
    private val cADv = DoubleArray(3)
    private val cAVw = DoubleArray(3)
    private var cDv2 = 0.0
    private var cVw2 = 0.0
    private var axis: DoubleArray? = null
    private var res2 = 1.0
    private var nRes = 0
    /** Integral der Beschleunigung (ohne Bias und Skala, nur mit Barometer-Neigung), Zähler der übrigen Intervalle, letzte Fixes [t, Tempo, Integral, Zähler]. */
    private var vImu = 0.0
    private var heldBins = 0.0
    private val gainHist = ArrayList<DoubleArray>()
    private var gN = 0.0
    private var gX = 0.0
    private var gY = 0.0
    private var gXX = 0.0
    private var gXY = 0.0

    // --- Stillstand ---
    private var accSd = Double.NaN
    private var gyrSd = Double.NaN
    private var muStill = Double.NaN
    private var muStillGyr = Double.NaN
    private var nStill = 0
    private var muMoving = Double.NaN
    private var stillS = 0.0

    // --- Ablauf ---
    private var lastFixT = Double.NaN
    private var lastFixV = 0.0
    private var prevAppliedT = Double.NaN
    private var prevAppliedV = 0.0
    private var lastSpeedT = Double.NEGATIVE_INFINITY
    private var coasting = true
    private var vEntry = 0.0
    private var aSmooth = 0.0
    /** Im Ausfall verloren (Grund) bzw. eingefroren (Grund); null = nein. */
    private var lost: String? = null
    private var frozen: String? = null
    private var lastRemount: String? = null

    // --- Wächter ---
    private val gyrBias = DoubleArray(3)
    private var gyrBiasAge = 0.0
    private var pitchInt = 0.0
    private var yawInt = 0.0
    /** Nickwächter: gleitendes Mittel von Drehraten-Integral + Fahrbahnneigung, laufender Ausschlag (Dauer, Tempo-/Weganteil). */
    private var epsBase = Double.NaN
    private var epsNow = Double.NaN
    private var excS = 0.0
    private var excDv = 0.0
    private var excDs = 0.0
    private var latS = 0.0
    private var latDv = 0.0
    private var latDs = 0.0
    private var remountPending = false
    /** Gültige Kurs-Fixes [t, Kurs (°), Gierwinkel-Integral zur Fixzeit − GPS_LAG]. */
    private val courseHist = ArrayList<DoubleArray>()
    private var courseBad = 0
    private var moveS = 0.0
    private var evSign = 0
    private var evDur = 0.0
    private var evDv = 0.0
    private var evDs = 0.0
    private var evQuiet = 0.0

    // --- Diagnose (Fahrtenschreiber, Tests) ---
    var calScale = 0.0; private set
    var calExcitation = 0.0; private set
    var remounts = 0; private set
    var zuptCount = 0; private set
    /** Stillstand erkannt, obwohl das GPS gleichzeitig Fahrt (> 1 m/s) meldete — sollte 0 bleiben. */
    var falseStillCount = 0; private set
    /** Seit dem letzten GPS-Tempo: Sekunden mit Stillstand bzw. mit integrierter Beschleunigung. */
    var coastStillS = 0.0; private set
    var coastActiveS = 0.0; private set
    /** Wächter-Zähler: Nickdrehungen, zurückgenommene Dauer-Manöver, herausgerechnete Drucksprünge. */
    var tiltEvents = 0; private set
    var longEvents = 0; private set
    var baroSteps = 0; private set

    /** Nickwächter: Drehraten-Integral + Fahrbahnneigung (rad), bei starrer Halterung konstant — Diagnose. */
    val pitchSum: Double @Synchronized get() = epsNow

    /** Im Ausfall eingefroren (Tempo konstant, Stillstand zählt): Grund, sonst null. */
    val frozenReason: String? @Synchronized get() = frozen
    /** Im Ausfall verloren ([estimate] = null bis zum nächsten GPS-Tempo/Stillstand): Grund, sonst null. */
    val lostReason: String? @Synchronized get() = lost
    /** Grund des letzten erkannten Umsteckens. */
    val remountReason: String? @Synchronized get() = lastRemount

    val speed: Double @Synchronized get() = x[1]
    val bias: Double @Synchronized get() = x[2]
    val sigmaV: Double @Synchronized get() = sqrt(p[4])
    /** Fahrbahnneigung (sin θ) und geglättete Längsbeschleunigung (m/s², nach Bias und Skala) — Diagnose. */
    val slope: Double @Synchronized get() = sinRoad
    val accelSmooth: Double @Synchronized get() = aSmooth
    val residualRms: Double @Synchronized get() = sqrt(res2)
    /** GPS-Fix-Paare im Selbsttest seit der letzten (Neu-)Kalibrierung ≈ Alter der Kalibrierung in s Fahrt mit GPS. */
    val calFixes: Int @Synchronized get() = nRes
    /** Gelernte Skala IMU/GPS (siehe [GAIN_DEFAULT]). */
    val gain: Double @Synchronized get() {
        // Steigung der Regression (mit Achsenabschnitt: ein konstanter Bias fällt heraus)
        val vx = if (gN > 0) gXX - gX * gX / gN else 0.0
        return if (vx >= GAIN_MIN_EXCITATION) ((gXY - gX * gY / gN) / vx).coerceIn(GAIN_MIN, GAIN_MAX) else GAIN_DEFAULT
    }
    val forwardAxis: DoubleArray? @Synchronized get() = axis?.clone()
    val isCoasting: Boolean @Synchronized get() = coasting
    /** Achse bestimmt und Selbsttest gegen GPS bestanden. */
    val calibrated: Boolean @Synchronized get() = axis != null && nRes >= CAL_MIN_FIXES && res2 < RES_MAX_MS2 * RES_MAX_MS2
    val stillThreshold: Double @Synchronized get() = stillThrAcc()

    // ------------------------------------------------------------------ Eingänge

    @Synchronized
    fun onAccel(tNs: Long, ax: Float, ay: Float, az: Float) {
        if (!(ax.isFinite() && ay.isFinite() && az.isFinite())) return
        val idx = Math.floorDiv(tNs, BIN_NS)
        if (binIdx == Long.MIN_VALUE) binIdx = idx
        if (idx > binIdx) {
            closeBin()
            if (lastAccNs != Long.MIN_VALUE && tNs - lastAccNs > (MAX_GAP_S * 1e9).toLong()) sensorGap()
            binIdx = idx
        } else if (idx < binIdx) return  // Zeit läuft rückwärts: verwerfen
        lastAccNs = tNs
        accN++
        accSum[0] = accSum[0] + ax; accSum[1] = accSum[1] + ay; accSum[2] = accSum[2] + az
        accSq += ax.toDouble() * ax + ay.toDouble() * ay + az.toDouble() * az
    }

    @Synchronized
    fun onGyro(tNs: Long, wx: Float, wy: Float, wz: Float) {
        if (!(wx.isFinite() && wy.isFinite() && wz.isFinite())) return
        val n2 = wx.toDouble() * wx + wy.toDouble() * wy + wz.toDouble() * wz
        gyrN++
        gyrSum[0] = gyrSum[0] + wx; gyrSum[1] = gyrSum[1] + wy; gyrSum[2] = gyrSum[2] + wz
        gyrSq += n2
        if (n2 > gyrMax * gyrMax) gyrMax = sqrt(n2)
    }

    @Synchronized
    fun onPressure(tNs: Long, hPa: Float) {
        if (!(hPa > 300f && hPa < 1100f)) return
        preSum += 44330.0 * (1.0 - (hPa / 1013.25).pow(0.1903))
        preN++
        lastPreNs = tNs
    }

    /**
     * Guter GPS-Fix. [speedMs] = Doppler-Tempo (NaN = keins), [routeS] = Lage entlang der Route (NaN = nicht auf der Route),
     * [bearingDeg] = GPS-Kurs (NaN = keiner). Ungenaue Fixes (Tunnel-Drift) nicht übergeben.
     */
    @Synchronized
    fun onFix(tNs: Long, speedMs: Double, routeS: Double, bearingDeg: Double = Double.NaN) {
        val t = tNs / 1e9
        val sp = speedMs.takeIf { it.isFinite() && it >= 0 } ?: Double.NaN
        if (!sp.isNaN()) {
            learnStillness(sp)
            if (!lastFixT.isNaN() && t - lastFixT > 0 && t - lastFixT <= 1.5) calibrateAxis(lastFixT, lastFixV, t, sp)
            if (sp >= COURSE_MIN_SPEED_MS && bearingDeg.isFinite()) checkCourse(t, bearingDeg)
            lastFixT = t
            lastFixV = sp
        }
        pending.add(doubleArrayOf(t, sp, if (routeS.isFinite()) routeS else Double.NaN))
        if (pending.size > 16) pending.removeAt(0)
    }

    /** Neue Route: die Lage beginnt neu (nächster Fix mit [onFix]-routeS setzt sie). */
    @Synchronized
    fun resetPosition() {
        posValid = false
        for (f in pending) f[2] = Double.NaN
    }

    /**
     * Schätzung für jetzt, oder null, wenn sie nicht gesund ist (Grund: [healthReason]): nicht kalibriert, keine Lage,
     * Sensoren (Beschleunigung, Barometer) fehlen/stocken, oder im Ausfall verloren ([lostReason]).
     */
    @Synchronized
    fun estimate(nowNs: Long): TunnelEstimate? {
        if (healthReason(nowNs) != null) return null
        val ahead = (nowNs / 1e9 - (bins.last()[0] - DELAY_S)).coerceIn(0.0, DELAY_S + 2 * MAX_GAP_S)
        return TunnelEstimate(x[0] + x[1] * ahead, x[1], sqrt(p[0]))
    }

    /** Warum [estimate] jetzt null liefert; null = gesund. */
    @Synchronized
    fun healthReason(nowNs: Long): String? = when {
        !(x[0].isFinite() && x[1].isFinite() && x[2].isFinite()) -> "Zustand ungültig"
        bins.isEmpty() || nowNs - lastAccNs > (MAX_GAP_S * 1e9).toLong() -> "Beschleunigungsmesser fehlt"
        lastPreNs == Long.MIN_VALUE || nowNs - lastPreNs > (BARO_MAX_AGE_S * 1e9).toLong() -> "Barometer fehlt"
        lost != null -> lost
        axis == null -> "Achse unbekannt" + (lastRemount?.let { " (umgesteckt: $it)" } ?: "")
        nRes < CAL_MIN_FIXES -> "Kalibrierung zu jung"
        res2 >= RES_MAX_MS2 * RES_MAX_MS2 -> "Selbsttest"
        !posValid -> "keine Lage"
        else -> null
    }

    /** Tiefe Kopie (Offline-Auswertung: viele künstliche Ausfälle ab demselben Stand). */
    @Synchronized
    fun copy(): TunnelEstimator {
        val bytes = java.io.ByteArrayOutputStream().also { java.io.ObjectOutputStream(it).use { o -> o.writeObject(this) } }.toByteArray()
        return java.io.ObjectInputStream(bytes.inputStream()).use { it.readObject() as TunnelEstimator }
    }

    // ------------------------------------------------------------------ Raster-Schritt

    private fun closeBin() {
        if (accN == 0) return
        val t = (binIdx + 1) * BIN_S
        val dt = if (lastBinIdx == Long.MIN_VALUE) BIN_S else ((binIdx - lastBinIdx) * BIN_S).coerceAtMost(MAX_GAP_S)
        val wN = max(gyrN, 1)
        bins.add(doubleArrayOf(t, accSum[0] / accN, accSum[1] / accN, accSum[2] / accN,
            gyrSum[0] / wN, gyrSum[1] / wN, gyrSum[2] / wN, accSq, accN.toDouble(), gyrSq, gyrN.toDouble(),
            0.0, 0.0, if (preN > 0) preSum / preN else Double.NaN, 0.0))
        preSum = 0.0; preN = 0
        if (bins.size > KEEP_BINS) bins.removeAt(0)
        val handled = gyrMax > GYRO_HANDLING_RADS
        accN = 0; accSum.fill(0.0); accSq = 0.0
        gyrN = 0; gyrSum.fill(0.0); gyrSq = 0.0; gyrMax = 0.0
        lastBinIdx = binIdx
        step(t, dt, handled)
    }

    private fun step(t: Double, dt: Double, handled: Boolean) {
        val cur = bins.last()

        // --- Halterung: Oben-Richtung, Umstecken ---
        if (handled) remount(null, "Drehrate")
        val u0 = up
        if (u0 == null) { up = doubleArrayOf(cur[1], cur[2], cur[3]); upAge = dt }
        else {
            val k = dt / min(max(upAge, dt), TAU_UP_S)
            for (i in 0..2) u0[i] += (cur[1 + i] - u0[i]) * k
            upAge += dt
        }
        val a1 = DoubleArray(3)
        val last4 = bins.subList(max(0, bins.size - 4), bins.size)
        for (b in last4) for (i in 0..2) a1[i] += b[1 + i] / last4.size
        val upv = up!!
        val cosT = dot(a1, upv) / (norm(a1) * norm(upv)).coerceAtLeast(1e-9)
        tiltS = if (Math.toDegrees(acos(cosT.coerceIn(-1.0, 1.0))) > TILT_DEG) tiltS + dt else 0.0
        if (tiltS > TILT_S) remount(a1, "gekippt")
        val un0 = norm(up!!).coerceAtLeast(1e-9)
        val upn = doubleArrayOf(up!![0] / un0, up!![1] / un0, up!![2] / un0)
        val axNow = axis
        val lat = axNow?.let { cross(upn, it) }

        // --- Drehraten: Bias (nur mit GPS gelernt), Nick- und Gierwinkel-Integral ---
        if (!coasting) {
            val k = dt / min(max(gyrBiasAge, dt), TAU_UP_S)
            for (i in 0..2) gyrBias[i] += (cur[4 + i] - gyrBias[i]) * k
            gyrBiasAge += dt
        }
        if (lat != null) pitchInt += ((cur[4] - gyrBias[0]) * lat[0] + (cur[5] - gyrBias[1]) * lat[1] + (cur[6] - gyrBias[2]) * lat[2]) * dt
        yawInt += (cur[4] * upn[0] + cur[5] * upn[1] + cur[6] * upn[2]) * dt
        cur[12] = pitchInt
        cur[14] = yawInt

        // --- Vibration über 1 s, Stillstand ---
        if (last4.size == 4) {
            var nA = 0.0; var ssA = 0.0; var nW = 0.0; var ssW = 0.0
            val mA = DoubleArray(3); val mW = DoubleArray(3)
            for (b in last4) {
                nA += b[8]; ssA += b[7]; nW += b[10]; ssW += b[9]
                for (i in 0..2) { mA[i] += b[1 + i] * b[8]; mW[i] += b[4 + i] * b[10] }
            }
            for (i in 0..2) { mA[i] /= nA; mW[i] /= max(nW, 1.0) }
            accSd = sqrt(max(ssA / nA - dot(mA, mA), 0.0))
            gyrSd = if (nW > 0) sqrt(max(ssW / nW - dot(mW, mW), 0.0)) else 0.0
            stillS = if (accSd < stillThrAcc() && gyrSd < stillThrGyr()) stillS + dt else 0.0
            val thrMove = moveThrAcc()
            // nur solange der Schätzer (fast) steht; sein Tempo ist DELAY_S alt, das steckt in der Schwelle
            moveS = if (thrMove.isNaN() || x[1] >= CREEP_V_MS) 0.0 else if (accSd > thrMove) moveS + dt else max(0.0, moveS - dt)
        } else { accSd = Double.NaN; gyrSd = Double.NaN; stillS = 0.0; moveS = 0.0 }
        val still = stillS >= ZUPT_S

        // --- Drucksprung: Höhenänderung über 1 s jenseits der steilsten Straße -> Neigung halten, bis er aus dem Fenster ist ---
        val vRef = max(x[1], if (t - lastFixT <= 1.5) lastFixV else 0.0)
        val before = bins.getOrNull(bins.size - 1 - BARO_STEP_BINS)
        if (before != null && !before[13].isNaN() && !cur[13].isNaN() && t - before[0] <= BARO_STEP_BINS * BIN_S + MAX_GAP_S &&
            abs(cur[13] - before[13]) > vRef * MAX_SLOPE * (t - before[0]) + BARO_STEP_RESERVE_M) {
            if (t > baroHoldUntil) baroSteps++
            baroHoldUntil = t + (SLOPE_BINS + BARO_STEP_BINS) * BIN_S
        }

        // --- Neigung aus dem Barometer: 1-s-Mittel der Höhe jetzt gegen vor SLOPE_BINS, geteilt durch den Weg ---
        val hNow = meanHeight(bins.size - 1)
        val hOld = meanHeight(bins.size - 1 - SLOPE_BINS)
        val tOld = bins.getOrNull(bins.size - 1 - SLOPE_BINS)?.get(0) ?: Double.NaN
        slopeLive = !hNow.isNaN() && !hOld.isNaN() && x[1] >= V_SLOPE_MS && t - tOld <= SLOPE_BINS * BIN_S + MAX_GAP_S && t > baroHoldUntil
        if (slopeLive) sinBaro = ((hNow - hOld) / (x[1] * (t - tOld))).coerceIn(-MAX_SLOPE, MAX_SLOPE)

        // --- wartende GPS-Fixes (Filterzeit = t − DELAY, GPS-Tempo gilt für Fixzeit − GPS_LAG) ---
        // Die Lage gilt für die Fixzeit selbst (Wahrheit und Ansagen hängen an der GPS-Position), also GPS_LAG später.
        for (f in pending) if (!f[1].isNaN() && t >= f[0] + DELAY_S - GPS_LAG_S - 1e-9) { applySpeed(f[0], f[1], t); f[1] = Double.NaN }
        while (pending.isNotEmpty() && t >= pending[0][0] + DELAY_S - 1e-9) applyPosition(pending.removeAt(0)[2])
        val wasCoasting = coasting
        coasting = t - lastSpeedT > COAST_AFTER_S
        if (coasting && !wasCoasting) { coastStillS = 0.0; coastActiveS = 0.0 }

        // --- Vorhersage mit der DELAY alten Beschleunigung ---
        val ax = axis
        val delayed = bins.getOrNull(bins.size - 1 - DELAY_BINS)
        var dv = 0.0
        var c = 0.0  // −∂v̇/∂b für die Kovarianz
        var evNow = 0
        if (ax != null && delayed != null) {
            // Mittel um den integrierten Wert (die neueren Intervalle liegen wegen DELAY schon vor)
            var rawS = 0.0
            var n = 0
            for (i in bins.size - 1 - DELAY_BINS - CORE_HALF_BINS..bins.size - 1 - DELAY_BINS + CORE_HALF_BINS)
                bins.getOrNull(i)?.let { rawS += it[1] * ax[0] + it[2] * ax[1] + it[3] * ax[2]; n++ }
            rawS /= n
            val raw = delayed[1] * ax[0] + delayed[2] * ax[1] + delayed[3] * ax[2]
            val k = gain
            val a: Double
            if (slopeLive) {
                // In Fahrt: Barometer-Neigung; der Kabinendruck-Effekt steckt in der Skala k (siehe GAIN_DEFAULT)
                val m = raw - x[2] - G * sinBaro
                a = m / k
                aSmooth = (rawS - x[2] - G * sinBaro) / k
                sinRoad = (sinBaro - (1 - k) * aSmooth / G).coerceIn(-MAX_SLOPE, MAX_SLOPE)
                vImu += (raw - G * sinBaro) * dt
            } else {
                // Langsam/Stand: Neigung halten (dort wirkt kein Kabinendruck-Effekt, Skala 1)
                a = raw - x[2] - G * sinRoad
                aSmooth = rawS - x[2] - G * sinRoad
                heldBins += 1.0
            }
            aHist.add(doubleArrayOf(t - DELAY_S, a))
            if (aHist.size > KEEP_BINS) aHist.removeAt(0)
            val w = when {
                !coasting -> 1.0
                frozen != null || sqrt(p[4]) > SIGMA_V_MAX -> 0.0
                else -> max(0.0, 1.0 - (tuneCore / max(abs(aSmooth), 1e-9)).let { it * it })
            }
            if (coasting && w > 0.0) coastActiveS += dt
            dv = w * a * dt
            c = if (slopeLive) w / k else w
            if (still) {
                // Im Stand misst der Beschleunigungsmesser Bias + Neigung direkt: Neigung so setzen, dass a = 0
                sinRoad = ((rawS - x[2]) / G).coerceIn(-MAX_SLOPE, MAX_SLOPE)
                dv = 0.0
            }
            evNow = if (coasting && w > 0.0 && !still) (if (aSmooth > 0) 1 else -1) else 0
        }
        if (!coasting) vEntry = x[1]
        val vMax = if (coasting) max(COAST_V_FACTOR * vEntry, COAST_V_MIN_CAP) else V_MAX
        val vNew = (x[1] + dv).coerceIn(0.0, vMax)
        val applied = vNew - x[1]  // nach den Grenzen: nur das kann ein Wächter zurücknehmen
        x[0] += 0.5 * (x[1] + vNew) * dt
        x[1] = vNew
        if (ax != null && delayed != null) {
            watchPitch(applied, dt)
            if (lat != null) watchLateral(lat, upn, applied, dt)
            if (coasting) watchEvent(evNow, applied, dt)
        }
        if (!coasting || still) { evSign = 0; evDur = 0.0; evDv = 0.0; evDs = 0.0; evQuiet = 0.0 }
        predictCovariance(dt, c)
        // Vibration wie in Fahrt, der Schätzer steht: sanftes Anfahren unter der Totzone oder falscher Stillstand
        if (coasting && lost == null && x[1] < CREEP_V_MS && moveS >= DELAY_S + CREEP_S) lost = "steht trotz Fahr-Vibration"

        if (still) {
            zuptCount++
            if (!coasting && lastFixV > 1.0 && t - lastFixT <= 1.5) falseStillCount++
            if (coasting) coastStillS += dt
            update(1, -x[1], R_ZUPT)
            if (lost != null && calibrated) lost = null  // Stillstand ist ein neuer Anker: v = 0
        }
    }

    /** Mittel der (bereinigten) Höhe über die 4 Intervalle bis [last] (1 s); NaN, wenn Werte fehlen oder eine Lücke darin liegt. */
    private fun meanHeight(last: Int): Double {
        if (last < 3) return Double.NaN
        var sum = 0.0
        for (i in last - 3..last) { val h = bins[i][13]; if (h.isNaN()) return Double.NaN; sum += h }
        return if (bins[last][0] - bins[last - 3][0] <= 3 * BIN_S + MAX_GAP_S) sum / 4 else Double.NaN
    }

    /**
     * Nickdrehung der Halterung (siehe [PITCH_MAX_DEG]), zur Filterzeit. Vorzeichen: Drehung +φ um die Querachse (Nase
     * runter) wirkt wie Gefälle φ, also ist φ + Fahrbahnwinkel konstant. Im Ausfall wird alles seit Beginn des
     * Ausschlags Integrierte zurückgenommen und das Tempo eingefroren; mit GPS lernt der Filter den neuen Bias selbst.
     */
    private fun watchPitch(dv: Double, dt: Double) {
        val b = bins.getOrNull(bins.size - 1 - DELAY_BINS) ?: return
        val eps = b[12] + kotlin.math.asin(sinRoad.coerceIn(-1.0, 1.0))
        epsNow = eps
        if (epsBase.isNaN()) epsBase = eps
        epsBase += (eps - epsBase) * min(1.0, dt / PITCH_BASE_TAU_S)
        if (abs(eps - epsBase) <= Math.toRadians(PITCH_MAX_DEG)) { excS = 0.0; excDv = 0.0; excDs = 0.0; return }
        excS += dt
        if (coasting) { excDv += dv; excDs += excDv * dt }
        if (excS < PITCH_HOLD_S) return
        tiltEvents++
        if (coasting && frozen == null) {
            // Läuft gerade ein „Manöver" in dieselbe Richtung, war es die Halterung: ganz zurücknehmen
            val whole = evSign != 0 && abs(evDv) > abs(excDv)
            x[1] = (x[1] - if (whole) evDv else excDv).coerceAtLeast(0.0)
            x[0] -= if (whole) evDs else excDs
            evSign = 0; evDur = 0.0; evDv = 0.0; evDs = 0.0
            frozen = "Halterung nickt"
        }
        epsBase = eps
        excS = 0.0; excDv = 0.0; excDs = 0.0
    }

    /**
     * Querkonsistenz zur Filterzeit: gemessene Querbeschleunigung (1-s-Mittel um den integrierten Wert) gegen Tempo ×
     * Gierrate. Passt das [LAT_S] lang nicht, zeigt die Längsachse nicht mehr nach vorn (Handy um die Hochachse gedreht).
     * Mit GPS: Umstecken. Im Ausfall: das seither Integrierte zurücknehmen, einfrieren und beim nächsten GPS umstecken.
     */
    private fun watchLateral(lat: DoubleArray, upn: DoubleArray, dv: Double, dt: Double) {
        val c = bins.size - 1 - DELAY_BINS
        var aLat = 0.0; var yaw = 0.0; var n = 0
        for (i in c - 2..c + 1) bins.getOrNull(i)?.let {
            aLat += it[1] * lat[0] + it[2] * lat[1] + it[3] * lat[2]
            yaw += it[4] * upn[0] + it[5] * upn[1] + it[6] * upn[2]
            n++
        }
        if (n < 4) return
        val pred = x[1] * yaw / n
        if (abs(aLat / n - pred) <= LAT_MAX_MS2 + LAT_REL * abs(pred)) { latS = 0.0; latDv = 0.0; latDs = 0.0; return }
        latS += dt
        if (coasting) { latDv += dv; latDs += latDv * dt }
        if (latS < LAT_S) return
        if (!coasting) remount(up, "quer")
        else if (frozen == null) {
            x[1] = (x[1] - latDv).coerceAtLeast(0.0)
            x[0] -= latDs
            frozen = "Achse passt nicht zur Querbeschleunigung"
            remountPending = true
        }
        latS = 0.0; latDv = 0.0; latDs = 0.0
    }

    /**
     * Im Ausfall: Dauer des laufenden „Manövers" (Beschleunigung ununterbrochen über der Totzone, gleiches Vorzeichen).
     * Über [MAX_EVENT_S] wird es zurückgenommen — Tempo und der damit gefahrene Weg — und das Tempo eingefroren.
     */
    private fun watchEvent(sign: Int, dv: Double, dt: Double) {
        if (sign != 0 && sign == evSign) { evDur += dt; evDv += dv; evQuiet = 0.0 }
        else if (sign != 0) { evSign = sign; evDur = dt; evDv = dv; evDs = 0.0; evQuiet = 0.0 }
        else if (evSign != 0) { evQuiet += dt; if (evQuiet >= EVENT_GAP_S) { evSign = 0; evDur = 0.0; evDv = 0.0; evDs = 0.0 } }
        if (evSign == 0) return
        evDs += evDv * dt
        if (evDur > MAX_EVENT_S) {
            x[1] = (x[1] - evDv).coerceAtLeast(0.0)
            x[0] -= evDs
            longEvents++
            if (frozen == null) frozen = "Dauer-Manöver"
            evSign = 0; evDur = 0.0; evDv = 0.0; evDs = 0.0
        }
    }

    /** GPS-Kurs gegen integrierte Gierrate: zweimal in Folge mehr als [COURSE_MAX_DEG] auseinander = Handy gedreht. */
    private fun checkCourse(t: Double, bearingDeg: Double) {
        val yaw = bins.lastOrNull { it[0] <= t - GPS_LAG_S + 1e-9 }?.get(14) ?: return
        courseHist.removeAll { t - it[0] > COURSE_MAX_AGE_S }
        val ref = courseHist.firstOrNull()
        if (ref != null) {
            // Kurs zählt im Uhrzeigersinn, die Gierrate um die Hochachse dagegen
            var d = (bearingDeg - ref[1] + Math.toDegrees(yaw - ref[2])) % 360.0
            if (d > 180) d -= 360.0 else if (d < -180) d += 360.0
            courseBad = if (abs(d) > COURSE_MAX_DEG) courseBad + 1 else 0
            if (courseBad >= 2) { remount(up, "Kurs"); return }
            if (courseBad > 0) return  // verdächtigen Fix nicht als Bezug aufnehmen
        }
        courseHist.add(doubleArrayOf(t, bearingDeg, yaw))
        if (courseHist.size > COURSE_KEEP) courseHist.removeAt(0)
    }

    private fun applySpeed(tf: Double, sp: Double, t: Double) {
        if (axis != null && !prevAppliedT.isNaN() && tf - prevAppliedT <= 1.5) {
            var sum = 0.0; var n = 0
            for (h in aHist) if (h[0] > prevAppliedT - GPS_LAG_S && h[0] <= tf - GPS_LAG_S + 1e-9) { sum += h[1]; n++ }
            if (n > 0) {
                val r = (sp - prevAppliedV) / (tf - prevAppliedT) - sum / n
                nRes++
                res2 += (r * r - res2) / min(nRes.toDouble(), RES_N)
            }
        }
        prevAppliedT = tf
        prevAppliedV = sp
        if (axis == null) {
            // Ohne Achse nur dem GPS folgen
            x[1] = sp
            p[4] = tuneRV; p[1] = 0.0; p[3] = 0.0; p[5] = 0.0; p[7] = 0.0
            gainHist.clear()
        } else {
            // Skala: Tempoänderung laut IMU gegen GPS über GAIN_FIXES Fixes
            // (nur Abschnitte, in denen durchgehend die Barometer-Neigung galt)
            gainHist.add(doubleArrayOf(tf, sp, vImu, heldBins))
            if (gainHist.size > GAIN_FIXES + 1) gainHist.removeAt(0)
            val o = gainHist[0]
            if (gainHist.size == GAIN_FIXES + 1 && tf - o[0] <= GAIN_FIXES + 1.5 && o[3] == heldBins && min(sp, o[1]) >= CAL_MIN_SPEED_MS) {
                val lam = 1.0 - 1.0 / CAL_N
                val dx = sp - o[1]
                val dy = vImu - o[2]
                gN = gN * lam + 1; gX = gX * lam + dx; gY = gY * lam + dy
                gXX = gXX * lam + dx * dx
                gXY = gXY * lam + dx * dy
            }
            update(1, sp - x[1], tuneRV)
        }
        lastSpeedT = t
        lost = null
        frozen = null
        if (remountPending) { remountPending = false; remount(up, "quer") }
    }

    private fun applyPosition(rs: Double) {
        if (rs.isNaN()) return
        val innov = rs - x[0]
        if (!posValid || abs(innov) > max(POS_GATE_M, 4 * sqrt(p[0] + R_S))) {
            x[0] = rs
            p[0] = R_S; p[1] = 0.0; p[2] = 0.0; p[3] = 0.0; p[6] = 0.0
            posValid = true
        } else update(0, innov, R_S)
    }

    // ------------------------------------------------------------------ Kalibrierung

    private fun stillThrAcc(): Double {
        if (nStill < ZUPT_MIN_LEARN) return ZUPT_ACC0
        val thr = exp(muStill) * ZUPT_FACTOR
        return if (muMoving.isNaN()) thr else min(thr, exp(muMoving) * ZUPT_MOVING_SHARE)
    }

    /** Vibration, ab der „in Fahrt" gilt: geometrisches Mittel aus gelerntem Stand- und Fahr-Niveau; NaN = noch nicht gelernt. */
    private fun moveThrAcc(): Double = if (nStill < ZUPT_MIN_LEARN || muMoving.isNaN()) Double.NaN else exp(0.5 * (muStill + muMoving))

    private fun stillThrGyr(): Double = if (nStill < ZUPT_MIN_LEARN) ZUPT_GYR0 else exp(muStillGyr) * ZUPT_FACTOR

    /** Vibrations-Niveau im Stand (GPS-Tempo 0) und in Fahrt lernen. */
    private fun learnStillness(speed: Double) {
        if (accSd.isNaN()) return
        val la = ln(max(accSd, 1e-4))
        val lg = ln(max(gyrSd, 1e-5))
        if (speed < STILL_SPEED_MS) {
            if (nStill == 0) { muStill = la; muStillGyr = lg }
            else { val k = 1.0 / min(nStill + 1, 30); muStill += (la - muStill) * k; muStillGyr += (lg - muStillGyr) * k }
            nStill++
        } else if (speed > MOVING_SPEED_MS) {
            muMoving = if (muMoving.isNaN()) la else muMoving + (la - muMoving) / 30
        }
    }

    /**
     * Ein Fix-Paar: horizontale Beschleunigung A (Mittel über das um [GPS_LAG_S] verschobene Intervall) gegen dv/dt
     * (längs) und v·ω (quer, ω = Drehrate um die Oben-Richtung). Längsachse ∝ Cov(A, dv)ₕ + Cov(A, vω)ₕ × oben.
     */
    private fun calibrateAxis(t1: Double, v1: Double, t2: Double, v2: Double) {
        val upv = up ?: return
        val a = DoubleArray(3); val w = DoubleArray(3)
        var n = 0
        for (b in bins) if (b[0] > t1 - GPS_LAG_S && b[0] <= t2 - GPS_LAG_S + 1e-9) {
            for (i in 0..2) { a[i] += b[1 + i]; w[i] += b[4 + i] }
            n++
        }
        if (n == 0) return
        for (i in 0..2) { a[i] = a[i] / n; w[i] = w[i] / n }
        val un = norm(upv).coerceAtLeast(1e-9)
        val upn = doubleArrayOf(upv[0] / un, upv[1] / un, upv[2] / un)
        val dv = (v2 - v1) / (t2 - t1)
        val vw = 0.5 * (v1 + v2) * dot(w, upn)
        // Kein Fahrmanöver (Handy wird noch bewegt, GPS-Sprung): würde die Regression auf Dauer verderben
        if (norm(w) > CAL_MAX_GYRO_RADS || abs(dv) > CAL_MAX_ACC_MS2 || abs(vw) > CAL_MAX_ACC_MS2) return
        if (min(v1, v2) < CAL_MIN_SPEED_MS) return
        val lam = 1.0 - 1.0 / CAL_N
        cn = cn * lam + 1
        cDv = cDv * lam + dv; cVw = cVw * lam + vw
        cDv2 = cDv2 * lam + dv * dv; cVw2 = cVw2 * lam + vw * vw
        for (i in 0..2) {
            cA[i] = cA[i] * lam + a[i]
            cADv[i] = cADv[i] * lam + a[i] * dv
            cAVw[i] = cAVw[i] * lam + a[i] * vw
        }
        if (cn < 20) return
        val pv = DoubleArray(3) { cADv[it] - cA[it] * cDv / cn }
        val qv = DoubleArray(3) { cAVw[it] - cA[it] * cVw / cn }
        val e = (cDv2 - cDv * cDv / cn) + (cVw2 - cVw * cVw / cn)
        val pu = dot(pv, upn); val qu = dot(qv, upn)
        for (i in 0..2) { pv[i] -= pu * upn[i]; qv[i] -= qu * upn[i] }
        val ur = doubleArrayOf(
            pv[0] + qv[1] * upn[2] - qv[2] * upn[1],
            pv[1] + qv[2] * upn[0] - qv[0] * upn[2],
            pv[2] + qv[0] * upn[1] - qv[1] * upn[0])
        val nrm = norm(ur)
        calExcitation = e
        calScale = if (e > 0) nrm / e else 0.0
        axis = if (e >= CAL_MIN_EXCITATION && calScale in CAL_SCALE_MIN..CAL_SCALE_MAX) doubleArrayOf(ur[0] / nrm, ur[1] / nrm, ur[2] / nrm) else null
    }

    /** Handy umgesteckt/bewegt: Achse, Bias und Selbsttest verwerfen. [newUp] = neue Oben-Richtung (null = neu mitteln). */
    private fun remount(newUp: DoubleArray?, reason: String) {
        if (up != null) { remounts++; lastRemount = reason }
        up = newUp?.clone()
        upAge = if (newUp != null) 1.0 else 0.0
        tiltS = 0.0
        cn = 0.0; cDv = 0.0; cVw = 0.0; cDv2 = 0.0; cVw2 = 0.0
        cA.fill(0.0); cADv.fill(0.0); cAVw.fill(0.0)
        axis = null
        calScale = 0.0; calExcitation = 0.0
        res2 = 1.0; nRes = 0
        gN = 0.0; gX = 0.0; gY = 0.0; gXX = 0.0; gXY = 0.0; gainHist.clear()
        x[2] = 0.0
        p[8] = P_B0; p[2] = 0.0; p[5] = 0.0; p[6] = 0.0; p[7] = 0.0
        latS = 0.0
        courseHist.clear(); courseBad = 0
        epsBase = Double.NaN; excS = 0.0
        if (coasting) lost = "umgesteckt ($reason)"
    }

    private fun sensorGap() {
        bins.clear()
        aHist.clear()
        gainHist.clear()
        stillS = 0.0
        tiltS = 0.0
        aSmooth = 0.0
        lastBinIdx = Long.MIN_VALUE
        epsBase = Double.NaN; excS = 0.0
        latS = 0.0; moveS = 0.0
        if (coasting) lost = "Sensorlücke"
    }

    // ------------------------------------------------------------------ Kalman

    /**
     * P ← F·P·Fᵀ + Q mit F = [[1, dt, 0], [0, 1, −c·dt], [0, 0, 1]]; [c] = Anteil, mit dem der Bias gerade ins Tempo
     * geht (Totzonen-Gewicht / Skala; 0, wenn nichts integriert wird).
     */
    private fun predictCovariance(dt: Double, c: Double) {
        val pss = p[0]; val psv = p[1]; val psb = p[2]; val pvv = p[4]; val pvb = p[5]; val pbb = p[8]
        val e = c * dt
        val nss = pss + 2 * dt * psv + dt * dt * pvv
        val nsv = psv + dt * pvv - e * psb - dt * e * pvb
        val nsb = psb + dt * pvb
        val nvv = pvv - 2 * e * pvb + e * e * pbb + Q_V * dt
        val nvb = pvb - e * pbb
        val nbb = pbb + Q_B * dt
        p[0] = nss; p[1] = nsv; p[2] = nsb
        p[3] = nsv; p[4] = nvv; p[5] = nvb
        p[6] = nsb; p[7] = nvb; p[8] = nbb
    }

    /** Skalare Messung der Zustandskomponente [i] mit Innovation [innov] und Varianz [r]. */
    private fun update(i: Int, innov: Double, r: Double) {
        val s = p[i * 3 + i] + r
        val k = DoubleArray(3) { p[it * 3 + i] / s }
        val row = DoubleArray(3) { p[i * 3 + it] }
        for (j in 0..2) {
            x[j] += k[j] * innov
            for (c in 0..2) p[j * 3 + c] -= k[j] * row[c]
        }
        x[1] = x[1].coerceAtLeast(0.0)
        x[2] = x[2].coerceIn(-B_MAX, B_MAX)
    }

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    private fun norm(a: DoubleArray) = sqrt(dot(a, a))
    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
}
