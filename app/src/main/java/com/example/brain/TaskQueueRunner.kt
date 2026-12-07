package com.example.brain

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.actions.BlindFileAssistant
import com.example.actions.ExecutionTier
import com.example.actions.LocalActionRouter
import com.example.actions.SafeCaller
import com.example.routines.HabitAssessmentEngine
import com.example.routines.UserPrefsState
import com.example.service.OmniAccessibilityService
import com.example.speech.HapticFeedback
import com.example.ui.VoiceOverlayActivity
import com.omnivoice.agent.service.WakeWordService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class PendingQueueGate(
    val taskIndex: Int,
    val prompt: String,
    val reason: String,
    val isExternalReActGate: Boolean = false,
    val reactHistorySnapshot: List<String> = emptyList(),
    val reactNextTurn: Int = 1,
    val reactGoal: String = ""
)

data class QueueExecutionState(
    val isRunning: Boolean = false,
    val originalCommand: String = "",
    val tasks: List<PlannedTask> = emptyList(),
    val currentTaskIndex: Int = 0,
    val activeStep: Int = 0,
    val maxSteps: Int = TaskQueueRunner.MAX_REACT_STEPS,
    val statusMessage: String = "",
    val pendingGate: PendingQueueGate? = null,
    val lastHeapMb: Int = 0,
    val isCompleted: Boolean = false
)

/**
 * Sequential Multi-Task Queue & External ReAct Runner hosted inside OmniAccessibilityService.
 * - Closes VoiceOverlayActivity immediately so external apps stay 100% in focus.
 * - Executes INTERNAL fast-path tasks (<0.2s, zero UI taps) and EXTERNAL Accessibility ReAct tasks
 *   one-by-one in order.
 * - Enforces Safety "OK" Gate with 1 long haptic pulse before CALL, SEND_MESSAGE, DELETE, PAYMENT.
 * - Enforces Strict No-Break Rule: if the final task launches music, exits silently with zero TTS.
 */
class TaskQueueRunner(
    private val service: OmniAccessibilityService,
    private val serviceScope: CoroutineScope
) {
    companion object {
        const val MAX_REACT_STEPS = 15

        private val _queueState = MutableStateFlow(QueueExecutionState())
        val queueState: StateFlow<QueueExecutionState> = _queueState.asStateFlow()

        fun clearIdleBanner() {
            _queueState.update {
                if (it.isRunning || it.pendingGate != null) it else QueueExecutionState()
            }
        }
    }

    private val appContext = service.applicationContext
    private val localRouter = LocalActionRouter(appContext)
    private val safeCaller = SafeCaller(appContext)
    private val stepExecutor = StepExecutor(appContext)
    private val sessionMemory = SessionMemory.shared
    private val habitEngine = HabitAssessmentEngine.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeJob: Job? = null
    private var activePrefs: UserPrefsState = UserPrefsState()
    private var sessionStartMs: Long = 0L
    private var lastExternalGoal: String = ""
    private val lastFailedNodeIds = linkedSetOf<Int>()
    private var lastFailureReason: String = ""

    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("en", "IN")) ?: TextToSpeech.LANG_NOT_SUPPORTED
                isTtsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                if (!isTtsReady) {
                    tts?.setLanguage(Locale.US)
                    isTtsReady = true
                }
            }
        }
    }

    fun startQueue(
        userCommand: String,
        prefs: UserPrefsState,
        onCloseOverlay: () -> Unit = {}
    ) {
        activeJob?.cancel()
        activePrefs = prefs
        sessionStartMs = System.currentTimeMillis()
        mainHandler.post { onCloseOverlay() }

        activeJob = serviceScope.launch {
            _queueState.value = QueueExecutionState(
                isRunning = true,
                originalCommand = userCommand,
                statusMessage = "Local AI command ko chhote tasks me split kar raha hai…",
                lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
            )
            AutonomousNotificationHelper.showProgress(appContext, 0, 1, "Splitting tasks offline…")

            val queue = LocalBrainEngine.decomposeCommand(
                context = appContext,
                userCommand = userCommand,
                prefs = prefs,
                sessionContext = sessionMemory.asPromptContext(),
                habitContext = habitEngine.asPromptContext()
            )
            if (queue.tasks.isEmpty()) {
                finishWithSpeech("Command samajh nahi aaya, dubara boliye.", suppressAudio = false)
                return@launch
            }

            _queueState.value = QueueExecutionState(
                isRunning = true,
                originalCommand = userCommand,
                tasks = queue.tasks,
                currentTaskIndex = 0,
                statusMessage = "${queue.tasks.size} task queue ready.",
                lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
            )

            // Brief initial focus settle if VoiceOverlayActivity just dismissed
            delay(450L)
            runFromTaskIndex(startIndex = 0, skipSafetyGateForStartIndex = false)
        }
    }

    /**
     * Command Regenerate Loop: captures a fresh numbered UI map + previous failure reason +
     * excluded failed node IDs and asks LocalBrainEngine for an alternative plan without
     * repeating the failed element ID.
     */
    fun regenerateCurrentGoal(onCloseOverlay: () -> Unit = {}) {
        val goal = lastExternalGoal.ifBlank { _queueState.value.originalCommand }
        if (goal.isBlank()) return
        activeJob?.cancel()
        sessionStartMs = System.currentTimeMillis()
        mainHandler.post { onCloseOverlay() }

        activeJob = serviceScope.launch {
            val failedSnapshot = (lastFailedNodeIds + sessionMemory.state.value.lastFailedNodeIds).toMutableSet()
            val reason = lastFailureReason.ifBlank { "User requested Regenerate for an alternative UI action" }
            _queueState.update {
                it.copy(
                    isRunning = true,
                    pendingGate = null,
                    statusMessage = "Regenerate: Fresh screen map se alternative step try kar raha hu…"
                )
            }
            delay(450L)
            val outcome = runExternalReActTask(
                taskIndex = _queueState.value.currentTaskIndex.coerceAtLeast(0),
                taskGoal = goal,
                initialHistory = listOf("REGENERATE requested ($reason). Excluded node IDs: ${failedSnapshot.joinToString(",")}"),
                startTurn = 1,
                initialFailedNodeIds = failedSnapshot,
                initialFailureReason = reason
            )
            when (outcome) {
                ReactTaskOutcome.COMPLETED_SILENT -> finishQueueSilently("Playback started with no-break rule")
                ReactTaskOutcome.COMPLETED -> finishWithSpeech("Alternative plan complete ho gaya.", suppressAudio = false)
                ReactTaskOutcome.PAUSED_FOR_GATE -> Unit
                ReactTaskOutcome.FAILED -> finishWithSpeech("Alternative plan me matching element nahi mila.", suppressAudio = false, isError = true)
            }
        }
    }

    fun confirmPendingGate(onCloseOverlay: () -> Unit = {}) {
        val gate = _queueState.value.pendingGate ?: return
        mainHandler.post { onCloseOverlay() }
        activeJob?.cancel()

        activeJob = serviceScope.launch {
            _queueState.update { it.copy(pendingGate = null, isRunning = true) }
            delay(500L)
            if (gate.isExternalReActGate) {
                val resumedHistory = gate.reactHistorySnapshot +
                    "ASK_OK requested (${gate.reason}) -> User confirmed: OK, proceed with this action."
                val taskIndex = gate.taskIndex
                val reactOutcome = runExternalReActTask(
                    taskIndex = taskIndex,
                    taskGoal = gate.reactGoal,
                    initialHistory = resumedHistory,
                    startTurn = gate.reactNextTurn
                )
                if (reactOutcome == ReactTaskOutcome.PAUSED_FOR_GATE) return@launch
                markTaskStatus(
                    taskIndex,
                    if (reactOutcome == ReactTaskOutcome.COMPLETED_SILENT || reactOutcome == ReactTaskOutcome.COMPLETED) {
                        PlannedTaskStatus.COMPLETED
                    } else {
                        PlannedTaskStatus.FAILED
                    }
                )
                if (reactOutcome == ReactTaskOutcome.COMPLETED_SILENT) {
                    finishQueueSilently("Playback started with no-break rule")
                    return@launch
                }
                runFromTaskIndex(startIndex = taskIndex + 1, skipSafetyGateForStartIndex = false)
            } else {
                runFromTaskIndex(startIndex = gate.taskIndex, skipSafetyGateForStartIndex = true)
            }
        }
    }

    fun cancelPendingGate() {
        val gate = _queueState.value.pendingGate ?: return
        activeJob?.cancel()
        val taskIndex = gate.taskIndex
        markTaskStatus(taskIndex, PlannedTaskStatus.SKIPPED)
        _queueState.update { it.copy(pendingGate = null) }

        val tasks = _queueState.value.tasks
        val hasMore = taskIndex + 1 < tasks.size
        if (hasMore) {
            activeJob = serviceScope.launch {
                speakAndAwait("Theek hai, yeh step skip kar diya. Agla task chala raha hu.")
                runFromTaskIndex(startIndex = taskIndex + 1, skipSafetyGateForStartIndex = false)
            }
        } else {
            AutonomousNotificationHelper.cancel(appContext)
            service.clearNodeCache()
            val msg = "Theek hai, ${gate.reason.ifBlank { "action" }} cancel kar diya."
            _queueState.update {
                it.copy(isRunning = false, isCompleted = true, statusMessage = msg)
            }
            speakAsync(msg)
        }
    }

    fun stopTask(announce: Boolean = true) {
        activeJob?.cancel()
        activeJob = null
        service.clearNodeCache()
        AutonomousNotificationHelper.cancel(appContext)
        tts?.stop()
        val msg = "OmniVoice task queue rok di gayi."
        _queueState.update {
            it.copy(
                isRunning = false,
                pendingGate = null,
                statusMessage = msg,
                lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
            )
        }
        if (announce) {
            speakAsync(msg)
        }
    }

    fun release() {
        activeJob?.cancel()
        activeJob = null
        service.clearNodeCache()
        AutonomousNotificationHelper.cancel(appContext)
        mainHandler.removeCallbacksAndMessages(null)
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        isTtsReady = false
    }

    private suspend fun runFromTaskIndex(
        startIndex: Int,
        skipSafetyGateForStartIndex: Boolean
    ) {
        val total = _queueState.value.tasks.size
        var endedWithSilentMusic = false
        val completedSummaries = mutableListOf<String>()

        try {
            for (i in startIndex until total) {
                currentCoroutineContext().ensureActive()
                val task = _queueState.value.tasks[i]
                val isLastTask = i == total - 1
                val confirmedAlready = skipSafetyGateForStartIndex && i == startIndex

                // 1. Safety Gate Check (Mandatory before CALL, SEND_MESSAGE, DELETE, PAYMENT)
                if (task.requiresOk && !confirmedAlready) {
                    val prompt = buildSafetyPrompt(task)
                    markTaskStatus(i, PlannedTaskStatus.AWAITING_OK)
                    val gate = PendingQueueGate(
                        taskIndex = i,
                        prompt = prompt,
                        reason = task.humanSummary(),
                        isExternalReActGate = false
                    )
                    _queueState.update {
                        it.copy(
                            isRunning = false,
                            currentTaskIndex = i,
                            pendingGate = gate,
                            statusMessage = "Safety Gate: $prompt"
                        )
                    }
                    AutonomousNotificationHelper.showProgress(
                        appContext,
                        i + 1,
                        total,
                        "Awaiting OK: $prompt"
                    )
                    HapticFeedback.buzzSafetyGate(appContext)
                    launchSafetyGateOverlay(prompt)
                    return
                }

                markTaskStatus(i, PlannedTaskStatus.RUNNING)
                _queueState.update {
                    it.copy(
                        isRunning = true,
                        currentTaskIndex = i,
                        statusMessage = "Task ${i + 1}/$total: ${task.humanSummary()}",
                        lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
                    )
                }
                AutonomousNotificationHelper.showProgress(
                    appContext,
                    i + 1,
                    total,
                    "Task ${i + 1}/$total: ${task.humanSummary()}"
                )

                // 2. Dispatch INTERNAL (<0.2s) vs EXTERNAL (Accessibility ReAct)
                if (task.type == PlannedTaskType.INTERNAL) {
                    val outcome = executeInternalTask(task)
                    markTaskStatus(
                        i,
                        if (outcome.success) PlannedTaskStatus.COMPLETED else PlannedTaskStatus.FAILED
                    )
                    if (outcome.feedback.isNotBlank()) {
                        completedSummaries.add(outcome.feedback)
                    }
                    if (outcome.suppressTts) {
                        endedWithSilentMusic = true
                        if (isLastTask) {
                            finishQueueSilently(outcome.feedback.ifBlank { "Playback started with no-break rule" })
                            return
                        }
                    } else if (!isLastTask && activePrefs.spokenNarrationEnabled && outcome.feedback.isNotBlank()) {
                        // Brief between-task voice status for blind users
                        speakAndAwait(outcome.feedback)
                    }
                    delay(350L)
                } else {
                    val reactOutcome = runExternalReActTask(
                        taskIndex = i,
                        taskGoal = task.rawClause.ifBlank { task.value },
                        initialHistory = if (confirmedAlready) {
                            listOf("User confirmed: OK, proceed with ${task.humanSummary()}.")
                        } else {
                            emptyList()
                        },
                        startTurn = 1
                    )
                    if (reactOutcome == ReactTaskOutcome.PAUSED_FOR_GATE) return
                    markTaskStatus(
                        i,
                        if (reactOutcome == ReactTaskOutcome.COMPLETED || reactOutcome == ReactTaskOutcome.COMPLETED_SILENT) {
                            PlannedTaskStatus.COMPLETED
                        } else {
                            PlannedTaskStatus.FAILED
                        }
                    )
                    if (reactOutcome == ReactTaskOutcome.COMPLETED_SILENT) {
                        endedWithSilentMusic = true
                        if (isLastTask) {
                            finishQueueSilently("Playback started with no-break rule")
                            return
                        }
                    }
                }
            }

            if (endedWithSilentMusic) {
                finishQueueSilently("Queue complete (playback active).")
            } else {
                val finalSummary = when {
                    completedSummaries.size == 1 -> completedSummaries.first()
                    completedSummaries.isNotEmpty() -> "Sabhi $total tasks complete ho gaye."
                    else -> "Task complete ho gaya."
                }
                finishWithSpeech(finalSummary, suppressAudio = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val errMsg = e.localizedMessage ?: "Task queue me error aaya."
            finishWithSpeech(errMsg, suppressAudio = false, isError = true)
        } finally {
            service.clearNodeCache()
        }
    }

    private data class InternalTaskOutcome(
        val success: Boolean,
        val feedback: String,
        val suppressTts: Boolean = false
    )

    private suspend fun executeInternalTask(task: PlannedTask): InternalTaskOutcome {
        return when (task.action) {
            "CALL" -> {
                val match = safeCaller.findContactOrNumber(task.rawClause.ifBlank { task.target })
                if (match == null) {
                    InternalTaskOutcome(false, "${task.target.ifBlank { "Contact" }} nahi mila.")
                } else {
                    val msg = withContext(Dispatchers.Main) { safeCaller.placeCall(match.number) }
                    InternalTaskOutcome(true, msg)
                }
            }

            "READ_PDF" -> {
                val query = task.target.ifBlank {
                    when (val parsed = BlindFileAssistant.parsePdfCommand(task.rawClause)) {
                        is com.example.actions.PdfVoiceCommand.ReadPdfAloud -> parsed.query
                        else -> ""
                    }
                }
                val msg = BlindFileAssistant.startReadingPdfByQuery(appContext, query) { text, onDone ->
                    speakAsync(text, onDone)
                }
                InternalTaskOutcome(true, msg, suppressTts = true)
            }

            "DOWNLOAD_FILE" -> {
                val url = task.value.ifBlank { BlindFileAssistant.parseFileDownloadUrl(task.rawClause).orEmpty() }
                val msg = BlindFileAssistant.downloadFileFromUrl(appContext, url) { completionSpeech ->
                    HapticFeedback.buzzQueueComplete(appContext)
                    speakAsync(completionSpeech)
                }
                InternalTaskOutcome(true, msg)
            }

            "LOCK_SCREEN" -> {
                val locked = withContext(Dispatchers.Main) { service.lockScreen() }
                InternalTaskOutcome(locked, if (locked) "Screen lock kar di." else "Screen lock failed.")
            }

            "POWER_MENU" -> {
                val ok = withContext(Dispatchers.Main) { service.openPowerMenu() }
                InternalTaskOutcome(ok, if (ok) "Power menu khol diya." else "Power menu nahi khul paya.")
            }

            else -> {
                val cmd = task.toExecutableCommand()
                val res = withContext(Dispatchers.Main) { localRouter.route(cmd, allowCompoundBypass = false) }
                if (res.handled) {
                    InternalTaskOutcome(
                        success = true,
                        feedback = res.feedback,
                        suppressTts = res.suppressTts
                    )
                } else {
                    InternalTaskOutcome(false, "$cmd execute nahi ho paya.")
                }
            }
        }
    }

    private enum class ReactTaskOutcome {
        COMPLETED,
        COMPLETED_SILENT,
        PAUSED_FOR_GATE,
        FAILED
    }

    private suspend fun runExternalReActTask(
        taskIndex: Int,
        taskGoal: String,
        initialHistory: List<String>,
        startTurn: Int,
        initialFailedNodeIds: Set<Int> = emptySet(),
        initialFailureReason: String = ""
    ): ReactTaskOutcome {
        lastExternalGoal = taskGoal
        val history = initialHistory.toMutableList()
        val failedNodeIds = initialFailedNodeIds.toMutableSet()
        var currentFailureReason = initialFailureReason
        var previousFingerprint = ""
        var stuckCount = 0

        for (turn in startTurn..MAX_REACT_STEPS) {
            currentCoroutineContext().ensureActive()
            try {
                val preSnapshot = service.captureNumberedScreenSnapshot()
                if (preSnapshot.packageName != "unknown") {
                    sessionMemory.updateForegroundPackage(preSnapshot.packageName)
                }
                if (preSnapshot.fingerprint == previousFingerprint && previousFingerprint.isNotEmpty()) {
                    stuckCount++
                } else {
                    stuckCount = 0
                }
                previousFingerprint = preSnapshot.fingerprint

                val screenElementsForBrain = if (stuckCount >= 2) {
                    "${preSnapshot.formattedElements}\n[HINT: Screen unchanged after last action. Try a different button, CLICK_NTH_ITEM, SCROLL_DOWN, or BACK.]"
                } else {
                    preSnapshot.formattedElements
                }

                _queueState.update {
                    it.copy(
                        activeStep = turn,
                        statusMessage = "External Step $turn/$MAX_REACT_STEPS: Screen observe kar raha hu…",
                        lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
                    )
                }
                AutonomousNotificationHelper.showProgress(
                    appContext,
                    turn,
                    MAX_REACT_STEPS,
                    "Step $turn/$MAX_REACT_STEPS: $taskGoal"
                )

                val decision = LocalBrainEngine.decideNextAction(
                    context = appContext,
                    userGoal = taskGoal,
                    stepHistory = history,
                    currentApp = preSnapshot.packageName,
                    screenElements = screenElementsForBrain,
                    prefs = activePrefs,
                    failedNodeIds = failedNodeIds.toSet(),
                    previousFailureReason = currentFailureReason,
                    sessionContext = sessionMemory.asPromptContext(),
                    habitContext = habitEngine.asPromptContext()
                ) { status ->
                    _queueState.update { it.copy(statusMessage = status) }
                }

                when (decision) {
                    is AgentTurnResult.Error -> return ReactTaskOutcome.FAILED
                    is AgentTurnResult.Success -> {
                        val action = decision.agentAction
                        when (action.action) {
                            "DONE" -> {
                                return if (action.speak.isBlank()) {
                                    ReactTaskOutcome.COMPLETED_SILENT
                                } else {
                                    if (activePrefs.spokenNarrationEnabled) {
                                        speakAndAwait(action.speak)
                                    }
                                    ReactTaskOutcome.COMPLETED
                                }
                            }

                            "FAIL" -> {
                                if (action.speak.isNotBlank()) speakAndAwait(action.speak)
                                return ReactTaskOutcome.FAILED
                            }

                            "ASK_OK" -> {
                                markTaskStatus(taskIndex, PlannedTaskStatus.AWAITING_OK)
                                val gate = PendingQueueGate(
                                    taskIndex = taskIndex,
                                    prompt = action.speak,
                                    reason = action.reason.ifBlank { taskGoal },
                                    isExternalReActGate = true,
                                    reactHistorySnapshot = history.toList(),
                                    reactNextTurn = turn + 1,
                                    reactGoal = taskGoal
                                )
                                _queueState.update {
                                    it.copy(
                                        isRunning = false,
                                        pendingGate = gate,
                                        statusMessage = "Safety Gate: ${action.speak}"
                                    )
                                }
                                HapticFeedback.buzzSafetyGate(appContext)
                                launchSafetyGateOverlay(action.speak)
                                return ReactTaskOutcome.PAUSED_FOR_GATE
                            }

                            else -> {
                                val outcome = stepExecutor.executeSingleAction(action)
                                val postSnap = if (outcome.checkScreenChange) {
                                    service.captureScreenFingerprintOnly()
                                } else {
                                    null
                                }
                                val screenUnchanged = postSnap != null && postSnap.fingerprint == preSnapshot.fingerprint
                                if (!outcome.success || screenUnchanged) {
                                    if (action.id > 0) {
                                        failedNodeIds.add(action.id)
                                        lastFailedNodeIds.add(action.id)
                                    }
                                    currentFailureReason = if (!outcome.success) {
                                        "${action.action}(${action.id}) failed"
                                    } else {
                                        "${action.action}(${action.id}) left screen unchanged"
                                    }
                                    lastFailureReason = currentFailureReason
                                    sessionMemory.recordFailure(action.id.takeIf { it > 0 }, currentFailureReason)
                                } else {
                                    currentFailureReason = ""
                                    if (action.action == "CLICK_ID" || action.action == "CLICK_NTH_ITEM") {
                                        sessionMemory.recordClickedItem(action.reason.ifBlank { action.value })
                                    }
                                }
                                val suffix = if (postSnap != null) {
                                    if (screenUnchanged) " (screen unchanged -> auto-regenerating alternative)"
                                    else " (screen updated: ${postSnap.packageName})"
                                } else {
                                    ""
                                }
                                history.add("${outcome.historyEntry}$suffix")
                            }
                        }
                    }
                }
            } finally {
                // Zero lingering AccessibilityNodeInfo references between turns
                service.clearNodeCache()
                val heapMb = MemoryUsageLogger.logTurnHeapUsage(turn, service.retainedNodeCount())
                _queueState.update { it.copy(lastHeapMb = heapMb) }
            }
        }
        return ReactTaskOutcome.COMPLETED
    }

    private fun buildSafetyPrompt(task: PlannedTask): String {
        return when (task.action) {
            "CALL" -> {
                val match = safeCaller.findContactOrNumber(task.rawClause.ifBlank { task.target })
                if (match != null) {
                    "${match.name} (${match.number}) ko call karu? OK boliye."
                } else {
                    "${task.target.ifBlank { "Contact" }} ko call karu? OK boliye."
                }
            }
            "SEND_MESSAGE" -> "${task.humanSummary()} bheju? OK boliye."
            "DELETE" -> "${task.humanSummary()} delete karu? OK boliye."
            "LOCK_SCREEN" -> "Phone screen lock karu? OK boliye."
            "PAYMENT" -> "${task.humanSummary()} payment aage badhau? OK boliye."
            else -> "${task.humanSummary()} karu? OK boliye."
        }
    }

    private fun launchSafetyGateOverlay(prompt: String) {
        val intent = Intent(appContext, VoiceOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(VoiceOverlayActivity.EXTRA_RESUME_SAFETY_GATE, true)
            putExtra(VoiceOverlayActivity.EXTRA_SAFETY_PROMPT, prompt)
        }
        runCatching { appContext.startActivity(intent) }
    }

    private fun finishQueueSilently(reason: String) {
        AutonomousNotificationHelper.cancel(appContext)
        service.clearNodeCache()
        val state = _queueState.value
        _queueState.update {
            it.copy(
                isRunning = false,
                isCompleted = true,
                pendingGate = null,
                statusMessage = reason,
                lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
            )
        }
        ActivityLogStore.record(
            command = state.originalCommand,
            tier = ExecutionTier.TASK_QUEUE,
            response = reason,
            latencyMs = System.currentTimeMillis() - sessionStartMs,
            stepCount = state.tasks.size
        )
    }

    private fun finishWithSpeech(message: String, suppressAudio: Boolean, isError: Boolean = false) {
        AutonomousNotificationHelper.cancel(appContext)
        service.clearNodeCache()
        val state = _queueState.value
        _queueState.update {
            it.copy(
                isRunning = false,
                isCompleted = true,
                pendingGate = null,
                statusMessage = message,
                lastHeapMb = MemoryUsageLogger.currentHeapUsedMb()
            )
        }
        ActivityLogStore.record(
            command = state.originalCommand,
            tier = ExecutionTier.TASK_QUEUE,
            response = message,
            latencyMs = System.currentTimeMillis() - sessionStartMs,
            stepCount = state.tasks.size,
            isError = isError
        )
        if (!suppressAudio) {
            if (isError) HapticFeedback.buzzError(appContext) else HapticFeedback.buzzQueueComplete(appContext)
            if (message.isNotBlank()) {
                speakAsync(message) {
                    WakeWordService.resumeAfterCommand(appContext, delayMs = 300L)
                }
                return
            }
        }
        WakeWordService.resumeAfterCommand(appContext, delayMs = 300L)
    }

    private fun markTaskStatus(index: Int, status: PlannedTaskStatus) {
        _queueState.update { current ->
            if (index !in current.tasks.indices) return@update current
            val mutable = current.tasks.toMutableList()
            mutable[index] = mutable[index].copy(status = status)
            current.copy(tasks = mutable)
        }
    }

    private fun speakAsync(text: String, onDone: (() -> Unit)? = null) {
        if (!isTtsReady || text.isBlank()) {
            onDone?.invoke()
            return
        }
        val utteranceId = "omni_queue_${System.currentTimeMillis()}"
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId) mainHandler.post { onDone?.invoke() }
            }
            override fun onError(id: String?, errorCode: Int) {
                if (id == utteranceId) mainHandler.post { onDone?.invoke() }
            }
            override fun onDone(id: String?) {
                if (id == utteranceId) mainHandler.post { onDone?.invoke() }
            }
        })
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private suspend fun speakAndAwait(text: String) {
        if (!isTtsReady || text.isBlank()) return
        val done = CompletableDeferred<Unit>()
        speakAsync(text) {
            if (!done.isCompleted) done.complete(Unit)
        }
        // Guard timeout so TTS never stalls the queue
        val timeoutJob = serviceScope.launch {
            delay(5_500L)
            if (!done.isCompleted) done.complete(Unit)
        }
        done.await()
        timeoutJob.cancel()
    }
}
