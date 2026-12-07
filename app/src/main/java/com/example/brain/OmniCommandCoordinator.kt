package com.example.brain

import android.content.Context
import com.example.actions.ExecutionTier
import com.example.actions.LocalActionRouter
import com.example.actions.SafeCaller
import com.example.actions.SafetyDecision
import com.example.actions.SafetyGateParser
import com.example.routines.RoutineRunner
import com.example.routines.UserPreferencesRepository
import com.example.routines.UserPrefsState
import com.example.service.OmniAccessibilityService
import com.example.service.ScreenSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PendingSafetyAction(
    val title: String,
    val prompt: String,
    val actionCategory: String,
    val managesOwnCompletion: Boolean = false,
    val onConfirm: suspend () -> String
)

data class StepProgressState(
    val current: Int,
    val total: Int,
    val description: String
)

data class VoiceSessionUiState(
    val isListening: Boolean = false,
    val isProcessing: Boolean = false,
    val rmsDb: Float = 0f,
    val languageCode: String = "en-IN",
    val transcript: String = "Boliye, main sun raha hu…",
    val statusResponse: String = "",
    val activeTier: ExecutionTier = ExecutionTier.IDLE,
    val pendingSafetyAction: PendingSafetyAction? = null,
    val stepProgress: StepProgressState? = null,
    val errorMessage: String? = null
)

/**
 * Central Hybrid Intent Orchestrator enforcing strict Tier-1-first routing:
 * 1) Pending Safety Gate Confirmation (supports resuming paused Autonomous Agent workflows)
 * 2) Bixby-Style Voice Routines (Offline)
 * 3) SafeCaller (Contacts + Mandatory Safety Gate)
 * 4) Tier 1 Local Fast-Path Router (Torch, Wi-Fi/BT, Volume, Alarm, Battery, Notifications, Fingers, App Launch)
 * 5) Tier 2 Firebase AI Logic:
 *    - Live Google Search Grounding for real-time Q&A
 *    - Step-by-step OmniVoice Autonomous Android Agent loop (Observe -> Decide 1 Action -> Act -> Repeat)
 */
class OmniCommandCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    private val onSpeak: (text: String, useGeminiTts: Boolean, onDone: (() -> Unit)?) -> Unit,
    private val onReopenMic: () -> Unit,
    private val onDismissOverlay: () -> Unit = {}
) {
    companion object {
        const val MAX_AGENT_TURNS = 15
    }

    private val appContext = context.applicationContext
    private val localRouter = LocalActionRouter(appContext)
    private val safeCaller = SafeCaller(appContext)
    private val prefsRepo = UserPreferencesRepository(appContext)
    private val routineRunner = RoutineRunner(appContext)
    private val aiPlanner = AIPlanner()
    private val stepExecutor = StepExecutor(appContext)

    private val _uiState = MutableStateFlow(VoiceSessionUiState())
    val uiState: StateFlow<VoiceSessionUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null

    fun setLanguage(langCode: String) {
        _uiState.update { it.copy(languageCode = langCode) }
    }

    fun updateListening(listening: Boolean) {
        _uiState.update {
            it.copy(
                isListening = listening,
                errorMessage = if (listening) null else it.errorMessage
            )
        }
    }

    fun updateRms(rmsDb: Float) {
        _uiState.update { it.copy(rmsDb = rmsDb) }
    }

    fun updatePartialTranscript(partial: String) {
        _uiState.update { it.copy(transcript = partial, errorMessage = null) }
    }

    fun updateSpeechError(message: String) {
        _uiState.update {
            it.copy(
                isListening = false,
                errorMessage = message,
                statusResponse = message
            )
        }
    }

    fun cancelActiveTask() {
        activeJob?.cancel()
        activeJob = null
        OmniAccessibilityService.instance?.stopAutonomousTask(announce = false)
        _uiState.update {
            it.copy(
                isProcessing = false,
                pendingSafetyAction = null,
                stepProgress = null,
                activeTier = ExecutionTier.IDLE,
                statusResponse = "Task cancel kar diya."
            )
        }
    }

    fun confirmPendingSafetyAction() {
        val autonomousGate = AutonomousLoopManager.taskState.value.pendingGate
        if (autonomousGate != null && OmniAccessibilityService.instance != null) {
            _uiState.update { it.copy(pendingSafetyAction = null, isProcessing = false) }
            OmniAccessibilityService.instance?.confirmAutonomousSafetyGate(onCloseOverlay = onDismissOverlay)
            return
        }
        val pending = _uiState.value.pendingSafetyAction ?: return
        activeJob?.cancel()
        activeJob = scope.launch {
            executeConfirmedAction(pending)
        }
    }

    fun cancelPendingSafetyAction() {
        val autonomousGate = AutonomousLoopManager.taskState.value.pendingGate
        if (autonomousGate != null && OmniAccessibilityService.instance != null) {
            _uiState.update {
                it.copy(
                    pendingSafetyAction = null,
                    isProcessing = false,
                    stepProgress = null,
                    activeTier = ExecutionTier.IDLE,
                    statusResponse = "Theek hai, ${autonomousGate.reason.ifBlank { "action" }} cancel kar diya."
                )
            }
            OmniAccessibilityService.instance?.cancelAutonomousSafetyGate()
            return
        }
        val pending = _uiState.value.pendingSafetyAction ?: return
        _uiState.update {
            it.copy(
                pendingSafetyAction = null,
                isProcessing = false,
                stepProgress = null,
                activeTier = ExecutionTier.IDLE,
                statusResponse = "Theek hai, ${pending.title} cancel kar diya.",
                errorMessage = null
            )
        }
        ActivityLogStore.record(
            command = "Cancel: ${pending.title}",
            tier = ExecutionTier.SAFETY_GATE,
            response = "User cancelled action at Safety Gate.",
            latencyMs = 1L
        )
        onSpeak("Theek hai, cancel kar diya.", false, null)
    }

    fun handleCommand(rawCommand: String, autoDismissOnUiAutomation: Boolean = false) {
        val cleaned = rawCommand.trim()
        if (cleaned.isEmpty()) return

        activeJob?.cancel()
        activeJob = scope.launch {
            val startTime = System.currentTimeMillis()
            _uiState.update {
                it.copy(
                    transcript = cleaned,
                    errorMessage = null,
                    stepProgress = null
                )
            }

            // 1. Check Pending Safety Gate Confirmation FIRST (Local or Service-Hosted Autonomous Gate)
            val autonomousGate = AutonomousLoopManager.taskState.value.pendingGate
            if (autonomousGate != null && OmniAccessibilityService.instance != null) {
                when (SafetyGateParser.parse(cleaned)) {
                    SafetyDecision.CONFIRM -> {
                        OmniAccessibilityService.instance?.confirmAutonomousSafetyGate(
                            onCloseOverlay = { if (autoDismissOnUiAutomation) onDismissOverlay() }
                        )
                    }
                    SafetyDecision.CANCEL -> {
                        OmniAccessibilityService.instance?.cancelAutonomousSafetyGate()
                    }
                    SafetyDecision.UNCLEAR -> {
                        val reprompt = "Confirm karne ke liye OK ya Cancel boliye."
                        _uiState.update { it.copy(statusResponse = reprompt) }
                        onSpeak(reprompt, false) { onReopenMic() }
                    }
                }
                return@launch
            }

            val pending = _uiState.value.pendingSafetyAction
            if (pending != null) {
                when (SafetyGateParser.parse(cleaned)) {
                    SafetyDecision.CONFIRM -> {
                        executeConfirmedAction(pending, autoDismissOnUiAutomation)
                    }
                    SafetyDecision.CANCEL -> {
                        cancelPendingSafetyAction()
                    }
                    SafetyDecision.UNCLEAR -> {
                        val reprompt = "Confirm karne ke liye OK ya Cancel boliye."
                        _uiState.update { it.copy(statusResponse = reprompt) }
                        onSpeak(reprompt, false) { onReopenMic() }
                    }
                }
                return@launch
            }

            // 2. Check Bixby-Style Voice Routines (Offline Fast-Path)
            val matchedRoutine = prefsRepo.findVoiceRoutine(cleaned)
            if (matchedRoutine != null) {
                val feedback = routineRunner.run(matchedRoutine)
                val latency = System.currentTimeMillis() - startTime
                _uiState.update {
                    it.copy(
                        activeTier = ExecutionTier.ROUTINE,
                        statusResponse = feedback,
                        isProcessing = false
                    )
                }
                ActivityLogStore.record(
                    command = cleaned,
                    tier = ExecutionTier.ROUTINE,
                    response = feedback,
                    latencyMs = latency,
                    stepCount = matchedRoutine.commands.size
                )
                onSpeak(feedback, false, null)
                return@launch
            }

            // 3. Check SafeCaller (Contacts Search -> Mandatory Safety Gate)
            if (SafeCaller.isCallCommand(cleaned)) {
                val query = SafeCaller.extractContactQuery(cleaned)
                val match = safeCaller.findContactOrNumber(cleaned)
                if (match == null) {
                    val msg = if (query.isBlank()) {
                        "Kisko call karna hai? Naam ya number bolein."
                    } else {
                        "$query contact me nahi mila, ya Contacts permission check karein."
                    }
                    val latency = System.currentTimeMillis() - startTime
                    _uiState.update {
                        it.copy(
                            activeTier = ExecutionTier.LOCAL_FAST_PATH,
                            statusResponse = msg,
                            isProcessing = false
                        )
                    }
                    ActivityLogStore.record(cleaned, ExecutionTier.LOCAL_FAST_PATH, msg, latency)
                    onSpeak(msg, false, null)
                } else {
                    val prompt = "${match.name} (${match.number}) ko call karu? OK boliye."
                    val pendingCall = PendingSafetyAction(
                        title = "Call ${match.name}",
                        prompt = prompt,
                        actionCategory = "CALL",
                        onConfirm = {
                            safeCaller.placeCall(match.number)
                        }
                    )
                    _uiState.update {
                        it.copy(
                            activeTier = ExecutionTier.SAFETY_GATE,
                            pendingSafetyAction = pendingCall,
                            statusResponse = prompt,
                            isProcessing = false
                        )
                    }
                    ActivityLogStore.record(
                        command = cleaned,
                        tier = ExecutionTier.SAFETY_GATE,
                        response = "Awaiting OK confirmation to call ${match.name}.",
                        latencyMs = System.currentTimeMillis() - startTime
                    )
                    onSpeak(prompt, false) { onReopenMic() }
                }
                return@launch
            }

            // 4. Tier 1 Local Fast-Path Router (Offline < 0.5s, Zero API Quota!)
            val localResult = localRouter.route(cleaned)
            if (localResult.handled) {
                val latency = System.currentTimeMillis() - startTime
                _uiState.update {
                    it.copy(
                        activeTier = localResult.tier,
                        statusResponse = localResult.feedback,
                        isProcessing = false
                    )
                }
                ActivityLogStore.record(
                    command = cleaned,
                    tier = localResult.tier,
                    response = localResult.feedback,
                    latencyMs = latency
                )
                // STRICT NO-BREAK RULE: dismiss overlay immediately and skip TTS so audio focus is never stolen
                if (localResult.dismissOverlayImmediately) {
                    onDismissOverlay()
                }
                if (!localResult.suppressTts && localResult.feedback.isNotBlank()) {
                    onSpeak(localResult.feedback, false, null)
                }
                return@launch
            }

            // 5. Tier 2 Cloud AI Brain (Live Search Grounding OR Step-by-Step Autonomous Agent)
            val prefs = prefsRepo.getCurrentPrefs()
            val useLiveSearch = prefs.searchGroundingEnabled && AIPlanner.isLiveSearchQuery(cleaned)

            if (useLiveSearch) {
                runLiveSearchQuery(cleaned, prefs, startTime)
            } else {
                val accService = OmniAccessibilityService.instance
                if (accService != null) {
                    // Hand off to AutonomousLoopManager inside OmniAccessibilityService's CoroutineScope
                    // and close VoiceOverlayActivity so the target app stays 100% in focus!
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            activeTier = if (prefs.enableDeepThinking) ExecutionTier.DEEP_THINK else ExecutionTier.AI_PLANNER,
                            statusResponse = "Autonomous Agent shuru ho gaya (STOP TASK notification me available hai)…"
                        )
                    }
                    accService.startAutonomousTask(
                        userGoal = cleaned,
                        prefs = prefs,
                        onCloseOverlay = { if (autoDismissOnUiAutomation) onDismissOverlay() }
                    )
                } else {
                    runAutonomousAgentLoop(
                        userGoal = cleaned,
                        initialHistory = emptyList(),
                        startTurn = 1,
                        prefs = prefs,
                        sessionStartMs = startTime,
                        autoDismissOnUiAutomation = autoDismissOnUiAutomation
                    )
                }
            }
        }
    }

    private suspend fun runLiveSearchQuery(
        query: String,
        prefs: UserPrefsState,
        startTime: Long
    ) {
        _uiState.update {
            it.copy(
                isProcessing = true,
                activeTier = ExecutionTier.LIVE_SEARCH,
                statusResponse = "Google Search se live info la raha hu…"
            )
        }
        try {
            when (val result = aiPlanner.answerWithGoogleSearch(query, prefs) { partial ->
                _uiState.update { it.copy(statusResponse = partial) }
            }) {
                is SearchAnswerResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            errorMessage = result.message,
                            statusResponse = result.message
                        )
                    }
                    ActivityLogStore.record(
                        command = query,
                        tier = ExecutionTier.LIVE_SEARCH,
                        response = result.message,
                        latencyMs = System.currentTimeMillis() - startTime,
                        isError = true
                    )
                }
                is SearchAnswerResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            statusResponse = result.reply
                        )
                    }
                    ActivityLogStore.record(
                        command = query,
                        tier = ExecutionTier.LIVE_SEARCH,
                        response = result.reply,
                        latencyMs = System.currentTimeMillis() - startTime
                    )
                    onSpeak(result.reply, prefs.useGeminiTts, null)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val err = e.localizedMessage ?: "Live search failed."
            _uiState.update {
                it.copy(isProcessing = false, errorMessage = err, statusResponse = err)
            }
        }
    }

    /**
     * Closed-loop Observe -> Decide 1 Action -> Execute -> Verify Screen Change agent runner.
     * Supports seamless pause/resume at ASK_OK Safety Gates and enforces MAX_AGENT_TURNS to prevent loops.
     */
    private suspend fun runAutonomousAgentLoop(
        userGoal: String,
        initialHistory: List<String>,
        startTurn: Int,
        prefs: UserPrefsState,
        sessionStartMs: Long,
        autoDismissOnUiAutomation: Boolean
    ): String {
        val targetTier = if (prefs.enableDeepThinking) ExecutionTier.DEEP_THINK else ExecutionTier.AI_PLANNER
        val history = initialHistory.toMutableList()
        var executedUiSteps = 0

        _uiState.update {
            it.copy(
                isProcessing = true,
                activeTier = targetTier,
                errorMessage = null
            )
        }

        try {
            for (turn in startTurn..MAX_AGENT_TURNS) {
                currentCoroutineContext().ensureActive()

                val acc = OmniAccessibilityService.instance
                val preSnapshot = acc?.captureNumberedScreenSnapshot() ?: ScreenSnapshot(
                    packageName = "unknown",
                    formattedElements = "(Accessibility Fingers Engine is OFF — only OPEN_APP, OPEN_URL, DONE, or FAIL available)",
                    fingerprint = "no_accessibility",
                    elementCount = 0
                )

                _uiState.update {
                    it.copy(
                        isProcessing = true,
                        stepProgress = StepProgressState(turn, MAX_AGENT_TURNS, "Screen observe kar raha hu…"),
                        statusResponse = if (turn == 1) "Gemini Autonomous Agent start ho raha hai…" else "Step $turn/$MAX_AGENT_TURNS: Agla action soch raha hu…"
                    )
                }

                val decision = aiPlanner.decideNextAction(
                    userGoal = userGoal,
                    stepHistory = history,
                    currentApp = preSnapshot.packageName,
                    screenElements = preSnapshot.formattedElements,
                    prefs = prefs
                ) { progressMsg ->
                    _uiState.update { it.copy(statusResponse = progressMsg) }
                }

                when (decision) {
                    is AgentTurnResult.Error -> {
                        _uiState.update {
                            it.copy(
                                isProcessing = false,
                                stepProgress = null,
                                errorMessage = decision.message,
                                statusResponse = decision.message
                            )
                        }
                        ActivityLogStore.record(
                            command = userGoal,
                            tier = targetTier,
                            response = decision.message,
                            latencyMs = System.currentTimeMillis() - sessionStartMs,
                            stepCount = executedUiSteps,
                            isError = true
                        )
                        return decision.message
                    }

                    is AgentTurnResult.Success -> {
                        val action = decision.agentAction
                        val stepLabel = action.reason.ifBlank { action.action }

                        when {
                            action.action == "DONE" -> {
                                val displaySummary = action.speak.ifBlank {
                                    action.reason.ifBlank { "Playback started with no-break rule" }
                                }
                                _uiState.update {
                                    it.copy(
                                        isProcessing = false,
                                        stepProgress = null,
                                        statusResponse = displaySummary
                                    )
                                }
                                ActivityLogStore.record(
                                    command = userGoal,
                                    tier = targetTier,
                                    response = displaySummary,
                                    latencyMs = System.currentTimeMillis() - sessionStartMs,
                                    stepCount = executedUiSteps
                                )
                                // STRICT NO-BREAK RULE: when speak is empty (""), never invoke TTS and dismiss overlay immediately
                                if (action.speak.isBlank()) {
                                    if (autoDismissOnUiAutomation) onDismissOverlay()
                                } else {
                                    onSpeak(action.speak, prefs.useGeminiTts) {
                                        if (autoDismissOnUiAutomation && executedUiSteps > 0) {
                                            onDismissOverlay()
                                        }
                                    }
                                }
                                return displaySummary
                            }

                            action.action == "FAIL" -> {
                                _uiState.update {
                                    it.copy(
                                        isProcessing = false,
                                        stepProgress = null,
                                        errorMessage = action.speak,
                                        statusResponse = action.speak
                                    )
                                }
                                ActivityLogStore.record(
                                    command = userGoal,
                                    tier = targetTier,
                                    response = action.speak,
                                    latencyMs = System.currentTimeMillis() - sessionStartMs,
                                    stepCount = executedUiSteps,
                                    isError = true
                                )
                                onSpeak(action.speak, false, null)
                                return action.speak
                            }

                            action.action == "ASK_OK" -> {
                                val resumedHistory = history.toList() +
                                    "ASK_OK requested (${action.reason}) -> User confirmed: OK, proceed with this action."
                                val pendingGate = PendingSafetyAction(
                                    title = action.reason.ifBlank { userGoal },
                                    prompt = action.speak,
                                    actionCategory = "AUTONOMOUS_GATE",
                                    managesOwnCompletion = true,
                                    onConfirm = {
                                        runAutonomousAgentLoop(
                                            userGoal = userGoal,
                                            initialHistory = resumedHistory,
                                            startTurn = turn + 1,
                                            prefs = prefs,
                                            sessionStartMs = sessionStartMs,
                                            autoDismissOnUiAutomation = autoDismissOnUiAutomation
                                        )
                                    }
                                )
                                _uiState.update {
                                    it.copy(
                                        isProcessing = false,
                                        stepProgress = null,
                                        activeTier = ExecutionTier.SAFETY_GATE,
                                        pendingSafetyAction = pendingGate,
                                        statusResponse = action.speak
                                    )
                                }
                                ActivityLogStore.record(
                                    command = userGoal,
                                    tier = ExecutionTier.SAFETY_GATE,
                                    response = "Paused at Step $turn (ASK_OK): ${action.speak}",
                                    latencyMs = System.currentTimeMillis() - sessionStartMs,
                                    stepCount = executedUiSteps
                                )
                                onSpeak(action.speak, false) { onReopenMic() }
                                return action.speak
                            }

                            else -> {
                                _uiState.update {
                                    it.copy(
                                        isProcessing = true,
                                        stepProgress = StepProgressState(turn, MAX_AGENT_TURNS, stepLabel),
                                        statusResponse = "${action.action}: $stepLabel"
                                    )
                                }

                                val outcome = stepExecutor.executeSingleAction(action)
                                if (outcome.missingAccessibility) {
                                    val msg = "Is multi-step task ke liye Control Center me Accessibility Fingers Engine ON karein."
                                    _uiState.update {
                                        it.copy(
                                            isProcessing = false,
                                            stepProgress = null,
                                            errorMessage = msg,
                                            statusResponse = msg
                                        )
                                    }
                                    ActivityLogStore.record(
                                        command = userGoal,
                                        tier = targetTier,
                                        response = msg,
                                        latencyMs = System.currentTimeMillis() - sessionStartMs,
                                        stepCount = executedUiSteps,
                                        isError = true
                                    )
                                    onSpeak(msg, false, null)
                                    return msg
                                }

                                executedUiSteps++
                                val screenSuffix = if (outcome.checkScreenChange && acc != null) {
                                    val postSnapshot = acc.captureNumberedScreenSnapshot()
                                    if (postSnapshot.fingerprint == preSnapshot.fingerprint) {
                                        " (screen unchanged)"
                                    } else {
                                        " (screen updated: ${postSnapshot.packageName})"
                                    }
                                } else {
                                    ""
                                }
                                history.add("${outcome.historyEntry}$screenSuffix")
                            }
                        }
                    }
                }
            }

            val capMsg = "$MAX_AGENT_TURNS steps poore ho gaye, safe loop limit par ruk gaya hu."
            _uiState.update {
                it.copy(
                    isProcessing = false,
                    stepProgress = null,
                    statusResponse = capMsg
                )
            }
            ActivityLogStore.record(
                command = userGoal,
                tier = targetTier,
                response = capMsg,
                latencyMs = System.currentTimeMillis() - sessionStartMs,
                stepCount = executedUiSteps
            )
            onSpeak(capMsg, false, null)
            return capMsg
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val errMsg = e.localizedMessage ?: "Autonomous workflow me error aaya."
            _uiState.update {
                it.copy(
                    isProcessing = false,
                    stepProgress = null,
                    errorMessage = errMsg,
                    statusResponse = errMsg
                )
            }
            ActivityLogStore.record(
                command = userGoal,
                tier = targetTier,
                response = errMsg,
                latencyMs = System.currentTimeMillis() - sessionStartMs,
                stepCount = executedUiSteps,
                isError = true
            )
            return errMsg
        }
    }

    private suspend fun executeConfirmedAction(
        pending: PendingSafetyAction,
        autoDismissAfter: Boolean = false
    ) {
        val start = System.currentTimeMillis()
        _uiState.update {
            it.copy(
                pendingSafetyAction = null,
                isProcessing = true,
                statusResponse = "Confirmed! Executing ${pending.title}…"
            )
        }
        val outcome = pending.onConfirm()
        if (pending.managesOwnCompletion) {
            // Resumed autonomous loop already updated state, logged activity, and spoke final result
            return
        }
        _uiState.update {
            it.copy(
                isProcessing = false,
                stepProgress = null,
                statusResponse = outcome
            )
        }
        ActivityLogStore.record(
            command = "Confirmed: ${pending.title}",
            tier = ExecutionTier.SAFETY_GATE,
            response = outcome,
            latencyMs = System.currentTimeMillis() - start
        )
        onSpeak(outcome, false) {
            if (autoDismissAfter) onDismissOverlay()
        }
    }
}
