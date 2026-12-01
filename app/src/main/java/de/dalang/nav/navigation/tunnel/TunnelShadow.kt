package de.dalang.nav.navigation.tunnel

import de.dalang.nav.navigation.RouteProgress
import kotlin.math.max
import kotlin.math.min

/**
 * Buchführung eines GPS-Ausfalls für den Fahrtenschreiber (reines Kotlin): führt BEIDE Schätzungen nebeneinander — das
 * bisherige Verfahren (konstantes Tempo) und den IMU-Schätzer — und vergleicht sie beim ersten Match nach dem Ausfall
 * mit der Wahrheit. Im Schatten-Modus ([TUNNEL_ESTIMATOR_ACTIVE] = false) fährt RouteProgress das bisherige Verfahren
 * und die Schätzer-Lage wird hier so nachgeführt, wie RouteProgress es täte (nie rückwärts, bei Ausfall des Schätzers
 * konstant weiter); im aktiven Modus ist es umgekehrt.
 *
 * Events — je Ausfall genau ein Ergebnis:
 *  - `tunnelStart` (Beginn, mit Grund, falls der Schätzer nicht gesund war), `tunnelFrozen` (Schätzer hält das Tempo
 *    fest), `tunnelGiveUp` (Schätzer mitten im Ausfall verloren) — jeweils mit Grund.
 *  - `tunnelResult`: beide Lagen auf die Zeit des ersten guten Fixes hochgerechnet, Wahrheit vom ersten Match, Fehler
 *    alt/neu; dazu, wie das Wiederfinden lief (seitlicher Abstand, Fixgenauigkeit, Kurs vorhanden, Fenstergrenze, Step
 *    vorher/nachher) und was in den [WATCH_MS] danach geschah (Off-Route, Fixes ohne Match). `usable` = taugt als
 *    Vergleich: Match nah an der Route, kein Off-Route danach, nicht abgebrochen. Kommt [WATCH_MS] nach dem Match, oder
 *    sofort mit Grund, wenn die Route wechselt oder die Navigation endet (dann ohne Wahrheit, falls noch kein Match).
 *  - `tunnelMissed`: GPS-Ausfall, in dem das bisherige Verfahren gar nicht schätzt (Stau an der Einfahrt: Tempo < 2 m/s),
 *    der Schätzer aber gesund ist und Fahrt meldet — Schatten-Lage gegen die Wahrheit beim ersten Match.
 */
class TunnelShadow {

    companion object {
        /** So lange nach dem Match wird beobachtet, ob das Wiederfinden hielt. */
        const val WATCH_MS = 20_000L
        /** Ohne Match so lange nach dem ersten guten Fix: Ergebnis ohne Wahrheit. */
        const val MATCH_WAIT_MS = 30_000L
        /** Match weiter neben der Route taugt nicht als Wahrheit (Fahrbahnbreite + GPS-Rauschen). */
        const val USABLE_LATERAL_M = 25.0
    }

    class Event(val type: String, val text: String?, val data: Map<String, Any?>)

    // --- Ausfall, in dem RouteProgress schätzt ---
    private var running = false
    private var startMs = 0L
    private var startS = 0.0
    private var startStep = 0
    private var ticks = 0
    private var lastTickMs = 0L
    private var active = false
    private var oldS = 0.0
    private var oldV = 0.0
    private var newS = Double.NaN
    private var newV = 0.0
    private var following = false
    private var fromStart = false
    private var startReason: String? = null
    private var gaveUpReason: String? = null
    private var gaveUpAfterS = Double.NaN
    private var frozenReason: String? = null
    /** RouteProgress hat die Schätzung am Limit (5 min / 8 km) abgebrochen, GPS ist noch weg. */
    private var limit = false
    // Ende (erster guter Fix), Match, Nachbeobachtung
    private var ended = false
    private var endMs = 0L
    private var oldEnd = Double.NaN
    private var newEnd = Double.NaN
    private var matchMs = 0L
    private var matched = false
    private var trueS = Double.NaN
    private var trueAtEnd = Double.NaN
    private var matchSpeed = Double.NaN
    private var matchLateral = Double.NaN
    private var matchAccuracy: Float? = null
    private var matchCourse = false
    private var matchRecoverToS = Double.NaN
    private var matchAhead = false
    private var matchStep = 0
    private var offRouteAfter = false
    private var maxLateralAfter = 0.0
    private var unmatchedAfter = 0
    private var lastFixMs = 0L

    // --- Ausfall, in dem RouteProgress nicht schätzt (tunnelMissed) ---
    private var missed = false
    private var mStartMs = 0L
    private var mStartS = 0.0
    private var mNewS = 0.0
    private var mNewV = 0.0
    private var mLastMs = 0L
    private var mGaveUp: String? = null

    /**
     * Nach jedem 1-Hz-Takt von [RouteProgress.deadReckon]; [moved] = dessen Rückgabe. [est] = was der Schätzer jetzt
     * liefert (auch wenn RouteProgress es im Schatten-Modus nicht bekam), [reason] = warum null, [frozen] = warum er das
     * Tempo festhält.
     */
    fun onTick(nowMs: Long, p: RouteProgress, moved: Boolean, est: TunnelEstimate?, reason: String?, frozen: String?): List<Event> {
        val out = ArrayList<Event>()
        val e = est?.takeIf { it.s.isFinite() && it.v.isFinite() }
        if (!p.estimating) {
            if (running && !ended) {
                // Schätzung am Limit abgebrochen, GPS noch weg: beide Lagen bleiben stehen
                limit = true
                lastTickMs = nowMs
            } else if (!running) tickMissed(nowMs, p, e, reason)
            return out
        }
        missed = false  // RouteProgress schätzt jetzt selbst
        if (!running || p.drStartMs != startMs) {
            if (running) finish(nowMs, "neuer Ausfall")?.let { out += it }
            running = true; ended = false; limit = false; matchMs = 0L
            startMs = p.drStartMs; startS = p.drStartS; startStep = p.stepIndex
            ticks = 0; lastTickMs = startMs
            active = p.drTunnel
            following = e != null; fromStart = following
            newS = if (e != null) max(startS, e.s) else Double.NaN
            newV = e?.v ?: 0.0
            startReason = reason; gaveUpReason = null; gaveUpAfterS = Double.NaN; frozenReason = null
            out += Event("tunnelStart", if (following) null else reason, mapOf(
                "s" to startS, "active" to active, "imu" to following, "reason" to reason,
                "vOld" to p.drGpsSpeedMs, "vImu" to e?.v, "sigmaS" to e?.sigmaS))
        }
        if (!moved) {
            // Stillstandspause von RouteProgress (ein ungenauer Fix meldet Stand): keine Strecke, aber die Zeit läuft weiter
            lastTickMs = nowMs
            return out
        }
        val dt = ((nowMs - lastTickMs) / 1000.0).coerceIn(0.0, 5.0)
        lastTickMs = nowMs
        ticks++
        if (active) {
            // RouteProgress folgt dem Schätzer: das bisherige Verfahren nachrechnen (ohne dessen Stillstandspausen)
            oldV = p.drGpsSpeedMs
            oldS = min(startS + oldV * (nowMs - startMs) / 1000.0, p.lengthM)
            newS = p.s; newV = p.drSpeedMs
            if (following && !p.drTunnel) giveUp(nowMs, reason, out)
        } else {
            oldS = p.s; oldV = p.drSpeedMs
            if (following) {
                if (e != null) { newS = min(max(newS, e.s), p.lengthM); newV = e.v }
                else {
                    // wie RouteProgress beim Rückfall: konstant weiter, aus dem Stand mit dem GPS-Tempo von vorher
                    if (newV < RouteProgress.DR_MIN_SPEED_MS) newV = p.drGpsSpeedMs
                    newS = min(newS + newV * dt, p.lengthM)
                    giveUp(nowMs, reason, out)
                }
            } else if (fromStart) newS = min(newS + newV * dt, p.lengthM)
        }
        if (following && frozen != null && frozen != frozenReason) {
            frozenReason = frozen
            out += Event("tunnelFrozen", frozen, mapOf("afterS" to (nowMs - startMs) / 1000.0, "s" to newS, "v" to newV))
        }
        return out
    }

    private fun giveUp(nowMs: Long, reason: String?, out: MutableList<Event>) {
        following = false
        gaveUpReason = reason ?: "unbekannt"
        gaveUpAfterS = (nowMs - startMs) / 1000.0
        out += Event("tunnelGiveUp", gaveUpReason, mapOf("afterS" to gaveUpAfterS, "s" to newS, "v" to newV))
    }

    /** GPS weg, RouteProgress schätzt nicht (Tempo an der Einfahrt < 2 m/s), der Schätzer ist gesund und meldet Fahrt. */
    private fun tickMissed(nowMs: Long, p: RouteProgress, e: TunnelEstimate?, reason: String?) {
        if (!missed) {
            if (e == null || e.v < RouteProgress.DR_MIN_SPEED_MS || !p.matched || p.lastGoodFixMs == 0L ||
                nowMs - p.lastGoodFixMs <= RouteProgress.GPS_LOSS_MS) return
            missed = true
            mStartMs = p.lastGoodFixMs; mStartS = p.s
            mNewS = max(p.s, e.s); mNewV = e.v; mLastMs = nowMs; mGaveUp = null
            return
        }
        val dt = ((nowMs - mLastMs) / 1000.0).coerceIn(0.0, 5.0)
        mLastMs = nowMs
        if (e != null && mGaveUp == null) { mNewS = min(max(mNewS, e.s), p.lengthM); mNewV = e.v }
        else {
            if (mGaveUp == null) mGaveUp = reason ?: "unbekannt"
            mNewS = min(mNewS + mNewV * dt, p.lengthM)
        }
    }

    /**
     * Nach [RouteProgress.update] mit einem Fix. [est] = Schätzung zur Fixzeit (vor dem Einspeisen dieses Fixes geholt),
     * [speedMs] = GPS-Tempo, [accuracyM] = Genauigkeit, [hasCourse] = Fix trug einen verwertbaren GPS-Kurs.
     */
    fun onFix(nowMs: Long, good: Boolean, p: RouteProgress, est: TunnelEstimate?, speedMs: Double, accuracyM: Float? = null, hasCourse: Boolean = false): Event? {
        lastFixMs = nowMs
        val e = est?.takeIf { it.s.isFinite() }
        if (missed) {
            if (!(good && p.matched)) return null
            missed = false
            val dt = ((nowMs - mLastMs) / 1000.0).coerceIn(0.0, 5.0)
            val new = if (e != null && mGaveUp == null) max(mNewS, e.s) else mNewS + mNewV * dt
            return Event("tunnelMissed", null, mapOf(
                "startS" to mStartS, "durationS" to (nowMs - mStartMs) / 1000.0, "trueS" to p.s, "distM" to p.s - mStartS,
                "newS" to new, "errNewM" to new - p.s, "errOldM" to mStartS - p.s, "imuGaveUp" to mGaveUp,
                "lateralM" to p.lateralM, "accuracyM" to accuracyM, "course" to hasCourse, "speed" to speedMs,
                "usable" to (p.lateralM <= USABLE_LATERAL_M)))
        }
        if (!running) return null
        if (!ended) {
            // Nur ein guter Fix beendet den Ausfall (nach dem Limit schätzt RouteProgress nicht mehr, GPS ist aber noch weg)
            if (!good || p.estimating) return null
            ended = true
            endMs = nowMs
            val dt = if (limit) 0.0 else ((nowMs - lastTickMs) / 1000.0).coerceIn(0.0, 5.0)
            oldEnd = min(oldS + oldV * dt, p.lengthM)
            newEnd = when {
                !fromStart -> Double.NaN
                following && !active && !limit && e != null -> min(max(newS, e.s), p.lengthM)
                else -> min(newS + newV * dt, p.lengthM)
            }
        }
        if (matchMs == 0L) {
            val m = good && p.matched
            if (!m && nowMs - endMs <= MATCH_WAIT_MS) return null
            matchMs = nowMs
            matched = m
            matchSpeed = speedMs
            // Wahrheit auf das Ende des Ausfalls zurückgerechnet (meist ist der erste gute Fix auch der erste Match: 0 s)
            trueS = if (m) p.s else Double.NaN
            trueAtEnd = if (m) p.s - (if (speedMs.isFinite()) speedMs else 0.0) * (nowMs - endMs) / 1000.0 else Double.NaN
            matchLateral = p.lateralM
            matchAccuracy = accuracyM
            matchCourse = hasCourse
            matchRecoverToS = p.recoverToS
            matchAhead = p.recoveredAhead
            matchStep = p.stepIndex
            offRouteAfter = p.offRoute
            maxLateralAfter = if (m) p.lateralM else 0.0
            unmatchedAfter = 0
            return if (m) null else finish(nowMs, null)
        }
        // Nachbeobachtung: hielt das Wiederfinden?
        if (p.offRoute) offRouteAfter = true
        if (good) { if (p.matched) maxLateralAfter = max(maxLateralAfter, p.lateralM) else unmatchedAfter++ }
        return if (nowMs - matchMs >= WATCH_MS) finish(nowMs, null) else null
    }

    /**
     * Route gewechselt oder Navigation beendet: das offene Ergebnis jetzt schreiben (ohne Wahrheit, falls noch kein Match).
     * Danach ist die Buchführung leer.
     */
    fun abort(nowMs: Long, reason: String): Event? {
        if (missed) {
            missed = false
            return Event("tunnelMissed", reason, mapOf("startS" to mStartS, "durationS" to (nowMs - mStartMs) / 1000.0,
                "trueS" to null, "newS" to mNewS, "imuGaveUp" to mGaveUp, "aborted" to reason, "usable" to false))
        }
        return if (running) finish(nowMs, reason) else null
    }

    private fun finish(nowMs: Long, aborted: String?): Event {
        running = false
        if (!ended) {
            // abgebrochen, bevor ein guter Fix kam: Stand des letzten Takts
            endMs = nowMs; oldEnd = oldS; newEnd = if (fromStart) newS else Double.NaN
        }
        val hasTruth = matchMs != 0L && matched
        val usable = hasTruth && aborted == null && matchLateral <= USABLE_LATERAL_M && !offRouteAfter
        return Event("tunnelResult", aborted ?: if (hasTruth) null else "kein Match", mapOf(
            "active" to active, "startS" to startS, "durationS" to (endMs - startMs) / 1000.0, "ticks" to ticks,
            "lastTickAgeS" to (endMs - lastTickMs) / 1000.0, "limit" to limit,
            "matchDelayS" to (if (matchMs != 0L) (matchMs - endMs) / 1000.0 else null), "speed" to (if (matchMs != 0L) matchSpeed else null),
            "trueS" to (if (hasTruth) trueS else null), "distM" to (if (hasTruth) trueAtEnd - startS else null),
            "oldS" to oldEnd, "errOldM" to (if (hasTruth) oldEnd - trueAtEnd else null),
            "newS" to newEnd, "errNewM" to (if (hasTruth) newEnd - trueAtEnd else null),
            "imuFromStart" to fromStart, "imuNotUsed" to (if (fromStart) null else startReason),
            "imuGaveUp" to gaveUpReason, "imuGaveUpAfterS" to gaveUpAfterS, "imuFrozen" to frozenReason,
            // wie das Wiederfinden lief
            "lateralM" to (if (matchMs != 0L) matchLateral else null), "accuracyM" to matchAccuracy, "course" to (if (matchMs != 0L) matchCourse else null),
            "recoverToS" to (if (matchMs != 0L) matchRecoverToS else null), "recoveredAhead" to (if (matchMs != 0L) matchAhead else null),
            "stepBefore" to startStep, "stepAfter" to (if (matchMs != 0L) matchStep else null),
            "watchS" to (if (matchMs != 0L) (nowMs - matchMs) / 1000.0 else null),
            "offRouteAfter" to (if (matchMs != 0L) offRouteAfter else null), "maxLateralAfterM" to (if (hasTruth) maxLateralAfter else null),
            "unmatchedAfter" to (if (matchMs != 0L) unmatchedAfter else null),
            "aborted" to aborted, "usable" to usable))
    }
}
