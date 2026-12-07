package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.brain.ActivityLogStore
import com.example.brain.AutonomousLoopManager
import com.example.brain.AutonomousTaskState
import com.example.brain.CommandTrace
import com.example.brain.GeminiTtsSynthesizer
import com.example.brain.OmniCommandCoordinator
import com.example.brain.VoiceSessionUiState
import com.example.music.MediaControlAction
import com.example.music.MusicPlaybackState
import com.example.music.OmniMusicPlaybackService
import com.example.routines.Routine
import com.example.routines.RoutineRunner
import com.example.routines.UserPreferencesRepository
import com.example.routines.UserPrefsState
import com.example.service.FloatingAssistantOverlayService
import com.example.service.OmniAccessibilityService
import com.example.speech.SpeechManager
import com.example.ui.theme.AppThemeMode
import com.example.util.PermissionHealth
import com.example.util.PermissionHealthSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class OmniTab {
    CONTROL,
    ROUTINES,
    ACTIVITY
}

class OmniMainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefsRepo = UserPreferencesRepository(appContext)
    private val routineRunner = RoutineRunner(appContext)
    private val geminiTts = GeminiTtsSynthesizer()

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

    val autonomousTaskState: StateFlow<AutonomousTaskState> = AutonomousLoopManager.taskState

    val musicPlaybackState: StateFlow<MusicPlaybackState> = OmniMusicPlaybackService.playbackState

    private var speechManager: SpeechManager? = null

    private val coordinator = OmniCommandCoordinator(
        context = appContext,
        scope = viewModelScope,
        onSpeak = { text, useGeminiTts, onDone ->
            speakOutput(text, useGeminiTts, onDone)
        },
        onReopenMic = {
            ensureSpeechManager().startListening(userPrefs.value.defaultLanguage)
        }
    )

    val sessionState: StateFlow<VoiceSessionUiState> = coordinator.uiState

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

    private fun speakOutput(text: String, useGeminiTts: Boolean, onDone: (() -> Unit)?) {
        if (useGeminiTts) {
            viewModelScope.launch {
                val played = geminiTts.speakIfAvailable(text)
                if (played) {
                    onDone?.invoke()
                } else {
                    ensureSpeechManager().speak(text, onDone)
                }
            }
        } else {
            ensureSpeechManager().speak(text, onDone)
        }
    }

    fun selectTab(tab: OmniTab) {
        _selectedTab.value = tab
    }

    fun refreshPermissions() {
        _permissionHealth.value = PermissionHealth.snapshot(appContext)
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
        speakOutput(feedback, false, null)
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

    fun updateUseGeminiTts(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateUseGeminiTts(enabled) }
    }

    fun updateDeepThinking(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateDeepThinking(enabled) }
    }

    fun updateSearchGrounding(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.updateSearchGrounding(enabled) }
    }

    fun updateThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { prefsRepo.updateThemeMode(mode.storageKey) }
    }

    /**
     * Toggles the system-wide draggable glassmorphic floating activation orb.
     * Returns false when SYSTEM_ALERT_WINDOW permission must be granted first.
     */
    fun toggleFloatingOrb(): Boolean {
        return if (FloatingAssistantOverlayService.isRunning.value) {
            FloatingAssistantOverlayService.stop(appContext)
            true
        } else {
            FloatingAssistantOverlayService.start(appContext)
        }
    }

    fun clearActivityLog() {
        ActivityLogStore.clear()
    }

    override fun onCleared() {
        speechManager?.release()
        speechManager = null
        super.onCleared()
    }
}
