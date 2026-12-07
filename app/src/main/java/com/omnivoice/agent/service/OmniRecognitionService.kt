package com.omnivoice.agent.service

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.example.speech.VoskListeningConfig
import com.example.speech.VoskSpeechListener
import com.example.speech.VoskSpeechService
import com.omnivoice.agent.setup.DownloadCenter

/**
 * Registers OmniVoice Local Agent as a complete Android Speech RecognitionService.
 * Required alongside VoiceInteractionService + VoiceInteractionSessionService in
 * res/xml/voice_interaction_service.xml so Android 10-15 lists OmniVoice cleanly
 * under Settings -> Default Digital Assistant and grants RoleManager.ROLE_ASSISTANT.
 *
 * Delegates offline model initialization, 16 kHz PCM stream processing, and recognition events
 * to [VoskSpeechService] with zero cloud dependency.
 */
class OmniRecognitionService : RecognitionService() {

    private val voskSpeechService by lazy { VoskSpeechService(applicationContext) }

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback) {
        voskSpeechService.stopListening()

        val modelDir = DownloadCenter.getInstalledSpeechModelDir(applicationContext)
        if (modelDir == null) {
            runCatching { listener.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
            return
        }

        var speechBegun = false
        var terminalDelivered = false

        voskSpeechService.startListening(
            config = VoskListeningConfig(
                singleShotCommand = true,
                deliverCallbacksOnMainThread = false
            ),
            customModelDir = modelDir,
            listener = object : VoskSpeechListener {
                override fun onListeningStateChanged(isListening: Boolean) {
                    if (isListening) {
                        runCatching { listener.readyForSpeech(Bundle()) }
                    }
                }

                override fun onAudioLevelChanged(rmsDb: Float) {
                    runCatching { listener.rmsChanged(rmsDb) }
                }

                override fun onPartialResult(text: String) {
                    if (text.isBlank()) return
                    if (!speechBegun) {
                        speechBegun = true
                        runCatching { listener.beginningOfSpeech() }
                    }
                    val bundle = Bundle().apply {
                        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
                    }
                    runCatching { listener.partialResults(bundle) }
                }

                override fun onCommandRecognized(command: String) {
                    if (terminalDelivered) return
                    terminalDelivered = true
                    runCatching { listener.endOfSpeech() }
                    val bundle = Bundle().apply {
                        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(command))
                        putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.92f))
                    }
                    runCatching { listener.results(bundle) }
                }

                override fun onTimeout(message: String) {
                    if (terminalDelivered) return
                    terminalDelivered = true
                    runCatching { listener.endOfSpeech() }
                    runCatching { listener.error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }
                }

                override fun onError(message: String, cause: Throwable?) {
                    if (terminalDelivered) return
                    terminalDelivered = true
                    val code = if (cause is SecurityException) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    } else {
                        SpeechRecognizer.ERROR_AUDIO
                    }
                    runCatching { listener.error(code) }
                }
            }
        )
    }

    override fun onStopListening(listener: Callback) {
        voskSpeechService.stopListening()
        runCatching { listener.endOfSpeech() }
    }

    override fun onCancel(listener: Callback) {
        voskSpeechService.stopListening()
    }

    override fun onDestroy() {
        voskSpeechService.release()
        super.onDestroy()
    }
}
