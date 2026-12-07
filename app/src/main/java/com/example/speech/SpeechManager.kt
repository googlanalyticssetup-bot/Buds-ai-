package com.example.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.setup.DownloadCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.util.Locale

/**
 * 100% Offline-First Speech Engine for OmniVoice Local Super-Agent:
 * 1. Primary (when downloaded): Lightweight Vosk Hindi/Hinglish/English on-device model (~42 MB)
 *    running in filesDir/speech_model/ with zero internet dependency.
 * 2. Fallback: Native Android SpeechRecognizer with EXTRA_PREFER_OFFLINE = true.
 * 3. Crisp Android TextToSpeech with reliable main-thread callbacks for Safety Gate & Hands-Free Alexa mode.
 */
class SpeechManager(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (String) -> Unit,
    private val onListeningStateChanged: (Boolean) -> Unit,
    private val onRmsChanged: (Float) -> Unit = {},
    private val onError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var speechRecognizer: SpeechRecognizer? = null
    private var voskModel: Model? = null
    private var voskModelPath: String? = null
    private var voskService: SpeechService? = null
    private var voskRmsPulseJob: Job? = null
    private var voskLoadJob: Job? = null

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var currentLanguageCode = "en-IN"

    val isUsingOfflineVosk: Boolean
        get() = DownloadCenter.getInstalledSpeechModelDir(appContext) != null

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                applyTtsLocale(currentLanguageCode)
            }
        }
    }

    fun setLanguage(languageCode: String) {
        currentLanguageCode = languageCode
        if (isTtsReady) {
            applyTtsLocale(languageCode)
        }
    }

    private fun applyTtsLocale(languageCode: String) {
        val locale = if (languageCode.startsWith("hi")) {
            Locale("hi", "IN")
        } else {
            Locale("en", "IN")
        }
        val result = tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        isTtsReady = result != TextToSpeech.LANG_MISSING_DATA &&
            result != TextToSpeech.LANG_NOT_SUPPORTED
        if (!isTtsReady) {
            val fallback = tts?.setLanguage(Locale.US) ?: TextToSpeech.LANG_NOT_SUPPORTED
            isTtsReady = fallback != TextToSpeech.LANG_MISSING_DATA &&
                fallback != TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    fun startListening(languageCode: String = currentLanguageCode, playHapticCue: Boolean = true) {
        currentLanguageCode = languageCode
        mainHandler.post {
            stopSpeaking()
            stopListeningInternal()

            if (playHapticCue) {
                HapticFeedback.buzzListening(appContext)
            }

            // Prefer unpacked Vosk model when downloaded for 100% offline Hinglish/Hindi recognition
            val voskDir = DownloadCenter.getInstalledSpeechModelDir(appContext)
            if (voskDir != null) {
                startVoskOfflineListening(voskDir)
                return@post
            }

            // Fallback: Android SpeechRecognizer with EXTRA_PREFER_OFFLINE = true
            startAndroidOfflineFallbackListening(languageCode)
        }
    }

    private fun startVoskOfflineListening(modelDir: File) {
        voskLoadJob?.cancel()
        onListeningStateChanged(true)
        voskLoadJob = ioScope.launch {
            try {
                val model = synchronized(this@SpeechManager) {
                    if (voskModel == null || voskModelPath != modelDir.absolutePath) {
                        runCatching { voskModel?.close() }
                        voskModel = Model(modelDir.absolutePath)
                        voskModelPath = modelDir.absolutePath
                    }
                    voskModel!!
                }
                val recognizer = Recognizer(model, 16000.0f)
                val service = SpeechService(recognizer, 16000.0f)
                voskService = service

                // Lightweight synthetic level pulse when Vosk partial transcripts arrive
                var lastPartialLen = 0
                startVoskWaveformPulse()

                service.startListening(object : VoskRecognitionListener {
                    override fun onPartialResult(hypothesis: String?) {
                        val partial = extractVoskField(hypothesis, "partial")
                        if (partial.isNotBlank()) {
                            val delta = (partial.length - lastPartialLen).coerceAtLeast(1)
                            lastPartialLen = partial.length
                            mainHandler.post {
                                onRmsChanged((4f + delta * 1.4f).coerceIn(2f, 11f))
                                this@SpeechManager.onPartialResult(partial)
                            }
                        }
                    }

                    override fun onResult(hypothesis: String?) {
                        val text = extractVoskField(hypothesis, "text")
                        if (text.isNotBlank()) {
                            mainHandler.post {
                                stopVoskInternal()
                                onListeningStateChanged(false)
                                this@SpeechManager.onFinalResult(text)
                            }
                        }
                    }

                    override fun onFinalResult(hypothesis: String?) {
                        val text = extractVoskField(hypothesis, "text")
                        mainHandler.post {
                            stopVoskInternal()
                            onListeningStateChanged(false)
                            if (text.isNotBlank()) {
                                this@SpeechManager.onFinalResult(text)
                            } else {
                                this@SpeechManager.onError("Samajh nahi aaya, dubara boliye.")
                            }
                        }
                    }

                    override fun onError(exception: Exception?) {
                        mainHandler.post {
                            stopVoskInternal()
                            // Seamlessly fall back to Android offline SpeechRecognizer if Vosk mic fails
                            startAndroidOfflineFallbackListening(currentLanguageCode)
                        }
                    }

                    override fun onTimeout() {
                        mainHandler.post {
                            stopVoskInternal()
                            onListeningStateChanged(false)
                            this@SpeechManager.onError("Awaaz nahi sunai di. Mic tap karein.")
                        }
                    }
                })
            } catch (_: Throwable) {
                mainHandler.post {
                    stopVoskInternal()
                    startAndroidOfflineFallbackListening(currentLanguageCode)
                }
            }
        }
    }

    private fun startVoskWaveformPulse() {
        voskRmsPulseJob?.cancel()
        voskRmsPulseJob = ioScope.launch {
            var tick = 0
            while (isActive && voskService != null) {
                val base = 1.6f + ((tick % 5) * 0.6f)
                mainHandler.post { onRmsChanged(base) }
                tick++
                delay(180L)
            }
        }
    }

    private fun extractVoskField(jsonRaw: String?, field: String): String {
        if (jsonRaw.isNullOrBlank()) return ""
        return runCatching {
            JSONObject(jsonRaw).optString(field, "").trim()
        }.getOrDefault("")
    }

    private fun startAndroidOfflineFallbackListening(languageCode: String) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onListeningStateChanged(false)
            onError("Offline Speech Recognition unavailable. Setup me Vosk Speech Pack download karein.")
            return
        }

        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                this@SpeechManager.onListeningStateChanged(true)
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                this@SpeechManager.onRmsChanged(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                this@SpeechManager.onListeningStateChanged(false)
            }

            override fun onError(error: Int) {
                this@SpeechManager.onListeningStateChanged(false)
                val message = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "Samajh nahi aaya, dubara boliye."
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Awaaz nahi sunai di. Mic tap karein."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission dijiye."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Offline speech pack install nahi hai. Setup tab se Vosk pack download karein."
                    SpeechRecognizer.ERROR_AUDIO -> "Audio recording issue."
                    else -> "Speech recognizer error ($error)."
                }
                this@SpeechManager.onError(message)
            }

            override fun onResults(results: Bundle?) {
                this@SpeechManager.onListeningStateChanged(false)
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotBlank()) {
                    this@SpeechManager.onFinalResult(text)
                } else {
                    this@SpeechManager.onError("Samajh nahi aaya, dubara boliye.")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    this@SpeechManager.onPartialResult(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageCode)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            onListeningStateChanged(false)
            onError(e.localizedMessage ?: "Unable to start microphone.")
        }
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        if (!isTtsReady || text.isBlank()) {
            mainHandler.post { onDone?.invoke() }
            return
        }
        val utteranceId = "omni_tts_${System.currentTimeMillis()}"
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId) {
                    mainHandler.post { onDone?.invoke() }
                }
            }

            override fun onError(id: String?, errorCode: Int) {
                if (id == utteranceId) {
                    mainHandler.post { onDone?.invoke() }
                }
            }

            override fun onDone(id: String?) {
                if (id == utteranceId) {
                    mainHandler.post { onDone?.invoke() }
                }
            }
        })
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    fun stopListening() {
        mainHandler.post { stopListeningInternal() }
    }

    private fun stopVoskInternal() {
        voskLoadJob?.cancel()
        voskLoadJob = null
        voskRmsPulseJob?.cancel()
        voskRmsPulseJob = null
        runCatching {
            voskService?.stop()
            voskService?.shutdown()
        }
        voskService = null
    }

    private fun stopListeningInternal() {
        stopVoskInternal()
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
        onListeningStateChanged(false)
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        stopListeningInternal()
        runCatching { voskModel?.close() }
        voskModel = null
        voskModelPath = null
        ioScope.cancel()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        isTtsReady = false
    }
}
