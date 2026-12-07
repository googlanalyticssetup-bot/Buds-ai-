package com.example.brain

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Optional Gemini TTS synthesizer (gemini-3.1-flash-tts-preview) for expressive cloud replies.
 * Automatically falls back to native Android TextToSpeech if audio synthesis is unavailable
 * or times out, ensuring fast responsiveness on 2-3 GB RAM phones.
 */
class GeminiTtsSynthesizer {

    companion object {
        private const val TAG = "GeminiTtsSynthesizer"
        private const val TTS_MODEL = "gemini-3.1-flash-tts-preview"
        private const val TTS_TIMEOUT_MS = 12_000L
        private const val SAMPLE_RATE = 24000
    }

    private val ttsModel by lazy {
        Firebase.ai.generativeModel(
            modelName = TTS_MODEL,
            generationConfig = generationConfig {
                responseModalities = listOf(ResponseModality.AUDIO)
            }
        )
    }

    /**
     * Attempts to synthesize and play Gemini TTS audio.
     * Returns true if played successfully, false to trigger instant native Android TTS fallback.
     */
    suspend fun speakIfAvailable(text: String): Boolean = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext false
        try {
            val response = withTimeout(TTS_TIMEOUT_MS) {
                ttsModel.generateContent("Read aloud clearly and naturally in an Indian voice: $text")
            }
            val audioPart = response.candidates.firstOrNull()
                ?.content?.parts
                ?.filterIsInstance<InlineDataPart>()
                ?.firstOrNull { it.mimeType.startsWith("audio/") }
                ?: return@withContext false

            val audioBytes = audioPart.inlineData
            if (audioBytes.isEmpty()) return@withContext false

            playPcmOrWav(audioBytes)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Gemini TTS unavailable, falling back to native Android TTS", e)
            false
        }
    }

    private fun playPcmOrWav(bytes: ByteArray) {
        // Strip standard 44-byte WAV header if present; otherwise play raw 24kHz 16-bit mono PCM
        val hasRiffHeader = bytes.size > 44 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        val offset = if (hasRiffHeader) 44 else 0
        val length = bytes.size - offset
        if (length <= 0) return

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, length))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        try {
            audioTrack.write(bytes, offset, length)
            audioTrack.play()
            val durationMs = ((length / 2.0) / SAMPLE_RATE * 1000.0).toLong().coerceIn(250L, 15_000L)
            Thread.sleep(durationMs)
        } finally {
            runCatching {
                audioTrack.stop()
                audioTrack.release()
            }
        }
    }
}
