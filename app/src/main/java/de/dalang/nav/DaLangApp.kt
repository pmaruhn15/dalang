package de.dalang.nav

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import de.dalang.nav.config.HereConfig
import de.dalang.nav.util.CrashLogger
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer

class DaLangApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Globalen Crash-Handler ZUERST setzen
        setupCrashHandler()

        // CrashLogger initialisieren
        try {
            CrashLogger.init(this)
        } catch (e: Exception) {
            // Ignorieren
        }

        // HERE Config initialisieren
        try {
            HereConfig.init(this)
            CrashLogger.log("DaLangApp: HereConfig initialized")
        } catch (e: Exception) {
            CrashLogger.logError("DaLangApp", "HereConfig init failed", e)
        }

        // Nicht im :crash-Prozess (CrashActivity) — sonst flushen zwei Prozesse dieselbe Queue
        val isMainProcess = android.app.Application.getProcessName() == packageName
        if (isMainProcess) try { de.dalang.nav.util.DebugUpload.init(this) } catch (e: Exception) {
            CrashLogger.logError("DaLangApp", "DebugUpload init failed", e)
        }

        if (isMainProcess) try { de.dalang.nav.util.TripRecorder.recoverIncomplete(this) } catch (e: Exception) {
            CrashLogger.logError("DaLangApp", "TripRecorder recover failed", e)
        }

        // MapLibre MUSS vor jeder View initialisiert werden
        try {
            CrashLogger.log("DaLangApp: Initializing MapLibre")
            MapLibre.getInstance(this, null, WellKnownTileServer.MapLibre)
            CrashLogger.log("DaLangApp: MapLibre initialized successfully")
        } catch (e: Exception) {
            CrashLogger.logError("DaLangApp", "MapLibre init failed", e)
        }

        try {
            createNotificationChannel()
        } catch (e: Exception) {
            CrashLogger.logError("DaLangApp", "createNotificationChannel failed", e)
        }

        // Ist der vorige Prozess in der nativen Piper-Init gestorben → Piper aus, Android-TTS (einmalig melden)
        if (isMainProcess) try {
            // Exit-Grund des vorigen Prozesses (API 30+): nur echte Abstürze (4/5) deaktivieren Piper
            val lastExit = if (Build.VERSION.SDK_INT >= 30) getSystemService(android.app.ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, 0, 5).firstOrNull { it.processName == packageName } else null  // nicht der :crash-Prozess
            lastExit?.let { CrashLogger.log("PiperCrashGuard: last exit reason=${it.reason} status=${it.status} desc=${it.description}") }
            // Starb der vorige Prozess während die Sprachbibliothek startete, steht ihr Grund nur im Systemprotokoll:
            // die eigenen Zeilen daraus ins App-Log holen, solange der Puffer sie noch hat
            if (de.dalang.nav.settings.SettingsRepository(this).piperInitInProgressVersion >= 0) logNativeSpeechErrors()
            if (de.dalang.nav.tts.PiperCrashGuard.checkOnStartup(de.dalang.nav.settings.SettingsRepository(this), BuildConfig.VERSION_CODE, lastExit?.reason)) {
                android.widget.Toast.makeText(this, "Piper-Stimme auf diesem Gerät deaktiviert (Absturz) – Android-Stimme aktiv", android.widget.Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            CrashLogger.logError("DaLangApp", "PiperCrashGuard failed", e)
        }

        // Piper TTS wird NICHT beim App-Start initialisiert
        // Stattdessen: Lazy-Init beim ersten Sprachgebrauch in NavigationService
    }

    private fun logNativeSpeechErrors() = try {
        val process = ProcessBuilder("logcat", "-d", "-t", "400", "-v", "brief").redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().useLines { all ->
            all.filter { l -> NATIVE_SPEECH_TAGS.any { l.contains(it, ignoreCase = true) } }.toList().takeLast(40)
        }
        process.destroy()
        CrashLogger.log("PiperCrashGuard: Systemprotokoll zur Sprachbibliothek (${lines.size} Zeilen)")
        lines.forEach { CrashLogger.log("  $it") }
    } catch (e: Exception) {
        CrashLogger.logError("DaLangApp", "Systemprotokoll nicht lesbar", e)
    }

    private fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                // Fehler loggen
                CrashLogger.logCrash("FATAL", throwable)

                // CrashActivity starten um den Fehler anzuzeigen
                val intent = Intent(this, CrashActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    putExtra("error_message", throwable.message ?: "Unbekannter Fehler")
                    putExtra("error_class", throwable.javaClass.simpleName)
                    putExtra("stack_trace", throwable.stackTraceToString())
                }
                startActivity(intent)

                // Kurz warten damit Activity starten kann
                Thread.sleep(500)

            } catch (e: Exception) {
                // Falls alles fehlschlägt, default handler nutzen
            }

            // App beenden (aber CrashActivity bleibt offen)
            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(1)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NAVIGATION_CHANNEL_ID,
                "Navigation",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Navigationsanweisungen"
                setShowBadge(false)
            }

            val manager = getSystemService(NotificationManager::class.java)
            if (manager != null) {
                manager.createNotificationChannel(channel)
            } else {
                CrashLogger.logError("DaLangApp", "NotificationManager is null")
            }
        }
    }

    companion object {
        /** Kennungen, unter denen die Sprachbibliothek und der Lader des Systems ins Systemprotokoll schreiben. */
        private val NATIVE_SPEECH_TAGS = listOf("sherpa", "onnx", "espeak", "linker", "libc", "DEBUG")
        const val NAVIGATION_CHANNEL_ID = "dalang_navigation"
    }
}
