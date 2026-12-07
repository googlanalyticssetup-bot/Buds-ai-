package com.example.brain

import android.content.Context
import android.content.Intent
import com.example.actions.ExecutionTier
import com.example.routines.UserPrefsState
import com.example.service.OmniAccessibilityService
import com.example.speech.SpeechManager
import com.example.ui.VoiceOverlayActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PendingAutonomousGate(
    val userGoal: String,
    val prompt: String,
    val reason: String,
    val nextStep: Int,
    val history: List<String>,
    val prefs: UserPrefsState,
    val sessionStartMs: Long,
    val executedUiSteps: Int
)

data class AutonomousTaskState(
    val isRunning: Boolean = false,
    val userGoal: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = AutonomousLoopManager.MAX_STEPS,
    val statusMessage: String = "",
    val lastAction: String = "",
    val lastHeapMb: Double? = null,
    val pendingGate: PendingAutonomousGate? = null,
    val isError: Boolean = false
)

/**
 * Autonomous Observe-Think-Act (ReAct) Loop Manager hosted inside OmniAccessibilityService's
 * CoroutineScope so multi-step tasks continue smoothly across Chrome, YouTube, My Files, and
 * WhatsApp even after VoiceOverlayActivity closes.
 */
class AutonomousLoopManager(
    private val service: OmniAccessibilityService,
    private val scope: CoroutineScope
) {
    companion object {
        const val MAX_STEPS = 15
        private const val OVERLAY_CLOSE_SETTLE_MS = 380L
        private const val POST_ACTION_VERIFY_DELAY_MS = 300L

        private val _taskState = MutableStateFlow(AutonomousTaskState())
        val taskState: StateFlow<AutonomousTaskState> = _taskState.asStateFlow()

        fun clearTerminalState() {
            _taskState.update {
                if (it.isRunning || it.pendingGate != null) it else AutonomousTaskState()
            }
        }
    }

    private val appContext: Context = service.applicationContext
    private val aiPlanner = AIPlanner()
    private val stepExecutor = StepExecutor(appContext)
    private val geminiTts = GeminiTtsSynthesizer()
    private var speechManager: SpeechManager? = null
    private var activeLoopJob: Job? = null

    private fun getOrCreateTts(): SpeechManager {
        speechManager?.let { return it }
        val mgr = SpeechManager(
            context = appContext,
            onPartialResult = {},
            onFinalResult = {},
            onListeningStateChanged = {},
            onRmsChanged = {},
            onError = {}
        )
        speechManager = mgr
        return mgr
    }

    private fun speakStatus(text: String, useGeminiTts: Boolean, onDone: (() -> Unit)? = null) {
        if (text.isBlank()) {
            onDone?.invoke()
            return
        }
        if (useGeminiTts) {
            scope.launch {
                val played = geminiTts.speakIfAvailable(text)
                if (played) {
                    onDone?.invoke()
                } else {
                    getOrCreateTts().speak(text, onDone)
                }
            }
        } else {
            getOrCreateTts().speak(text, onDone)
        }
    }

    /**
     * Starts a new multi-step autonomous task.
     * Immediately invokes [onCloseOverlay] so VoiceOverlayActivity finishes and the target app
     * remains completely in focus before Turn 1 observes the screen.
     */
    fun startTask(
        userGoal: String,
        prefs: UserPrefsState,
        onCloseOverlay: () -> Unit = {}
    ) {
        val cleanedGoal = userGoal.trim()
        if (cleanedGoal.isEmpty()) return

        activeLoopJob?.cancel()
        getOrCreateTts().setLanguage(prefs.defaultLanguage)

        // Close VoiceOverlayActivity right away so the target app stays in focus
        onCloseOverlay()

        val startMs = System.currentTimeMillis()
        activeLoopJob = scope.launch {
            delay(OVERLAY_CLOSE_SETTLE_MS)
            runLoop(
                userGoal = cleanedGoal,
                initialHistory = emptyList(),
                startStep = 1,
                prefs = prefs,
                sessionStartMs = startMs,
                initialExecutedSteps = 0
            )
        }
    }

    /**
     * Resumes a task paused at ASK_OK after the user says "OK" / "Haan" or taps Confirm.
     */
    fun confirmPendingGate(onCloseOverlay: () -> Unit = {}) {
        val gate = _taskState.value.pendingGate ?: return
        activeLoopJob?.cancel()
        onCloseOverlay()

        val resumedHistory = gate.history +
            "ASK_OK(${gate.reason}) -> User confirmed OK, proceed now."
        activeLoopJob = scope.launch {
            delay(OVERLAY_CLOSE_SETTLE_MS)
            runLoop(
                userGoal = gate.userGoal,
                initialHistory = resumedHistory,
                startStep = gate.nextStep,
                prefs = gate.prefs,
                sessionStartMs = gate.sessionStartMs,
                initialExecutedSteps = gate.executedUiSteps
            )
        }
    }

    /**
     * Cancels a task paused at ASK_OK after the user says "Cancel" / "Nahi".
     */
    fun cancelPendingGate() {
        val gate = _taskState.value.pendingGate ?: return
        activeLoopJob?.cancel()
        activeLoopJob = null
        AutonomousNotificationHelper.cancel(appContext)
        _taskState.value = AutonomousTaskState(
            isRunning = false,
            userGoal = gate.userGoal,
            currentStep = gate.nextStep - 1,
            statusMessage = "Theek hai, ${gate.reason.ifBlank { "action" }} cancel kar diya.",
            pendingGate = null
        )
        ActivityLogStore.record(
            command = "Cancel: ${gate.userGoal}",
            tier = ExecutionTier.SAFETY_GATE,
            response = "User cancelled autonomous task at ASK_OK Safety Gate.",
            latencyMs = System.currentTimeMillis() - gate.sessionStartMs,
            stepCount = gate.executedUiSteps
        )
        speakStatus("Theek hai, cancel kar diya.", false)
    }

    /**
     * Immediately stops any active ReAct loop (e.g. via notification "STOP TASK" button or UI).
     */
    fun stopTask(announce: Boolean = true) {
        val hadActive = activeLoopJob != null || _taskState.value.isRunning || _taskState.value.pendingGate != null
        activeLoopJob?.cancel()
        activeLoopJob = null
        AutonomousNotificationHelper.cancel(appContext)
        service.clearNodeCache()

        if (hadActive) {
            val prevGoal = _taskState.value.userGoal
            val prevStep = _taskState.value.currentStep
            _taskState.value = AutonomousTaskState(
                isRunning = false,
                userGoal = prevGoal,
                currentStep = prevStep,
                statusMessage = "Task rok diya gaya.",
                pendingGate = null
            )
            ActivityLogStore.record(
                command = prevGoal.ifBlank { "Autonomous Task" },
                tier = ExecutionTier.AI_PLANNER,
                response = "Stopped by user at step $prevStep.",
                latencyMs = 1L,
                stepCount = prevStep
            )
            if (announce) {
                speakStatus("Task rok diya.", false)
            }
        }
    }

    private suspend fun runLoop(
        userGoal: String,
        initialHistory: List<String>,
        startStep: Int,
        prefs: UserPrefsState,
        sessionStartMs: Long,
        initialExecutedSteps: Int
    ) {
        val targetTier = if (prefs.enableDeepThinking) ExecutionTier.DEEP_THINK else ExecutionTier.AI_PLANNER
        val history = initialHistory.toMutableList()
        var executedSteps = initialExecutedSteps
        var unchangedScreenHint = ""

        try {
            for (step in startStep..MAX_STEPS) {
                currentCoroutineContext().ensureActive()

                try {
                    // a) OBSERVE: Capture live package + numbered interactive elements (max 40)
                    val preSnapshot = service.captureNumberedScreenSnapshot()
                    val currentPkg = preSnapshot.packageName
                    val observeText = "Observing $currentPkg (${preSnapshot.elementCount} items)…"

                    _taskState.value = AutonomousTaskState(
                        isRunning = true,
                        userGoal = userGoal,
                        currentStep = step,
                        maxSteps = MAX_STEPS,
                        statusMessage = observeText,
                        lastAction = "OBSERVE"
                    )
                    AutonomousNotificationHelper.showProgress(appContext, step, MAX_STEPS, observeText)

                    // b) THINK: Send USER_GOAL + compressed last 5 steps + current screen elements
                    val compressedHistory = history.takeLast(5).toMutableList().apply {
                        if (unchangedScreenHint.isNotBlank()) {
                            add(unchangedScreenHint)
                        }
                    }
                    unchangedScreenHint = ""

                    val decision = aiPlanner.decideNextAction(
                        userGoal = userGoal,
                        stepHistory = compressedHistory,
                        currentApp = currentPkg,
                        screenElements = preSnapshot.formattedElements,
                        prefs = prefs
                    ) { progressMsg ->
                        _taskState.update { it.copy(statusMessage = progressMsg) }
                    }

                    when (decision) {
                        is AgentTurnResult.Error -> {
                            AutonomousNotificationHelper.cancel(appContext)
                            _taskState.value = AutonomousTaskState(
                                isRunning = false,
                                userGoal = userGoal,
                                currentStep = step,
                                statusMessage = decision.message,
                                isError = true
                            )
                            ActivityLogStore.record(
                                command = userGoal,
                                tier = targetTier,
                                response = decision.message,
                                latencyMs = System.currentTimeMillis() - sessionStartMs,
                                stepCount = executedSteps,
                                isError = true
                            )
                            speakStatus("AI planner me dikkat aayi, dubara try karein.", false)
                            return
                        }

                        is AgentTurnResult.Success -> {
                            val action = decision.agentAction
                            val reasonLabel = action.reason.ifBlank { action.action }

                            // e) Handle DONE, FAIL, ASK_OK
                            when (action.action) {
                                "DONE" -> {
                                    AutonomousNotificationHelper.cancel(appContext)
                                    val displaySummary = action.speak.ifBlank {
                                        action.reason.ifBlank { "Playback started with no-break rule" }
                                    }
                                    _taskState.value = AutonomousTaskState(
                                        isRunning = false,
                                        userGoal = userGoal,
                                        currentStep = step,
                                        statusMessage = displaySummary,
                                        lastAction = "DONE"
                                    )
                                    ActivityLogStore.record(
                                        command = userGoal,
                                        tier = targetTier,
                                        response = displaySummary,
                                        latencyMs = System.currentTimeMillis() - sessionStartMs,
                                        stepCount = executedSteps
                                    )
                                    // STRICT NO-BREAK RULE: skip TTS completely when speak is empty ("")
                                    if (action.speak.isNotBlank()) {
                                        speakStatus(action.speak, prefs.useGeminiTts)
                                    }
                                    return
                                }

                                "FAIL" -> {
                                    AutonomousNotificationHelper.cancel(appContext)
                                    _taskState.value = AutonomousTaskState(
                                        isRunning = false,
                                        userGoal = userGoal,
                                        currentStep = step,
                                        statusMessage = action.speak,
                                        lastAction = "FAIL",
                                        isError = true
                                    )
                                    ActivityLogStore.record(
                                        command = userGoal,
                                        tier = targetTier,
                                        response = action.speak,
                                        latencyMs = System.currentTimeMillis() - sessionStartMs,
                                        stepCount = executedSteps,
                                        isError = true
                                    )
                                    speakStatus(action.speak, false)
                                    return
                                }

                                "ASK_OK" -> {
                                    val gate = PendingAutonomousGate(
                                        userGoal = userGoal,
                                        prompt = action.speak,
                                        reason = reasonLabel,
                                        nextStep = step + 1,
                                        history = history.toList(),
                                        prefs = prefs,
                                        sessionStartMs = sessionStartMs,
                                        executedUiSteps = executedSteps
                                    )
                                    _taskState.value = AutonomousTaskState(
                                        isRunning = false,
                                        userGoal = userGoal,
                                        currentStep = step,
                                        statusMessage = action.speak,
                                        lastAction = "ASK_OK",
                                        pendingGate = gate
                                    )
                                    AutonomousNotificationHelper.showProgress(
                                        appContext,
                                        step,
                                        MAX_STEPS,
                                        "Waiting for OK: ${action.speak}"
                                    )
                                    ActivityLogStore.record(
                                        command = userGoal,
                                        tier = ExecutionTier.SAFETY_GATE,
                                        response = "Paused at step $step (ASK_OK): ${action.speak}",
                                        latencyMs = System.currentTimeMillis() - sessionStartMs,
                                        stepCount = executedSteps
                                    )
                                    speakStatus(action.speak, false) {
                                        launchOverlayForSafetyGate()
                                    }
                                    return
                                }

                                else -> {
                                    // c) ACT: Execute single atomic action
                                    val actionStatus = "${action.action}: $reasonLabel"
                                    _taskState.update {
                                        it.copy(
                                            currentStep = step,
                                            statusMessage = actionStatus,
                                            lastAction = action.action
                                        )
                                    }
                                    AutonomousNotificationHelper.showProgress(
                                        appContext,
                                        step,
                                        MAX_STEPS,
                                        actionStatus
                                    )

                                    val outcome = stepExecutor.executeSingleAction(action)
                                    executedSteps++

                                    // Release cached AccessibilityNodeInfo objects immediately after acting
                                    service.clearNodeCache()

                                    // d) VERIFY / WAIT: Zero-retention screen hash diff detection
                                    if (outcome.checkScreenChange) {
                                        delay(POST_ACTION_VERIFY_DELAY_MS)
                                        val postSnapshot = service.captureScreenFingerprintOnly()
                                        if (postSnapshot.fingerprint == preSnapshot.fingerprint) {
                                            unchangedScreenHint =
                                                "HINT: Last action (${action.action}) did NOT change the screen. Try a different ID, LONG_CLICK_ID, or SCROLL_DOWN."
                                            history.add("${outcome.historyEntry} (screen unchanged)")
                                        } else {
                                            history.add("${outcome.historyEntry} (screen changed: ${postSnapshot.packageName})")
                                        }
                                    } else {
                                        history.add(outcome.historyEntry)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    // Guaranteed per-turn node recycling & GC eligibility on every exit path
                    service.clearNodeCache()
                    val snapshot = MemoryUsageLogger.logTurnHeapUsage(
                        step = step,
                        actionLabel = _taskState.value.lastAction.ifBlank { "TURN" },
                        retainedNodes = service.retainedNodeCount()
                    )
                    _taskState.update { it.copy(lastHeapMb = snapshot.totalAllocatedMb) }
                }
            }

            // Hard loop cap reached
            AutonomousNotificationHelper.cancel(appContext)
            val capMsg = "$MAX_STEPS steps poore ho gaye, safe limit par task rok diya."
            _taskState.value = AutonomousTaskState(
                isRunning = false,
                userGoal = userGoal,
                currentStep = MAX_STEPS,
                statusMessage = capMsg,
                lastAction = "LIMIT_REACHED"
            )
            ActivityLogStore.record(
                command = userGoal,
                tier = targetTier,
                response = capMsg,
                latencyMs = System.currentTimeMillis() - sessionStartMs,
                stepCount = executedSteps
            )
            speakStatus(capMsg, false)
        } catch (e: CancellationException) {
            AutonomousNotificationHelper.cancel(appContext)
            throw e
        } catch (e: Exception) {
            AutonomousNotificationHelper.cancel(appContext)
            val errMsg = e.localizedMessage ?: "Autonomous task me error aaya."
            _taskState.value = AutonomousTaskState(
                isRunning = false,
                userGoal = userGoal,
                statusMessage = errMsg,
                isError = true
            )
            ActivityLogStore.record(
                command = userGoal,
                tier = targetTier,
                response = errMsg,
                latencyMs = System.currentTimeMillis() - sessionStartMs,
                stepCount = executedSteps,
                isError = true
            )
            speakStatus("Task chalane me error aaya.", false)
        } finally {
            service.clearNodeCache()
        }
    }

    private fun launchOverlayForSafetyGate() {
        val intent = Intent(appContext, VoiceOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, true)
            putExtra(VoiceOverlayActivity.EXTRA_RESUME_SAFETY_GATE, true)
        }
        runCatching { appContext.startActivity(intent) }
    }

    fun release() {
        activeLoopJob?.cancel()
        activeLoopJob = null
        AutonomousNotificationHelper.cancel(appContext)
        service.clearNodeCache()
        speechManager?.release()
        speechManager = null
    }
}
