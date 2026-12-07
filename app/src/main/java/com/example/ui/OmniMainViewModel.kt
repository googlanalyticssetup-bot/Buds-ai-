package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.actions.BlindFileAssistant
import com.example.actions.PdfReadingState
import com.example.brain.ActivityLogStore
import com.example.brain.CommandTrace
import com.example.brain.LocalBrainEngine
import com.example.brain.LocalModelState
import com.example.brain.MemoryManager
import com.example.brain.MemoryManagerState
import com.example.brain.OmniCommandCoordinator
import com.example.brain.QueueExecutionState
import com.example.brain.SessionMemory
import com.example.brain.SessionMemorySnapshot
import com.example.brain.TaskQueueRunner
import com.example.brain.VoiceSessionUiState
import com.example.music.MediaControlAction
import com.example.music.MusicPlaybackState
import com.example.music.OmniMusicPlaybackService
import com.example.routines.HabitAssessmentEngine
import com.example.routines.HabitProfileSnapshot
import com.example.routines.Routine
import com.example.routines.RoutineRunner
import com.example.routines.UserPreferencesRepository
import com.example.routines.UserPrefsState
import com.example.service.FloatingAssistantOverlayService
import com.example.service.OmniAccessibilityService
import com.example.setup.LocalModelTier
import com.example.speech.SpeechManager
import com.example.ui.theme.AppThemeMode
import com.example.util.PermissionHealth
import com.example.util.PermissionHealthSnapshot
import com.omnivoice.agent.service.DefaultAssistantEnforcer
import com.omnivoice.agent.service.DefaultPersistenceState
import com.omnivoice.agent.service.WakeWordService
import com.omnivoice.agent.service.WakeWordUiState
import com.omnivoice.agent.setup.DownloadCenter
import com.omnivoice.agent.setup.DownloadCenterState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class OmniTab {
    CONTROL,
    DOWNLOADS,
    ROUTINES,
    ACTIVITY
}

class OmniMainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefsRepo = UserPreferencesRepository(appContext)
    private val routineRunner = RoutineRunner(appContext)

    private val _selectedTab = MutableStateFlow(OmniTab.CONTROL)
    val selectedTab: StateFlow<OmniTab> = _selectedTab.asStateFlow()

    private val _permissionHealth = MutableStateFlow(PermissionHealth.snapshot(appContext))
    val permissionHealth: StateFlow<PermissionHealthSnapshot> = _permissionHealth.asStateFlow()

    val userPrefs: StateFlow<UserPrefsState> = prefsRepo.userPrefsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UserPrefsState())

    val routines: StateFlow<List<Routine>> = prefsRepo.routinesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UserPreferencesRepository.defaultRoutines())

    val activityLogs: StateFlow<List<CommandTrace>> = ActivityLogStore.entries
    val isFloatingOrbActive: StateFlow<Boolean> = FloatingAssistantOverlayService.isRunning
    val wakeWordState: StateFlow<WakeWordUiState> = WakeWordService.state
    val queueState: StateFlow<QueueExecutionState> = TaskQueueRunner.queueState
    val musicPlaybackState: StateFlow<MusicPlaybackState> = OmniMusicPlaybackService.playbackState
    private val memoryManager = MemoryManager.getInstance(appContext)
    private val habitEngine = HabitAssessmentEngine.getInstance(appContext)
    val downloadState: StateFlow<DownloadCenterState> = DownloadCenter.state
    val localModelState: StateFlow<LocalModelState> = LocalBrainEngine.modelState
    val pdfReadingState: StateFlow<PdfReadingState> = BlindFileAssistant.readingState
    val memoryState: StateFlow<MemoryManagerState> = memoryManager.state
    val persistenceState: StateFlow<DefaultPersistenceState> = DefaultAssistantEnforcer.state
    val habitProfile: StateFlow<HabitProfileSnapshot> = habitEngine.profile
    val sessionMemoryState: StateFlow<SessionMemorySnapshot> = SessionMemory.shared.state

    private var speechManager: SpeechManager? = null

    private val coordinator = OmniCommandCoordinator(
        context = appContext,
        scope = viewModelScope,
        onSpeak = { text, onDone -> speakOutput(text, onDone) },
        onStopSpeaking = { speechManager?.stopSpeaking() },
        onReopenMic = {
            ensureSpeechManager().startListening(userPrefs.value.defaultLanguage)
        }
    )

    val sessionState: StateFlow<VoiceSessionUiState> = coordinator.uiState

    init {
        memoryManager.startMonitoring()
        refreshSystemSetup()
    }

    private fun ensureSpeechManager(): SpeechManager {
        speechManager?.let { return it }
        val mgr = SpeechManager(
            context = appContext,
            onPartialResult = { coordinator.updatePartialTranscript(it) },
            onFinalResult = { coordinator.handleCommand(it, autoDismissOnUiAutomation = false) },
            onListeningStateChanged = { coordinator.updateListening(it) },
            onRmsChanged = { coordinator.updateRms(it) },
            onError = { coordinator.updateSpeechError(it) }
        )
        mgr.setLanguage(userPrefs.value.defaultLanguage)
        speechManager = mgr
        return mgr
    }

    private fun speakOutput(text: String, onDone: (() -> Unit)? = null) {
        ensureSpeechManager().speak(text, onDone)
    }

    fun selectTab(tab: OmniTab) {
        _selectedTab.value = tab
    }

    fun refreshPermissions() {
        _permissionHealth.value = PermissionHealth.snapshot(appContext)
        DefaultAssistantEnforcer.refreshState(appContext)
        refreshSystemSetup()
    }

    fun setDefaultAssistantLock(enabled: Boolean) {
        DefaultAssistantEnforcer.setDefaultAssistantLockEnabled(appContext, enabled)
        speakOutput(
            if (enabled) {
                "Default Assistant lock on kar diya. Phone restart ke baad bhi OmniVoice active rahega."
            } else {
                "Default Assistant lock band kar diya."
            }
        )
    }

    fun copyShizukuLockCommands(includeLauncher: Boolean) {
        DefaultAssistantEnforcer.copyShizukuCommandsToClipboard(appContext, includeLauncher)
        speakOutput("Shizuku lock commands copy kar diye.")
    }

    fun openShizukuApp() {
        val opened = DefaultAssistantEnforcer.openShizukuApp(appContext)
        if (!opened) {
            speakOutput("Shizuku app installed nahi hai.")
        }
    }

    fun refreshSystemSetup() {
        DefaultAssistantEnforcer.refreshState(appContext)
        DownloadCenter.registerCompletionReceiver(appContext)
        DownloadCenter.refresh(appContext) { spokenMilestone ->
            LocalBrainEngine.refreshModelAvailability(appContext)
            speakOutput(spokenMilestone)
        }
        LocalBrainEngine.refreshModelAvailability(appContext)
    }

    fun startSpeechPackDownload() {
        DownloadCenter.startSpeechPackDownload(appContext) { spokenMilestone ->
            speakOutput(spokenMilestone)
        }
    }

    fun cancelSpeechPackDownload() {
        DownloadCenter.cancelSpeechPackDownload(appContext) { spoken ->
            speakOutput(spoken)
        }
    }

    fun startLocalModelDownload(tier: LocalModelTier? = null) {
        DownloadCenter.startLocalModelDownload(appContext, tier = tier) { spokenMilestone ->
            LocalBrainEngine.refreshModelAvailability(appContext)
            speakOutput(spokenMilestone)
        }
    }

    fun cancelLocalModelDownload() {
        DownloadCenter.cancelLocalModelDownload(appContext) { spoken ->
            speakOutput(spoken)
        }
    }

    fun importLocalModel(uri: Uri) {
        DownloadCenter.importLocalModelFromUri(appContext, uri) { spokenMilestone ->
            LocalBrainEngine.refreshModelAvailability(appContext)
            speakOutput(spokenMilestone)
        }
    }

    fun unloadLocalModel() {
        LocalBrainEngine.trimMemory()
        memoryManager.clearDownscaleNotice()
        speakOutput("Local AI model unload kar diya, RAM free ho gayi.")
    }

    fun downscaleLocalModel(tier: LocalModelTier) {
        LocalBrainEngine.trimMemory()
        memoryManager.clearDownscaleNotice()
        DownloadCenter.startLocalModelDownload(appContext, tier = tier) { spokenMilestone ->
            LocalBrainEngine.refreshModelAvailability(appContext)
            speakOutput(spokenMilestone)
        }
    }

    fun dismissMemoryAlert() {
        memoryManager.clearDownscaleNotice()
    }

    fun pickAndReadPdf(uri: Uri) {
        BlindFileAssistant.startReadingPdfUri(appContext, uri) { text, onDone ->
            speakOutput(text, onDone)
        }
    }

    fun pdfPreviousPage() {
        BlindFileAssistant.previousPage(appContext) { text, onDone -> speakOutput(text, onDone) }
    }

    fun pdfNextPage() {
        BlindFileAssistant.nextPage(appContext) { text, onDone -> speakOutput(text, onDone) }
    }

    fun pdfPauseOrResume() {
        if (pdfReadingState.value.isPaused) {
            BlindFileAssistant.resumeReading(appContext) { text, onDone -> speakOutput(text, onDone) }
        } else {
            BlindFileAssistant.pauseReading { speechManager?.stopSpeaking() }
        }
    }

    fun pdfStopReading() {
        val msg = BlindFileAssistant.stopReading { speechManager?.stopSpeaking() }
        speakOutput(msg)
    }

    fun submitTextCommand(command: String) {
        coordinator.handleCommand(command, autoDismissOnUiAutomation = false)
    }

    fun toggleInlineListening() {
        val mgr = ensureSpeechManager()
        if (sessionState.value.isListening) {
            mgr.stopListening()
        } else {
            mgr.setLanguage(userPrefs.value.defaultLanguage)
            mgr.startListening(userPrefs.value.defaultLanguage)
        }
    }

    fun confirmPendingAction() = coordinator.confirmPendingSafetyAction()
    fun cancelPendingAction() = coordinator.cancelPendingSafetyAction()
    fun cancelActiveTask() = coordinator.cancelActiveTask()
    fun regenerateLastCommand() = coordinator.regenerateLastCommand(autoDismissOnUiAutomation = false)

    fun resetSessionContext() {
        coordinator.resetSessionContext()
        speakOutput("Naya task session shuru kar diya.")
    }

    fun resetHabitProfile() {
        habitEngine.resetHabits()
        speakOutput("Habit profile reset kar diya.")
    }

    fun stopAutonomousTask() {
        OmniAccessibilityService.instance?.stopAutonomousTask(announce = true)
    }

    fun sendMusicControl(action: MediaControlAction) {
        OmniMusicPlaybackService.sendControl(appContext, action)
    }

    fun toggleRoutine(routine: Routine, enabled: Boolean) {
        viewModelScope.launch {
            prefsRepo.addOrUpdateRoutine(routine.copy(enabled = enabled))
        }
    }

    fun addRoutine(name: String, triggerPhrase: String, commands: List<String>) {
        if (name.isBlank() || triggerPhrase.isBlank() || commands.isEmpty()) return
        viewModelScope.launch {
            val routine = Routine(
                id = "custom_${System.currentTimeMillis()}",
                name = name.trim(),
                triggerType = "VOICE",
                triggerPhrase = triggerPhrase.trim().lowercase(),
                commands = commands,
                enabled = true
            )
            prefsRepo.addOrUpdateRoutine(routine)
        }
    }

    fun deleteRoutine(id: String) {
        viewModelScope.launch {
            prefsRepo.deleteRoutine(id)
        }
    }

    fun runRoutineNow(routine: Routine) {
        val feedback = routineRunner.run(routine)
        coordinator.updatePartialTranscript(routine.name)
        ActivityLogStore.record(
            command = "Manual Routine: ${routine.name}",
            tier = com.example.actions.ExecutionTier.ROUTINE,
            response = feedback,
            latencyMs = 15L,
            stepCount = routine.commands.size
        )
        speakOutput(feedback)
    }

    fun updatePreferredChatApp(app: String) {
        viewModelScope.launch { prefsRepo.updatePreferredChatApp(app) }
    }

    fun updatePreferredMusicApp(app: String) {
        viewModelScope.launch { prefsRepo.updatePreferredMusicApp(app) }
    }

    fun updateDefaultLanguage(lang: String) {
        viewModelScope.launch {
            prefsRepo.updateDefaultLanguage(lang)
            coordinator.setLanguage(lang)
            speechManager?.setLanguage(lang)
        }
    }

    fun updateDeepThinking(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateDeepThinking(enabled) }
    }

    fun updateAlexaHandsFreeMode(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateAlexaHandsFreeMode(enabled) }
    }

    fun updateHighContrastBlindMode(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateHighContrastBlindMode(enabled) }
    }

    fun updateSpokenNarration(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateSpokenNarration(enabled) }
    }

    fun updateAutoUnloadIdleModel(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateAutoUnloadIdleModel(enabled) }
    }

    fun updateThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { prefsRepo.updateThemeMode(mode.storageKey) }
    }

    fun toggleFloatingOrb(): Boolean {
        return if (FloatingAssistantOverlayService.isRunning.value) {
            FloatingAssistantOverlayService.stop(appContext)
            DefaultAssistantEnforcer.setFloatingOrbAutoStart(appContext, false)
            true
        } else {
            val started = FloatingAssistantOverlayService.start(appContext)
            if (started) {
                DefaultAssistantEnforcer.setFloatingOrbAutoStart(appContext, true)
            }
            started
        }
    }

    fun toggleWakeWordService(): Boolean {
        return if (WakeWordService.state.value.isRunning) {
            WakeWordService.stop(appContext)
            DefaultAssistantEnforcer.setWakeWordAutoStart(appContext, false)
            speakOutput("Always-on OK wake-word band kar diya.")
            true
        } else {
            val started = WakeWordService.start(appContext)
            if (started) {
                DefaultAssistantEnforcer.setWakeWordAutoStart(appContext, true)
                speakOutput("OK wake-word chalu ho gaya. Kabhi bhi OK boliye.")
            } else {
                speakOutput(WakeWordService.state.value.statusText)
            }
            started
        }
    }

    fun clearActivityLog() {
        ActivityLogStore.clear()
    }

    override fun onCleared() {
        memoryManager.stopMonitoring()
        DownloadCenter.unregisterCompletionReceiver(appContext)
        speechManager?.release()
        speechManager = null
        super.onCleared()
    }
}
