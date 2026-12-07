package com.example.brain

import android.content.Context
import android.util.Log
import com.example.actions.BlindFileAssistant
import com.example.actions.SafeCaller
import com.example.music.MusicCommandParser
import com.example.music.MusicIntent
import com.example.routines.UserPrefsState
import com.example.setup.DownloadCenter
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

data class AgentAction(
    val action: String,
    val id: Int = -1,
    val value: String = "",
    val pressEnter: Boolean = false,
    val speak: String = "",
    val reason: String = ""
) {
    val isConfirmationGate: Boolean
        get() = action == "ASK_OK"

    val isTerminal: Boolean
        get() = action == "DONE" || action == "FAIL"
}

sealed interface AgentTurnResult {
    data class Success(val agentAction: AgentAction, val usedLocalLlm: Boolean = false) : AgentTurnResult
    data class Error(val message: String) : AgentTurnResult
}

enum class PlannedTaskType {
    INTERNAL,
    EXTERNAL
}

enum class PlannedTaskStatus {
    PENDING,
    RUNNING,
    AWAITING_OK,
    COMPLETED,
    SKIPPED,
    FAILED
}

data class PlannedTask(
    val id: Int,
    val type: PlannedTaskType,
    val action: String,
    val target: String = "",
    val value: String = "",
    val rawClause: String = "",
    val requiresOk: Boolean = false,
    val status: PlannedTaskStatus = PlannedTaskStatus.PENDING
) {
    fun humanSummary(): String {
        return rawClause.ifBlank {
            listOf(action.replace('_', ' ').lowercase(Locale.ROOT), target, value)
                .filter { it.isNotBlank() }
                .joinToString(" ")
        }
    }
}

data class TaskQueue(
    val originalCommand: String,
    val tasks: List<PlannedTask>,
    val usedLocalLlm: Boolean = false
)

enum class LocalModelStatus {
    NOT_DOWNLOADED,
    UNLOADED_IDLE,
    LOADING,
    LOADED_READY,
    ERROR
}

data class LocalModelState(
    val status: LocalModelStatus = LocalModelStatus.NOT_DOWNLOADED,
    val modelFileName: String = "",
    val detail: String = "Offline heuristic engine active. Download local .task model for deep multi-app planning."
)

/**
 * 100% Offline Local AI Brain powered by MediaPipe LlmInference (ZERO Cloud API keys):
 * - Lazily loads the quantized Gemma/Qwen `.task` model on a dedicated single-thread dispatcher.
 * - Auto-unloads after 90s idle timeout or onTrimMemory() to keep idle RAM <60 MB on 2-3 GB RAM phones.
 * - Multi-Task Decomposition: splits compound Hinglish/Hindi/English commands into an ordered JSON TaskQueue.
 * - Auto-Reorder Rule: always moves PLAY_SONG to the LAST slot so music playback is never interrupted.
 * - Seamless Offline Heuristic Fallback: works immediately on Day 1 even before the 550 MB model finishes downloading.
 */
object LocalBrainEngine {
    private const val TAG = "OmniLocalBrain"
    private const val IDLE_UNLOAD_DELAY_MS = 90_000L

    private val inferenceDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "omni-local-llm").apply { priority = Thread.NORM_PRIORITY - 1 }
    }.asCoroutineDispatcher()
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var llmInference: LlmInference? = null
    private var loadedModelPath: String? = null
    private var idleUnloadJob: Job? = null

    private val _modelState = MutableStateFlow(LocalModelState())
    val modelState: StateFlow<LocalModelState> = _modelState.asStateFlow()

    private val ALLOWED_AGENT_ACTIONS = setOf(
        "OPEN_APP",
        "OPEN_URL",
        "CLICK_ID",
        "LONG_CLICK_ID",
        "TYPE_ID",
        "CLEAR_AND_TYPE_ID",
        "SCROLL_DOWN",
        "SCROLL_UP",
        "BACK",
        "WAIT",
        "ASK_OK",
        "DONE",
        "FAIL"
    )

    private val SAFETY_REQUIRED_ACTIONS = setOf(
        "CALL",
        "SEND_MESSAGE",
        "DELETE",
        "PAYMENT"
    )

    fun refreshModelAvailability(context: Context) {
        val file = DownloadCenter.getInstalledLocalModelFile(context)
        if (file == null) {
            _modelState.value = LocalModelState(
                status = LocalModelStatus.NOT_DOWNLOADED,
                modelFileName = "",
                detail = "Heuristic offline planner active. Download or import a .task model for deep local LLM."
            )
        } else if (llmInference != null && loadedModelPath == file.absolutePath) {
            _modelState.value = LocalModelState(
                status = LocalModelStatus.LOADED_READY,
                modelFileName = file.name,
                detail = "Loaded in RAM: ${file.name} (auto-unloads after 90s idle)"
            )
        } else {
            val mb = (file.length() / (1024L * 1024L)).coerceAtLeast(1L)
            _modelState.value = LocalModelState(
                status = LocalModelStatus.UNLOADED_IDLE,
                modelFileName = file.name,
                detail = "Installed ($mb MB) · Idle unloaded to save RAM"
            )
        }
    }

    /**
     * Immediately unloads MediaPipe LlmInference to reclaim RAM (called on idle timeout or Android onTrimMemory).
     */
    fun trimMemory() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
        lifecycleScope.launch(inferenceDispatcher) {
            unloadModelLocked()
        }
    }

    private fun unloadModelLocked() {
        runCatching { llmInference?.close() }
        llmInference = null
        val prevFile = loadedModelPath?.let { File(it).name }.orEmpty()
        loadedModelPath = null
        if (prevFile.isNotBlank()) {
            _modelState.value = LocalModelState(
                status = LocalModelStatus.UNLOADED_IDLE,
                modelFileName = prevFile,
                detail = "Unloaded to save RAM (<60 MB idle). Auto-loads on next AI task."
            )
        }
    }

    private fun scheduleIdleUnload(autoUnloadEnabled: Boolean) {
        idleUnloadJob?.cancel()
        if (!autoUnloadEnabled) return
        idleUnloadJob = lifecycleScope.launch {
            delay(IDLE_UNLOAD_DELAY_MS)
            withContext(inferenceDispatcher) {
                unloadModelLocked()
            }
        }
    }

    private suspend fun ensureLoadedLlm(
        context: Context,
        prefs: UserPrefsState
    ): LlmInference? = withContext(inferenceDispatcher) {
        val modelFile = DownloadCenter.getInstalledLocalModelFile(context)
        if (modelFile == null || !modelFile.exists()) {
            _modelState.value = LocalModelState(
                status = LocalModelStatus.NOT_DOWNLOADED,
                detail = "Local .task model not installed yet — using fast offline planner."
            )
            return@withContext null
        }

        if (llmInference != null && loadedModelPath == modelFile.absolutePath) {
            scheduleIdleUnload(prefs.autoUnloadIdleModel)
            return@withContext llmInference
        }

        unloadModelLocked()
        _modelState.value = LocalModelState(
            status = LocalModelStatus.LOADING,
            modelFileName = modelFile.name,
            detail = "Loading ${modelFile.name} into local inference engine…"
        )

        return@withContext try {
            val maxTokens = if (prefs.enableDeepThinking) 768 else 384
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelFile.absolutePath)
                .setMaxTokens(maxTokens)
                .build()
            val instance = LlmInference.createFromOptions(context.applicationContext, options)
            llmInference = instance
            loadedModelPath = modelFile.absolutePath
            _modelState.value = LocalModelState(
                status = LocalModelStatus.LOADED_READY,
                modelFileName = modelFile.name,
                detail = "Local LLM active: ${modelFile.name}"
            )
            scheduleIdleUnload(prefs.autoUnloadIdleModel)
            instance
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load MediaPipe LlmInference: ${t.message}", t)
            _modelState.value = LocalModelState(
                status = LocalModelStatus.ERROR,
                modelFileName = modelFile.name,
                detail = "Model load fallback (${t.localizedMessage ?: "RAM limit"}) — offline heuristic engine active."
            )
            null
        }
    }

    /**
     * Splits a single or complex compound Hinglish/Hindi/English command into a clean, ordered TaskQueue.
     * Uses MediaPipe Local LLM when installed for complex multi-task commands, and always guarantees
     * instant offline decomposition via deterministic heuristic splitting + Auto-Reorder Rule.
     */
    suspend fun decomposeCommand(
        context: Context,
        userCommand: String,
        prefs: UserPrefsState
    ): TaskQueue {
        val heuristicTasks = normalizeTaskQueue(splitCompoundCommandHeuristic(userCommand))

        // If the deterministic parser cleanly split a multi-task command where all items are unambiguous
        // INTERNAL fast-path tools, execute immediately in <5ms without waking a 550 MB model!
        val allInternal = heuristicTasks.isNotEmpty() && heuristicTasks.all { it.type == PlannedTaskType.INTERNAL }
        if (allInternal && heuristicTasks.size > 1) {
            return TaskQueue(
                originalCommand = userCommand,
                tasks = heuristicTasks,
                usedLocalLlm = false
            )
        }

        // Otherwise, if a local MediaPipe LLM model is installed, let it decompose deeply into structured JSON
        val llm = ensureLoadedLlm(context, prefs)
        if (llm != null) {
            val prompt = buildDecompositionPrompt(userCommand, prefs)
            val rawResponse = withContext(inferenceDispatcher) {
                runCatching { llm.generateResponse(prompt).orEmpty() }.getOrDefault("")
            }
            scheduleIdleUnload(prefs.autoUnloadIdleModel)

            val parsedFromLlm = parseTaskQueueJson(rawResponse, userCommand)
            if (parsedFromLlm.isNotEmpty()) {
                return TaskQueue(
                    originalCommand = userCommand,
                    tasks = normalizeTaskQueue(parsedFromLlm),
                    usedLocalLlm = true
                )
            }
        }

        return TaskQueue(
            originalCommand = userCommand,
            tasks = heuristicTasks,
            usedLocalLlm = false
        )
    }

    /**
     * Decides the next single atomic UI action for an EXTERNAL app task inside the live ReAct loop.
     */
    suspend fun decideNextAction(
        context: Context,
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String,
        prefs: UserPrefsState,
        onStatus: (String) -> Unit = {}
    ): AgentTurnResult {
        val llm = ensureLoadedLlm(context, prefs)
        if (llm != null) {
            onStatus("Local AI brain screen padh kar agla step soch raha hai…")
            val prompt = buildReActPrompt(userGoal, stepHistory, currentApp, screenElements, prefs)
            val raw = withContext(inferenceDispatcher) {
                runCatching { llm.generateResponse(prompt).orEmpty() }.getOrDefault("")
            }
            scheduleIdleUnload(prefs.autoUnloadIdleModel)
            if (raw.isNotBlank()) {
                val parsed = parseAgentActionJson(raw)
                if (parsed.action != "FAIL" || raw.contains("FAIL", ignoreCase = true)) {
                    return AgentTurnResult.Success(parsed, usedLocalLlm = true)
                }
            }
        }

        onStatus("Offline ReAct screen matcher agla step choose kar raha hai…")
        val fallback = decideHeuristicFallbackAction(userGoal, stepHistory, currentApp, screenElements)
        return AgentTurnResult.Success(sanitizeAgentAction(fallback), usedLocalLlm = false)
    }

    private fun buildDecompositionPrompt(userCommand: String, prefs: UserPrefsState): String = """
You are OmniVoice Local Super-Agent, an offline blind-accessible Android task splitter.
Split the user's Hinglish/Hindi/English command into a strict JSON object with ordered subtasks.
Return ONLY raw JSON (no markdown, no explanation):
{"tasks":[{"id":1,"type":"INTERNAL|EXTERNAL","action":"TORCH|ALARM|VOLUME|WIFI|BLUETOOTH|BATTERY|READ_NOTIFICATIONS|OPEN_PDF|READ_PDF|DOWNLOAD_FILE|OPEN_APP|CALL|PLAY_SONG|EXTERNAL_WORKFLOW","target":"...","value":"...","requires_ok":false}]}

RULES:
1. type="INTERNAL" for: TORCH, ALARM, VOLUME, WIFI, BLUETOOTH, BATTERY, READ_NOTIFICATIONS, OPEN_PDF, READ_PDF, DOWNLOAD_FILE, OPEN_APP, CALL, PLAY_SONG.
2. type="EXTERNAL" for multi-step UI automation inside external apps (e.g., WhatsApp message, YouTube search, renaming files, clicking inside apps).
3. ALWAYS set requires_ok=true for CALL, SEND_MESSAGE, DELETE, or PAYMENT.
4. ALWAYS put PLAY_SONG as the LAST task in the array so music is never interrupted.
5. User Context: ${prefs.asPromptContext()}

User Command: "$userCommand"
JSON:
""".trimIndent()

    private fun buildReActPrompt(
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String,
        prefs: UserPrefsState
    ): String {
        val recentHistory = if (stepHistory.isEmpty()) {
            "(No previous steps)"
        } else {
            stepHistory.takeLast(8).mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        }
        return """
You are OmniVoice Offline Android Agent. Look at the numbered UI screen elements and return ONE atomic JSON action.
Return ONLY raw JSON:
{"action":"OPEN_APP|OPEN_URL|CLICK_ID|LONG_CLICK_ID|TYPE_ID|CLEAR_AND_TYPE_ID|SCROLL_DOWN|SCROLL_UP|BACK|WAIT|ASK_OK|DONE|FAIL","id":-1,"value":"","press_enter":false,"speak":"","reason":""}

RULES:
- NEVER click Send, Call, Delete, or Pay without first returning action="ASK_OK" with speak="[Action] karu? OK boliye".
- If a music/video starts playing, immediately return {"action":"DONE","speak":"","reason":"Playback started with no-break rule"} with EMPTY speak "".
- If a Skip/Dismiss ad button is visible, click it.
- User Context: ${prefs.asPromptContext()}
- Current App: $currentApp
- History:
$recentHistory
- Screen Elements:
${screenElements.take(1_800)}

GOAL: $userGoal
JSON:
""".trimIndent()
    }

    /**
     * Pure deterministic Hinglish/Hindi/English multi-task splitter.
     * Example:
     * "Torch off karo, 6 baje alarm lagao, physics PDF kholo aur my files se pehla song play karo"
     * -> [TORCH(off), ALARM(6 baje), OPEN_PDF(physics), PLAY_SONG(my files se pehla song)]
     */
    fun splitCompoundCommandHeuristic(rawCommand: String): List<PlannedTask> {
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) return emptyList()

        // Split by commas, semicolons, "aur", "and", "phir", "fir", "uske baad", "then"
        val splitRegex = Regex(
            pattern = """\s*(?:,|;|\b(?:aur|and|phir|fir|uske baad|then|also)\b)\s*""",
            option = RegexOption.IGNORE_CASE
        )

        val rawClauses = splitRegex.split(trimmed)
            .map { it.trim() }
            .filter { it.length >= 2 }

        // Avoid splitting a single phrase like "Tom and Jerry song play karo"
        val mergedClauses = mergeFalsePositiveSplits(rawClauses)
        val clauses = if (mergedClauses.isEmpty()) listOf(trimmed) else mergedClauses

        return clauses.mapIndexed { index, clause ->
            classifyClause(index + 1, clause)
        }
    }

    private fun mergeFalsePositiveSplits(clauses: List<String>): List<String> {
        if (clauses.size <= 1) return clauses
        val actionKeywords = listOf(
            "torch", "flashlight", "alarm", "utha", "volume", "awaaz", "mute", "wifi", "wi-fi",
            "bluetooth", "battery", "pdf", "document", "song", "gaana", "gana", "music", "play",
            "bajao", "chalao", "open", "khol", "launch", "call", "phone", "message", "whatsapp",
            "bhej", "send", "delete", "pay", "paise", "download", "youtube", "chrome", "search",
            "scroll", "back", "home", "notification", "padh", "read", "rename"
        )
        val result = mutableListOf<String>()
        for (clause in clauses) {
            val lower = clause.lowercase(Locale.ROOT)
            val hasAction = actionKeywords.any { lower.contains(it) }
            if (!hasAction && result.isNotEmpty()) {
                result[result.lastIndex] = "${result.last()} and $clause"
            } else {
                result.add(clause)
            }
        }
        return result
    }

    private fun classifyClause(id: Int, clause: String): PlannedTask {
        val lower = clause.lowercase(Locale.ROOT).trim()

        // 1. Download URL
        val downloadUrl = BlindFileAssistant.parseFileDownloadUrl(clause)
        if (downloadUrl != null) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.INTERNAL,
                action = "DOWNLOAD_FILE",
                value = downloadUrl,
                rawClause = clause
            )
        }

        // 2. Call (Mandatory Safety Gate)
        if (SafeCaller.isCallCommand(clause)) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.INTERNAL,
                action = "CALL",
                target = SafeCaller.extractContactQuery(clause),
                value = clause,
                rawClause = clause,
                requiresOk = true
            )
        }

        // 3. Music / Song Playback
        val musicIntent = MusicCommandParser.parse(clause)
        if (musicIntent != null) {
            val actionName = if (musicIntent is MusicIntent.Play) "PLAY_SONG" else "MUSIC_CONTROL"
            return PlannedTask(
                id = id,
                type = PlannedTaskType.INTERNAL,
                action = actionName,
                value = clause,
                rawClause = clause,
                requiresOk = false
            )
        }

        // 4. PDF Open or Read Aloud
        val pdfCmd = BlindFileAssistant.parsePdfCommand(clause)
        if (pdfCmd != null) {
            val actionName = when (pdfCmd) {
                is com.example.actions.PdfVoiceCommand.OpenPdf -> "OPEN_PDF"
                is com.example.actions.PdfVoiceCommand.ReadPdfAloud -> "READ_PDF"
                else -> "PDF_CONTROL"
            }
            return PlannedTask(
                id = id,
                type = PlannedTaskType.INTERNAL,
                action = actionName,
                value = clause,
                rawClause = clause
            )
        }

        // 5. Irreversible external actions (SEND_MESSAGE, DELETE, PAYMENT)
        if (lower.contains("message bhej") || lower.contains("send message") || lower.contains("whatsapp par")) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.EXTERNAL,
                action = "SEND_MESSAGE",
                target = "WhatsApp",
                value = clause,
                rawClause = clause,
                requiresOk = true
            )
        }
        if (lower.contains("delete ") || lower.contains("hatao") || lower.contains("mita do")) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.EXTERNAL,
                action = "DELETE",
                value = clause,
                rawClause = clause,
                requiresOk = true
            )
        }
        if (lower.contains("pay ") || lower.contains("paise bhej") || lower.contains("upi") || lower.contains("transfer ")) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.EXTERNAL,
                action = "PAYMENT",
                value = clause,
                rawClause = clause,
                requiresOk = true
            )
        }

        // 6. Standard Internal Fast-Path Tools
        if (lower.contains("torch") || lower.contains("flashlight") || lower.contains("flash light")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "TORCH", value = clause, rawClause = clause)
        }
        if (lower.contains("alarm") || lower.contains("utha dena")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "ALARM", value = clause, rawClause = clause)
        }
        if (lower.contains("volume") || lower.contains("awaaz") || lower.contains("aawaz") || lower.contains("mute")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "VOLUME", value = clause, rawClause = clause)
        }
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "WIFI", value = clause, rawClause = clause)
        }
        if (lower.contains("bluetooth")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "BLUETOOTH", value = clause, rawClause = clause)
        }
        if (lower.contains("battery")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "BATTERY", value = clause, rawClause = clause)
        }
        if (lower.contains("notification") || lower.contains("message padho") || lower.contains("read messages")) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "READ_NOTIFICATIONS", value = clause, rawClause = clause)
        }

        // Simple single app launch vs multi-step external UI workflow
        val isSimpleOpen = (lower.startsWith("open ") || lower.startsWith("launch ") ||
            lower.endsWith(" kholo") || lower.endsWith(" khol")) &&
            !lower.contains("khol kar") && !lower.contains("search") && !lower.contains("rename")
        if (isSimpleOpen) {
            return PlannedTask(id, PlannedTaskType.INTERNAL, "OPEN_APP", value = clause, rawClause = clause)
        }

        // 7. Everything else runs via Accessibility External ReAct workflow
        return PlannedTask(
            id = id,
            type = PlannedTaskType.EXTERNAL,
            action = "EXTERNAL_WORKFLOW",
            value = clause,
            rawClause = clause,
            requiresOk = false
        )
    }

    /**
     * Deterministic Queue Normalizer:
     * 1. Auto-Reorder Rule: Moves any PLAY_SONG task to the LAST position so music playback is never broken.
     * 2. Safety Gate Enforcement: Ensures CALL, SEND_MESSAGE, DELETE, and PAYMENT always have requiresOk = true.
     * 3. Re-numbers task IDs sequentially 1..N.
     */
    fun normalizeTaskQueue(tasks: List<PlannedTask>): List<PlannedTask> {
        if (tasks.isEmpty()) return emptyList()

        val enforced = tasks.map { task ->
            val upperAction = task.action.uppercase(Locale.ROOT).trim()
            val mustConfirm = task.requiresOk || upperAction in SAFETY_REQUIRED_ACTIONS
            task.copy(
                action = upperAction,
                requiresOk = mustConfirm
            )
        }

        val nonMusic = enforced.filter { it.action != "PLAY_SONG" }
        val musicLast = enforced.filter { it.action == "PLAY_SONG" }
        return (nonMusic + musicLast).mapIndexed { index, task ->
            task.copy(id = index + 1)
        }
    }

    /**
     * Parses a strict JSON task list generated by the local MediaPipe LLM.
     */
    fun parseTaskQueueJson(rawJson: String, fallbackCommand: String): List<PlannedTask> {
        val clean = extractFirstJsonObject(rawJson) ?: return emptyList()
        return runCatching {
            val root = JSONObject(clean)
            val arr: JSONArray = root.optJSONArray("tasks") ?: return emptyList()
            val list = mutableListOf<PlannedTask>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val typeStr = obj.optString("type", "INTERNAL").uppercase(Locale.ROOT)
                val type = if (typeStr == "EXTERNAL") PlannedTaskType.EXTERNAL else PlannedTaskType.INTERNAL
                val action = obj.optString("action", "EXTERNAL_WORKFLOW").uppercase(Locale.ROOT).trim()
                val target = obj.optString("target", "").trim()
                val value = obj.optString("value", "").trim().ifBlank { target.ifBlank { fallbackCommand } }
                val reqOk = obj.optBoolean("requires_ok", false) || action in SAFETY_REQUIRED_ACTIONS
                list.add(
                    PlannedTask(
                        id = i + 1,
                        type = type,
                        action = action,
                        target = target,
                        value = value,
                        rawClause = value,
                        requiresOk = reqOk
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    /**
     * Lightweight offline ReAct fallback when no MediaPipe .task model is installed yet.
     * Matches goal keywords directly against the live numbered screen map (`[1] [BTN] Search`).
     */
    private fun decideHeuristicFallbackAction(
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String
    ): AgentAction {
        val lowerGoal = userGoal.lowercase(Locale.ROOT)

        // 1. Auto-dismiss ads/popups first
        val lines = screenElements.lines().filter { it.startsWith("[") }
        for (line in lines) {
            val l = line.lowercase(Locale.ROOT)
            if (l.contains("skip ad") || l.contains("skip ads") || l.contains("] [btn] dismiss")) {
                val id = parseLineId(line)
                if (id > 0) {
                    return AgentAction("CLICK_ID", id = id, reason = "Skip popup/ad")
                }
            }
        }

        // 2. Step 1: Launch target app or Chrome/YouTube URL if mentioned and not yet opened
        if (stepHistory.isEmpty()) {
            if (lowerGoal.contains("youtube") && (lowerGoal.contains("most viewed") || lowerGoal.contains("chrome"))) {
                val cleanQ = lowerGoal
                    .replace("youtube", "")
                    .replace("chrome", "")
                    .replace("most viewed", "")
                    .replace("chalao", "")
                    .replace("search", "")
                    .replace("par", "")
                    .trim()
                    .ifBlank { "trending" }
                val encoded = URLEncoder.encode(cleanQ, "UTF-8")
                val suffix = if (lowerGoal.contains("most viewed")) "&sp=CAM%253D" else ""
                return AgentAction(
                    action = "OPEN_URL",
                    value = "https://m.youtube.com/results?search_query=$encoded$suffix",
                    reason = "Open YouTube search in Chrome"
                )
            }

            val knownApps = listOf("whatsapp", "youtube", "chrome", "my files", "files", "settings", "gmail", "maps", "telegram", "instagram")
            val requestedApp = knownApps.firstOrNull { lowerGoal.contains(it) }
            if (requestedApp != null && !currentApp.lowercase(Locale.ROOT).contains(requestedApp.replace(" ", ""))) {
                return AgentAction(
                    action = "OPEN_APP",
                    value = requestedApp,
                    reason = "Open $requestedApp"
                )
            }
        }

        // 3. Enforce ASK_OK before clicking Send / Delete / Pay if not already confirmed
        val alreadyConfirmed = stepHistory.any { it.contains("User confirmed: OK", ignoreCase = true) }
        val isRiskyGoal = lowerGoal.contains("delete") || lowerGoal.contains("send") ||
            lowerGoal.contains("bhej") || lowerGoal.contains("pay") || lowerGoal.contains("paise")
        if (isRiskyGoal && !alreadyConfirmed && stepHistory.size >= 1) {
            return AgentAction(
                action = "ASK_OK",
                speak = "$userGoal karu? OK boliye.",
                reason = userGoal
            )
        }

        // 4. Match goal tokens against visible [ID] elements on screen
        val stopWords = setOf("open", "khol", "kholo", "karo", "kar", "par", "me", "mein", "ko", "se", "aur", "and", "the", "app")
        val tokens = lowerGoal.split(Regex("\\s+")).filter { it.length >= 3 && it !in stopWords }
        for (line in lines) {
            val l = line.lowercase(Locale.ROOT)
            val id = parseLineId(line)
            if (id <= 0) continue
            if (tokens.any { l.contains(it) } && stepHistory.none { it.contains("CLICK_ID($id)") }) {
                return AgentAction(
                    action = "CLICK_ID",
                    id = id,
                    reason = "Tap matching element $id"
                )
            }
        }

        // 5. If we already performed at least 1 step and no further match is obvious, finish gracefully
        if (stepHistory.size >= 2) {
            return AgentAction(
                action = "DONE",
                speak = "Screen task complete kar diya. Aur deep control ke liye Local AI .task model download karein.",
                reason = "Heuristic offline steps finished"
            )
        }

        return AgentAction(
            action = "DONE",
            speak = "Yeh screen step manually check karein ya Setup tab me Local AI model download karein.",
            reason = "No matching UI element found offline"
        )
    }

    private fun parseLineId(line: String): Int {
        val end = line.indexOf(']')
        if (!line.startsWith("[") || end <= 1) return -1
        return line.substring(1, end).toIntOrNull() ?: -1
    }

    fun isSafeHttpUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase(Locale.ROOT)
        return trimmed.startsWith("https://") || trimmed.startsWith("http://")
    }

    fun sanitizeAgentAction(raw: AgentAction): AgentAction {
        val normalizedAction = raw.action.trim().uppercase(Locale.ROOT)
        if (normalizedAction !in ALLOWED_AGENT_ACTIONS) {
            return AgentAction(
                action = "FAIL",
                speak = "Samajh nahi aaya kaunsa step chalana hai. Dubara boliye.",
                reason = "Blocked unknown action: $normalizedAction"
            )
        }

        if (normalizedAction == "OPEN_URL" && !isSafeHttpUrl(raw.value)) {
            return AgentAction(
                action = "FAIL",
                speak = "Unsafe web link block kar diya gaya.",
                reason = "Rejected non-HTTP(S) URL: ${raw.value}"
            )
        }

        // Preserve empty speak ("") on DONE to enforce the Strict No-Break Playback Rule
        val safeSpeak = when (normalizedAction) {
            "ASK_OK" -> {
                val base = raw.speak.ifBlank { "Kya main yeh action complete karu?" }.trim()
                if (base.contains("ok", ignoreCase = true)) base else "$base OK boliye."
            }
            "FAIL" -> raw.speak.ifBlank { "Task poora nahi ho paya." }
            "DONE" -> raw.speak.trim()
            else -> raw.speak.trim()
        }

        return raw.copy(
            action = normalizedAction,
            value = raw.value.trim(),
            speak = safeSpeak,
            reason = raw.reason.trim()
        )
    }

    internal fun parseAgentActionJson(rawJson: String): AgentAction {
        val clean = extractFirstJsonObject(rawJson) ?: return AgentAction(
            action = "FAIL",
            speak = "Local AI response samajh nahi aaya.",
            reason = "Invalid JSON"
        )

        return runCatching {
            val obj = JSONObject(clean)
            val rawAction = AgentAction(
                action = obj.optString("action", "FAIL"),
                id = obj.optInt("id", -1),
                value = obj.optString("value", ""),
                pressEnter = obj.optBoolean("press_enter", false),
                speak = obj.optString("speak", ""),
                reason = obj.optString("reason", "")
            )
            sanitizeAgentAction(rawAction)
        }.getOrElse {
            AgentAction(
                action = "FAIL",
                speak = "Local AI response parse nahi ho paya.",
                reason = it.localizedMessage ?: "JSON parse error"
            )
        }
    }

    private fun extractFirstJsonObject(raw: String): String? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return cleaned.substring(start, end + 1)
    }
}
