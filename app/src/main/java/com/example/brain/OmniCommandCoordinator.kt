package com.example.brain

import android.content.Context
import com.example.actions.ExecutionTier
import com.example.actions.LocalActionRouter
import com.example.actions.SafeCaller
import com.example.actions.SafetyDecision
import com.example.actions.SafetyGateParser
import com.example.routines.HabitAssessmentEngine
import com.example.routines.RoutineRunner
import com.example.routines.UserPreferencesRepository
import com.example.routines.UserPrefsState
import com.example.service.OmniAccessibilityService
import com.example.service.VoiceUiAction
import com.example.service.VoiceUiCommandParser
import com.example.speech.HapticFeedback
import kotlinx.coroutines.CancellationException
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
    val commandCheckSummary: String = "",
    val activeContextLabel: String = "Ready · Universal Mode",
    val canRegenerate: Boolean = false,
    val activeTier: ExecutionTier = ExecutionTier.IDLE,
    val pendingSafetyAction: PendingSafetyAction? = null,
    val stepProgress: StepProgressState? = null,
    val errorMessage: String? = null
)

/**
 * 100% Offline Hybrid Intent Orchestrator (ZERO Cloud Gemini API calls):
 * 1) Pending Safety Gate Confirmation (Local or Service-Hosted Queue Gate)
 * 2) Bixby-Style Voice Routines (Offline)
 * 3) Single-Step SafeCaller (Contacts + Mandatory Safety Gate + Long Haptic Pulse)
 * 4) Tier 1 Offline Fast-Path Router (<0.2s: Music No-Break, PDF Reader, File Download, Torch, Wi-Fi/BT, Volume, Alarm, Battery, Notifications, Fingers, App Launch)
 * 5) Tier 2 Local AI Multi-Task Splitter & Sequential Queue Engine (MediaPipe LlmInference + Offline Fallback):
 *    - When Accessibility Service is active -> hands off to TaskQueueRunner & closes VoiceOverlayActivity
 *    - When Accessibility Service is off -> executes INTERNAL multi-task steps inline so compound offline commands STILL work!
 */
class OmniCommandCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    private val onSpeak: (text: String, onDone: (() -> Unit)?) -> Unit,
    private val onStopSpeaking: () -> Unit = {},
    private val onReopenMic: () -> Unit,
    private val onDismissOverlay: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val localRouter = LocalActionRouter(
        context = appContext,
        speakerCallback = { txt, done -> onSpeak(txt, done) },
        stopSpeakerCallback = onStopSpeaking
    )
    private val safeCaller = SafeCaller(appContext)
    private val prefsRepo = UserPreferencesRepository(appContext)
    private val routineRunner = RoutineRunner(appContext)
    private val sessionMemory = SessionMemory.shared
    private val habitEngine = HabitAssessmentEngine.getInstance(appContext)

    private val _uiState = MutableStateFlow(
        VoiceSessionUiState(activeContextLabel = sessionMemory.state.value.activeContextLabel)
    )
    val uiState: StateFlow<VoiceSessionUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private var lastSubmittedCommand: String = ""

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

    fun resetSessionContext() {
        sessionMemory.reset("user_reset")
        _uiState.update {
            it.copy(
                activeContextLabel = sessionMemory.state.value.activeContextLabel,
                commandCheckSummary = "Session memory reset",
                canRegenerate = false,
                statusResponse = "Naya session shuru ho gaya. Boliye kya karna hai."
            )
        }
    }

    fun regenerateLastCommand(autoDismissOnUiAutomation: Boolean = false) {
        val acc = OmniAccessibilityService.instance
        val queueState = TaskQueueRunner.queueState.value
        val goalToRetry = lastSubmittedCommand
            .ifBlank { queueState.originalCommand }
            .ifBlank { sessionMemory.state.value.turns.lastOrNull()?.command.orEmpty() }

        if (goalToRetry.isBlank()) {
            val msg = "Regenerate karne ke liye pehle koi command boliye."
            _uiState.update { it.copy(statusResponse = msg, canRegenerate = false) }
            onSpeak(msg, null)
            return
        }

        sessionMemory.recordFailure(nodeId = null, reason = "User requested Regenerate for: $goalToRetry")
        _uiState.update {
            it.copy(
                commandCheckSummary = "Regenerating alternative plan: $goalToRetry",
                activeContextLabel = sessionMemory.state.value.activeContextLabel,
                statusResponse = "Fresh screen map capture karke alternative plan try kar raha hu…"
            )
        }

        if (acc != null && queueState.originalCommand.isNotBlank()) {
            acc.regenerateAutonomousTask(
                onCloseOverlay = { if (autoDismissOnUiAutomation) onDismissOverlay() }
            )
            return
        }

        // Fallback: re-run through Tier 2 planner with fresh screen context
        if (acc != null) {
            activeJob?.cancel()
            activeJob = scope.launch {
                val prefs = prefsRepo.getCurrentPrefs()
                acc.startAutonomousTask(
                    userGoal = goalToRetry,
                    prefs = prefs,
                    onCloseOverlay = { if (autoDismissOnUiAutomation) onDismissOverlay() }
                )
            }
        } else {
            handleCommand(goalToRetry, autoDismissOnUiAutomation = autoDismissOnUiAutomation)
        }
    }

    fun confirmPendingSafetyAction() {
        val queueGate = TaskQueueRunner.queueState.value.pendingGate
        if (queueGate != null && OmniAccessibilityService.instance != null) {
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
        val queueGate = TaskQueueRunner.queueState.value.pendingGate
        if (queueGate != null && OmniAccessibilityService.instance != null) {
            _uiState.update {
                it.copy(
                    pendingSafetyAction = null,
                    isProcessing = false,
                    stepProgress = null,
                    activeTier = ExecutionTier.IDLE,
                    statusResponse = "Theek hai, ${queueGate.reason.ifBlank { "action" }} cancel kar diya."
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
        onSpeak("Theek hai, cancel kar diya.", null)
    }

    fun handleCommand(rawCommand: String, autoDismissOnUiAutomation: Boolean = false) {
        val cleaned = rawCommand.trim()
        if (cleaned.isEmpty()) return

        activeJob?.cancel()
        activeJob = scope.launch {
            val startTime = System.currentTimeMillis()
            val prefs = prefsRepo.getCurrentPrefs()
            _uiState.update {
                it.copy(
                    transcript = cleaned,
                    errorMessage = null,
                    stepProgress = null
                )
            }

            // 1. Check Pending Safety Gate Confirmation FIRST (Service-hosted queue gate or local gate)
            val queueGate = TaskQueueRunner.queueState.value.pendingGate
            if (queueGate != null && OmniAccessibilityService.instance != null) {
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
                        HapticFeedback.buzzSafetyGate(appContext)
                        onSpeak(reprompt) { onReopenMic() }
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
                        HapticFeedback.buzzSafetyGate(appContext)
                        onSpeak(reprompt) { onReopenMic() }
                    }
                }
                return@launch
            }

            // 1b. Session Reset ("new task" / "fresh start") or Command Regenerate ("Regenerate" / "Galat hai")
            if (sessionMemory.isResetCommand(cleaned)) {
                resetSessionContext()
                onSpeak("Naya task shuru kar diya. Boliye kya karna hai.", null)
                return@launch
            }
            if (sessionMemory.isRegenerateCommand(cleaned)) {
                regenerateLastCommand(autoDismissOnUiAutomation = autoDismissOnUiAutomation)
                return@launch
            }

            // Enrich follow-up command with SessionMemory (last 6 turns + active foreground app)
            // and apply learned offline HabitAssessmentEngine preferences when user omits app name.
            val foregroundPkg = OmniAccessibilityService.instance?.getCurrentPackageName().orEmpty()
                .takeUnless { it == "unknown" }
                .orEmpty()
            val memoryEnriched = sessionMemory.enrichFollowUpCommand(cleaned, foregroundPkg)
            val effectiveCommand = habitEngine.applyLearnedPreferenceIfOmitted(memoryEnriched)
            lastSubmittedCommand = effectiveCommand

            val commandCheckLabel = if (effectiveCommand.equals(cleaned, ignoreCase = true)) {
                "Command Check: $cleaned"
            } else {
                "Command Check: $effectiveCommand"
            }
            _uiState.update {
                it.copy(
                    commandCheckSummary = commandCheckLabel,
                    activeContextLabel = sessionMemory.state.value.activeContextLabel,
                    canRegenerate = true
                )
            }

            // 1c. Power Lock (Mandatory Safety Gate) & Power Menu via AccessibilityService
            when (VoiceUiCommandParser.parse(effectiveCommand)) {
                VoiceUiAction.LockScreen -> {
                    val acc = OmniAccessibilityService.instance
                    if (acc == null) {
                        val msg = "Phone lock karne ke liye Control Center me Accessibility Fingers Engine ON karein."
                        _uiState.update { it.copy(statusResponse = msg, isProcessing = false) }
                        onSpeak(msg, null)
                        return@launch
                    }
                    val prompt = "Phone screen lock karu? OK boliye."
                    val pendingLock = PendingSafetyAction(
                        title = "Lock Screen",
                        prompt = prompt,
                        actionCategory = "LOCK_SCREEN",
                        onConfirm = {
                            val locked = withContext(Dispatchers.Main) { acc.lockScreen() }
                            if (locked) "Screen lock kar di." else "Screen lock Android 9+ me hi supported hai."
                        }
                    )
                    _uiState.update {
                        it.copy(
                            activeTier = ExecutionTier.SAFETY_GATE,
                            pendingSafetyAction = pendingLock,
                            statusResponse = prompt,
                            isProcessing = false
                        )
                    }
                    HapticFeedback.buzzSafetyGate(appContext)
                    onSpeak(prompt) { onReopenMic() }
                    return@launch
                }
                VoiceUiAction.OpenPowerMenu -> {
                    val acc = OmniAccessibilityService.instance
                    val ok = if (acc != null) withContext(Dispatchers.Main) { acc.openPowerMenu() } else false
                    val msg = when {
                        acc == null -> "Power menu ke liye Accessibility Fingers Engine ON karein."
                        ok -> "Power menu khol diya."
                        else -> "Power menu nahi khul paya."
                    }
                    _uiState.update {
                        it.copy(
                            activeTier = ExecutionTier.LOCAL_FAST_PATH,
                            statusResponse = msg,
                            isProcessing = false
                        )
                    }
                    if (ok && autoDismissOnUiAutomation) onDismissOverlay()
                    onSpeak(msg, null)
                    return@launch
                }
                else -> Unit
            }

            // Record turn in multi-turn SessionMemory & local HabitAssessmentEngine
            val resolvedAppForTurn = SessionMemory.extractExplicitApp(effectiveCommand)
                .ifBlank { SessionMemory.friendlyPackageLabel(foregroundPkg) }
            sessionMemory.recordTurn(
                command = cleaned,
                resolvedApp = resolvedAppForTurn,
                actionSummary = effectiveCommand
            )
            habitEngine.observeCommand(effectiveCommand, resolvedAppForTurn)
            _uiState.update { it.copy(activeContextLabel = sessionMemory.state.value.activeContextLabel) }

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
                HapticFeedback.buzzQueueComplete(appContext)
                onSpeak(feedback, null)
                return@launch
            }

            // 3. Single-step SafeCaller (if NOT a compound multi-task command)
            if (!LocalActionRouter.isCompoundMultiTask(effectiveCommand) && SafeCaller.isCallCommand(effectiveCommand)) {
                val query = SafeCaller.extractContactQuery(effectiveCommand)
                val match = safeCaller.findContactOrNumber(effectiveCommand)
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
                    onSpeak(msg, null)
                } else {
                    val prompt = "${match.name} (${match.number}) ko call karu? OK boliye."
                    val pendingCall = PendingSafetyAction(
                        title = "Call ${match.name}",
                        prompt = prompt,
                        actionCategory = "CALL",
                        onConfirm = { safeCaller.placeCall(match.number) }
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
                    HapticFeedback.buzzSafetyGate(appContext)
                    onSpeak(prompt) { onReopenMic() }
                }
                return@launch
            }

            // 4. Tier 1 Offline Fast-Path Router (<0.2s, Zero UI Taps)
            val localResult = localRouter.route(effectiveCommand, allowCompoundBypass = true)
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
                    HapticFeedback.buzzQueueComplete(appContext, playEarcon = false)
                    onSpeak(localResult.feedback, null)
                }
                return@launch
            }

            // 5. Tier 2 Local AI Multi-Task Splitter & Sequential Queue Engine (100% Offline)
            val accService = OmniAccessibilityService.instance
            if (accService != null) {
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        activeTier = if (prefs.enableDeepThinking) ExecutionTier.DEEP_THINK else ExecutionTier.TASK_QUEUE,
                        statusResponse = "Local AI Task Queue shuru ho gayi (STOP TASK notification me available hai)…"
                    )
                }
                accService.startAutonomousTask(
                    userGoal = effectiveCommand,
                    prefs = prefs,
                    onCloseOverlay = { if (autoDismissOnUiAutomation) onDismissOverlay() }
                )
            } else {
                // Accessibility service is OFF -> run INTERNAL subtasks inline so multi-task commands
                // like "Torch off karo, 6 baje alarm lagao, physics PDF kholo aur song play karo" STILL work!
                runInlineLocalQueueFallback(effectiveCommand, prefs, startTime, autoDismissOnUiAutomation)
            }
        }
    }

    private suspend fun runInlineLocalQueueFallback(
        userCommand: String,
        prefs: UserPrefsState,
        startTime: Long,
        autoDismissOverlay: Boolean
    ) {
        _uiState.update {
            it.copy(
                isProcessing = true,
                activeTier = ExecutionTier.LOCAL_BRAIN,
                statusResponse = "Local AI command split kar raha hai…"
            )
        }
        try {
            val queue = LocalBrainEngine.decomposeCommand(appContext, userCommand, prefs)
            if (queue.tasks.isEmpty()) {
                val msg = "Command samajh nahi aaya. Dubara boliye."
                _uiState.update { it.copy(isProcessing = false, statusResponse = msg) }
                onSpeak(msg, null)
                return
            }

            val summaries = mutableListOf<String>()
            var endedWithSilentMusic = false
            var neededAccessibility = false

            for ((idx, task) in queue.tasks.withIndex()) {
                currentCoroutineContext().ensureActive()
                _uiState.update {
                    it.copy(
                        stepProgress = StepProgressState(idx + 1, queue.tasks.size, task.humanSummary()),
                        statusResponse = "Task ${idx + 1}/${queue.tasks.size}: ${task.humanSummary()}"
                    )
                }

                if (task.requiresOk) {
                    val prompt = "${task.humanSummary()} karu? OK boliye."
                    val pendingGate = PendingSafetyAction(
                        title = task.humanSummary(),
                        prompt = prompt,
                        actionCategory = task.action,
                        onConfirm = {
                            if (task.action == "CALL") {
                                val match = safeCaller.findContactOrNumber(task.rawClause)
                                if (match != null) safeCaller.placeCall(match.number) else "Contact nahi mila."
                            } else {
                                "Is external action ke liye Accessibility Fingers Engine ON karein."
                            }
                        }
                    )
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            stepProgress = null,
                            activeTier = ExecutionTier.SAFETY_GATE,
                            pendingSafetyAction = pendingGate,
                            statusResponse = prompt
                        )
                    }
                    HapticFeedback.buzzSafetyGate(appContext)
                    onSpeak(prompt) { onReopenMic() }
                    return
                }

                if (task.type == PlannedTaskType.EXTERNAL) {
                    neededAccessibility = true
                    summaries.add("External step '${task.humanSummary()}' ke liye Accessibility ON karein.")
                    continue
                }

                val res = withContext(Dispatchers.Main) {
                    localRouter.route(task.rawClause.ifBlank { task.value }, allowCompoundBypass = false)
                }
                if (res.handled) {
                    if (res.feedback.isNotBlank()) summaries.add(res.feedback)
                    if (res.suppressTts) {
                        endedWithSilentMusic = true
                        if (res.dismissOverlayImmediately && autoDismissOverlay) {
                            onDismissOverlay()
                        }
                    }
                }
                delay(280L)
            }

            val finalMsg = when {
                endedWithSilentMusic -> "Playback started with no-break rule"
                neededAccessibility -> summaries.joinToString(" ")
                summaries.isNotEmpty() -> "Sabhi ${queue.tasks.size} tasks complete: ${summaries.joinToString(" · ")}"
                else -> "External apps control karne ke liye Control Center me Accessibility Fingers Engine ON karein."
            }

            _uiState.update {
                it.copy(
                    isProcessing = false,
                    stepProgress = null,
                    activeTier = ExecutionTier.TASK_QUEUE,
                    statusResponse = finalMsg
                )
            }
            ActivityLogStore.record(
                command = userCommand,
                tier = ExecutionTier.TASK_QUEUE,
                response = finalMsg,
                latencyMs = System.currentTimeMillis() - startTime,
                stepCount = queue.tasks.size
            )
            if (!endedWithSilentMusic) {
                HapticFeedback.buzzQueueComplete(appContext)
                onSpeak(finalMsg, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val err = e.localizedMessage ?: "Local AI queue me error aaya."
            _uiState.update {
                it.copy(isProcessing = false, stepProgress = null, errorMessage = err, statusResponse = err)
            }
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
        if (pending.managesOwnCompletion) return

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
        HapticFeedback.buzzQueueComplete(appContext)
        onSpeak(outcome) {
            if (autoDismissAfter) onDismissOverlay()
        }
    }
}
