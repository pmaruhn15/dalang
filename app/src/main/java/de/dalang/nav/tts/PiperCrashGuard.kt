package de.dalang.nav.tts

import de.dalang.nav.settings.SettingsRepository
import de.dalang.nav.util.CrashLogger

/**
 * Schutz gegen native Abstürze bei der Piper-Init (auf einzelnen Geräten/Android-Versionen):
 * PiperTts setzt vor dem nativen Teil ein Flag mit der versionCode und löscht es danach.
 * Steht es beim App-Start noch, ist der vorige Prozess währenddessen gestorben.
 */
object PiperCrashGuard {

    enum class Action { NONE, DISABLE, RETRY, IGNORE }

    /**
     * ApplicationExitInfo.REASON_EXIT_SELF / REASON_CRASH / REASON_CRASH_NATIVE (API 30+). Die App beendet sich nie
     * selbst: endet der Prozess während der nativen Init „von selbst“, hat die Bibliothek ihn beendet.
     */
    private val CRASH_REASONS = setOf(1, 4, 5)

    /**
     * Reine Entscheidung; -1 = nicht gesetzt. [lastExitReason] = ApplicationExitInfo.reason des vorigen
     * Prozesses (null = unbekannt, API < 30): nur ein echter Absturz deaktiviert Piper, nicht LMK/Wischen.
     */
    fun decide(initInProgressVersion: Int, autoDisabledVersion: Int, currentVersion: Int, lastExitReason: Int? = null): Action = when {
        initInProgressVersion == currentVersion && lastExitReason != null && lastExitReason !in CRASH_REASONS -> Action.IGNORE
        initInProgressVersion == currentVersion -> Action.DISABLE
        // Absturz bzw. Auto-Deaktivierung stammt aus anderer Version → nach Update einmal neu versuchen
        initInProgressVersion >= 0 || autoDisabledVersion in 0 until currentVersion -> Action.RETRY
        else -> Action.NONE
    }

    /** Beim App-Start im Hauptprozess. true = Piper wurde gerade deaktiviert → Nutzer informieren. */
    fun checkOnStartup(settings: SettingsRepository, currentVersion: Int, lastExitReason: Int? = null): Boolean {
        val inProgress = settings.piperInitInProgressVersion
        val autoDisabled = settings.piperAutoDisabledVersion
        val action = decide(inProgress, autoDisabled, currentVersion, lastExitReason)
        when (action) {
            Action.NONE -> return false
            Action.IGNORE -> CrashLogger.log("PiperCrashGuard: process died during Piper init, but exit reason=$lastExitReason (kein Crash) -> Piper bleibt an")
            Action.DISABLE -> {
                CrashLogger.log("PiperCrashGuard: previous process died during native Piper init (v$inProgress) -> Piper disabled, Android TTS active")
                settings.piperTtsEnabled = false
                settings.piperAutoDisabledVersion = currentVersion
            }
            Action.RETRY -> {
                CrashLogger.log("PiperCrashGuard: app updated (initFlag=v$inProgress, autoDisabled=v$autoDisabled -> v$currentVersion), retrying Piper once")
                if (autoDisabled >= 0) settings.piperTtsEnabled = true
            }
        }
        settings.piperInitInProgressVersion = -1
        return action == Action.DISABLE
    }
}
