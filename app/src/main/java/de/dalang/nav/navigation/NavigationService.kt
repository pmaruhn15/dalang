package de.dalang.nav.navigation

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import de.dalang.nav.MainActivity
import de.dalang.nav.R
import de.dalang.nav.settings.SettingsRepository
import de.dalang.nav.tts.PiperTts
import de.dalang.nav.util.CrashLogger
import de.dalang.nav.util.TripRecorder
import kotlinx.coroutines.*
import java.util.Locale

class NavigationService : Service(), TextToSpeech.OnInitListener {

    private val binder = LocalBinder()

    // Piper TTS - Lazy Init beim ersten Sprachgebrauch
    private var piperTts: PiperTts? = null
    private var isPiperReady = false
    private var piperInitStarted = false
    @Volatile private var piperInitDone = false
    // Ansagen während der ~2 s Piper-Init: warten statt Roboterstimme
    private val pendingSpeech = mutableListOf<String>()

    // Android TTS (wird sofort verwendet, bis Piper bereit)
    private var androidTts: TextToSpeech? = null
    private var isAndroidTtsReady = false
    // Die Engine meldet sich erst kurz nach dem Start des Dienstes: Ansagen bis dahin warten ([pendingSpeech])
    @Volatile private var androidTtsInitDone = false
    private var androidTtsSpoke = false
    // Andere Wiedergabe (Musik, Hörbuch) wird für die Dauer der Ansagen leiser bzw. pausiert — wie bei der Piper-Stimme
    private val speechAttributes = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val duckOthers = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(speechAttributes)
        .build()

    /**
     * Nach jeder beendeten Ansage: die andere Wiedergabe wieder freigeben, sobald nichts mehr gesprochen wird oder
     * wartet. Meldet die Engine das Ende, bevor ihre Warteschlange leer ist, entscheidet die Nachprüfung kurz danach —
     * eine noch laufende Ansage meldet ihr eigenes Ende.
     */
    private fun androidUtteranceEnded() {
        serviceScope.launch {
            if (androidTts?.isSpeaking == true) kotlinx.coroutines.delay(2_000)
            if (androidTts?.isSpeaking != true) {
                (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).abandonAudioFocusRequest(duckOthers)
            }
        }
    }

    var voiceEnabled = true

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    inner class LocalBinder : Binder() {
        fun getService(): NavigationService = this@NavigationService
    }

    override fun onCreate() {
        super.onCreate()
        CrashLogger.log("NavigationService onCreate")

        // Android TTS sofort initialisieren (schnell, blockiert nicht)
        try {
            androidTts = TextToSpeech(this, this)
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "Android TTS init failed", e)
        }

        // Piper TTS wird NICHT hier initialisiert - erst bei erstem Sprachgebrauch
        CrashLogger.log("NavigationService: Piper TTS will be initialized lazily on first speak")
    }

    /**
     * Startet Piper TTS Initialisierung im Hintergrund.
     * Wird beim ersten speak() aufgerufen.
     */
    private fun startPiperInitialization() {
        if (piperInitStarted) return
        piperInitStarted = true

        // Prüfe ob Piper TTS in Einstellungen aktiviert ist
        val settings = SettingsRepository(this)
        if (!settings.piperTtsEnabled) {
            CrashLogger.log("NavigationService: Piper TTS disabled in settings, using Android TTS only")
            piperInitDone = true  // sonst puffert speak() für immer
            return
        }

        serviceScope.launch {
            try {
                CrashLogger.log("NavigationService: Starting lazy Piper TTS init...")
                val piper = PiperTts(this@NavigationService)
                val success = piper.initialize()

                if (success) {
                    piperTts = piper
                    isPiperReady = true
                    CrashLogger.log("NavigationService: Piper TTS ready (lazy init)")
                } else {
                    CrashLogger.log("NavigationService: Piper TTS init failed, staying with Android TTS")
                }
            } catch (e: Exception) {
                CrashLogger.logError("NavigationService", "Piper TTS lazy init failed", e)
            } finally {
                flushPendingSpeech()
            }
        }
        // Hängt die Init, nach 6 s auf Android TTS ausweichen
        serviceScope.launch {
            kotlinx.coroutines.delay(6_000)
            if (!piperInitDone) {
                CrashLogger.log("NavigationService: Piper init >6s, flushing pending speech to Android TTS")
                flushPendingSpeech()
            }
        }
    }

    private fun flushPendingSpeech() {
        val texts = synchronized(pendingSpeech) {
            piperInitDone = true
            pendingSpeech.toList().also { pendingSpeech.clear() }
        }
        texts.forEach { speak(it, replay = true) }
    }

    /** true = Text gepuffert, weil Piper gerade initialisiert. */
    private fun bufferWhilePiperInits(text: String): Boolean = synchronized(pendingSpeech) {
        if (piperInitStarted && !piperInitDone && !isPiperReady) {
            pendingSpeech.add(text); true
        } else false
    }

    override fun onBind(intent: Intent?): IBinder {
        CrashLogger.log("NavigationService onBind")
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CrashLogger.log("NavigationService onStartCommand: ${intent?.action}")
        try {
            when (intent?.action) {
                ACTION_START -> {
                    startForegroundNavigation(intent.getStringExtra(EXTRA_TITLE))
                    holdWakeLock(intent.getBooleanExtra(EXTRA_WAKE_LOCK, false))
                }
                ACTION_STOP -> {
                    holdWakeLock(false)
                    // Der Dienst bleibt ans ViewModel gebunden und lebt nach stopSelf() weiter — samt Vordergrund-Status und
                    // Benachrichtigung. Deshalb ausdrücklich wegnehmen; der nächste ACTION_START baut sie neu auf.
                    foreground = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                null -> {
                    // Service wurde vom System neu gestartet - stoppen um Crash-Loop zu vermeiden
                    CrashLogger.log("NavigationService: Restarted by system with null intent, stopping")
                    stopSelf()
                }
            }
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "onStartCommand failed", e)
        }
        return START_NOT_STICKY
    }

    override fun onInit(status: Int) {
        CrashLogger.log("NavigationService Android TTS onInit: status=$status")
        try {
            if (status == TextToSpeech.SUCCESS) {
                val result = androidTts?.setLanguage(Locale.GERMAN)
                isAndroidTtsReady = result != TextToSpeech.LANG_MISSING_DATA &&
                        result != TextToSpeech.LANG_NOT_SUPPORTED

                androidTts?.setSpeechRate(1.0f)
                androidTts?.setPitch(1.0f)
                // Die Engine spricht in ihrem eigenen Prozess: ohne Rückmeldung bliebe ein Fehler dort unsichtbar
                androidTts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (!androidTtsSpoke) { androidTtsSpoke = true; CrashLogger.log("Android TTS: erste Ansage läuft") }
                    }
                    override fun onDone(utteranceId: String?) = androidUtteranceEnded()
                    override fun onStop(utteranceId: String?, interrupted: Boolean) = androidUtteranceEnded()
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        CrashLogger.logError("NavigationService", "Android TTS: Ansage fehlgeschlagen")
                        androidUtteranceEnded()
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        CrashLogger.logError("NavigationService", "Android TTS: Ansage fehlgeschlagen (Fehler $errorCode)")
                        androidUtteranceEnded()
                    }
                })
                androidTts?.setAudioAttributes(speechAttributes)

                CrashLogger.log("Android TTS ready: $isAndroidTtsReady (Engine ${androidTts?.defaultEngine}, Sprache $result, " +
                    "Stimme ${try { androidTts?.voice?.name } catch (e: Exception) { null }})")
            } else {
                CrashLogger.logError("NavigationService", "Android TTS init failed with status: $status")
            }
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "Android TTS configuration failed", e)
        }
        androidTtsInitDone = true
        // was vor der Rückmeldung der Engine angesagt werden sollte
        val waiting = synchronized(pendingSpeech) { if (piperInitDone) pendingSpeech.toList().also { pendingSpeech.clear() } else emptyList() }
        waiting.forEach { speak(it, replay = true) }
    }

    /** Ansage an die Android-Engine; false = sie ist noch nicht so weit (Text wartet) oder gar nicht nutzbar. */
    private fun speakAndroid(text: String, queueMode: Int): Boolean {
        if (!androidTtsInitDone && androidTts != null) {
            synchronized(pendingSpeech) { pendingSpeech.add(text) }
            return false
        }
        if (!isAndroidTtsReady) {
            CrashLogger.logError("NavigationService", "Keine Sprach-Engine bereit, Ansage entfällt")
            return false
        }
        val audio = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        audio.requestAudioFocus(duckOthers)
        // der Ruf zum Fahrtbeginn am Ende einer Ansage wird höher und etwas langsamer gesprochen
        val (spoken, call) = splitStartCall(text)
        var r = if (spoken.isBlank()) TextToSpeech.SUCCESS else androidTts?.speak(spoken, queueMode, null, text.hashCode().toString())
        if (call != null && r == TextToSpeech.SUCCESS) {
            androidTts?.setPitch(1.3f)
            androidTts?.setSpeechRate(0.9f)
            r = androidTts?.speak(call, if (spoken.isBlank()) queueMode else TextToSpeech.QUEUE_ADD, null, call.hashCode().toString())
            androidTts?.setPitch(1.0f)
            androidTts?.setSpeechRate(1.0f)
        }
        if (r != TextToSpeech.SUCCESS) {
            CrashLogger.logError("NavigationService", "Android TTS nimmt die Ansage nicht an (Ergebnis $r)")
            androidUtteranceEnded()
        }
        return r == TextToSpeech.SUCCESS
    }

    fun speak(text: String, replay: Boolean = false) {
        TripRecorder.event("speak", text, mapOf("mode" to "speak", "voice" to voiceEnabled, "replay" to replay))
        if (!voiceEnabled) return

        // Piper TTS lazy init beim ersten Sprachgebrauch starten
        if (!piperInitStarted) {
            startPiperInitialization()
        }

        if (bufferWhilePiperInits(text)) return

        try {
            if (isPiperReady && piperTts != null) {
                // Piper TTS verwenden (hochwertige Stimme)
                piperTts?.speak(text)
                de.dalang.nav.util.TripRecorder.recordTtsEngine("piper")
            } else if (speakAndroid(text, TextToSpeech.QUEUE_ADD)) {
                // Android TTS verwenden (bis Piper bereit)
                de.dalang.nav.util.TripRecorder.recordTtsEngine("android")
            }
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "speak failed", e)
        }
    }

    fun speakNow(text: String) {
        TripRecorder.event("speak", text, mapOf("mode" to "speakNow", "voice" to voiceEnabled, "replay" to false))
        if (!voiceEnabled) return

        // Piper TTS lazy init beim ersten Sprachgebrauch starten
        if (!piperInitStarted) {
            startPiperInitialization()
        }

        if (bufferWhilePiperInits(text)) return

        try {
            if (isPiperReady && piperTts != null) {
                piperTts?.speakNow(text)
                de.dalang.nav.util.TripRecorder.recordTtsEngine("piper")
            } else if (speakAndroid(text, TextToSpeech.QUEUE_FLUSH)) {
                de.dalang.nav.util.TripRecorder.recordTtsEngine("android")
            }
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "speakNow failed", e)
        }
    }

    /**
     * ÖPNV-Begleitung: CPU wach halten, solange sie läuft. Ohne das schläft das Gerät bei ausgeschaltetem Bildschirm
     * ein, sobald keine GPS-Fixes mehr kommen (U-Bahn, Tunnel): der Vordergrund-Dienst hält nur den Prozess am Leben,
     * nicht die CPU — der Sekundentakt (Ausstiegs-Ansage nach Fahrplan), die Live-Auffrischung und die Benachrichtigung
     * blieben stehen. Ein Vordergrund-Dienst darf auch im Doze-Modus einen Wake-Lock halten und ins Netz.
     * Auto/Rad/Fuß halten keinen (unverändert): dort kommt jede Sekunde ein Fix.
     */
    private var wakeLock: PowerManager.WakeLock? = null

    /** Zwischen ACTION_START und ACTION_STOP: nur dann darf [updateNotification] die Benachrichtigung anfassen. */
    @Volatile private var foreground = false

    private fun holdWakeLock(hold: Boolean) {
        try {
            if (hold) {
                val lock = wakeLock ?: (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dalang:transit").apply { setReferenceCounted(false) }.also { wakeLock = it }
                lock.acquire(WAKE_LOCK_MAX_MS)  // Obergrenze, falls das Ende nie ankommt
            } else wakeLock?.takeIf { it.isHeld }?.release()
            CrashLogger.log("NavigationService: Wake-Lock ${if (wakeLock?.isHeld == true) "gehalten" else "frei"}")
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "Wake-Lock fehlgeschlagen", e)
        }
    }

    /** @param title erste Zeile der Benachrichtigung bis zum ersten [updateNotification] (ÖPNV: „ÖPNV-Begleitung“). */
    private fun startForegroundNavigation(title: String? = null) {
        CrashLogger.log("startForegroundNavigation")
        try {
            val notification = createNotification(title ?: "Navigation aktiv", "")
            startForeground(NOTIFICATION_ID, notification)
            foreground = true
            // Piper schon bei Navigationsstart laden (Speicherprofil wie bei Lazy Init während
            // der Navigation), damit die erste Ansage nicht mit der Android-Stimme kommt.
            startPiperInitialization()
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "startForeground failed", e)
        }
    }

    /** @return false = nicht angezeigt (Dienst noch nicht bzw. nicht mehr im Vordergrund) — wer mag, versucht es später wieder */
    fun updateNotification(instruction: String, distance: String): Boolean {
        // nach dem Ende nichts mehr anzeigen: notify() legte sonst eine Benachrichtigung an, die niemand mehr wegnimmt
        if (!foreground) return false
        try {
            val notification = createNotification(instruction, distance)
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, notification)
                return true
            } else {
                CrashLogger.logError("NavigationService", "NotificationManager is null")
            }
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "updateNotification failed", e)
        }
        return false
    }

    private fun createNotification(title: String, content: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NAVIGATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .build()
    }

    override fun onDestroy() {
        CrashLogger.log("NavigationService onDestroy")
        holdWakeLock(false)

        // Piper TTS beenden
        try {
            piperTts?.shutdown()
            piperTts = null
            isPiperReady = false
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "Piper TTS shutdown failed", e)
        }

        // Android TTS beenden
        try {
            androidTts?.stop()
            androidTts?.shutdown()
        } catch (e: Exception) {
            CrashLogger.logError("NavigationService", "Android TTS shutdown failed", e)
        }

        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "de.dalang.nav.START_NAVIGATION"
        const val ACTION_STOP = "de.dalang.nav.STOP_NAVIGATION"
        const val EXTRA_TITLE = "title"
        /** ACTION_START: CPU wach halten bis ACTION_STOP (ÖPNV-Begleitung). */
        const val EXTRA_WAKE_LOCK = "wakeLock"
        /** Länger dauert keine Begleitung; danach gibt das System den Wake-Lock von selbst frei. */
        const val WAKE_LOCK_MAX_MS = 6 * 60 * 60 * 1000L
        const val NOTIFICATION_ID = 1
        const val NAVIGATION_CHANNEL_ID = "dalang_navigation"
    }
}
