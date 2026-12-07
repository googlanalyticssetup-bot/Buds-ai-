package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Assistant
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.brain.AutonomousTaskState
import com.example.brain.VoiceSessionUiState
import com.example.music.MediaControlAction
import com.example.music.MusicPlaybackState
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LocalOmniColors
import com.example.util.PermissionHealthSnapshot

@Composable
fun ControlCenterTab(
    health: PermissionHealthSnapshot,
    sessionState: VoiceSessionUiState,
    autonomousTaskState: AutonomousTaskState,
    musicPlaybackState: MusicPlaybackState,
    isFloatingOrbActive: Boolean,
    themeMode: AppThemeMode,
    onCycleThemeMode: () -> Unit,
    onLaunchVoiceOverlay: () -> Unit,
    onToggleFloatingOrb: () -> Unit,
    onStopAutonomousTask: () -> Unit,
    onMusicControl: (MediaControlAction) -> Unit,
    onRunCommand: (String) -> Unit,
    onToggleInlineMic: () -> Unit,
    onConfirmSafety: () -> Unit,
    onCancelSafety: () -> Unit,
    onGrantMic: () -> Unit,
    onGrantContactsAndCall: () -> Unit,
    onGrantAudioMedia: () -> Unit,
    onSetDefaultAssistant: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    var commandText by rememberSaveable { mutableStateOf("") }
    val quickChips = remember {
        listOf(
            "Song play karo",
            "Battery kitni hai",
            "Torch on karo",
            "Volume kam karo",
            "Alarm 6:30 subah",
            "Aaj ka mausam kaisa hai"
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Live Autonomous ReAct Loop Status Banner (with instant STOP TASK button)
        if (autonomousTaskState.isRunning || autonomousTaskState.pendingGate != null) {
            item {
                AutonomousAgentBannerCard(
                    state = autonomousTaskState,
                    onStopTask = onStopAutonomousTask,
                    onConfirmGate = onConfirmSafety,
                    onCancelGate = onCancelSafety
                )
            }
        }

        // 1b. Active No-Break Local Music Queue Bar
        if (musicPlaybackState.isActive) {
            item {
                NowPlayingMiniCard(
                    state = musicPlaybackState,
                    onControl = onMusicControl
                )
            }
        }

        // 2. Hero Readiness & On-Demand Launch Card
        item {
            HeroStatusCard(
                health = health,
                isFloatingOrbActive = isFloatingOrbActive,
                themeMode = themeMode,
                onCycleThemeMode = onCycleThemeMode,
                onLaunchVoiceOverlay = onLaunchVoiceOverlay,
                onToggleFloatingOrb = onToggleFloatingOrb
            )
        }

        // 2. Live Command Console (Tier 1 Offline -> Tier 2 Gemini AI)
        item {
            CommandTesterCard(
                commandText = commandText,
                onCommandTextChange = { commandText = it },
                sessionState = sessionState,
                quickChips = quickChips,
                onSubmit = {
                    if (commandText.isNotBlank()) {
                        onRunCommand(commandText)
                        commandText = ""
                    }
                },
                onChipClick = onRunCommand,
                onToggleMic = onToggleInlineMic,
                onConfirmSafety = onConfirmSafety,
                onCancelSafety = onCancelSafety
            )
        }

        // 3. Section Heading for Permission Health
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Permission Health",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "${health.readyCount}/${health.totalCount} Active",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        // 4. Permission Health Checklist Cards
        item {
            PermissionRowCard(
                title = "Microphone Access",
                subtitle = "Native Hinglish/Hindi SpeechRecognizer",
                icon = Icons.Filled.Mic,
                isGranted = health.hasMic,
                actionLabel = "Grant",
                testTag = "perm_mic_button",
                onClick = onGrantMic
            )
        }

        item {
            PermissionRowCard(
                title = "Default Digital Assistant",
                subtitle = "Trigger hands-free from Power/Home gesture",
                icon = Icons.Filled.Assistant,
                isGranted = health.isDefaultAssistant,
                actionLabel = "Set Default",
                testTag = "perm_assistant_button",
                onClick = onSetDefaultAssistant
            )
        }

        item {
            PermissionRowCard(
                title = "Fingers Engine (Accessibility)",
                subtitle = "Tap buttons, type text, scroll & read screen",
                icon = Icons.Filled.AccessibilityNew,
                isGranted = health.hasAccessibility,
                actionLabel = "Enable",
                testTag = "perm_accessibility_button",
                onClick = onOpenAccessibility
            )
        }

        item {
            PermissionRowCard(
                title = "SafeCaller (Contacts & Call)",
                subtitle = "Voice contact lookup with OK Safety Gate",
                icon = Icons.Filled.Call,
                isGranted = health.hasContactsAndCall,
                actionLabel = "Grant",
                testTag = "perm_contacts_call_button",
                onClick = onGrantContactsAndCall
            )
        }

        item {
            PermissionRowCard(
                title = "Notification Reader",
                subtitle = "Read incoming WhatsApp, SMS & Gmail aloud",
                icon = Icons.Filled.NotificationsActive,
                isGranted = health.hasNotificationAccess,
                actionLabel = "Allow",
                testTag = "perm_notification_button",
                onClick = onOpenNotificationAccess
            )
        }

        item {
            PermissionRowCard(
                title = stringResource(R.string.perm_audio_library_title),
                subtitle = stringResource(R.string.perm_audio_library_subtitle),
                icon = Icons.Filled.LibraryMusic,
                isGranted = health.hasAudioMedia,
                actionLabel = "Grant",
                testTag = "perm_audio_media_button",
                onClick = onGrantAudioMedia
            )
        }

        item {
            PermissionRowCard(
                title = "Display Over Other Apps",
                subtitle = "Translucent glassmorphic overlay on any screen",
                icon = Icons.Filled.Layers,
                isGranted = health.hasOverlay,
                actionLabel = "Allow",
                testTag = "perm_overlay_button",
                onClick = onOpenOverlaySettings
            )
        }
    }
}

@Composable
private fun NowPlayingMiniCard(
    state: MusicPlaybackState,
    onControl: (MediaControlAction) -> Unit
) {
    val omniColors = LocalOmniColors.current
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        border = BorderStroke(1.dp, omniColors.readyAccent.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("now_playing_mini_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.LibraryMusic,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.currentTitle.ifBlank { "Local Audio" },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1
                )
                Text(
                    text = "Track ${state.currentIndex + 1}/${state.queueSize.coerceAtLeast(1)} · No-Break Queue",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    maxLines = 1
                )
            }
            IconButton(
                onClick = { onControl(MediaControlAction.PREVIOUS) },
                modifier = Modifier.testTag("music_prev_button")
            ) {
                Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous song")
            }
            IconButton(
                onClick = {
                    onControl(if (state.isPlaying) MediaControlAction.PAUSE else MediaControlAction.RESUME)
                },
                modifier = Modifier.testTag("music_play_pause_button")
            ) {
                Icon(
                    imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (state.isPlaying) "Pause" else "Resume"
                )
            }
            IconButton(
                onClick = { onControl(MediaControlAction.NEXT) },
                modifier = Modifier.testTag("music_next_button")
            ) {
                Icon(Icons.Filled.SkipNext, contentDescription = "Next song")
            }
            IconButton(
                onClick = { onControl(MediaControlAction.STOP) },
                modifier = Modifier.testTag("music_stop_button")
            ) {
                Icon(Icons.Filled.Stop, contentDescription = "Stop music")
            }
        }
    }
}

@Composable
private fun AutonomousAgentBannerCard(
    state: AutonomousTaskState,
    onStopTask: () -> Unit,
    onConfirmGate: () -> Unit,
    onCancelGate: () -> Unit
) {
    val omniColors = LocalOmniColors.current
    val isGate = state.pendingGate != null

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isGate) omniColors.safetyContainer else MaterialTheme.colorScheme.primaryContainer
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isGate) omniColors.safetyAccent.copy(alpha = 0.55f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("autonomous_agent_banner")
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isGate) {
                        "Safety Gate · Step ${state.currentStep}/${state.maxSteps}"
                    } else {
                        "Autonomous ReAct · Step ${state.currentStep}/${state.maxSteps}"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = if (isGate) omniColors.safetyAccent else MaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.Bold
                )
                Button(
                    onClick = onStopTask,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("stop_autonomous_task_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("STOP TASK", style = MaterialTheme.typography.labelMedium)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = state.statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            state.lastHeapMb?.let { heapMb ->
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = String.format(java.util.Locale.US, "Heap: %.1f MB / <300 MB budget", heapMb),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (heapMb < 300.0) omniColors.readyAccent else MaterialTheme.colorScheme.error
                )
            }

            if (state.isRunning) {
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { state.currentStep.toFloat() / state.maxSteps.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (isGate) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onCancelGate,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.safety_cancel))
                    }
                    Button(
                        onClick = onConfirmGate,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = omniColors.safetyAccent,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.safety_confirm))
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroStatusCard(
    health: PermissionHealthSnapshot,
    isFloatingOrbActive: Boolean,
    themeMode: AppThemeMode,
    onCycleThemeMode: () -> Unit,
    onLaunchVoiceOverlay: () -> Unit,
    onToggleFloatingOrb: () -> Unit
) {
    val omniColors = LocalOmniColors.current
    val progress = health.readyCount.toFloat() / health.totalCount.toFloat()
    val ringTrack = MaterialTheme.colorScheme.surfaceVariant
    val ringActive = omniColors.readyAccent

    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = omniColors.readyContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Bolt,
                                    contentDescription = null,
                                    tint = omniColors.readyAccent,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "LOW-RAM ON-DEMAND",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = omniColors.readyAccent,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        Surface(
                            onClick = onCycleThemeMode,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.testTag("control_theme_toggle_chip")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = when (themeMode) {
                                        AppThemeMode.SYSTEM -> Icons.Outlined.BrightnessAuto
                                        AppThemeMode.LIGHT -> Icons.Filled.LightMode
                                        AppThemeMode.DARK -> Icons.Filled.DarkMode
                                    },
                                    contentDescription = stringResource(R.string.cd_toggle_theme),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = themeMode.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "OmniVoice Agent",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Tier 1 offline controls (<0.5s) + Tier 2 built-in Gemini AI & Search.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(72.dp)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stroke = Stroke(width = 16f, cap = StrokeCap.Round)
                        drawArc(
                            color = ringTrack,
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            style = stroke
                        )
                        drawArc(
                            color = ringActive,
                            startAngle = -90f,
                            sweepAngle = 360f * progress,
                            useCenter = false,
                            style = stroke
                        )
                    }
                    Text(
                        text = "${health.readyCount}/${health.totalCount}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            Button(
                onClick = onLaunchVoiceOverlay,
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(vertical = 14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("launch_voice_overlay_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.launch_voice_overlay),
                    style = MaterialTheme.typography.labelLarge
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            FilledTonalButton(
                onClick = onToggleFloatingOrb,
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(vertical = 12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("toggle_floating_orb_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Layers,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isFloatingOrbActive) {
                        stringResource(R.string.floating_bubble_stop)
                    } else {
                        stringResource(R.string.floating_bubble_start)
                    },
                    style = MaterialTheme.typography.labelLarge
                )
            }

            AnimatedVisibility(visible = isFloatingOrbActive) {
                Text(
                    text = stringResource(R.string.floating_bubble_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = omniColors.readyAccent,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun CommandTesterCard(
    commandText: String,
    onCommandTextChange: (String) -> Unit,
    sessionState: VoiceSessionUiState,
    quickChips: List<String>,
    onSubmit: () -> Unit,
    onChipClick: (String) -> Unit,
    onToggleMic: () -> Unit,
    onConfirmSafety: () -> Unit,
    onCancelSafety: () -> Unit
) {
    val omniColors = LocalOmniColors.current

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Hybrid Command Console",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = sessionState.activeTier.badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = commandText,
                    onValueChange = onCommandTextChange,
                    placeholder = { Text("Try: 'Torch on' or 'Aaj mausam kaisa hai'") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSubmit() }),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("command_tester_input")
                )
                Spacer(modifier = Modifier.width(8.dp))
                FilledTonalIconButton(
                    onClick = onToggleMic,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("inline_mic_button")
                ) {
                    Icon(
                        imageVector = if (sessionState.isListening) Icons.Filled.Stop else Icons.Filled.Mic,
                        contentDescription = stringResource(R.string.cd_voice_mic)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                FilledTonalIconButton(
                    onClick = onSubmit,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("command_tester_send_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.cd_send_command)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(quickChips) { sample ->
                    AssistChip(
                        onClick = { onChipClick(sample) },
                        label = { Text(sample, style = MaterialTheme.typography.bodySmall) }
                    )
                }
            }

            if (sessionState.isProcessing) {
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            AnimatedVisibility(visible = sessionState.statusResponse.isNotBlank()) {
                val isErr = sessionState.errorMessage != null
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isErr) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                ) {
                    Text(
                        text = sessionState.statusResponse,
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

            AnimatedVisibility(visible = sessionState.pendingSafetyAction != null) {
                sessionState.pendingSafetyAction?.let { pending ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = omniColors.safetyContainer,
                        border = BorderStroke(1.dp, omniColors.safetyAccent.copy(alpha = 0.5f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.Shield,
                                    contentDescription = null,
                                    tint = omniColors.safetyAccent,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = pending.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = omniColors.safetyAccent
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = onCancelSafety,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.safety_cancel))
                                }
                                Button(
                                    onClick = onConfirmSafety,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = omniColors.safetyAccent,
                                        contentColor = Color.White
                                    ),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.safety_confirm))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRowCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    isGranted: Boolean,
    actionLabel: String,
    testTag: String,
    onClick: () -> Unit
) {
    val omniColors = LocalOmniColors.current

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = if (isGranted) {
                omniColors.readyAccent.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isGranted) omniColors.readyContainer else MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (isGranted) omniColors.readyAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            if (isGranted) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = omniColors.readyContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Enabled",
                            tint = omniColors.readyAccent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "ON",
                            style = MaterialTheme.typography.labelMedium,
                            color = omniColors.readyAccent,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            } else {
                FilledTonalButton(
                    onClick = onClick,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag(testTag)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(actionLabel, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
