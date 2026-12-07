package com.example.speech

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.omnivoice.agent.service.WakeWordService
import com.omnivoice.agent.setup.DownloadCenter
import java.io.File
import java.util.Locale

/**
 * Two-Stage Offline Speech Engine for OmniVoice Local Agent:
 * - Stage 1 (WakeWordService): Always-on Vosk restricted grammar (`["ok", "ok omni", "okay", "[unk]"]`).
 * - Stage 2 (This class): Native Google Offline SpeechRecognizer (`EXTRA_LANGUAGE="en-IN"`,
 *   `EXTRA_PREFER_OFFLINE=true`, `EXTRA_PARTIAL_RESULTS=true`, 2500ms silence timeout) explicitly
 *   targeting Google's RecognitionService (so it never self-binds to OmniRecognitionService),
 *   with automatic fallback to downloaded Vosk free-form offline speech model.
 * - Crisp Android TextToSpeech with reliable main-thread callbacks.
 */
class SpeechManager(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (String) -> Unit,
    private val onListeningStateChanged: (Boolean) -> Unit,
    private val onRmsChanged: (Float) -> Unit = {},
    private val onError: (String) -> Unit
) {
    companion object {
        const val COMMAND_SILENCE_TIMEOUT_MS = 2_500L
        const val COMMAND_MIN_LENGTH_MS = 4_000L
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val voskSpeechService = VoskSpeechService(appContext)

    private var speechRecognizer: SpeechRecognizer? = null

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var currentLanguageCode = "en-IN"

    val isUsingOfflineVosk: Boolean
        get() = voskSpeechService.isModelAvailable()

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

    /**
     * Starts Stage 2 command capture.
     * When `preferGoogleOfflineStt = true` (default for WakeWord -> Command pipeline), uses Android's
     * native Google Offline SpeechRecognizer (`en-IN`, `EXTRA_PREFER_OFFLINE=true`, 2500ms silence
     * timeout) and falls back automatically to Vosk free-form if Google STT is unavailable.
     */
    fun startListening(
        languageCode: String = currentLanguageCode,
        playHapticCue: Boolean = true,
        preferGoogleOfflineStt: Boolean = true
    ) {
        currentLanguageCode = languageCode
        mainHandler.post {
            // Pause Stage 1 WakeWordService so AudioRecord is free for Stage 2 command capture
            WakeWordService.pauseForCommand(appContext)
            stopSpeaking()
            stopListeningInternal()

            if (playHapticCue) {
                HapticFeedback.buzzListening(appContext, playEarcon = false)
            }

            if (preferGoogleOfflineStt) {
                val startedGoogle = startGoogleOfflineCommandListening(languageCode)
                if (startedGoogle) return@post
            }

            val voskDir = DownloadCenter.getInstalledSpeechModelDir(appContext)
            if (voskDir != null) {
                startVoskOfflineListening(voskDir)
            } else if (!preferGoogleOfflineStt) {
                startGoogleOfflineCommandListening(languageCode)
            } else {
                onListeningStateChanged(false)
                onError("Offline Speech Recognition unavailable. Setup me Google Offline Pack ya Vosk model install karein.")
            }
        }
    }

    private fun findGoogleRecognitionComponent(): ComponentName? {
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val services = runCatching {
            appContext.packageManager.queryIntentServices(intent, 0)
        }.getOrDefault(emptyList())

        val preferredPackages = listOf(
            "com.google.android.tts",
            "com.google.android.googlequicksearchbox",
            "com.google.android.as"
        )
        for (pkg in preferredPackages) {
            val match = services.firstOrNull { it.serviceInfo?.packageName == pkg }
            if (match != null) {
                return ComponentName(match.serviceInfo.packageName, match.serviceInfo.name)
            }
        }
        // Any non-self RecognitionService
        val external = services.firstOrNull { it.serviceInfo?.packageName != appContext.packageName }
        return external?.let { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
    }

    private fun startGoogleOfflineCommandListening(languageCode: String): Boolean {
        val googleComponent = findGoogleRecognitionComponent()
        if (googleComponent == null && !SpeechRecognizer.isRecognitionAvailable(context)) {
            return false
        }

        val recognizer = try {
            if (googleComponent != null) {
                SpeechRecognizer.createSpeechRecognizer(context, googleComponent)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (_: Exception) {
            return false
        }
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
                // If Google offline pack isn't downloaded yet, seamlessly fall back to Vosk free-form if present
                val isPackMissing = error == SpeechRecognizer.ERROR_NETWORK ||
                    error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_SERVER ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                if (isPackMissing) {
                    val voskDir = DownloadCenter.getInstalledSpeechModelDir(appContext)
                    if (voskDir != null) {
                        stopListeningInternal()
                        startVoskOfflineListening(voskDir)
                        return
                    }
                }

                val message = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "Samajh nahi aaya, dubara boliye."
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Awaaz nahi sunai di. 'OK' bolein ya Mic tap karein."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission dijiye."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Google Offline Speech Pack install nahi hai. Setup tab me download karein."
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, COMMAND_SILENCE_TIMEOUT_MS)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                COMMAND_SILENCE_TIMEOUT_MS
            )
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, COMMAND_MIN_LENGTH_MS)
        }

        return try {
            recognizer.startListening(intent)
            true
        } catch (e: Exception) {
            onListeningStateChanged(false)
            false
        }
    }

    private fun startVoskOfflineListening(modelDir: File) {
        voskSpeechService.startListening(
            config = VoskListeningConfig(
                singleShotCommand = true,
                silenceTimeoutMs = COMMAND_SILENCE_TIMEOUT_MS,
                deliverCallbacksOnMainThread = true
            ),
            customModelDir = modelDir,
            listener = object : VoskSpeechListener {
                override fun onListeningStateChanged(isListening: Boolean) {
                    this@SpeechManager.onListeningStateChanged(isListening)
                }

                override fun onAudioLevelChanged(rmsDb: Float) {
                    this@SpeechManager.onRmsChanged(rmsDb)
                }

                override fun onPartialResult(text: String) {
                    this@SpeechManager.onPartialResult(text)
                }

                override fun onCommandRecognized(command: String) {
                    this@SpeechManager.onFinalResult(command)
                }

                override fun onTimeout(message: String) {
                    this@SpeechManager.onError(message)
                }

                override fun onError(message: String, cause: Throwable?) {
                    this@SpeechManager.onError(message)
                }
            }
        )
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

    private fun stopListeningInternal() {
        voskSpeechService.stopListening()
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
        voskSpeechService.release()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        isTtsReady = false
    }
}
