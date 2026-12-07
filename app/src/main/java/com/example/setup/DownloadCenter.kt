package com.example.setup

import android.app.DownloadManager
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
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
import java.util.zip.ZipInputStream

enum class DownloadStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    UNPACKING,
    READY,
    FAILED
}

data class AssetDownloadState(
    val status: DownloadStatus = DownloadStatus.NOT_INSTALLED,
    val progressPercent: Int = 0,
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
 * First-Launch Offline Setup & Download Center powered by Android DownloadManager
 * (survives app backgrounding & screen lock on 2-3 GB RAM phones).
 *
 * - Speech Pack: Downloads lightweight ~42 MB Vosk Hindi/Hinglish pack and auto-unzips into filesDir/speech_model/
 * - Local AI Brain: Downloads RAM-matched quantized MediaPipe .task/.bin model into externalFilesDir/models/
 *   or imports a locally stored .task/.bin file via Android SAF (zero broad storage permissions).
 * - Blind-Friendly Audio Milestones: Invokes onAnnounceMilestone at 25%, 50%, 75%, and 100%.
 */
object DownloadCenter {

    const val SPEECH_MODEL_DIR_NAME = "speech_model"
    const val MODELS_DIR_NAME = "models"
    const val VOSK_HI_ZIP_URL = "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip"
    const val VOSK_HI_ZIP_FILE = "vosk-model-small-hi-0.22.zip"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadCenterState())
    val state: StateFlow<DownloadCenterState> = _state.asStateFlow()

    private var speechPollJob: Job? = null
    private var llmPollJob: Job? = null

    fun refresh(context: Context): DownloadCenterState {
        val appCtx = context.applicationContext
        val profile = HardwareProfiler.inspect(appCtx)
        val speechDir = getInstalledSpeechModelDir(appCtx)
        val modelFile = getInstalledLocalModelFile(appCtx)

        _state.update { current ->
            val updatedSpeech = if (current.speechPack.status == DownloadStatus.DOWNLOADING ||
                current.speechPack.status == DownloadStatus.UNPACKING
            ) {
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

            val updatedLlm = if (current.localLlm.status == DownloadStatus.DOWNLOADING) {
                current.localLlm
            } else if (modelFile != null) {
                val mb = (modelFile.length() / (1024L * 1024L)).coerceAtLeast(1L)
                AssetDownloadState(
                    status = DownloadStatus.READY,
                    progressPercent = 100,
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
                selectedTier = profile.recommendedTier,
                speechPack = updatedSpeech,
                localLlm = updatedLlm
            )
        }
        return _state.value
    }

    fun getSpeechModelRootDir(context: Context): File =
        File(context.applicationContext.filesDir, SPEECH_MODEL_DIR_NAME).apply { if (!exists()) mkdirs() }

    fun getModelsDir(context: Context): File =
        (context.applicationContext.getExternalFilesDir(MODELS_DIR_NAME)
            ?: File(context.applicationContext.filesDir, MODELS_DIR_NAME)).apply {
            if (!exists()) mkdirs()
        }

    /**
     * Returns the extracted Vosk model directory containing `am/` or `conf/` files, or null if not installed.
     */
    fun getInstalledSpeechModelDir(context: Context): File? {
        val root = File(context.applicationContext.filesDir, SPEECH_MODEL_DIR_NAME)
        if (!root.exists() || !root.isDirectory) return null
        if (isValidVoskModelDir(root)) return root
        return root.listFiles()?.firstOrNull { it.isDirectory && isValidVoskModelDir(it) }
    }

    private fun isValidVoskModelDir(dir: File): Boolean {
        return File(dir, "am").isDirectory ||
            File(dir, "conf").isDirectory ||
            File(dir, "final.mdl").exists()
    }

    /**
     * Returns the largest valid `.task` or `.bin` MediaPipe LLM file in externalFilesDir/models/.
     */
    fun getInstalledLocalModelFile(context: Context): File? {
        val dir = getModelsDir(context)
        return dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 1024L * 1024L &&
                    (file.name.endsWith(".task", ignoreCase = true) ||
                        file.name.endsWith(".bin", ignoreCase = true))
            }
            ?.maxByOrNull { it.length() }
    }

    fun startSpeechPackDownload(
        context: Context,
        onAnnounceMilestone: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (dm == null) {
            _state.update {
                it.copy(
                    speechPack = AssetDownloadState(
                        status = DownloadStatus.FAILED,
                        statusDetail = "Android DownloadManager unavailable on this device."
                    )
                )
            }
            return
        }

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

        _state.update {
            it.copy(
                speechPack = AssetDownloadState(
                    status = DownloadStatus.DOWNLOADING,
                    progressPercent = 0,
                    statusDetail = "Downloading Vosk speech pack (~42 MB)…",
                    downloadId = downloadId
                )
            )
        }
        onAnnounceMilestone("Offline speech pack download shuru ho gaya hai.")

        speechPollJob?.cancel()
        speechPollJob = scope.launch {
            pollDownloadAndUnzipSpeech(appCtx, dm, downloadId, zipDest, onAnnounceMilestone)
        }
    }

    fun startLocalModelDownload(
        context: Context,
        tier: LocalModelTier? = null,
        onAnnounceMilestone: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        val profile = HardwareProfiler.inspect(appCtx)
        val chosenTier = tier ?: profile.recommendedTier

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

        _state.update {
            it.copy(
                selectedTier = chosenTier,
                localLlm = AssetDownloadState(
                    status = DownloadStatus.DOWNLOADING,
                    progressPercent = 0,
                    statusDetail = "Downloading ${chosenTier.displayName} (${chosenTier.sizeLabel})…",
                    downloadId = downloadId
                )
            )
        }
        onAnnounceMilestone("${chosenTier.displayName} local AI model download shuru ho gaya hai.")

        llmPollJob?.cancel()
        llmPollJob = scope.launch {
            pollLocalModelDownload(appCtx, dm, downloadId, destFile, chosenTier, onAnnounceMilestone)
        }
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
        scope.launch {
            val fileName = queryFileName(appCtx, sourceUri) ?: "imported_local_model.task"
            if (!fileName.endsWith(".task", ignoreCase = true) && !fileName.endsWith(".bin", ignoreCase = true)) {
                val msg = "Kripya MediaPipe .task ya .bin local model file select karein."
                _state.update {
                    it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                }
                withContext(Dispatchers.Main) { onAnnounceMilestone(msg) }
                return@launch
            }

            _state.update {
                it.copy(
                    localLlm = AssetDownloadState(
                        status = DownloadStatus.DOWNLOADING,
                        progressPercent = 10,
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
                        var read = input.read(buffer)
                        while (read != -1) {
                            output.write(buffer, 0, read)
                            read = input.read(buffer)
                        }
                        output.flush()
                    }
                } ?: error("Cannot open selected model file.")
            }

            if (result.isSuccess && destFile.exists() && destFile.length() > 1024L * 1024L) {
                val mb = destFile.length() / (1024L * 1024L)
                _state.update {
                    it.copy(
                        localLlm = AssetDownloadState(
                            status = DownloadStatus.READY,
                            progressPercent = 100,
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

    private suspend fun pollDownloadAndUnzipSpeech(
        context: Context,
        dm: DownloadManager,
        downloadId: Long,
        zipFile: File,
        onAnnounceMilestone: (String) -> Unit
    ) {
        var lastAnnouncedMilestone = 0
        while (scope.isActive) {
            val statusInfo = queryDownloadProgress(dm, downloadId)
            when (statusInfo.status) {
                DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED -> {
                    val pct = statusInfo.percent
                    _state.update {
                        it.copy(
                            speechPack = it.speechPack.copy(
                                status = DownloadStatus.DOWNLOADING,
                                progressPercent = pct,
                                statusDetail = "Downloading speech pack: $pct%"
                            )
                        )
                    }
                    val nextMilestone = nextSpokenMilestone(pct, lastAnnouncedMilestone)
                    if (nextMilestone > 0 && nextMilestone < 100) {
                        lastAnnouncedMilestone = nextMilestone
                        withContext(Dispatchers.Main) {
                            onAnnounceMilestone("Speech pack $nextMilestone percent download ho gaya.")
                        }
                    }
                }

                DownloadManager.STATUS_SUCCESSFUL -> {
                    _state.update {
                        it.copy(
                            speechPack = it.speechPack.copy(
                                status = DownloadStatus.UNPACKING,
                                progressPercent = 95,
                                statusDetail = "Unzipping offline speech model…"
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
                        _state.update {
                            it.copy(
                                speechPack = AssetDownloadState(
                                    status = DownloadStatus.READY,
                                    progressPercent = 100,
                                    statusDetail = "Offline Vosk Hindi/Hinglish ready",
                                    installedPath = readyDir?.absolutePath
                                )
                            )
                        }
                        withContext(Dispatchers.Main) {
                            onAnnounceMilestone("Offline speech pack 100 percent complete. Ab bina internet aawaz pehchanunga.")
                        }
                    } else {
                        val msg = "Speech pack unzip fail hua. Android Offline SpeechRecognizer active rahega."
                        _state.update {
                            it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                        }
                        withContext(Dispatchers.Main) { onAnnounceMilestone(msg) }
                    }
                    return
                }

                DownloadManager.STATUS_FAILED, -1 -> {
                    val msg = "Speech pack download fail hua. Internet check karein ya fallback offline STT use karein."
                    _state.update {
                        it.copy(speechPack = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                    }
                    withContext(Dispatchers.Main) { onAnnounceMilestone(msg) }
                    return
                }
            }
            delay(1_200L)
        }
    }

    private suspend fun pollLocalModelDownload(
        context: Context,
        dm: DownloadManager,
        downloadId: Long,
        destFile: File,
        tier: LocalModelTier,
        onAnnounceMilestone: (String) -> Unit
    ) {
        var lastAnnouncedMilestone = 0
        while (scope.isActive) {
            val statusInfo = queryDownloadProgress(dm, downloadId)
            when (statusInfo.status) {
                DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED -> {
                    val pct = statusInfo.percent
                    _state.update {
                        it.copy(
                            localLlm = it.localLlm.copy(
                                status = DownloadStatus.DOWNLOADING,
                                progressPercent = pct,
                                statusDetail = "Downloading ${tier.displayName}: $pct%"
                            )
                        )
                    }
                    val nextMilestone = nextSpokenMilestone(pct, lastAnnouncedMilestone)
                    if (nextMilestone > 0 && nextMilestone < 100) {
                        lastAnnouncedMilestone = nextMilestone
                        withContext(Dispatchers.Main) {
                            onAnnounceMilestone("Local AI brain $nextMilestone percent download ho gaya.")
                        }
                    }
                }

                DownloadManager.STATUS_SUCCESSFUL -> {
                    val mb = (destFile.length() / (1024L * 1024L)).coerceAtLeast(1L)
                    _state.update {
                        it.copy(
                            localLlm = AssetDownloadState(
                                status = DownloadStatus.READY,
                                progressPercent = 100,
                                statusDetail = "Ready: ${destFile.name} ($mb MB)",
                                installedPath = destFile.absolutePath
                            )
                        )
                    }
                    refresh(context)
                    withContext(Dispatchers.Main) {
                        onAnnounceMilestone("Local AI brain 100 percent complete. Ab OmniVoice 100 percent offline ready hai.")
                    }
                    return
                }

                DownloadManager.STATUS_FAILED, -1 -> {
                    if (destFile.exists()) destFile.delete()
                    val msg = "Local AI download fail hua. Aap Import .task button se manual model bhi load kar sakte hain."
                    _state.update {
                        it.copy(localLlm = AssetDownloadState(status = DownloadStatus.FAILED, statusDetail = msg))
                    }
                    withContext(Dispatchers.Main) { onAnnounceMilestone(msg) }
                    return
                }
            }
            delay(1_500L)
        }
    }

    /**
     * Pure milestone calculator for spoken blind progress cues (25%, 50%, 75%, 100%).
     */
    fun nextSpokenMilestone(currentPercent: Int, lastAnnounced: Int): Int {
        val milestones = listOf(25, 50, 75, 100)
        return milestones.lastOrNull { currentPercent >= it && it > lastAnnounced } ?: 0
    }

    private data class DmProgress(val status: Int, val percent: Int)

    private fun queryDownloadProgress(dm: DownloadManager, downloadId: Long): DmProgress {
        var cursor: Cursor? = null
        return try {
            cursor = dm.query(DownloadManager.Query().setFilterById(downloadId))
            if (cursor != null && cursor.moveToFirst()) {
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val soFarIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else -1
                val soFar = if (soFarIdx >= 0) cursor.getLong(soFarIdx) else 0L
                val total = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L
                val pct = if (total > 0L) ((soFar * 100L) / total).toInt().coerceIn(0, 100) else 0
                DmProgress(status, pct)
            } else {
                DmProgress(-1, 0)
            }
        } catch (_: Exception) {
            DmProgress(-1, 0)
        } finally {
            cursor?.close()
        }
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
}
