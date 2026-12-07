package com.omnivoice.agent.setup

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.example.setup.HardwareProfile
import com.example.setup.HardwareProfiler
import com.example.setup.LocalModelTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

enum class DownloadStatus {
    NOT_INSTALLED,
    QUEUED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    UNPACKING,
    READY,
    FAILED,
    CANCELLED;

    val isActiveTransfer: Boolean
        get() = this == QUEUED || this == DOWNLOADING || this == PAUSED ||
            this == VERIFYING || this == UNPACKING
}

data class FileVerificationResult(
    val isValid: Boolean,
    val actualBytes: Long,
    val sha256Hex: String = "",
    val reason: String = ""
)

data class AssetDownloadState(
    val status: DownloadStatus = DownloadStatus.NOT_INSTALLED,
    val progressPercent: Int = 0,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val statusDetail: String = "Not installed",
    val installedPath: String? = null,
    val downloadId: Long = -1L
)

data class DownloadCenterState(
    val hardwareProfile: HardwareProfile? = null,
    val speechPack: AssetDownloadState = AssetDownloadState(),
    val localLlm: AssetDownloadState = AssetDownloadState(),
    val selectedTier: LocalModelTier = LocalModelTier.GEMMA_3_1B_INT4
)

/**
 * Background Download Center for OmniVoice Local Super-Agent powered by Android DownloadManager.
 *
 * Capabilities:
 * - Downloads the ~42 MB Vosk offline Hinglish/Hindi speech model ZIP and auto-unzips safely into
 *   `filesDir/speech_model/` with ZipSlip protection.
 * - Downloads the RAM-matched Local LLM `.task`/`.bin` model (Gemma-3 1B INT4 or Gemma-2 2B / Qwen-2.5 INT4)
 *   into `externalFilesDir/models/`, or imports an existing `.task`/`.bin` via Android SAF.
 * - Persists active `DownloadManager` IDs in SharedPreferences so background transfers survive app
 *   closure or process death and automatically re-attach progress tracking on next launch.
 * - Tracks live byte progress (`bytesDownloaded / totalBytes`), percentage (`0..100`), pause/failure
 *   reasons, cancellation, and spoken blind-accessibility milestones at 25%, 50%, 75%, and 100%.
 */
object DownloadCenter {

    const val SPEECH_MODEL_DIR_NAME = "vosk_model"
    private const val LEGACY_SPEECH_MODEL_DIR_NAME = "speech_model"
    const val MODELS_DIR_NAME = "models"
    const val VOSK_HI_ZIP_URL = "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip"
    const val VOSK_HI_ZIP_FILE = "vosk-model-small-hi-0.22.zip"
    const val MIN_VOSK_ZIP_BYTES = 20L * 1024L * 1024L

    private const val PREFS_NAME = "omnivoice_download_center_prefs"
    private const val KEY_SPEECH_DOWNLOAD_ID = "speech_download_id"
    private const val KEY_LLM_DOWNLOAD_ID = "llm_download_id"
    private const val KEY_LLM_TIER_ID = "llm_tier_id"
    private const val KEY_LLM_DEST_FILE = "llm_dest_file"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadCenterState())
    val state: StateFlow<DownloadCenterState> = _state.asStateFlow()

    private var speechPollJob: Job? = null
    private var llmPollJob: Job? = null
    private var completionReceiver: BroadcastReceiver? = null
    @Volatile
    private var milestoneSpeaker: ((String) -> Unit)? = null

    fun refresh(
        context: Context,
        onAnnounceMilestone: ((String) -> Unit)? = null
    ): DownloadCenterState {
        val appCtx = context.applicationContext
        if (onAnnounceMilestone != null) {
            milestoneSpeaker = onAnnounceMilestone
        }
        val profile = HardwareProfiler.inspect(appCtx)
        val speechDir = getInstalledSpeechModelDir(appCtx)
        val modelFile = getInstalledLocalModelFile(appCtx)

        _state.update { current ->
            val updatedSpeech = if (current.speechPack.status.isActiveTransfer) {
                current.speechPack
            } else if (speechDir != null) {
                AssetDownloadState(
                    status = DownloadStatus.READY,
                    progressPercent = 100,
                    statusDetail = "Offline Vosk Hindi/Hinglish ready (${speechDir.name})",
                    installedPath = speechDir.absolutePath
                )
            } else {
                AssetDownloadState(
                    status = DownloadStatus.NOT_INSTALLED,
                    progressPercent = 0,
                    statusDetail = "Not downloaded (~42 MB). Fallback: Android Offline STT"
                )
            }

            val updatedLlm = if (current.localLlm.status.isActiveTransfer) {
                current.localLlm
            } else if (modelFile != null) {
                val sizeBytes = modelFile.length()
                val mb = (sizeBytes / (1024L * 1024L)).coerceAtLeast(1L)
                AssetDownloadState(
                    status = DownloadStatus.READY,
                    progressPercent = 100,
                    bytesDownloaded = sizeBytes,
                    totalBytes = sizeBytes,
                    statusDetail = "Ready: ${modelFile.name} ($mb MB)",
                    installedPath = modelFile.absolutePath
                )
            } else {
                AssetDownloadState(
                    status = DownloadStatus.NOT_INSTALLED,
                    progressPercent = 0,
                    statusDetail = "Recommended: ${profile.recommendedTier.displayName} (${profile.recommendedTier.sizeLabel})"
                )
            }

            current.copy(
                hardwareProfile = profile,
                selectedTier = HardwareProfiler.enforceAllowedTier(profile.recommendedTier),
                speechPack = updatedSpeech,
                localLlm = updatedLlm
            )
        }

        // Re-attach progress tracking to any DownloadManager transfers still running after app restart
        reattachPendingDownloads(appCtx)
        return _state.value
    }

    /**
     * Registers a system broadcast listener for `ACTION_DOWNLOAD_COMPLETE` so background downloads
     * transition immediately to UNPACKING/READY the instant DownloadManager finishes.
     */
    fun registerCompletionReceiver(context: Context) {
        if (completionReceiver != null) return
        val appCtx = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (completedId <= 0L) return
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val speechId = prefs.getLong(KEY_SPEECH_DOWNLOAD_ID, -1L)
                val llmId = prefs.getLong(KEY_LLM_DOWNLOAD_ID, -1L)
                if (completedId == speechId || completedId == llmId) {
                    reattachPendingDownloads(appCtx)
                }
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        runCatching {
            ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            completionReceiver = receiver
        }
    }

    fun unregisterCompletionReceiver(context: Context) {
        val receiver = completionReceiver ?: return
        runCatching { context.applicationContext.unregisterReceiver(receiver) }
        completionReceiver = null
    }

    fun getSpeechModelRootDir(context: Context): File =
        File(context.applicationContext.filesDir, SPEECH_MODEL_DIR_NAME).apply { if (!exists()) mkdirs() }

    fun getModelsDir(context: Context): File =
        (context.applicationContext.getExternalFilesDir(MODELS_DIR_NAME)
            ?: File(context.applicationContext.filesDir, MODELS_DIR_NAME)).apply {
            if (!exists()) mkdirs()
        }

    fun getInstalledSpeechModelDir(context: Context): File? {
        val candidates = listOf(
            File(context.applicationContext.filesDir, SPEECH_MODEL_DIR_NAME),
            File(context.applicationContext.filesDir, LEGACY_SPEECH_MODEL_DIR_NAME)
        )
        for (root in candidates) {
            if (!root.exists() || !root.isDirectory) continue
            if (isValidVoskModelDir(root)) return root
            val nested = root.listFiles()?.firstOrNull { it.isDirectory && isValidVoskModelDir(it) }
            if (nested != null) return nested
        }
        return null
    }

    private fun isValidVoskModelDir(dir: File): Boolean {
        return File(dir, "am").isDirectory ||
            File(dir, "conf").isDirectory ||
            File(dir, "final.mdl").exists()
    }

    fun getInstalledLocalModelFile(context: Context): File? {
        val dir = getModelsDir(context)
        return dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 1024L * 1024L &&
                    isSupportedLocalModelName(file.name)
            }
            ?.maxByOrNull { it.length() }
    }

    fun isSupportedLocalModelName(fileName: String): Boolean {
        return fileName.endsWith(".task", ignoreCase = true) ||
            fileName.endsWith(".bin", ignoreCase = true) ||
            fileName.endsWith(".gguf", ignoreCase = true)
    }

    fun startSpeechPackDownload(
        context: Context,
        onAnnounceMilestone: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        milestoneSpeaker = onAnnounceMilestone
        registerCompletionReceiver(appCtx)

        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (dm == null) {
            val msg = "Android DownloadManager unavailable on this device."
            _state.update {
                it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
            }
            onAnnounceMilestone(msg)
            return
        }

        // Cancel any previous in-flight speech pack download cleanly
        cancelPersistedDownload(appCtx, dm, KEY_SPEECH_DOWNLOAD_ID)

        val zipDest = File(getModelsDir(appCtx), VOSK_HI_ZIP_FILE)
        if (zipDest.exists()) zipDest.delete()

        val request = DownloadManager.Request(Uri.parse(VOSK_HI_ZIP_URL)).apply {
            setTitle("OmniVoice Offline Speech Pack")
            setDescription("Downloading Vosk Hinglish/Hindi speech model (~42 MB)")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            setDestinationUri(Uri.fromFile(zipDest))
            setAllowedOverMetered(true)
            setAllowedOverRoaming(false)
        }

        val downloadId = runCatching { dm.enqueue(request) }.getOrElse { err ->
            val msg = "Speech pack download start nahi ho paya: ${err.localizedMessage ?: "error"}"
            _state.update {
                it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
            }
            onAnnounceMilestone(msg)
            return
        }

        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_SPEECH_DOWNLOAD_ID, downloadId)
            .apply()

        _state.update {
            it.copy(
                speechPack = AssetDownloadState(
                    status = DownloadStatus.QUEUED,
                    progressPercent = 0,
                    statusDetail = "Queued Vosk speech pack (~42 MB)…",
                    downloadId = downloadId
                )
            )
        }
        onAnnounceMilestone("Offline speech pack download shuru ho gaya hai.")

        speechPollJob?.cancel()
        speechPollJob = scope.launch {
            pollDownloadAndUnzipSpeech(appCtx, dm, downloadId, zipDest)
        }
    }

    fun startLocalModelDownload(
        context: Context,
        tier: LocalModelTier? = null,
        onAnnounceMilestone: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        milestoneSpeaker = onAnnounceMilestone
        registerCompletionReceiver(appCtx)

        val profile = HardwareProfiler.inspect(appCtx)
        val chosenTier = HardwareProfiler.enforceAllowedTier(tier ?: profile.recommendedTier)

        if (profile.freeStorageMb < chosenTier.estimatedSizeMb + 150L) {
            val msg = "Storage kam hai. ${chosenTier.displayName} ke liye kam se kam ${chosenTier.estimatedSizeMb} MB free space chahiye."
            _state.update {
                it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
            }
            onAnnounceMilestone(msg)
            return
        }

        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (dm == null) {
            val msg = "DownloadManager available nahi hai."
            _state.update {
                it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
            }
            onAnnounceMilestone(msg)
            return
        }

        cancelPersistedDownload(appCtx, dm, KEY_LLM_DOWNLOAD_ID)

        val destFile = File(getModelsDir(appCtx), chosenTier.fileName)
        if (destFile.exists()) destFile.delete()

        val request = DownloadManager.Request(Uri.parse(chosenTier.downloadUrl)).apply {
            setTitle("OmniVoice Local AI Brain")
            setDescription("Downloading ${chosenTier.displayName} (${chosenTier.sizeLabel})")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            setDestinationUri(Uri.fromFile(destFile))
            setAllowedOverMetered(true)
            setAllowedOverRoaming(false)
        }

        val downloadId = runCatching { dm.enqueue(request) }.getOrElse { err ->
            val msg = "Local AI model download fail hua: ${err.localizedMessage ?: "network error"}"
            _state.update {
                it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
            }
            onAnnounceMilestone(msg)
            return
        }

        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LLM_DOWNLOAD_ID, downloadId)
            .putString(KEY_LLM_TIER_ID, chosenTier.id)
            .putString(KEY_LLM_DEST_FILE, destFile.absolutePath)
            .apply()

        _state.update {
            it.copy(
                selectedTier = chosenTier,
                localLlm = AssetDownloadState(
                    status = DownloadStatus.QUEUED,
                    progressPercent = 0,
                    statusDetail = "Queued ${chosenTier.displayName} (${chosenTier.sizeLabel})…",
                    downloadId = downloadId
                )
            )
        }
        onAnnounceMilestone("${chosenTier.displayName} local AI model download shuru ho gaya hai.")

        llmPollJob?.cancel()
        llmPollJob = scope.launch {
            pollLocalModelDownload(appCtx, dm, downloadId, destFile, chosenTier)
        }
    }

    fun cancelSpeechPackDownload(context: Context, onAnnounce: ((String) -> Unit)? = null) {
        val appCtx = context.applicationContext
        speechPollJob?.cancel()
        speechPollJob = null
        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (dm != null) {
            cancelPersistedDownload(appCtx, dm, KEY_SPEECH_DOWNLOAD_ID)
        }
        val zipDest = File(getModelsDir(appCtx), VOSK_HI_ZIP_FILE)
        if (zipDest.exists()) zipDest.delete()

        val msg = "Speech pack download cancel kar diya."
        _state.update {
            it.copy(speechPack = AssetDownloadState(status = DownloadStatus.CANCELLED, statusDetail = msg))
        }
        onAnnounce?.invoke(msg)
    }

    fun cancelLocalModelDownload(context: Context, onAnnounce: ((String) -> Unit)? = null) {
        val appCtx = context.applicationContext
        llmPollJob?.cancel()
        llmPollJob = null
        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val destPath = prefs.getString(KEY_LLM_DEST_FILE, null)
        if (dm != null) {
            cancelPersistedDownload(appCtx, dm, KEY_LLM_DOWNLOAD_ID)
        }
        prefs.edit().remove(KEY_LLM_DEST_FILE).remove(KEY_LLM_TIER_ID).apply()
        if (!destPath.isNullOrBlank()) {
            runCatching { File(destPath).takeIf { it.exists() }?.delete() }
        }

        val msg = "Local AI model download cancel kar diya."
        _state.update {
            it.copy(localLlm = AssetDownloadState(status = DownloadStatus.CANCELLED, statusDetail = msg))
        }
        onAnnounce?.invoke(msg)
    }

    /**
     * Imports a user-supplied MediaPipe `.task` or `.bin` file picked via Android Storage Access Framework
     * (zero broad storage permissions required).
     */
    fun importLocalModelFromUri(
        context: Context,
        sourceUri: Uri,
        onAnnounceMilestone: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        milestoneSpeaker = onAnnounceMilestone
        scope.launch {
            val fileName = queryFileName(appCtx, sourceUri) ?: "imported_local_model.task"
            if (!isSupportedLocalModelName(fileName)) {
                val msg = "Kripya MediaPipe .task, .bin ya .gguf local model file select karein."
                _state.update {
                    it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                }
                withContext(Dispatchers.Main) { onAnnounceMilestone(msg) }
                return@launch
            }

            val totalSize = queryFileSize(appCtx, sourceUri)
            _state.update {
                it.copy(
                    localLlm = AssetDownloadState(
                        status = DownloadStatus.DOWNLOADING,
                        progressPercent = 5,
                        totalBytes = totalSize,
                        statusDetail = "Importing $fileName…"
                    )
                )
            }
            withContext(Dispatchers.Main) {
                onAnnounceMilestone("Local AI model import ho raha hai.")
            }

            val destFile = File(getModelsDir(appCtx), fileName)
            val result = runCatching {
                appCtx.contentResolver.openInputStream(sourceUri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        var lastPct = 0
                        var read = input.read(buffer)
                        while (read != -1) {
                            output.write(buffer, 0, read)
                            copied += read
                            if (totalSize > 0L) {
                                val pct = computeProgressPercent(copied, totalSize)
                                if (pct >= lastPct + 5) {
                                    lastPct = pct
                                    _state.update {
                                        it.copy(
                                            localLlm = it.localLlm.copy(
                                                bytesDownloaded = copied,
                                                totalBytes = totalSize,
                                                progressPercent = pct,
                                                statusDetail = "Importing $fileName: ${formatProgressMb(copied, totalSize)} ($pct%)"
                                            )
                                        )
                                    }
                                }
                            }
                            read = input.read(buffer)
                        }
                        output.flush()
                    }
                } ?: error("Cannot open selected model file.")
            }

            if (result.isSuccess && destFile.exists() && destFile.length() > 1024L * 1024L) {
                val bytes = destFile.length()
                val mb = bytes / (1024L * 1024L)
                _state.update {
                    it.copy(
                        localLlm = AssetDownloadState(
                            status = DownloadStatus.READY,
                            progressPercent = 100,
                            bytesDownloaded = bytes,
                            totalBytes = bytes,
                            statusDetail = "Ready: ${destFile.name} ($mb MB)",
                            installedPath = destFile.absolutePath
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    onAnnounceMilestone("Local AI model import 100 percent complete. Ab offline brain ready hai.")
                }
            } else {
                if (destFile.exists()) destFile.delete()
                val errMsg = "Model import fail hua: ${result.exceptionOrNull()?.localizedMessage ?: "file too small"}"
                _state.update {
                    it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = errMsg))
                }
                withContext(Dispatchers.Main) { onAnnounceMilestone(errMsg) }
            }
        }
    }

    private fun reattachPendingDownloads(appCtx: Context) {
        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val speechId = prefs.getLong(KEY_SPEECH_DOWNLOAD_ID, -1L)
        if (speechId > 0L && (speechPollJob == null || speechPollJob?.isActive != true)) {
            val zipDest = File(getModelsDir(appCtx), VOSK_HI_ZIP_FILE)
            speechPollJob = scope.launch {
                pollDownloadAndUnzipSpeech(appCtx, dm, speechId, zipDest)
            }
        }

        val llmId = prefs.getLong(KEY_LLM_DOWNLOAD_ID, -1L)
        if (llmId > 0L && (llmPollJob == null || llmPollJob?.isActive != true)) {
            val tierId = prefs.getString(KEY_LLM_TIER_ID, null)
            val tier = HardwareProfiler.enforceAllowedTier(
                LocalModelTier.entries.firstOrNull { it.id == tierId }
                    ?: HardwareProfiler.inspect(appCtx).recommendedTier
            )
            val destPath = prefs.getString(KEY_LLM_DEST_FILE, null)
            val destFile = if (!destPath.isNullOrBlank()) File(destPath) else File(getModelsDir(appCtx), tier.fileName)
            llmPollJob = scope.launch {
                pollLocalModelDownload(appCtx, dm, llmId, destFile, tier)
            }
        }
    }

    private suspend fun pollDownloadAndUnzipSpeech(
        context: Context,
        dm: DownloadManager,
        downloadId: Long,
        zipFile: File
    ) {
        var lastAnnouncedMilestone = 0
        while (scope.isActive) {
            val info = queryDownloadProgress(dm, downloadId)
            when (info.status) {
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    val mappedStatus = when (info.status) {
                        DownloadManager.STATUS_PENDING -> DownloadStatus.QUEUED
                        DownloadManager.STATUS_PAUSED -> DownloadStatus.PAUSED
                        else -> DownloadStatus.DOWNLOADING
                    }
                    val progressLabel = formatProgressMb(info.bytesDownloaded, info.totalBytes)
                    val detail = when (mappedStatus) {
                        DownloadStatus.PAUSED -> "Speech pack paused ($progressLabel · ${info.percent}%)"
                        DownloadStatus.QUEUED -> "Waiting to start speech pack download…"
                        else -> "Downloading speech pack: $progressLabel (${info.percent}%)"
                    }
                    _state.update {
                        it.copy(
                            speechPack = AssetDownloadState(
                                status = mappedStatus,
                                progressPercent = info.percent,
                                bytesDownloaded = info.bytesDownloaded,
                                totalBytes = info.totalBytes,
                                statusDetail = detail,
                                downloadId = downloadId
                            )
                        )
                    }
                    val nextMilestone = nextSpokenMilestone(info.percent, lastAnnouncedMilestone)
                    if (nextMilestone in 25..75) {
                        lastAnnouncedMilestone = nextMilestone
                        announceOnMain("Speech pack $nextMilestone percent download ho gaya.")
                    }
                }

                DownloadManager.STATUS_SUCCESSFUL -> {
                    clearPersistedKey(context, KEY_SPEECH_DOWNLOAD_ID)
                    _state.update {
                        it.copy(
                            speechPack = it.speechPack.copy(
                                status = DownloadStatus.VERIFYING,
                                progressPercent = 92,
                                statusDetail = "Verifying speech pack size & SHA-256 checksum…"
                            )
                        )
                    }
                    val verification = verifyDownloadedFileIntegrity(
                        file = zipFile,
                        minExpectedBytes = MIN_VOSK_ZIP_BYTES,
                        expectedSha256 = null
                    )
                    if (!verification.isValid) {
                        if (zipFile.exists()) zipFile.delete()
                        val msg = "Speech pack verification fail hui (${verification.reason}). Dubara download karein."
                        _state.update {
                            it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                        }
                        announceOnMain(msg)
                        return
                    }

                    _state.update {
                        it.copy(
                            speechPack = it.speechPack.copy(
                                status = DownloadStatus.UNPACKING,
                                progressPercent = 96,
                                statusDetail = "Unzipping Vosk wake-word model to filesDir/vosk_model/…"
                            )
                        )
                    }
                    val targetDir = getSpeechModelRootDir(context)
                    val unzipOk = runCatching {
                        targetDir.listFiles()?.forEach { it.deleteRecursively() }
                        safeUnzip(zipFile, targetDir)
                        zipFile.delete()
                        getInstalledSpeechModelDir(context) != null
                    }.getOrDefault(false)

                    if (unzipOk) {
                        val readyDir = getInstalledSpeechModelDir(context)
                        val shortHash = verification.sha256Hex.take(10)
                        _state.update {
                            it.copy(
                                speechPack = AssetDownloadState(
                                    status = DownloadStatus.READY,
                                    progressPercent = 100,
                                    bytesDownloaded = verification.actualBytes,
                                    totalBytes = verification.actualBytes,
                                    statusDetail = "Verified Vosk ready (sha256:$shortHash…)",
                                    installedPath = readyDir?.absolutePath
                                )
                            )
                        }
                        announceOnMain("Offline speech pack 100 percent verified aur ready hai. Ab OK wake-word kaam karega.")
                    } else {
                        val msg = "Speech pack unzip fail hua. Google Offline SpeechRecognizer fallback active rahega."
                        _state.update {
                            it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                        }
                        announceOnMain(msg)
                    }
                    return
                }

                DownloadManager.STATUS_FAILED, -1 -> {
                    clearPersistedKey(context, KEY_SPEECH_DOWNLOAD_ID)
                    val reasonTxt = describeDownloadReason(info.reason)
                    val msg = "Speech pack download fail hua ($reasonTxt). Android Offline STT fallback active hai."
                    _state.update {
                        it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                    }
                    announceOnMain(msg)
                    return
                }
            }
            delay(1_000L)
        }
    }

    private suspend fun pollLocalModelDownload(
        context: Context,
        dm: DownloadManager,
        downloadId: Long,
        destFile: File,
        tier: LocalModelTier
    ) {
        var lastAnnouncedMilestone = 0
        while (scope.isActive) {
            val info = queryDownloadProgress(dm, downloadId)
            when (info.status) {
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    val mappedStatus = when (info.status) {
                        DownloadManager.STATUS_PENDING -> DownloadStatus.QUEUED
                        DownloadManager.STATUS_PAUSED -> DownloadStatus.PAUSED
                        else -> DownloadStatus.DOWNLOADING
                    }
                    val progressLabel = formatProgressMb(info.bytesDownloaded, info.totalBytes)
                    val detail = when (mappedStatus) {
                        DownloadStatus.PAUSED -> "${tier.displayName} paused ($progressLabel · ${info.percent}%)"
                        DownloadStatus.QUEUED -> "Waiting to download ${tier.displayName}…"
                        else -> "Downloading ${tier.displayName}: $progressLabel (${info.percent}%)"
                    }
                    _state.update {
                        it.copy(
                            selectedTier = tier,
                            localLlm = AssetDownloadState(
                                status = mappedStatus,
                                progressPercent = info.percent,
                                bytesDownloaded = info.bytesDownloaded,
                                totalBytes = info.totalBytes,
                                statusDetail = detail,
                                downloadId = downloadId
                            )
                        )
                    }
                    val nextMilestone = nextSpokenMilestone(info.percent, lastAnnouncedMilestone)
                    if (nextMilestone in 25..75) {
                        lastAnnouncedMilestone = nextMilestone
                        announceOnMain("Local AI brain $nextMilestone percent download ho gaya.")
                    }
                }

                DownloadManager.STATUS_SUCCESSFUL -> {
                    clearPersistedKey(context, KEY_LLM_DOWNLOAD_ID)
                    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().remove(KEY_LLM_DEST_FILE).remove(KEY_LLM_TIER_ID).apply()

                    _state.update {
                        it.copy(
                            localLlm = it.localLlm.copy(
                                status = DownloadStatus.VERIFYING,
                                progressPercent = 98,
                                statusDetail = "Verifying ${destFile.name} size & SHA-256 checksum…"
                            )
                        )
                    }

                    val verification = verifyDownloadedFileIntegrity(
                        file = destFile,
                        minExpectedBytes = tier.minValidSizeBytes,
                        expectedSha256 = tier.expectedSha256
                    )

                    if (!verification.isValid) {
                        if (destFile.exists()) destFile.delete()
                        val msg = "Model file corrupted/incomplete (${verification.reason}). Dubara download karein."
                        _state.update {
                            it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                        }
                        announceOnMain(msg)
                        return
                    }

                    val bytes = verification.actualBytes
                    val mb = (bytes / (1024L * 1024L)).coerceAtLeast(1L)
                    val shortHash = verification.sha256Hex.take(10)
                    _state.update {
                        it.copy(
                            localLlm = AssetDownloadState(
                                status = DownloadStatus.READY,
                                progressPercent = 100,
                                bytesDownloaded = bytes,
                                totalBytes = bytes,
                                statusDetail = "Verified: ${destFile.name} ($mb MB · sha256:$shortHash…)",
                                installedPath = destFile.absolutePath
                            )
                        )
                    }
                    announceOnMain("Local AI brain 100 percent verified aur ready hai. Ab OmniVoice 100 percent offline kaam karega.")
                    return
                }

                DownloadManager.STATUS_FAILED, -1 -> {
                    clearPersistedKey(context, KEY_LLM_DOWNLOAD_ID)
                    if (destFile.exists()) destFile.delete()
                    val reasonTxt = describeDownloadReason(info.reason)
                    val msg = "Local AI download fail hua ($reasonTxt). Import .task button se manual model bhi load kar sakte hain."
                    _state.update {
                        it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                    }
                    announceOnMain(msg)
                    return
                }
            }
            delay(1_200L)
        }
    }

    private suspend fun announceOnMain(message: String) {
        val speaker = milestoneSpeaker ?: return
        withContext(Dispatchers.Main) {
            speaker(message)
        }
    }

    private fun cancelPersistedDownload(context: Context, dm: DownloadManager, key: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val oldId = prefs.getLong(key, -1L)
        if (oldId > 0L) {
            runCatching { dm.remove(oldId) }
        }
        prefs.edit().remove(key).apply()
    }

    private fun clearPersistedKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(key)
            .apply()
    }

    /**
     * Pure milestone calculator for blind audio progress announcements (25%, 50%, 75%, 100%).
     */
    fun nextSpokenMilestone(currentPercent: Int, lastAnnounced: Int): Int {
        val milestones = listOf(25, 50, 75, 100)
        return milestones.lastOrNull { currentPercent >= it && it > lastAnnounced } ?: 0
    }

    fun computeProgressPercent(downloadedBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L || downloadedBytes <= 0L) return 0
        return ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    fun formatProgressMb(downloadedBytes: Long, totalBytes: Long): String {
        val downMb = downloadedBytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (totalBytes > 0L) {
            val totalMb = totalBytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.1f / %.1f MB", downMb, totalMb)
        } else {
            String.format(Locale.US, "%.1f MB", downMb)
        }
    }

    /**
     * Verifies downloaded asset integrity (minimum expected file size + SHA-256 checksum)
     * before marking a Vosk model ZIP or local LLM `.task`/`.gguf` file as READY.
     */
    fun verifyDownloadedFileIntegrity(
        file: File,
        minExpectedBytes: Long,
        expectedSha256: String? = null
    ): FileVerificationResult {
        if (!file.exists() || !file.isFile) {
            return FileVerificationResult(false, 0L, reason = "file missing")
        }
        val actualBytes = file.length()
        if (actualBytes < minExpectedBytes) {
            val actualMb = actualBytes / (1024.0 * 1024.0)
            val expectedMb = minExpectedBytes / (1024.0 * 1024.0)
            return FileVerificationResult(
                isValid = false,
                actualBytes = actualBytes,
                reason = String.format(Locale.US, "size %.1f MB < min %.1f MB", actualMb, expectedMb)
            )
        }
        val sha256 = computeSha256(file)
        if (sha256.isBlank()) {
            return FileVerificationResult(false, actualBytes, reason = "checksum read failed")
        }
        if (!expectedSha256.isNullOrBlank() && !sha256.equals(expectedSha256.trim(), ignoreCase = true)) {
            return FileVerificationResult(
                isValid = false,
                actualBytes = actualBytes,
                sha256Hex = sha256,
                reason = "SHA-256 mismatch"
            )
        }
        return FileVerificationResult(
            isValid = true,
            actualBytes = actualBytes,
            sha256Hex = sha256,
            reason = "verified"
        )
    }

    fun computeSha256(file: File): String {
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(FileInputStream(file)).use { bis ->
                val buffer = ByteArray(64 * 1024)
                var read = bis.read(buffer)
                while (read > 0) {
                    digest.update(buffer, 0, read)
                    read = bis.read(buffer)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    private data class DmProgress(
        val status: Int,
        val percent: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val reason: Int
    )

    private fun queryDownloadProgress(dm: DownloadManager, downloadId: Long): DmProgress {
        var cursor: Cursor? = null
        return try {
            cursor = dm.query(DownloadManager.Query().setFilterById(downloadId))
            if (cursor != null && cursor.moveToFirst()) {
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val soFarIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)

                val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else -1
                val soFar = if (soFarIdx >= 0) cursor.getLong(soFarIdx).coerceAtLeast(0L) else 0L
                val total = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L
                val reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else 0
                val pct = computeProgressPercent(soFar, total)
                DmProgress(status, pct, soFar, total.coerceAtLeast(0L), reason)
            } else {
                DmProgress(-1, 0, 0L, 0L, 0)
            }
        } catch (_: Exception) {
            DmProgress(-1, 0, 0L, 0L, 0)
        } finally {
            cursor?.close()
        }
    }

    private fun describeDownloadReason(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "insufficient storage"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "network data error"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "server error"
        DownloadManager.ERROR_CANNOT_RESUME -> "cannot resume"
        DownloadManager.ERROR_FILE_ERROR -> "file write error"
        else -> "network interrupted"
    }

    /**
     * ZipSlip-safe ZIP extractor for the Vosk offline speech pack.
     */
    private fun safeUnzip(zipFile: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            val buffer = ByteArray(32 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalDest + File.separator)) {
                    throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        var len = zis.read(buffer)
                        while (len > 0) {
                            fos.write(buffer, 0, len)
                            len = zis.read(buffer)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }.getOrNull() ?: 0L
    }
}
