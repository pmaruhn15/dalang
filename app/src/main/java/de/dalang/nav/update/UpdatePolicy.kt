package de.dalang.nav.update

import android.content.Context
import de.dalang.nav.settings.SettingsRepository

/** Reine Entscheidungslogik für den automatischen Update-Check beim Start. */
object UpdatePolicy {
    const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    const val LATER_SUPPRESS_MS = 24L * 60 * 60 * 1000

    /** Höchstens alle 6 h gegen die GitHub-API (60 Requests/h pro IP unauthentifiziert). */
    fun shouldCheck(lastCheckMs: Long, nowMs: Long): Boolean =
        nowMs - lastCheckMs >= CHECK_INTERVAL_MS || nowMs < lastCheckMs

    /** Dialog automatisch zeigen? "Später" unterdrückt nur dieselbe (oder niedrigere) Version für 24 h. */
    fun shouldShow(
        remoteVersionCode: Int,
        currentVersionCode: Int,
        navigating: Boolean,
        laterVersionCode: Int,
        laterAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (remoteVersionCode <= currentVersionCode || navigating) return false
        val suppressed = remoteVersionCode <= laterVersionCode && nowMs - laterAtMs in 0 until LATER_SUPPRESS_MS
        return !suppressed
    }
}

/** Prozessweit, damit Rotation/Activity-Recreate weder erneut prüft noch den Status verliert. */
object StartupUpdate {
    @Volatile private var started = false
    @Volatile private var repo: UpdateRepository? = null

    fun repository(context: Context): UpdateRepository =
        repo ?: synchronized(this) { repo ?: UpdateRepository(context.applicationContext).also { repo = it } }

    /** Einmal pro Prozessstart, wenn das 6-h-Intervall es erlaubt. Fehler nur im Log (Repository loggt). */
    suspend fun checkOnce(context: Context, settings: SettingsRepository) {
        if (started) return
        started = true
        val now = System.currentTimeMillis()
        if (!UpdatePolicy.shouldCheck(settings.lastUpdateCheckMs, now)) return
        val r = repository(context)
        r.checkForUpdates()
        if (r.status.value !is UpdateStatus.Error) settings.lastUpdateCheckMs = now
    }
}
