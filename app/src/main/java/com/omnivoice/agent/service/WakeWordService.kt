package com.omnivoice.agent.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.speech.HapticFeedback
import com.example.ui.VoiceOverlayActivity
import com.omnivoice.agent.setup.DownloadCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.util.Locale

data class WakeWordUiState(
    val isRunning: Boolean = false,
    val isListening: Boolean = false,
    val isPausedForCommand: Boolean = false,
    val lastDetectedPhrase: String = "",
    val statusText: String = "Always-on 'OK' wake-word OFF"
)

/**
 * Two-Stage Always-On "OK" Wake-Word Foreground Service (`FOREGROUND_SERVICE_TYPE_MICROPHONE`).
 *
 * Stage 1 (This Service):
 * - Runs lightweight Vosk Android SDK in restricted grammar mode:
 *   `["ok", "ok omni", "okay", "[unk]"]`
 * - Zero beeps, minimal CPU/RAM on 2-3 GB RAM Android phones.
 * - On detecting "ok" / "ok omni" / "okay":
 *   1. Immediately pauses Vosk SpeechService to free the microphone cleanly.
 *   2. Fires 1 crisp 50ms haptic pulse (silent, zero beep).
 *   3. Launches Stage 2 (`VoiceOverlayActivity` with Google Offline SpeechRecognizer).
 * - Automatically resumes Stage 1 when `resumeAfterCommand()` is called after Stage 2 finishes/times out.
 */
class WakeWordService : Service() {

    companion object {
        const val WAKE_GRAMMAR_JSON = """["ok", "ok omni", "okay", "[unk]"]"""

        private const val CHANNEL_ID = "omnivoice_wakeword_channel"
        private const val NOTIFICATION_ID = 4201
        private const val WAKE_COOLDOWN_MS = 1_800L

        const val ACTION_START = "com.omnivoice.agent.action.WAKE_START"
        const val ACTION_STOP = "com.omnivoice.agent.action.WAKE_STOP"
        const val ACTION_PAUSE_FOR_COMMAND = "com.omnivoice.agent.action.WAKE_PAUSE"
        const val ACTION_RESUME_AFTER_COMMAND = "com.omnivoice.agent.action.WAKE_RESUME"

        private val _state = MutableStateFlow(WakeWordUiState())
        val state: StateFlow<WakeWordUiState> = _state.asStateFlow()

        @Volatile
        private var instance: WakeWordService? = null

        fun start(context: Context): Boolean {
            val appCtx = context.applicationContext
            val hasMic = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                _state.value = WakeWordUiState(
                    isRunning = false,
                    statusText = "Microphone permission required for 'OK' wake-word."
                )
                return false
            }
            if (DownloadCenter.getInstalledSpeechModelDir(appCtx) == null) {
                _state.value = WakeWordUiState(
                    isRunning = false,
                    statusText = "Download Vosk Speech Pack (~42 MB) first to enable 'OK' wake-word."
                )
                return false
            }

            val intent = Intent(appCtx, WakeWordService::class.java).apply {
                action = ACTION_START
            }
            return runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, WakeWordService::class.java))
            }
            _state.value = WakeWordUiState(
                isRunning = false,
                isListening = false,
                isPausedForCommand = false,
                statusText = "Always-on 'OK' wake-word OFF"
            )
        }

        fun pauseForCommand(context: Context) {
            val svc = instance
            if (svc != null) {
                svc.pauseVoskForStage2()
            } else if (_state.value.isRunning) {
                runCatching {
                    context.applicationContext.startService(
                        Intent(context.applicationContext, WakeWordService::class.java).apply {
                            action = ACTION_PAUSE_FOR_COMMAND
                        }
                    )
                }
            }
        }

        fun resumeAfterCommand(context: Context, delayMs: Long = 350L) {
            val svc = instance
            if (svc != null) {
                svc.resumeVoskAfterStage2(delayMs)
            } else if (_state.value.isRunning) {
                runCatching {
                    context.applicationContext.startService(
                        Intent(context.applicationContext, WakeWordService::class.java).apply {
                            action = ACTION_RESUME_AFTER_COMMAND
                        }
                    )
                }
            }
        }

        /**
         * Pure wake-word parser for Vosk restricted-grammar JSON (`{"partial":"..."}` or `{"text":"..."}`).
         * Ignores `"[unk]"` and unrelated words.
         */
        fun detectWakeWord(hypothesisJson: String?): String? {
            if (hypothesisJson.isNullOrBlank()) return null
            val raw = runCatching {
                val obj = JSONObject(hypothesisJson)
                obj.optString("text", "").ifBlank { obj.optString("partial", "") }
            }.getOrElse {
                val fieldMatch = Regex(""""(?:text|partial)"\s*:\s*"([^"]*)"""").find(hypothesisJson)
                fieldMatch?.groupValues?.getOrNull(1) ?: hypothesisJson
            }

            val cleaned = raw
                .lowercase(Locale.ROOT)
                .replace("[unk]", " ")
                .replace(Regex("[^a-z\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

            if (cleaned.isEmpty()) return null
            val tokens = cleaned.split(" ")
            return when {
                cleaned == "ok omni" || cleaned.endsWith("ok omni") || cleaned.contains("ok omni") -> "ok omni"
                tokens.any { it == "ok" || it == "okay" } -> tokens.first { it == "ok" || it == "okay" }
                else -> null
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var voskModel: Model? = null
    private var voskModelPath: String? = null
    private var speechService: SpeechService? = null
    private var startListeningJob: Job? = null
    private var resumeJob: Job? = null
    @Volatile
    private var lastTriggerMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVoskRecognizer()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PAUSE_FOR_COMMAND -> {
                pauseVoskForStage2()
                return START_STICKY
            }

            ACTION_RESUME_AFTER_COMMAND -> {
                resumeVoskAfterStage2(delayMs = 350L)
                return START_STICKY
            }

            else -> {
                if (!promoteToMicrophoneForeground("Listening silently for 'OK' / 'OK Omni'")) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startVoskWakeWordListening()
                return START_STICKY
            }
        }
    }

    private fun promoteToMicrophoneForeground(statusLine: String): Boolean {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            _state.value = WakeWordUiState(
                isRunning = false,
                statusText = "Microphone permission missing for wake-word service."
            )
            return false
        }

        val notification = buildNotification(statusLine)
        return runCatching {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
            true
        }.getOrElse {
            _state.value = WakeWordUiState(
                isRunning = false,
                statusText = "Unable to start microphone foreground service."
            )
            false
        }
    }

    private fun startVoskWakeWordListening() {
        resumeJob?.cancel()
        startListeningJob?.cancel()

        val modelDir = DownloadCenter.getInstalledSpeechModelDir(applicationContext)
        if (modelDir == null) {
            _state.value = WakeWordUiState(
                isRunning = false,
                isListening = false,
                statusText = "Vosk speech pack not installed. Download it in Setup Center."
            )
            stopForegroundCompat()
            stopSelf()
            return
        }

        _state.update {
            it.copy(
                isRunning = true,
                isPausedForCommand = false,
                statusText = "Loading offline 'OK' wake-word listener…"
            )
        }

        startListeningJob = serviceScope.launch {
            stopVoskRecognizer()
            try {
                val model = loadOrReuseModel(modelDir)
                val recognizer = Recognizer(model, 16000.0f, WAKE_GRAMMAR_JSON)
                val vosk = SpeechService(recognizer, 16000.0f)
                speechService = vosk

                val started = vosk.startListening(object : VoskRecognitionListener {
                    override fun onPartialResult(hypothesis: String?) {
                        handleWakeHypothesis(hypothesis)
                    }

                    override fun onResult(hypothesis: String?) {
                        handleWakeHypothesis(hypothesis)
                    }

                    override fun onFinalResult(hypothesis: String?) {
                        handleWakeHypothesis(hypothesis)
                    }

                    override fun onError(exception: Exception?) {
                        _state.update {
                            it.copy(
                                isListening = false,
                                statusText = "Wake-word mic paused (${exception?.localizedMessage ?: "busy"}). Retrying…"
                            )
                        }
                        if (!_state.value.isPausedForCommand) {
                            resumeVoskAfterStage2(delayMs = 1_500L)
                        }
                    }

                    override fun onTimeout() {
                        if (!_state.value.isPausedForCommand) {
                            resumeVoskAfterStage2(delayMs = 250L)
                        }
                    }
                })

                if (started) {
                    _state.update {
                        it.copy(
                            isRunning = true,
                            isListening = true,
                            isPausedForCommand = false,
                            statusText = "Always-on: Say \"OK\" or \"OK Omni\" hands-free"
                        )
                    }
                    updateNotification("Listening silently for \"OK\" / \"OK Omni\"")
                } else {
                    _state.update {
                        it.copy(
                            isRunning = true,
                            isListening = false,
                            statusText = "Mic busy — waiting to resume 'OK' wake-word…"
                        )
                    }
                    resumeVoskAfterStage2(delayMs = 1_500L)
                }
            } catch (t: Throwable) {
                _state.value = WakeWordUiState(
                    isRunning = false,
                    isListening = false,
                    statusText = "Wake-word init error: ${t.localizedMessage ?: "model error"}"
                )
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun handleWakeHypothesis(hypothesis: String?) {
        if (_state.value.isPausedForCommand) return
        val matched = detectWakeWord(hypothesis) ?: return
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < WAKE_COOLDOWN_MS) return
        lastTriggerMs = now

        // Stage 1 -> Stage 2 Handoff:
        // 1. Immediately pause Vosk recognizer to release AudioRecord cleanly
        pauseVoskForStage2(detectedPhrase = matched)

        // 2. Single 50ms silent haptic vibration (zero beeps)
        HapticFeedback.buzzWakeWord(applicationContext)

        // 3. Launch Stage 2: VoiceOverlayActivity with Google Offline SpeechRecognizer
        mainHandler.post {
            val launchIntent = Intent(applicationContext, VoiceOverlayActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, true)
                putExtra(VoiceOverlayActivity.EXTRA_USE_GOOGLE_OFFLINE_STT, true)
                putExtra(VoiceOverlayActivity.EXTRA_FROM_WAKE_WORD, true)
            }
            runCatching { startActivity(launchIntent) }
        }
    }

    internal fun pauseVoskForStage2(detectedPhrase: String = "") {
        resumeJob?.cancel()
        startListeningJob?.cancel()
        stopVoskRecognizer()
        _state.update {
            it.copy(
                isRunning = true,
                isListening = false,
                isPausedForCommand = true,
                lastDetectedPhrase = detectedPhrase.ifBlank { it.lastDetectedPhrase },
                statusText = if (detectedPhrase.isNotBlank()) {
                    "Wake-word \"$detectedPhrase\" detected -> Google Offline STT active"
                } else {
                    "Paused while capturing command…"
                }
            )
        }
        updateNotification("Capturing voice command (Stage 2)…")
    }

    internal fun resumeVoskAfterStage2(delayMs: Long = 350L) {
        if (!_state.value.isRunning) return
        resumeJob?.cancel()
        resumeJob = serviceScope.launch {
            delay(delayMs)
            startVoskWakeWordListening()
        }
    }

    @Synchronized
    private fun loadOrReuseModel(modelDir: File): Model {
        val current = voskModel
        if (current != null && voskModelPath == modelDir.absolutePath) {
            return current
        }
        runCatching { current?.close() }
        val loaded = Model(modelDir.absolutePath)
        voskModel = loaded
        voskModelPath = modelDir.absolutePath
        return loaded
    }

    private fun stopVoskRecognizer() {
        runCatching {
            speechService?.stop()
            speechService?.shutdown()
        }
        speechService = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "OmniVoice Wake-Word Listener",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Silent always-on 'OK' wake-word detection for hands-free control."
                    setSound(null, null)
                    enableVibration(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, WakeWordService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("OmniVoice \"OK\" Wake-Word Active")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Turn Off", stopIntent)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(statusText)) }
    }

    private fun stopForegroundCompat() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onDestroy() {
        instance = null
        resumeJob?.cancel()
        startListeningJob?.cancel()
        stopVoskRecognizer()
        runCatching { voskModel?.close() }
        voskModel = null
        voskModelPath = null
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        _state.value = WakeWordUiState(
            isRunning = false,
            isListening = false,
            isPausedForCommand = false,
            statusText = "Always-on 'OK' wake-word OFF"
        )
        super.onDestroy()
    }
}
