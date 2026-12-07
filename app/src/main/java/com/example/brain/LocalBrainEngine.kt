package com.example.brain

import android.content.Context
import android.util.Log
import com.example.actions.BlindFileAssistant
import com.example.actions.SafeCaller
import com.example.music.MusicCommandParser
import com.example.music.MusicIntent
import com.example.routines.UserPrefsState
import com.example.setup.HardwareProfiler
import com.example.setup.LlmRuntimeConfig
import com.omnivoice.agent.setup.DownloadCenter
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
    val sort: String = "",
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

    /**
     * Synthesizes a clean Hinglish/English command string when a task came from compact LLM JSON
     * (e.g., `{"action":"TORCH_OFF"}` -> `"torch off"`, `{"action":"PLAY_SONG","target":"youtube","value":"kesariya","sort":"most_viewed"}` -> `"youtube par most viewed kesariya song play karo"`).
     */
    fun toExecutableCommand(): String {
        if (rawClause.isNotBlank()) return rawClause
        return when (action.uppercase(Locale.ROOT)) {
            "TORCH_OFF" -> "torch off"
            "TORCH_ON" -> "torch on"
            "SET_ALARM", "ALARM" -> if (value.isNotBlank()) "$value alarm lagao" else "alarm lagao"
            "OPEN_PDF" -> if (target.isNotBlank()) "$target pdf kholo" else if (value.isNotBlank()) "$value pdf kholo" else "pdf kholo"
            "READ_PDF" -> if (target.isNotBlank()) "$target pdf padh kar sunao" else "pdf padh kar sunao"
            "PLAY_SONG" -> buildString {
                if (target.isNotBlank()) append("$target par ")
                if (sort.equals("most_viewed", ignoreCase = true)) append("most viewed ")
                if (value.isNotBlank()) append("$value ")
                append("song play karo")
            }.trim()
            "OPEN_APP" -> "open ${target.ifBlank { value }}".trim()
            "EXTERNAL_LOOP", "EXTERNAL_WORKFLOW" -> listOf(target, value).filter { it.isNotBlank() }.joinToString(" ")
            else -> listOf(target, value).filter { it.isNotBlank() }.joinToString(" ").ifBlank { action }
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
 * - Enforces 4 GB RAM Optimization Rule: locked to Gemma-3-1B-INT4 (~550 MB) or Qwen2.5-1.5B-Q4 (~950 MB),
 *   strict maxTokens cap of 384, and 30-node Accessibility UI maps.
 * - Lazily loads the quantized `.task` model on a dedicated single-thread dispatcher.
 * - Auto-unloads after 60s of inactivity or onTrimMemory() while keeping Vosk wake-word (<45 MB)
 *   and Local Fast-Path completely active.
 * - Multi-Task Decomposition: splits compound Hinglish/Hindi/English commands into an ordered JSON TaskQueue.
 * - Auto-Reorder Rule: always moves PLAY_SONG to the LAST slot so music playback is never interrupted.
 */
object LocalBrainEngine {
    private const val TAG = "OmniLocalBrain"
    const val IDLE_UNLOAD_DELAY_MS = HardwareProfiler.IDLE_UNLOAD_TIMEOUT_MS // 60,000 ms (60s)
    const val MAX_TOKENS_CAP = HardwareProfiler.MAX_TOKENS_CAP // 384 tokens

    fun clampMaxTokens(requested: Int): Int = requested.coerceIn(128, MAX_TOKENS_CAP)

    fun clampIdleUnloadMs(requestedMs: Long): Long = requestedMs.coerceIn(15_000L, IDLE_UNLOAD_DELAY_MS)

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
        "CLICK_NTH_ITEM",
        "LONG_CLICK_ID",
        "TYPE_ID",
        "CLEAR_AND_TYPE_ID",
        "SCROLL_DOWN",
        "SCROLL_UP",
        "SWIPE_LEFT",
        "SWIPE_RIGHT",
        "BACK",
        "HOME",
        "RECENTS",
        "NOTIFICATIONS",
        "LOCK_SCREEN",
        "POWER_MENU",
        "WAIT",
        "ASK_OK",
        "DONE",
        "FAIL"
    )

    private val SAFETY_REQUIRED_ACTIONS = setOf(
        "CALL",
        "SEND_MESSAGE",
        "DELETE",
        "LOCK_SCREEN",
        "PAYMENT"
    )

    private val EXTERNAL_ACTIONS = setOf(
        "EXTERNAL_LOOP",
        "EXTERNAL_WORKFLOW",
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
                detail = "Loaded in RAM: ${file.name} (max $MAX_TOKENS_CAP tok · auto-unloads after 60s idle)"
            )
        } else {
            val mb = (file.length() / (1024L * 1024L)).coerceAtLeast(1L)
            _modelState.value = LocalModelState(
                status = LocalModelStatus.UNLOADED_IDLE,
                modelFileName = file.name,
                detail = "Installed ($mb MB) · LLM unloaded; Vosk wake-word (<45 MB) & Fast-Path active"
            )
        }
    }

    /**
     * Immediately unloads MediaPipe LlmInference to reclaim RAM (called after 60s inactivity or
     * Android onTrimMemory). Never stops Vosk wake-word (<45 MB) or Local Fast-Path.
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
                detail = "LLM unloaded after 60s idle · Vosk wake-word (<45 MB) & Local Fast-Path remain active."
            )
        }
    }

    private fun scheduleIdleUnload(
        autoUnloadEnabled: Boolean,
        timeoutMs: Long = IDLE_UNLOAD_DELAY_MS
    ) {
        idleUnloadJob?.cancel()
        if (!autoUnloadEnabled) return
        val cappedTimeoutMs = clampIdleUnloadMs(timeoutMs)
        idleUnloadJob = lifecycleScope.launch {
            delay(cappedTimeoutMs)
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

        val runtimeConfig: LlmRuntimeConfig = HardwareProfiler.getRuntimeConfig(context)
        val effectiveIdleMs = clampIdleUnloadMs(runtimeConfig.idleUnloadTimeoutMs)

        if (llmInference != null && loadedModelPath == modelFile.absolutePath) {
            if (!MemoryManager.getInstance(context).canSafelyRunLlmInference()) {
                return@withContext null
            }
            scheduleIdleUnload(prefs.autoUnloadIdleModel, effectiveIdleMs)
            return@withContext llmInference
        }

        // Pre-inference OOM guard: abort heavy LLM load when system RAM is critically low
        val memManager = MemoryManager.getInstance(context)
        if (!memManager.canSafelyRunLlmInference()) {
            val avail = memManager.state.value.lastSnapshot.availableRamMb
            _modelState.value = LocalModelState(
                status = LocalModelStatus.UNLOADED_IDLE,
                modelFileName = modelFile.name,
                detail = "Paused LLM load (low RAM: $avail MB free) — Vosk wake-word (<45 MB) & Local Fast-Path active."
            )
            return@withContext null
        }

        unloadModelLocked()
        _modelState.value = LocalModelState(
            status = LocalModelStatus.LOADING,
            modelFileName = modelFile.name,
            detail = "Loading ${modelFile.name} (${runtimeConfig.summaryLabel})…"
        )

        return@withContext try {
            val baseTokens = if (prefs.enableDeepThinking) runtimeConfig.maxTokens else (runtimeConfig.maxTokens / 2).coerceAtLeast(192)
            val requestedTokens = clampMaxTokens(baseTokens)
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelFile.absolutePath)
                .setMaxTokens(requestedTokens)
                .build()
            val instance = LlmInference.createFromOptions(context.applicationContext, options)
            llmInference = instance
            loadedModelPath = modelFile.absolutePath
            _modelState.value = LocalModelState(
                status = LocalModelStatus.LOADED_READY,
                modelFileName = modelFile.name,
                detail = "Active (${runtimeConfig.summaryLabel}): ${modelFile.name}"
            )
            scheduleIdleUnload(prefs.autoUnloadIdleModel, effectiveIdleMs)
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
        prefs: UserPrefsState,
        sessionContext: String = "",
        habitContext: String = ""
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
            val prompt = buildDecompositionPrompt(userCommand, prefs, sessionContext, habitContext)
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
     * Supports Command Regenerate by passing [failedNodeIds] and [previousFailureReason] so the
     * brain produces an alternative path without repeating previously failed node IDs.
     */
    suspend fun decideNextAction(
        context: Context,
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String,
        prefs: UserPrefsState,
        failedNodeIds: Set<Int> = emptySet(),
        previousFailureReason: String = "",
        sessionContext: String = "",
        habitContext: String = "",
        onStatus: (String) -> Unit = {}
    ): AgentTurnResult {
        val llm = ensureLoadedLlm(context, prefs)
        if (llm != null) {
            onStatus(
                if (failedNodeIds.isNotEmpty() || previousFailureReason.isNotBlank()) {
                    "Local AI brain alternative UI plan regenerate kar raha hai…"
                } else {
                    "Local AI brain screen padh kar agla step soch raha hai…"
                }
            )
            val prompt = buildReActPrompt(
                userGoal = userGoal,
                stepHistory = stepHistory,
                currentApp = currentApp,
                screenElements = screenElements,
                prefs = prefs,
                failedNodeIds = failedNodeIds,
                previousFailureReason = previousFailureReason,
                sessionContext = sessionContext,
                habitContext = habitContext
            )
            val raw = withContext(inferenceDispatcher) {
                runCatching { llm.generateResponse(prompt).orEmpty() }.getOrDefault("")
            }
            scheduleIdleUnload(prefs.autoUnloadIdleModel)
            if (raw.isNotBlank()) {
                val parsed = parseAgentActionJson(raw)
                val repeatsFailedNode = parsed.id > 0 && parsed.id in failedNodeIds &&
                    parsed.action in setOf("CLICK_ID", "LONG_CLICK_ID", "TYPE_ID", "CLEAR_AND_TYPE_ID")
                if (!repeatsFailedNode && (parsed.action != "FAIL" || raw.contains("FAIL", ignoreCase = true))) {
                    return AgentTurnResult.Success(parsed, usedLocalLlm = true)
                }
            }
        }

        onStatus(
            if (failedNodeIds.isNotEmpty()) {
                "Offline ReAct planner alternative step regenerate kar raha hai…"
            } else {
                "Offline ReAct screen matcher agla step choose kar raha hai…"
            }
        )
        val fallback = decideHeuristicFallbackAction(
            userGoal = userGoal,
            stepHistory = stepHistory,
            currentApp = currentApp,
            screenElements = screenElements,
            failedNodeIds = failedNodeIds,
            previousFailureReason = previousFailureReason
        )
        return AgentTurnResult.Success(sanitizeAgentAction(fallback), usedLocalLlm = false)
    }

    internal fun buildDecompositionPrompt(
        userCommand: String,
        prefs: UserPrefsState,
        sessionContext: String = "",
        habitContext: String = ""
    ): String = """
You are OmniVoice Offline Android Task Planner. Convert the Hinglish/Hindi/English command into a strict JSON array of atomic tasks.
Output ONLY a raw JSON array (no markdown, no commentary).

Allowed actions:
TORCH_ON, TORCH_OFF, SET_ALARM, VOLUME, WIFI, BLUETOOTH, BATTERY, READ_NOTIFICATIONS, OPEN_PDF, READ_PDF, DOWNLOAD_FILE, OPEN_APP, CALL, PLAY_SONG, SEND_MESSAGE, DELETE, LOCK_SCREEN, POWER_MENU, PAYMENT, EXTERNAL_LOOP.

Rules:
1. Always move PLAY_SONG to the LAST item in the array (strict no-break music rule).
2. Set "requires_ok":true for CALL, SEND_MESSAGE, DELETE, LOCK_SCREEN, or PAYMENT.
3. For YouTube "most viewed", include "sort":"most_viewed".
4. User Context: ${prefs.asPromptContext()}
5. Session Memory: ${sessionContext.ifBlank { "None" }}
6. Learned Habits: ${habitContext.ifBlank { "Default" }}

Examples:
Input: "torch band karo aur 6 baje alarm lagao"
Output: [{"action":"TORCH_OFF"},{"action":"SET_ALARM","value":"06:00"}]

Input: "my files se physics pdf kholo"
Output: [{"action":"OPEN_PDF","target":"physics"}]

Input: "youtube par most viewed kesariya song play karo"
Output: [{"action":"PLAY_SONG","target":"youtube","value":"kesariya","sort":"most_viewed"}]

Input: "my files me document ko rename kar buy from rakho"
Output: [{"action":"EXTERNAL_LOOP","target":"My Files","value":"rename document to buy from"}]

Input: "$userCommand"
Output:
""".trimIndent()

    internal fun buildReActPrompt(
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String,
        prefs: UserPrefsState,
        failedNodeIds: Set<Int> = emptySet(),
        previousFailureReason: String = "",
        sessionContext: String = "",
        habitContext: String = ""
    ): String {
        val recentHistory = if (stepHistory.isEmpty()) {
            "(No previous steps)"
        } else {
            stepHistory.takeLast(8).mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        }
        val regenBlock = if (failedNodeIds.isNotEmpty() || previousFailureReason.isNotBlank()) {
            "\n- REGENERATE CONSTRAINT: Previous attempt failed (${previousFailureReason.ifBlank { "screen unchanged" }}). NEVER repeat node IDs: ${failedNodeIds.sorted().joinToString(",")}. Choose a different element, CLICK_NTH_ITEM, SCROLL_DOWN, or BACK."
        } else {
            ""
        }
        return """
You are OmniVoice Universal Offline Android Agent. Look at the numbered UI screen elements and return ONE atomic JSON action.
Return ONLY raw JSON:
{"action":"OPEN_APP|OPEN_URL|CLICK_ID|CLICK_NTH_ITEM|LONG_CLICK_ID|TYPE_ID|CLEAR_AND_TYPE_ID|SCROLL_DOWN|SCROLL_UP|SWIPE_LEFT|SWIPE_RIGHT|BACK|HOME|RECENTS|NOTIFICATIONS|LOCK_SCREEN|POWER_MENU|WAIT|ASK_OK|DONE|FAIL","id":-1,"value":"","press_enter":false,"speak":"","reason":""}

RULES:
- NEVER click Send, Call, Delete, Lock Screen, or Pay without first returning action="ASK_OK" with speak="[Action] karu? OK boliye".
- If a music/video starts playing, immediately return {"action":"DONE","speak":"","reason":"Playback started with no-break rule"} with EMPTY speak "".
- If a Skip/Dismiss ad button is visible, click it.
- User Context: ${prefs.asPromptContext()}
- Session Memory: ${sessionContext.ifBlank { "None" }}
- Learned Habits: ${habitContext.ifBlank { "Default" }}$regenBlock
- Current App: $currentApp
- History:
$recentHistory
- Screen Elements (max 30 nodes):
${screenElements.take(1_500)}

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

        // 5b. Lock Screen (Mandatory Safety Gate) & Power Menu
        if (lower.contains("phone lock") || lower.contains("screen lock") || lower.contains("lock screen") || lower.contains("lock phone")) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.INTERNAL,
                action = "LOCK_SCREEN",
                value = clause,
                rawClause = clause,
                requiresOk = true
            )
        }
        if (lower.contains("power menu") || lower.contains("power dialog")) {
            return PlannedTask(
                id = id,
                type = PlannedTaskType.INTERNAL,
                action = "POWER_MENU",
                value = clause,
                rawClause = clause,
                requiresOk = false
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
     * Supports BOTH compact raw JSON arrays (`[{"action":"TORCH_OFF"},...]`) and wrapped objects
     * (`{"tasks":[...]}`) with a resilient pure-Kotlin fallback for small-LLM quirks (e.g. trailing commas)
     * and JVM unit test environments.
     */
    fun parseTaskQueueJson(rawJson: String, fallbackCommand: String): List<PlannedTask> {
        val arr = extractTaskJsonArray(rawJson)
        val parsedViaOrgJson = if (arr != null) {
            runCatching {
                val list = mutableListOf<PlannedTask>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    list.add(
                        buildPlannedTaskFromFields(
                            index = i + 1,
                            actionRaw = obj.optString("action", "EXTERNAL_LOOP"),
                            explicitTypeRaw = obj.optString("type", ""),
                            target = obj.optString("target", ""),
                            value = obj.optString("value", ""),
                            sort = obj.optString("sort", ""),
                            requiresOkRaw = obj.optBoolean("requires_ok", false),
                            fallbackCommand = fallbackCommand
                        )
                    )
                }
                list
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        if (parsedViaOrgJson.isNotEmpty()) return parsedViaOrgJson
        return parseTaskObjectsFallback(rawJson, fallbackCommand)
    }

    private fun buildPlannedTaskFromFields(
        index: Int,
        actionRaw: String,
        explicitTypeRaw: String,
        target: String,
        value: String,
        sort: String,
        requiresOkRaw: Boolean,
        fallbackCommand: String
    ): PlannedTask {
        val action = actionRaw.uppercase(Locale.ROOT).trim().ifBlank { "EXTERNAL_LOOP" }
        val explicitType = explicitTypeRaw.uppercase(Locale.ROOT).trim()
        val type = when {
            explicitType == "EXTERNAL" -> PlannedTaskType.EXTERNAL
            explicitType == "INTERNAL" -> PlannedTaskType.INTERNAL
            action in EXTERNAL_ACTIONS -> PlannedTaskType.EXTERNAL
            else -> PlannedTaskType.INTERNAL
        }
        val cleanTarget = target.trim()
        val cleanValue = value.trim()
        val cleanSort = sort.trim()
        val reqOk = requiresOkRaw || action in SAFETY_REQUIRED_ACTIONS

        val task = PlannedTask(
            id = index,
            type = type,
            action = action,
            target = cleanTarget,
            value = cleanValue,
            sort = cleanSort,
            rawClause = "",
            requiresOk = reqOk
        )
        val synthesizedClause = task.toExecutableCommand().ifBlank { fallbackCommand }
        return task.copy(rawClause = synthesizedClause)
    }

    private fun parseTaskObjectsFallback(rawJson: String, fallbackCommand: String): List<PlannedTask> {
        val cleaned = rawJson.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (cleaned.isEmpty()) return emptyList()

        val objRegex = Regex("""\{[^{}]*"action"\s*:\s*"[^"]+"[^{}]*\}""", RegexOption.IGNORE_CASE)
        val fieldRegex = Regex(""""([a-zA-Z_]+)"\s*:\s*(?:"([^"]*)"|(true|false))""")
        val matches = objRegex.findAll(cleaned).toList()
        if (matches.isEmpty()) return emptyList()

        return matches.mapIndexed { idx, match ->
            val fields = mutableMapOf<String, String>()
            fieldRegex.findAll(match.value).forEach { m ->
                val key = m.groupValues[1].lowercase(Locale.ROOT)
                val strVal = m.groupValues[2].ifEmpty { m.groupValues[3] }
                fields[key] = strVal
            }
            buildPlannedTaskFromFields(
                index = idx + 1,
                actionRaw = fields["action"].orEmpty(),
                explicitTypeRaw = fields["type"].orEmpty(),
                target = fields["target"].orEmpty(),
                value = fields["value"].orEmpty(),
                sort = fields["sort"].orEmpty(),
                requiresOkRaw = fields["requires_ok"].equals("true", ignoreCase = true),
                fallbackCommand = fallbackCommand
            )
        }
    }

    private fun extractTaskJsonArray(raw: String): JSONArray? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (cleaned.isEmpty()) return null

        // 1. Prefer direct JSON array `[...]` (compact few-shot format)
        val arrStart = cleaned.indexOf('[')
        val objStart = cleaned.indexOf('{')
        if (arrStart >= 0 && (objStart < 0 || arrStart < objStart)) {
            val arrEnd = cleaned.lastIndexOf(']')
            if (arrEnd > arrStart) {
                runCatching { return JSONArray(cleaned.substring(arrStart, arrEnd + 1)) }
            }
        }

        // 2. Fallback to wrapped object `{"tasks":[...]}`
        val objJson = extractFirstJsonObject(cleaned) ?: return null
        return runCatching { JSONObject(objJson).optJSONArray("tasks") }.getOrNull()
    }

    /**
     * Lightweight offline ReAct fallback when no MediaPipe .task model is installed yet.
     * Matches goal keywords directly against the live numbered screen map (`[1] [BTN] Search`).
     */
    internal fun decideHeuristicFallbackAction(
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String,
        failedNodeIds: Set<Int> = emptySet(),
        previousFailureReason: String = ""
    ): AgentAction {
        val lowerGoal = userGoal.lowercase(Locale.ROOT)
        val lines = screenElements.lines().filter { it.startsWith("[") }

        // 1. Auto-dismiss ads/popups first (skip any previously failed ID)
        for (line in lines) {
            val l = line.lowercase(Locale.ROOT)
            if (l.contains("skip ad") || l.contains("skip ads") || l.contains("] [btn] dismiss")) {
                val id = parseLineId(line)
                if (id > 0 && id !in failedNodeIds) {
                    return AgentAction("CLICK_ID", id = id, reason = "Skip popup/ad")
                }
            }
        }

        // 1b. Direct Nth-item click (e.g., "play 1st video", "open 2nd file", "click 3rd result")
        val nthIdx = com.example.service.VoiceUiCommandParser.extractNthItemIndex(lowerGoal)
        if (nthIdx != null && stepHistory.none { it.contains("CLICK_NTH_ITEM($nthIdx)") }) {
            return AgentAction(
                action = "CLICK_NTH_ITEM",
                id = nthIdx,
                value = nthIdx.toString(),
                reason = "Open item #$nthIdx"
            )
        }

        // 2. Step 1: Launch target app or Chrome/YouTube URL if mentioned and not yet opened
        if (stepHistory.isEmpty() && failedNodeIds.isEmpty()) {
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

        // 3. Enforce ASK_OK before clicking Send / Delete / Pay / Lock Screen if not already confirmed
        val alreadyConfirmed = stepHistory.any { it.contains("User confirmed: OK", ignoreCase = true) }
        val isRiskyGoal = lowerGoal.contains("delete") || lowerGoal.contains("send") ||
            lowerGoal.contains("bhej") || lowerGoal.contains("pay") || lowerGoal.contains("paise") ||
            lowerGoal.contains("lock screen") || lowerGoal.contains("phone lock")
        if (isRiskyGoal && !alreadyConfirmed && (stepHistory.size >= 1 || lowerGoal.contains("lock"))) {
            return AgentAction(
                action = "ASK_OK",
                speak = "$userGoal karu? OK boliye.",
                reason = userGoal
            )
        }

        // 4. Match goal tokens against visible [ID] elements on screen, STRICTLY excluding failedNodeIds
        val stopWords = setOf("open", "khol", "kholo", "karo", "kar", "par", "me", "mein", "ko", "se", "aur", "and", "the", "app", "in")
        val tokens = lowerGoal.split(Regex("\\s+")).filter { it.length >= 3 && it !in stopWords }
        for (line in lines) {
            val l = line.lowercase(Locale.ROOT)
            val id = parseLineId(line)
            if (id <= 0 || id in failedNodeIds) continue
            if (tokens.any { l.contains(it) } && stepHistory.none { it.contains("CLICK_ID($id)") }) {
                return AgentAction(
                    action = "CLICK_ID",
                    id = id,
                    reason = if (failedNodeIds.isNotEmpty()) {
                        "Regenerated alternative element $id (avoiding failed ${failedNodeIds.joinToString(",")})"
                    } else {
                        "Tap matching element $id"
                    }
                )
            }
        }

        // 4b. When regenerating after failure and no matching element is visible, scroll down to reveal alternatives
        if ((failedNodeIds.isNotEmpty() || previousFailureReason.isNotBlank()) &&
            stepHistory.none { it.contains("SCROLL_DOWN") }
        ) {
            return AgentAction(
                action = "SCROLL_DOWN",
                reason = "Regenerate fallback: scroll to reveal alternative UI elements"
            )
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
