package com.example.actions

import android.app.DownloadManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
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
import java.util.Locale

sealed class PdfVoiceCommand {
    data class OpenPdf(val query: String) : PdfVoiceCommand()
    data class ReadPdfAloud(val query: String) : PdfVoiceCommand()
    data object NextPage : PdfVoiceCommand()
    data object PreviousPage : PdfVoiceCommand()
    data object PauseReading : PdfVoiceCommand()
    data object ResumeReading : PdfVoiceCommand()
    data object StopReading : PdfVoiceCommand()
}

data class LocalPdfEntry(
    val uri: Uri,
    val title: String,
    val displayName: String,
    val sizeBytes: Long
)

data class PdfReadingState(
    val isActive: Boolean = false,
    val isPaused: Boolean = false,
    val documentName: String = "",
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val currentExcerpt: String = "",
    val statusMessage: String = ""
)

/**
 * Blind-Accessible PDF Reader & Voice File Downloader (Zero Cloud Dependency):
 * - Searches local PDFs via Android MediaStore.Files (and supports SAF OpenDocument picker).
 * - Extracts PDF text strictly 1 page at a time via PDFBox Android so RAM stays low on 2-3 GB phones.
 * - Supports Hinglish/English voice commands: "physics PDF kholo", "PDF padh kar sunao",
 *   "agla page", "pichla page", "pause reading", "stop reading", and "file download <url>".
 */
object BlindFileAssistant {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _readingState = MutableStateFlow(PdfReadingState())
    val readingState: StateFlow<PdfReadingState> = _readingState.asStateFlow()

    @Volatile
    private var pdfBoxInitialized = false
    private var activePdfUri: Uri? = null
    private var activeDocName: String = ""
    private var activeTotalPages: Int = 0
    private var activeCurrentPage: Int = 1
    private var cachedPageText: String = ""
    private var activeSpeaker: ((String, (() -> Unit)?) -> Unit)? = null
    private var downloadWatchJob: Job? = null

    fun ensurePdfBoxInitialized(context: Context) {
        if (!pdfBoxInitialized) {
            runCatching {
                PDFBoxResourceLoader.init(context.applicationContext)
                pdfBoxInitialized = true
            }
        }
    }

    /**
     * Pure Hinglish/Hindi/English parser for PDF open, read-aloud, and page navigation commands.
     */
    fun parsePdfCommand(rawCommand: String): PdfVoiceCommand? {
        val lower = rawCommand.lowercase(Locale.ROOT).trim()
        if (lower.isEmpty()) return null

        // Active reader controls (only matched when reading is active or explicitly mentions page/reading)
        if (lower == "agla page" || lower == "next page" || lower.contains("agla page padho") ||
            lower.contains("next page read")
        ) {
            return PdfVoiceCommand.NextPage
        }
        if (lower == "pichla page" || lower == "previous page" || lower.contains("pichla page padho") ||
            lower.contains("previous page read")
        ) {
            return PdfVoiceCommand.PreviousPage
        }
        if (lower.contains("pause reading") || lower.contains("padhna roko") || lower.contains("reading pause")) {
            return PdfVoiceCommand.PauseReading
        }
        if (lower.contains("resume reading") || lower.contains("aage padho") || lower.contains("reading resume")) {
            return PdfVoiceCommand.ResumeReading
        }
        if (lower.contains("stop reading") || lower.contains("padhna band") || lower.contains("reading band")) {
            return PdfVoiceCommand.StopReading
        }

        val mentionsPdf = lower.contains("pdf") || lower.contains("document") || lower.contains("notes file")
        if (!mentionsPdf) return null

        val wantsReadAloud = lower.contains("padh") || lower.contains("sunao") ||
            lower.contains("read") || lower.contains("bolkar") || lower.contains("aloud")

        val cleanQuery = extractPdfQuery(lower)
        return if (wantsReadAloud) {
            PdfVoiceCommand.ReadPdfAloud(cleanQuery)
        } else if (lower.contains("khol") || lower.contains("open") || lower.contains("dikhao") ||
            lower.contains("show") || lower.contains("launch") || lower.contains("nikalo")
        ) {
            PdfVoiceCommand.OpenPdf(cleanQuery)
        } else {
            null
        }
    }

    private fun extractPdfQuery(lower: String): String {
        val noise = listOf(
            "pdf", "file", "document", "kholo", "khol", "open", "padh kar sunao", "padhkar sunao",
            "padh ke sunao", "padho", "sunao", "read aloud", "read", "dikhao", "show", "launch",
            "nikalo", "karo", "mera", "meri", "my", "the", "a", "se", "wala", "wali", "please"
        )
        var q = lower
        for (word in noise) {
            q = q.replace(Regex("\\b${Regex.escape(word)}\\b"), " ")
        }
        return q.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Extracts a direct http/https file download URL from a voice/text command like
     * "file download https://example.com/notes.pdf" or "download https://...".
     */
    fun parseFileDownloadUrl(rawCommand: String): String? {
        val lower = rawCommand.lowercase(Locale.ROOT)
        if (!lower.contains("download") && !lower.contains("save file")) return null
        val match = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE).find(rawCommand) ?: return null
        return match.value.trimEnd('.', ',', ';', ')', ']')
    }

    /**
     * Searches device PDF files via MediaStore.Files sorted by most recently modified.
     */
    fun searchLocalPdfs(context: Context, query: String): List<LocalPdfEntry> {
        val results = mutableListOf<LocalPdfEntry>()
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.TITLE,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE
        )
        val selection = "${MediaStore.Files.FileColumns.MIME_TYPE} = ?"
        val selectionArgs = arrayOf("application/pdf")
        val sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"

        runCatching {
            context.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val titleCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.TITLE)
                val nameCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)

                while (cursor.moveToNext() && results.size < 40) {
                    val id = cursor.getLong(idCol)
                    val title = if (titleCol >= 0) cursor.getString(titleCol).orEmpty() else ""
                    val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else title
                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                    val contentUri = ContentUris.withAppendedId(uri, id)
                    results.add(LocalPdfEntry(contentUri, title, name, size))
                }
            }
        }

        val cleanQuery = query.lowercase(Locale.ROOT).trim()
        if (cleanQuery.isEmpty()) return results

        val tokens = cleanQuery.split(Regex("\\s+")).filter { it.length >= 2 }
        return results
            .filter { entry ->
                val hay = "${entry.displayName} ${entry.title}".lowercase(Locale.ROOT)
                hay.contains(cleanQuery) || tokens.any { hay.contains(it) }
            }
            .ifEmpty { emptyList() }
    }

    /**
     * Opens a matched local PDF in the system PDF viewer.
     */
    fun openPdfByQuery(context: Context, query: String): String {
        val matches = searchLocalPdfs(context, query)
        val target = matches.firstOrNull()
        if (target == null) {
            return if (query.isBlank()) {
                "Phone me koi PDF nahi mili. Control Center ke Open PDF button se file select karein."
            } else {
                "$query naam ki PDF nahi mili. Control Center me Open PDF button se file choose kar sakte hain."
            }
        }
        return openPdfUri(context, target.uri, target.displayName.ifBlank { target.title })
    }

    fun openPdfUri(context: Context, uri: Uri, displayName: String? = null): String {
        val name = displayName ?: queryDisplayName(context, uri) ?: "PDF"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(intent)
            "$name PDF khol di hai."
        }.getOrElse {
            "PDF viewer app nahi mila. Aap '$name PDF padh kar sunao' bolkar sun sakte hain."
        }
    }

    /**
     * Starts blind-friendly page-by-page TTS reading of a local PDF matched by voice query.
     */
    fun startReadingPdfByQuery(
        context: Context,
        query: String,
        speakFn: (String, (() -> Unit)?) -> Unit
    ): String {
        val matches = searchLocalPdfs(context, query)
        val target = matches.firstOrNull()
        if (target == null) {
            return if (query.isBlank()) {
                "Padhne ke liye koi PDF nahi mili. Control Center se Pick & Read PDF tap karein."
            } else {
                "$query PDF nahi mili. Pick & Read PDF button se file select karein."
            }
        }
        startReadingPdfUri(context, target.uri, speakFn)
        return "${target.displayName.ifBlank { "PDF" }} padhna shuru kar raha hu."
    }

    /**
     * Opens a SAF or MediaStore PDF URI and reads page 1 aloud via TTS, keeping RAM minimal.
     */
    fun startReadingPdfUri(
        context: Context,
        uri: Uri,
        speakFn: (String, (() -> Unit)?) -> Unit
    ) {
        val appCtx = context.applicationContext
        activeSpeaker = speakFn
        activePdfUri = uri
        activeDocName = queryDisplayName(appCtx, uri) ?: "Document.pdf"
        activeCurrentPage = 1

        scope.launch {
            ensurePdfBoxInitialized(appCtx)
            val total = countPdfPages(appCtx, uri)
            if (total <= 0) {
                val msg = "$activeDocName PDF khali hai ya encrypted hai."
                _readingState.value = PdfReadingState(
                    isActive = false,
                    documentName = activeDocName,
                    statusMessage = msg
                )
                withContext(Dispatchers.Main) { speakFn(msg, null) }
                return@launch
            }
            activeTotalPages = total
            readSpecificPage(appCtx, 1)
        }
    }

    fun nextPage(context: Context, speakFn: ((String, (() -> Unit)?) -> Unit)? = null): String {
        if (speakFn != null) activeSpeaker = speakFn
        val uri = activePdfUri ?: return "Abhi koi PDF reading active nahi hai."
        if (activeCurrentPage >= activeTotalPages) {
            return "Yeh aakhiri page $activeTotalPages hai."
        }
        activeCurrentPage++
        scope.launch { readSpecificPage(context.applicationContext, activeCurrentPage) }
        return "Page $activeCurrentPage padh raha hu."
    }

    fun previousPage(context: Context, speakFn: ((String, (() -> Unit)?) -> Unit)? = null): String {
        if (speakFn != null) activeSpeaker = speakFn
        val uri = activePdfUri ?: return "Abhi koi PDF reading active nahi hai."
        if (activeCurrentPage <= 1) {
            return "Aap pehle page par hain."
        }
        activeCurrentPage--
        scope.launch { readSpecificPage(context.applicationContext, activeCurrentPage) }
        return "Page $activeCurrentPage padh raha hu."
    }

    fun pauseReading(stopTtsFn: () -> Unit = {}): String {
        if (!_readingState.value.isActive) return "Abhi koi PDF nahi padhi ja rahi."
        stopTtsFn()
        _readingState.update { it.copy(isPaused = true, statusMessage = "Paused at page $activeCurrentPage/$activeTotalPages") }
        return "PDF reading pause kar di."
    }

    fun resumeReading(context: Context, speakFn: ((String, (() -> Unit)?) -> Unit)? = null): String {
        if (speakFn != null) activeSpeaker = speakFn
        if (!_readingState.value.isActive || activePdfUri == null) {
            return "Resume karne ke liye koi active PDF nahi hai."
        }
        _readingState.update { it.copy(isPaused = false) }
        val text = cachedPageText
        if (text.isNotBlank()) {
            activeSpeaker?.invoke(text, null)
        } else {
            scope.launch { readSpecificPage(context.applicationContext, activeCurrentPage) }
        }
        return "Page $activeCurrentPage dobara padh raha hu."
    }

    fun stopReading(stopTtsFn: () -> Unit = {}): String {
        stopTtsFn()
        activePdfUri = null
        cachedPageText = ""
        _readingState.value = PdfReadingState()
        return "PDF reading band kar di."
    }

    private suspend fun readSpecificPage(appCtx: Context, pageNum: Int) {
        val uri = activePdfUri ?: return
        val extracted = extractSinglePageText(appCtx, uri, pageNum)
        val readable = extracted
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(1_600)

        cachedPageText = readable
        val spokenText = if (readable.isBlank()) {
            "$activeDocName, page $pageNum of $activeTotalPages. Is page par readable text nahi mila, shayad yeh scanned image hai."
        } else {
            "$activeDocName, page $pageNum of $activeTotalPages. $readable"
        }

        _readingState.value = PdfReadingState(
            isActive = true,
            isPaused = false,
            documentName = activeDocName,
            currentPage = pageNum,
            totalPages = activeTotalPages,
            currentExcerpt = readable.take(260),
            statusMessage = "Reading page $pageNum / $activeTotalPages"
        )

        withContext(Dispatchers.Main) {
            activeSpeaker?.invoke(spokenText) {
                // Auto-advance hint for blind listener
                if (_readingState.value.isActive && !_readingState.value.isPaused && activeCurrentPage < activeTotalPages) {
                    _readingState.update {
                        it.copy(statusMessage = "Page $pageNum complete. Say 'Agla page' to continue.")
                    }
                }
            }
        }
    }

    private fun countPdfPages(context: Context, uri: Uri): Int {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                PDDocument.load(stream).use { doc -> doc.numberOfPages }
            } ?: 0
        }.getOrDefault(0)
    }

    private fun extractSinglePageText(context: Context, uri: Uri, pageNum: Int): String {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                PDDocument.load(stream).use { doc ->
                    val stripper = PDFTextStripper().apply {
                        startPage = pageNum.coerceIn(1, doc.numberOfPages)
                        endPage = pageNum.coerceIn(1, doc.numberOfPages)
                    }
                    stripper.getText(doc).orEmpty()
                }
            }.orEmpty()
        }.getOrDefault("")
    }

    /**
     * Downloads any http/https file URL into the public Downloads directory via Android DownloadManager
     * and speaks a completion confirmation aloud for blind users.
     */
    fun downloadFileFromUrl(
        context: Context,
        url: String,
        onSpokenCompletion: (String) -> Unit = {}
    ): String {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
            return "Valid HTTP ya HTTPS file link boliye."
        }
        val appCtx = context.applicationContext
        val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return "DownloadManager available nahi hai."

        val guessedName = Uri.parse(cleanUrl).lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() && it.length <= 80 }
            ?: "omnivoice_download_${System.currentTimeMillis()}"

        val request = DownloadManager.Request(Uri.parse(cleanUrl)).apply {
            setTitle("OmniVoice Download: $guessedName")
            setDescription("Downloading file to Downloads folder")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, guessedName)
            setAllowedOverMetered(true)
        }

        val downloadId = runCatching { dm.enqueue(request) }.getOrElse { err ->
            return "File download start nahi ho paya: ${err.localizedMessage ?: "error"}"
        }

        downloadWatchJob?.cancel()
        downloadWatchJob = scope.launch {
            var checks = 0
            while (isActive && checks < 180) {
                delay(1_500L)
                checks++
                val status = queryDmStatus(dm, downloadId)
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    withContext(Dispatchers.Main) {
                        onSpokenCompletion("$guessedName Downloads folder me save ho gayi hai.")
                    }
                    return@launch
                } else if (status == DownloadManager.STATUS_FAILED || status == -1) {
                    withContext(Dispatchers.Main) {
                        onSpokenCompletion("$guessedName download fail ho gaya.")
                    }
                    return@launch
                }
            }
        }
        return "$guessedName download shuru kar diya hai. Complete hone par bataunga."
    }

    private fun queryDmStatus(dm: DownloadManager, id: Long): Int {
        var cursor: Cursor? = null
        return try {
            cursor = dm.query(DownloadManager.Query().setFilterById(id))
            if (cursor != null && cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                if (idx >= 0) cursor.getInt(idx) else -1
            } else {
                -1
            }
        } catch (_: Exception) {
            -1
        } finally {
            cursor?.close()
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }
}
