package com.example.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PlaylistPlay
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.R
import com.example.actions.ExecutionTier
import com.example.brain.OmniCommandCoordinator
import com.example.brain.PendingSafetyAction
import com.example.brain.SessionMemory
import com.example.brain.StepProgressState
import com.example.brain.TaskQueueRunner
import com.example.brain.VoiceSessionUiState
import com.example.routines.UserPreferencesRepository
import com.example.routines.UserPrefsState
import com.example.speech.SpeechManager
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LocalOmniColors
import com.example.ui.theme.OmniVoiceTheme
import com.omnivoice.agent.service.WakeWordService
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Translucent glassmorphic on-demand Voice Overlay Activity (100% Offline & Blind-Accessible).
 * Features Vosk / Offline SpeechRecognizer capture, zero-allocation AudioWaveformVisualizer,
 * haptic cues, and hands-free Safety Gate "OK" voice confirmation.
 */
class VoiceOverlayActivity : ComponentActivity() {

    companion object {
        const val EXTRA_AUTO_LISTEN = "extra_auto_listen"
        const val EXTRA_RESUME_SAFETY_GATE = "extra_resume_safety_gate"
        const val EXTRA_SAFETY_PROMPT = "extra_safety_prompt"
        const val EXTRA_USE_GOOGLE_OFFLINE_STT = "extra_use_google_offline_stt"
        const val EXTRA_FROM_WAKE_WORD = "extra_from_wake_word"
    }

    private var speechManager: SpeechManager? = null
    private lateinit var coordinator: OmniCommandCoordinator
    private lateinit var prefsRepository: UserPreferencesRepository
    private var preferGoogleOfflineStt: Boolean = true
    private var launchedFromWakeWord: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lockScreenGuidanceText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configureLockScreenWakeAndDismiss()
        applyGlassBackdropBlurIfSupported()

        prefsRepository = UserPreferencesRepository(this)
        preferGoogleOfflineStt = intent?.getBooleanExtra(EXTRA_USE_GOOGLE_OFFLINE_STT, true) ?: true
        launchedFromWakeWord = intent?.getBooleanExtra(EXTRA_FROM_WAKE_WORD, false) ?: false
        if (launchedFromWakeWord) {
            acquireBriefWakeLock()
        }

        coordinator = OmniCommandCoordinator(
            context = this,
            scope = lifecycleScope,
            onSpeak = { text, onDone ->
                speechManager?.speak(text, onDone) ?: onDone?.invoke()
            },
            onStopSpeaking = {
                speechManager?.stopSpeaking()
            },
            onReopenMic = {
                val lang = coordinator.uiState.value.languageCode
                speechManager?.startListening(
                    languageCode = lang,
                    playHapticCue = true,
                    preferGoogleOfflineStt = preferGoogleOfflineStt
                )
            },
            onDismissOverlay = {
                // NO-BREAK RULE: release mic & TTS immediately so music audio focus is never interrupted
                speechManager?.stopListening()
                speechManager?.stopSpeaking()
                finish()
            }
        )

        val autoListen = intent?.getBooleanExtra(EXTRA_AUTO_LISTEN, true) ?: true
        val resumeSafetyGate = intent?.getBooleanExtra(EXTRA_RESUME_SAFETY_GATE, false) ?: false
        val safetyPromptExtra = intent?.getStringExtra(EXTRA_SAFETY_PROMPT).orEmpty()

        setContent {
            val prefs by prefsRepository.userPrefsFlow.collectAsStateWithLifecycle(initialValue = UserPrefsState())
            val themeMode = AppThemeMode.fromKey(prefs.themeMode)
            val coroutineScope = rememberCoroutineScope()

            OmniVoiceTheme(themeMode = themeMode) {
                val baseUiState by coordinator.uiState.collectAsStateWithLifecycle()
                val queueState by TaskQueueRunner.queueState.collectAsStateWithLifecycle()
                val sessionSnapshot by SessionMemory.shared.state.collectAsStateWithLifecycle()
                val uiState = remember(baseUiState, queueState, sessionSnapshot) {
                    val liveContext = sessionSnapshot.activeContextLabel
                    val gate = queueState.pendingGate
                    when {
                        gate != null -> baseUiState.copy(
                            activeContextLabel = liveContext,
                            activeTier = ExecutionTier.SAFETY_GATE,
                            transcript = queueState.originalCommand.ifBlank { gate.reason },
                            statusResponse = gate.prompt,
                            pendingSafetyAction = PendingSafetyAction(
                                title = gate.reason.ifBlank { queueState.originalCommand },
                                prompt = gate.prompt,
                                actionCategory = "QUEUE_GATE",
                                managesOwnCompletion = true,
                                onConfirm = { "" }
                            )
                        )
                        queueState.isRunning -> baseUiState.copy(
                            activeContextLabel = liveContext,
                            isProcessing = true,
                            activeTier = ExecutionTier.TASK_QUEUE,
                            statusResponse = queueState.statusMessage,
                            stepProgress = StepProgressState(
                                current = (queueState.currentTaskIndex + 1).coerceAtMost(queueState.tasks.size.coerceAtLeast(1)),
                                total = queueState.tasks.size.coerceAtLeast(1),
                                description = queueState.statusMessage
                            )
                        )
                        else -> baseUiState.copy(activeContextLabel = liveContext)
                    }
                }

                var hasMicPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            this@VoiceOverlayActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    )
                }

                val micPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { granted ->
                    hasMicPermission = granted
                    if (granted) {
                        speechManager?.startListening(uiState.languageCode)
                    } else {
                        coordinator.updateSpeechError("Microphone permission is required for voice commands.")
                    }
                }

                LaunchedEffect(prefs.defaultLanguage) {
                    coordinator.setLanguage(prefs.defaultLanguage)
                    speechManager?.setLanguage(prefs.defaultLanguage)
                }

                DisposableEffect(Unit) {
                    val mgr = SpeechManager(
                        context = this@VoiceOverlayActivity,
                        onPartialResult = { coordinator.updatePartialTranscript(it) },
                        onFinalResult = { coordinator.handleCommand(it, autoDismissOnUiAutomation = true) },
                        onListeningStateChanged = { coordinator.updateListening(it) },
                        onRmsChanged = { coordinator.updateRms(it) },
                        onError = { errMsg ->
                            coordinator.updateSpeechError(errMsg)
                            // If triggered by "OK" wake-word and user stayed silent/timed out, close overlay & resume Stage 1
                            if (launchedFromWakeWord &&
                                (errMsg.contains("nahi sunai", ignoreCase = true) || errMsg.contains("Samajh nahi", ignoreCase = true))
                            ) {
                                window.decorView.postDelayed({
                                    if (!isFinishing && !coordinator.uiState.value.isListening && !coordinator.uiState.value.isProcessing) {
                                        finish()
                                    }
                                }, 1_800L)
                            }
                        }
                    )
                    speechManager = mgr

                    if (resumeSafetyGate && safetyPromptExtra.isNotBlank()) {
                        mgr.speak(safetyPromptExtra) {
                            if (hasMicPermission) {
                                mgr.startListening(
                                    languageCode = coordinator.uiState.value.languageCode,
                                    playHapticCue = false,
                                    preferGoogleOfflineStt = preferGoogleOfflineStt
                                )
                            }
                        }
                    } else if (autoListen) {
                        if (hasMicPermission) {
                            mgr.startListening(
                                languageCode = coordinator.uiState.value.languageCode,
                                // WakeWordService already fired the 50ms silent vibration on Stage 1 -> Stage 2 handoff
                                playHapticCue = !launchedFromWakeWord,
                                preferGoogleOfflineStt = preferGoogleOfflineStt
                            )
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }

                    onDispose {
                        mgr.release()
                        speechManager = null
                    }
                }

                GlassmorphicVoiceOverlay(
                    state = uiState,
                    themeMode = themeMode,
                    lockScreenNote = lockScreenGuidanceText,
                    onCycleTheme = {
                        val nextMode = when (themeMode) {
                            AppThemeMode.SYSTEM -> AppThemeMode.LIGHT
                            AppThemeMode.LIGHT -> AppThemeMode.DARK
                            AppThemeMode.DARK -> AppThemeMode.SYSTEM
                        }
                        coroutineScope.launch {
                            prefsRepository.updateThemeMode(nextMode.storageKey)
                        }
                    },
                    onToggleLanguage = {
                        val nextLang = if (uiState.languageCode == "en-IN") "hi-IN" else "en-IN"
                        coordinator.setLanguage(nextLang)
                        speechManager?.setLanguage(nextLang)
                        if (hasMicPermission) {
                            speechManager?.startListening(nextLang)
                        }
                    },
                    onMicClick = {
                        when {
                            uiState.isProcessing -> coordinator.cancelActiveTask()
                            uiState.isListening -> speechManager?.stopListening()
                            !hasMicPermission -> micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            else -> speechManager?.startListening(uiState.languageCode)
                        }
                    },
                    onQuickCommand = { cmd ->
                        speechManager?.stopListening()
                        coordinator.handleCommand(cmd, autoDismissOnUiAutomation = true)
                    },
                    onConfirmSafety = {
                        speechManager?.stopListening()
                        coordinator.confirmPendingSafetyAction()
                    },
                    onCancelSafety = {
                        speechManager?.stopListening()
                        coordinator.cancelPendingSafetyAction()
                    },
                    onOkCapsuleAction = {
                        speechManager?.stopListening()
                        if (uiState.pendingSafetyAction != null) {
                            coordinator.confirmPendingSafetyAction()
                        } else if (hasMicPermission) {
                            speechManager?.startListening(
                                languageCode = uiState.languageCode,
                                playHapticCue = true,
                                preferGoogleOfflineStt = preferGoogleOfflineStt
                            )
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    onRegenerateAction = {
                        speechManager?.stopListening()
                        coordinator.regenerateLastCommand(autoDismissOnUiAutomation = true)
                    },
                    onStopCapsuleAction = {
                        speechManager?.stopListening()
                        speechManager?.stopSpeaking()
                        coordinator.cancelActiveTask()
                    },
                    onResetContext = {
                        coordinator.resetSessionContext()
                    },
                    onDismiss = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        preferGoogleOfflineStt = intent.getBooleanExtra(EXTRA_USE_GOOGLE_OFFLINE_STT, true)
        launchedFromWakeWord = intent.getBooleanExtra(EXTRA_FROM_WAKE_WORD, false)
        if (launchedFromWakeWord) {
            configureLockScreenWakeAndDismiss()
            acquireBriefWakeLock()
        }
        val resumeGate = intent.getBooleanExtra(EXTRA_RESUME_SAFETY_GATE, false)
        val prompt = intent.getStringExtra(EXTRA_SAFETY_PROMPT).orEmpty()
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        if (resumeGate && prompt.isNotBlank()) {
            speechManager?.speak(prompt) {
                if (hasMic) {
                    speechManager?.startListening(
                        languageCode = coordinator.uiState.value.languageCode,
                        playHapticCue = false,
                        preferGoogleOfflineStt = preferGoogleOfflineStt
                    )
                }
            }
        } else if (resumeGate || intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false)) {
            if (hasMic) {
                speechManager?.startListening(
                    languageCode = coordinator.uiState.value.languageCode,
                    playHapticCue = !launchedFromWakeWord,
                    preferGoogleOfflineStt = preferGoogleOfflineStt
                )
            }
        }
    }

    override fun onDestroy() {
        releaseWakeLockSafely()
        // Automatically resume Stage 1 always-on "OK" WakeWordService once Stage 2 overlay closes
        if (!TaskQueueRunner.queueState.value.isRunning && TaskQueueRunner.queueState.value.pendingGate == null) {
            WakeWordService.resumeAfterCommand(applicationContext, delayMs = 450L)
        }
        super.onDestroy()
    }

    /**
     * Enables wake-and-overlay over the lock screen when triggered by hands-free "OK" wake-word.
     * Dismisses swipe-only lockscreens cleanly via KeyguardManager.requestDismissKeyguard(),
     * while respecting PIN/biometric OS security (guiding users to Android Extend Unlock / Smart Lock).
     */
    private fun configureLockScreenWakeAndDismiss() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return
        if (km.isKeyguardLocked) {
            if (!km.isKeyguardSecure) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { km.requestDismissKeyguard(this, null) }
                }
            } else {
                lockScreenGuidanceText = "Lockscreen active · For hands-free unlock, enable Android Extend Unlock / Smart Lock in Settings."
            }
        }
    }

    private fun acquireBriefWakeLock() {
        runCatching {
            releaseWakeLockSafely()
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "OmniVoice:WakeOverlayLock"
            )
            wl.setReferenceCounted(false)
            wl.acquire(5_000L)
            wakeLock = wl
        }
    }

    private fun releaseWakeLockSafely() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun applyGlassBackdropBlurIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply {
                    blurBehindRadius = 28
                }
            }
        }
    }
}

@Composable
private fun GlassmorphicVoiceOverlay(
    state: VoiceSessionUiState,
    themeMode: AppThemeMode,
    lockScreenNote: String,
    onCycleTheme: () -> Unit,
    onToggleLanguage: () -> Unit,
    onMicClick: () -> Unit,
    onQuickCommand: (String) -> Unit,
    onConfirmSafety: () -> Unit,
    onCancelSafety: () -> Unit,
    onOkCapsuleAction: () -> Unit,
    onRegenerateAction: () -> Unit,
    onStopCapsuleAction: () -> Unit,
    onResetContext: () -> Unit,
    onDismiss: () -> Unit
) {
    val omniColors = LocalOmniColors.current
    val quickSamples = remember {
        listOf(
            "Open YouTube",
            "Play 1st video",
            "My files se pehla song play karo",
            "PDF padh kar sunao",
            "Phone lock karo",
            "New task"
        )
    }

    var sheetVisible by remember { mutableStateOf(false) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val animatedOffsetY by animateFloatAsState(
        targetValue = dragOffsetY,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium),
        label = "sheetDragOffset"
    )

    LaunchedEffect(Unit) {
        sheetVisible = true
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(omniColors.glassScrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.BottomCenter
    ) {
        AnimatedVisibility(
            visible = sheetVisible,
            enter = slideInVertically(
                initialOffsetY = { it / 2 },
                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)
            ) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut()
        ) {
            GlassmorphicContainer(
                shape = RoundedCornerShape(30.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 560.dp)
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 14.dp)
                    .offset { IntOffset(0, animatedOffsetY.roundToInt().coerceAtLeast(0)) }
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            dragOffsetY = (dragOffsetY + delta).coerceAtLeast(0f)
                        },
                        onDragStopped = {
                            if (dragOffsetY > 150f) {
                                onDismiss()
                            } else {
                                dragOffsetY = 0f
                            }
                        }
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .testTag("glassmorphic_voice_overlay_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    GlassDragHandle()

                    Spacer(modifier = Modifier.height(12.dp))

                    // Header Row: Tier Pill + Theme Mode Toggle + Language Switch + Dismiss
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TierBadgePill(tier = state.activeTier, isListening = state.isListening)

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = onCycleTheme,
                                modifier = Modifier.testTag("overlay_theme_toggle")
                            ) {
                                val themeIcon = when (themeMode) {
                                    AppThemeMode.SYSTEM -> Icons.Outlined.BrightnessAuto
                                    AppThemeMode.LIGHT -> Icons.Filled.LightMode
                                    AppThemeMode.DARK -> Icons.Filled.DarkMode
                                }
                                Icon(
                                    imageVector = themeIcon,
                                    contentDescription = stringResource(R.string.cd_toggle_theme),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            FilledTonalButton(
                                onClick = onToggleLanguage,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("overlay_language_toggle")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Language,
                                    contentDescription = stringResource(R.string.cd_toggle_language),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (state.languageCode == "en-IN") "Hinglish" else "Hindi",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }

                            Spacer(modifier = Modifier.width(2.dp))

                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.testTag("overlay_close_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.cd_close_overlay)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Active App Context Badge (SessionMemory) + 1-tap New Task Reset
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = omniColors.glassInnerCard,
                            border = BorderStroke(1.dp, omniColors.glassBorderEdge),
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .testTag("overlay_active_context_badge")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Memory,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = state.activeContextLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (state.canRegenerate) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Surface(
                                onClick = onResetContext,
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.testTag("overlay_new_task_chip")
                            ) {
                                Text(
                                    text = "New Task",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }

                    // Command Check Banner (transparent understood intent)
                    if (state.commandCheckSummary.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("overlay_command_check_banner")
                        ) {
                            Text(
                                text = state.commandCheckSummary,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }

                    if (lockScreenNote.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = lockScreenNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Live Transcript
                    Text(
                        text = state.transcript,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("overlay_transcript_text"),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Lightweight zero-allocation microphone waveform visualizer
                    AudioWaveformVisualizer(
                        isListening = state.isListening,
                        isProcessing = state.isProcessing,
                        rmsDb = state.rmsDb
                    )

                    // Assistant Response / Error Frosted Card
                    if (state.statusResponse.isNotBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        val isErr = state.errorMessage != null
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = if (isErr) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f)
                            } else {
                                omniColors.glassInnerCard
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (isErr) {
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                                } else {
                                    omniColors.glassBorderHighlight.copy(alpha = 0.55f)
                                }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = state.statusResponse,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isErr) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    // Queue / Step Progress Indicator
                    AnimatedVisibility(
                        visible = state.isProcessing || state.stepProgress != null,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                        ) {
                            state.stepProgress?.let { progress ->
                                Text(
                                    text = "Task ${progress.current}/${progress.total} · ${progress.description}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { progress.current.toFloat() / progress.total.coerceAtLeast(1) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }

                    // Safety Gate Confirmation Banner (High-Contrast Large Touch Targets)
                    AnimatedVisibility(
                        visible = state.pendingSafetyAction != null,
                        enter = slideInVertically { it / 2 } + fadeIn(),
                        exit = fadeOut()
                    ) {
                        state.pendingSafetyAction?.let { pending ->
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = omniColors.safetyContainer.copy(alpha = 0.94f),
                                border = BorderStroke(1.5.dp, omniColors.safetyAccent.copy(alpha = 0.65f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Filled.Shield,
                                            contentDescription = null,
                                            tint = omniColors.safetyAccent,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.safety_gate_title),
                                            style = MaterialTheme.typography.titleSmall,
                                            color = omniColors.safetyAccent,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = pending.prompt,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = onCancelSafety,
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 52.dp)
                                                .testTag("safety_cancel_button")
                                        ) {
                                            Text(stringResource(R.string.safety_cancel))
                                        }
                                        Button(
                                            onClick = onConfirmSafety,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = omniColors.safetyAccent,
                                                contentColor = Color.White
                                            ),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 52.dp)
                                                .testTag("safety_confirm_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(stringResource(R.string.safety_confirm))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Translucent Quick Voice Sample Chips
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(quickSamples) { sample ->
                            AssistChip(
                                onClick = { onQuickCommand(sample) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = omniColors.glassInnerCard,
                                    labelColor = MaterialTheme.colorScheme.onSurface
                                ),
                                border = BorderStroke(1.dp, omniColors.glassBorderEdge),
                                label = {
                                    Text(
                                        text = sample,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // 1-Tap Tactile Control Pills: [OK] [Regenerate] [Stop] (>=48dp touch targets)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onOkCapsuleAction,
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("capsule_ok_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("OK", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }

                        FilledTonalButton(
                            onClick = onRegenerateAction,
                            enabled = state.canRegenerate,
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1.25f)
                                .heightIn(min = 48.dp)
                                .testTag("capsule_regenerate_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Regenerate", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }

                        OutlinedButton(
                            onClick = onStopCapsuleAction,
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("capsule_stop_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Stop,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Stop", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Audio-reactive Glassmorphic Mic Orb
                    GlassmorphicMicOrb(
                        isListening = state.isListening,
                        isProcessing = state.isProcessing,
                        rmsDb = state.rmsDb,
                        onClick = onMicClick
                    )
                }
            }
        }
    }
}

@Composable
private fun TierBadgePill(tier: ExecutionTier, isListening: Boolean) {
    val omniColors = LocalOmniColors.current
    val (bg, fg, icon) = when {
        isListening -> Triple(
            omniColors.readyContainer.copy(alpha = 0.90f),
            omniColors.readyAccent,
            Icons.Filled.Mic
        )
        tier == ExecutionTier.SAFETY_GATE -> Triple(
            omniColors.safetyContainer.copy(alpha = 0.90f),
            omniColors.safetyAccent,
            Icons.Filled.Shield
        )
        tier == ExecutionTier.TASK_QUEUE -> Triple(
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.90f),
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Outlined.PlaylistPlay
        )
        tier == ExecutionTier.LOCAL_BRAIN || tier == ExecutionTier.DEEP_THINK -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.90f),
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Outlined.AutoAwesome
        )
        else -> Triple(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.90f),
            MaterialTheme.colorScheme.onPrimaryContainer,
            Icons.Outlined.Bolt
        )
    }

    Surface(
        shape = RoundedCornerShape(50),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.25f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (isListening) "Listening (Offline)…" else tier.badgeLabel,
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
