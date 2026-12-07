package com.example.speech

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.omnivoice.agent.setup.DownloadCenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Lifecycle state of the local offline Vosk speech recognition engine.
 */
sealed class VoskEngineState {
    data object Idle : VoskEngineState()
    data class Initializing(val modelPath: String) : VoskEngineState()
    data class Ready(val modelPath: String) : VoskEngineState()
    data class Listening(val restrictedGrammar: Boolean) : VoskEngineState()
    data class Error(val message: String) : VoskEngineState()
}

/**
 * Strongly-typed recognition events emitted during offline PCM audio streaming.
 */
sealed class VoskRecognitionEvent {
    data class EngineInitialized(val modelPath: String) : VoskRecognitionEvent()
    data object ListeningStarted : VoskRecognitionEvent()
    data class AudioLevel(val rmsDb: Float) : VoskRecognitionEvent()
    data class PartialTranscript(val text: String) : VoskRecognitionEvent()
    data class FinalTranscript(val text: String) : VoskRecognitionEvent()
    data class CommandReady(val command: String) : VoskRecognitionEvent()
    data object ListeningStopped : VoskRecognitionEvent()
    data class Timeout(val message: String) : VoskRecognitionEvent()
    data class Error(val message: String, val cause: Throwable? = null) : VoskRecognitionEvent()
}

/**
 * Callback interface for consumers that want direct main-thread recognition and command callbacks.
 */
interface VoskSpeechListener {
    fun onEngineReady(modelPath: String) = Unit
    fun onListeningStateChanged(isListening: Boolean) = Unit
    fun onAudioLevelChanged(rmsDb: Float) = Unit
    fun onPartialResult(text: String) = Unit
    fun onFinalResult(text: String) = Unit
    fun onCommandRecognized(command: String) = Unit
    fun onTimeout(message: String) = Unit
    fun onError(message: String, cause: Throwable? = null) = Unit
}

/**
 * Configuration options for a single offline Vosk recognition session.
 */
data class VoskListeningConfig(
    val grammarJson: String? = null,
    val singleShotCommand: Boolean = true,
    val silenceTimeoutMs: Long = VoskSpeechService.DEFAULT_SILENCE_TIMEOUT_MS,
    val noSpeechTimeoutMs: Long = VoskSpeechService.DEFAULT_NO_SPEECH_TIMEOUT_MS,
    val deliverCallbacksOnMainThread: Boolean = true
)

/**
 * Local offline Vosk Speech Recognition Engine & Audio Stream Processor for OmniVoice.
 *
 * Responsibilities:
 * 1. Lazily initializes and reuses the downloaded offline Vosk [Model] (`filesDir/vosk_model/`)
 *    with low-RAM footprint and clean release semantics for 2-3 GB RAM Android phones.
 * 2. Captures raw 16 kHz 16-bit mono PCM audio via [AudioRecord], computes real-time microphone
 *    RMS dB for waveform visualizers, and feeds audio frames into Vosk [Recognizer.acceptWaveForm].
 * 3. Handles partial/final hypotheses, post-speech silence finalization, no-speech timeout,
 *    and dispatches normalized commands to [VoskSpeechListener] and reactive [events] Flow.
 */
class VoskSpeechService(
    context: Context,
    private val onCommandExecutor: ((String) -> Unit)? = null
) {
    companion object {
        private const val TAG = "VoskSpeechService"
        const val SAMPLE_RATE_HZ = 16_000
        const val AUDIO_FRAME_SAMPLES = 2_048 // ~128 ms per frame at 16 kHz
        const val DEFAULT_SILENCE_TIMEOUT_MS = 2_500L
        const val DEFAULT_NO_SPEECH_TIMEOUT_MS = 7_500L
        const val SPEECH_RMS_THRESHOLD_DB = 1.2f

        /**
         * Extracts a string field (`"text"` or `"partial"`) from a Vosk JSON response safely.
         * Includes a pure-Kotlin fallback parser so JVM unit tests work without Android's `org.json` runtime.
         */
        fun parseVoskJsonField(rawJson: String?, field: String): String {
            if (rawJson.isNullOrBlank()) return ""
            val parsed = runCatching {
                JSONObject(rawJson).optString(field, "")
            }.getOrElse {
                val pattern = Regex(""""${Regex.escape(field)}"\s*:\s*"((?:\\.|[^"\\])*)"""")
                pattern.find(rawJson)?.groupValues?.getOrNull(1)
                    ?.replace("\\\"", "\"")
                    ?.replace("\\\\", "\\")
                    .orEmpty()
            }
            return normalizeRecognizedCommand(parsed)
        }

        /**
         * Normalizes recognized speech text by stripping Vosk unknown tokens (`[unk]`)
         * and collapsing extra whitespace.
         */
        fun normalizeRecognizedCommand(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw
                .replace("[unk]", " ", ignoreCase = true)
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        /**
         * Computes a SpeechRecognizer-compatible RMS dB value (`-2f..10f`) directly from
         * a 16-bit PCM audio buffer so UI waveform visualizers respond to real microphone energy.
         */
        fun computeRmsDb(samples: ShortArray, sampleCount: Int): Float {
            if (sampleCount <= 0 || samples.isEmpty()) return -2f
            val count = sampleCount.coerceAtMost(samples.size)
            var sumSquares = 0.0
            for (i in 0 until count) {
                val normalized = samples[i].toDouble() / Short.MAX_VALUE.toDouble()
                sumSquares += normalized * normalized
            }
            val rms = sqrt(sumSquares / count.toDouble())
            if (rms <= 1e-6) return -2f
            // Convert dBFS (~ -60 dB quiet room to -6 dB loud voice) into SpeechRecognizer's -2..10 range
            val dbfs = 20.0 * log10(rms) // typically [-60, 0]
            val mapped = (((dbfs + 54.0) / 48.0) * 12.0 - 2.0).toFloat()
            return mapped.coerceIn(-2f, 10f)
        }

        /**
         * Pure silence/timeout evaluator for deterministic audio stream control and unit testing.
         */
        internal fun shouldFinalizeOnSilence(
            hasSpokenContent: Boolean,
            lastSpeechActivityMs: Long,
            nowMs: Long,
            silenceTimeoutMs: Long
        ): Boolean {
            if (!hasSpokenContent || silenceTimeoutMs <= 0L) return false
            return (nowMs - lastSpeechActivityMs) >= silenceTimeoutMs
        }

        internal fun shouldTriggerNoSpeechTimeout(
            hasSpokenContent: Boolean,
            sessionStartMs: Long,
            nowMs: Long,
            noSpeechTimeoutMs: Long
        ): Boolean {
            if (hasSpokenContent || noSpeechTimeoutMs <= 0L) return false
            return (nowMs - sessionStartMs) >= noSpeechTimeoutMs
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelLock = Any()

    private val _engineState = MutableStateFlow<VoskEngineState>(VoskEngineState.Idle)
    val engineState: StateFlow<VoskEngineState> = _engineState.asStateFlow()

    private val _events = MutableSharedFlow<VoskRecognitionEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<VoskRecognitionEvent> = _events.asSharedFlow()

    @Volatile
    private var voskModel: Model? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var streamJob: Job? = null

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var isListeningActive: Boolean = false

    val isListening: Boolean
        get() = isListeningActive

    fun isModelAvailable(): Boolean =
        DownloadCenter.getInstalledSpeechModelDir(appContext) != null

    fun isModelLoaded(): Boolean = synchronized(modelLock) { voskModel != null }

    /**
     * Initializes or reuses the offline Vosk [Model] on [Dispatchers.IO].
     * Returns [Result.success] with the loaded model directory path, or [Result.failure] on error.
     */
    suspend fun initializeEngine(customModelDir: File? = null): Result<String> =
        withContext(Dispatchers.IO) {
            val modelDir = customModelDir ?: DownloadCenter.getInstalledSpeechModelDir(appContext)
            if (modelDir == null || !modelDir.exists() || !modelDir.isDirectory) {
                val msg = "Offline Vosk speech model installed nahi hai. Setup Center se download karein."
                _engineState.value = VoskEngineState.Error(msg)
                emitEvent(VoskRecognitionEvent.Error(msg))
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val path = modelDir.absolutePath
            synchronized(modelLock) {
                if (voskModel != null && loadedModelPath == path) {
                    _engineState.value = VoskEngineState.Ready(path)
                    return@withContext Result.success(path)
                }
            }

            _engineState.value = VoskEngineState.Initializing(path)
            return@withContext try {
                val loaded = Model(path)
                synchronized(modelLock) {
                    runCatching { voskModel?.close() }
                    voskModel = loaded
                    loadedModelPath = path
                }
                _engineState.value = VoskEngineState.Ready(path)
                emitEvent(VoskRecognitionEvent.EngineInitialized(path))
                Result.success(path)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize Vosk model at $path", t)
                val msg = "Offline speech model load nahi ho paya: ${t.localizedMessage ?: "model error"}"
                _engineState.value = VoskEngineState.Error(msg)
                emitEvent(VoskRecognitionEvent.Error(msg, t))
                Result.failure(t)
            }
        }

    /**
     * Starts offline microphone capture and real-time Vosk PCM stream processing.
     */
    fun startListening(
        config: VoskListeningConfig = VoskListeningConfig(),
        customModelDir: File? = null,
        listener: VoskSpeechListener? = null
    ) {
        stopListening()

        if (!hasRecordAudioPermission()) {
            val msg = "Microphone permission required for offline speech recognition."
            _engineState.value = VoskEngineState.Error(msg)
            emitEvent(VoskRecognitionEvent.Error(msg))
            deliverCallback(config.deliverCallbacksOnMainThread) {
                listener?.onListeningStateChanged(false)
                listener?.onError(msg, SecurityException(msg))
            }
            return
        }

        streamJob = engineScope.launch {
            val initResult = initializeEngine(customModelDir)
            val modelPath = initResult.getOrElse { err ->
                val msg = err.localizedMessage ?: "Offline speech model unavailable."
                deliverCallback(config.deliverCallbacksOnMainThread) {
                    listener?.onListeningStateChanged(false)
                    listener?.onError(msg, err)
                }
                return@launch
            }

            deliverCallback(config.deliverCallbacksOnMainThread) {
                listener?.onEngineReady(modelPath)
            }

            val model = synchronized(modelLock) { voskModel } ?: run {
                val msg = "Offline speech engine was released before capture started."
                deliverCallback(config.deliverCallbacksOnMainThread) {
                    listener?.onListeningStateChanged(false)
                    listener?.onError(msg)
                }
                return@launch
            }

            processAudioStream(model = model, config = config, listener = listener)
        }
    }

    /**
     * Stops active audio capture cleanly without unloading the cached Vosk model.
     */
    fun stopListening() {
        val jobToCancel = streamJob
        streamJob = null
        jobToCancel?.cancel()

        val recorder = activeAudioRecord
        activeAudioRecord = null
        if (recorder != null) {
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder.release() }
        }

        if (isListeningActive) {
            isListeningActive = false
            emitEvent(VoskRecognitionEvent.ListeningStopped)
        }

        val currentPath = loadedModelPath
        if (currentPath != null && _engineState.value is VoskEngineState.Listening) {
            _engineState.value = VoskEngineState.Ready(currentPath)
        }
    }

    /**
     * Unloads native Vosk model weights to reclaim RAM (e.g., on low-memory pressure),
     * keeping the service reusable for future sessions.
     */
    fun unloadModel() {
        stopListening()
        synchronized(modelLock) {
            runCatching { voskModel?.close() }
            voskModel = null
            loadedModelPath = null
        }
        _engineState.value = VoskEngineState.Idle
    }

    /**
     * Permanently releases all native Vosk resources, audio buffers, and coroutine scopes.
     */
    fun release() {
        unloadModel()
        mainHandler.removeCallbacksAndMessages(null)
        engineScope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun processAudioStream(
        model: Model,
        config: VoskListeningConfig,
        listener: VoskSpeechListener?
    ) {
        var recognizer: Recognizer? = null
        var audioRecord: AudioRecord? = null

        try {
            recognizer = if (!config.grammarJson.isNullOrBlank()) {
                Recognizer(model, SAMPLE_RATE_HZ.toFloat(), config.grammarJson)
            } else {
                Recognizer(model, SAMPLE_RATE_HZ.toFloat())
            }

            audioRecord = createAudioRecord()
            if (audioRecord == null || audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                val msg = "Offline Vosk microphone initialize nahi ho paya."
                _engineState.value = VoskEngineState.Error(msg)
                emitEvent(VoskRecognitionEvent.Error(msg))
                deliverCallback(config.deliverCallbacksOnMainThread) {
                    listener?.onListeningStateChanged(false)
                    listener?.onError(msg)
                }
                return
            }

            activeAudioRecord = audioRecord
            audioRecord.startRecording()
            isListeningActive = true
            _engineState.value = VoskEngineState.Listening(
                restrictedGrammar = !config.grammarJson.isNullOrBlank()
            )
            emitEvent(VoskRecognitionEvent.ListeningStarted)
            deliverCallback(config.deliverCallbacksOnMainThread) {
                listener?.onListeningStateChanged(true)
            }

            val pcmBuffer = ShortArray(AUDIO_FRAME_SAMPLES)
            val sessionStartMs = System.currentTimeMillis()
            var lastSpeechActivityMs = sessionStartMs
            var lastPartial = ""
            var hasSpokenContent = false
            var dispatchedCommand = false

            while (engineScope.isActive && isListeningActive) {
                val readCount = audioRecord.read(pcmBuffer, 0, pcmBuffer.size)
                if (readCount < 0) {
                    val msg = "Audio stream read error ($readCount)."
                    emitEvent(VoskRecognitionEvent.Error(msg))
                    deliverCallback(config.deliverCallbacksOnMainThread) {
                        listener?.onError(msg)
                    }
                    break
                }
                if (readCount == 0) continue

                val nowMs = System.currentTimeMillis()
                val rmsDb = computeRmsDb(pcmBuffer, readCount)
                emitEvent(VoskRecognitionEvent.AudioLevel(rmsDb))
                deliverCallback(config.deliverCallbacksOnMainThread) {
                    listener?.onAudioLevelChanged(rmsDb)
                }

                if (rmsDb >= SPEECH_RMS_THRESHOLD_DB) {
                    lastSpeechActivityMs = nowMs
                }

                val isFinalSegment = recognizer.acceptWaveForm(pcmBuffer, readCount)
                if (isFinalSegment) {
                    val finalText = parseVoskJsonField(recognizer.result, "text")
                    if (finalText.isNotBlank()) {
                        hasSpokenContent = true
                        lastSpeechActivityMs = nowMs
                        handleRecognizedCommand(
                            command = finalText,
                            config = config,
                            listener = listener
                        )
                        dispatchedCommand = true
                        if (config.singleShotCommand) {
                            break
                        }
                        lastPartial = ""
                    }
                } else {
                    val partialText = parseVoskJsonField(recognizer.partialResult, "partial")
                    if (partialText.isNotBlank()) {
                        hasSpokenContent = true
                        if (partialText != lastPartial) {
                            lastPartial = partialText
                            lastSpeechActivityMs = nowMs
                            emitEvent(VoskRecognitionEvent.PartialTranscript(partialText))
                            deliverCallback(config.deliverCallbacksOnMainThread) {
                                listener?.onPartialResult(partialText)
                            }
                        }
                    }
                }

                if (config.singleShotCommand && shouldFinalizeOnSilence(
                        hasSpokenContent = hasSpokenContent,
                        lastSpeechActivityMs = lastSpeechActivityMs,
                        nowMs = nowMs,
                        silenceTimeoutMs = config.silenceTimeoutMs
                    )
                ) {
                    val flushed = parseVoskJsonField(recognizer.finalResult, "text")
                        .ifBlank { lastPartial }
                    if (flushed.isNotBlank()) {
                        handleRecognizedCommand(
                            command = flushed,
                            config = config,
                            listener = listener
                        )
                        dispatchedCommand = true
                    }
                    break
                }

                if (config.singleShotCommand && shouldTriggerNoSpeechTimeout(
                        hasSpokenContent = hasSpokenContent,
                        sessionStartMs = sessionStartMs,
                        nowMs = nowMs,
                        noSpeechTimeoutMs = config.noSpeechTimeoutMs
                    )
                ) {
                    val timeoutMsg = "Awaaz nahi sunai di. 'OK' bolein ya Mic tap karein."
                    emitEvent(VoskRecognitionEvent.Timeout(timeoutMsg))
                    deliverCallback(config.deliverCallbacksOnMainThread) {
                        listener?.onTimeout(timeoutMsg)
                    }
                    dispatchedCommand = true
                    break
                }
            }

            // Flush any buffered utterance if stopped externally before a final command fired
            if (!dispatchedCommand && hasSpokenContent && recognizer != null) {
                val flushed = runCatching {
                    parseVoskJsonField(recognizer.finalResult, "text")
                }.getOrDefault("").ifBlank { lastPartial }
                if (flushed.isNotBlank()) {
                    handleRecognizedCommand(
                        command = flushed,
                        config = config,
                        listener = listener
                    )
                }
            }
        } catch (_: CancellationException) {
            // Normal cancellation via stopListening()
        } catch (t: Throwable) {
            Log.e(TAG, "Offline Vosk audio stream error", t)
            val msg = "Offline Vosk mic error: ${t.localizedMessage ?: "audio error"}"
            _engineState.value = VoskEngineState.Error(msg)
            emitEvent(VoskRecognitionEvent.Error(msg, t))
            deliverCallback(config.deliverCallbacksOnMainThread) {
                listener?.onError(msg, t)
            }
        } finally {
            isListeningActive = false
            activeAudioRecord = null
            runCatching {
                if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
            }
            runCatching { audioRecord?.release() }
            runCatching { recognizer?.close() }

            val readyPath = loadedModelPath
            if (readyPath != null && _engineState.value !is VoskEngineState.Error) {
                _engineState.value = VoskEngineState.Ready(readyPath)
            }
            emitEvent(VoskRecognitionEvent.ListeningStopped)
            deliverCallback(config.deliverCallbacksOnMainThread) {
                listener?.onListeningStateChanged(false)
            }
        }
    }

    private fun handleRecognizedCommand(
        command: String,
        config: VoskListeningConfig,
        listener: VoskSpeechListener?
    ) {
        val clean = normalizeRecognizedCommand(command)
        if (clean.isBlank()) return
        emitEvent(VoskRecognitionEvent.FinalTranscript(clean))
        emitEvent(VoskRecognitionEvent.CommandReady(clean))
        deliverCallback(config.deliverCallbacksOnMainThread) {
            listener?.onFinalResult(clean)
            listener?.onCommandRecognized(clean)
            onCommandExecutor?.invoke(clean)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            return null
        }
        val bufferSizeBytes = maxOf(minBufBytes * 2, AUDIO_FRAME_SAMPLES * 2 * 2)

        val preferredSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in preferredSources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun emitEvent(event: VoskRecognitionEvent) {
        _events.tryEmit(event)
    }

    private fun deliverCallback(onMainThread: Boolean, block: () -> Unit) {
        if (onMainThread) {
            mainHandler.post(block)
        } else {
            block()
        }
    }
}
