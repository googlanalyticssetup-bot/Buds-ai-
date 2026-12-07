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
import java.util.Locale

/**
 * Low-RAM wrapper around Android's native SpeechRecognizer (en-IN / hi-IN)
 * and TextToSpeech with reliable main-thread callbacks for the Safety Gate loop.
 */
class SpeechManager(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (String) -> Unit,
    private val onListeningStateChanged: (Boolean) -> Unit,
    private val onRmsChanged: (Float) -> Unit = {},
    private val onError: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var currentLanguageCode = "en-IN"

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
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

    fun startListening(languageCode: String = currentLanguageCode) {
        currentLanguageCode = languageCode
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Google Speech Recognition is not available on this device.")
                return@post
            }

            stopListeningInternal()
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
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error."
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
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        isTtsReady = false
    }
}
