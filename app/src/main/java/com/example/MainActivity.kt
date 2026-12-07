package com.example

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.ActivityLogTab
import com.example.ui.ControlCenterTab
import com.example.ui.GlassmorphicFloatingOrb
import com.example.ui.OmniMainViewModel
import com.example.ui.OmniTab
import com.example.ui.RoutinesAndSettingsTab
import com.example.ui.VoiceOverlayActivity
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.OmniVoiceTheme
import com.example.util.PermissionHealth

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // If invoked directly via android.intent.action.ASSIST, open the translucent Voice Overlay
        if (intent?.action == Intent.ACTION_ASSIST) {
            launchVoiceOverlay(autoListen = true)
            finish()
            return
        }

        enableEdgeToEdge()

        setContent {
            val viewModel: OmniMainViewModel = viewModel()
            val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()
            OmniVoiceTheme(themeMode = AppThemeMode.fromKey(prefs.themeMode)) {
                OmniVoiceAppShell(
                    viewModel = viewModel,
                    onLaunchVoiceOverlay = { launchVoiceOverlay(autoListen = true) },
                    onRequestDefaultAssistant = { launchDefaultAssistantSetup() }
                )
            }
        }
    }

    private fun launchVoiceOverlay(autoListen: Boolean) {
        val overlayIntent = Intent(this, VoiceOverlayActivity::class.java).apply {
            putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, autoListen)
        }
        startActivity(overlayIntent)
    }

    private fun launchDefaultAssistantSetup() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                try {
                    startActivity(rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                    return
                } catch (_: Exception) {
                    // Fall through to voice input settings
                }
            }
        }
        PermissionHealth.openVoiceAssistantSettings(this)
    }
}

@Composable
private fun OmniVoiceAppShell(
    viewModel: OmniMainViewModel,
    onLaunchVoiceOverlay: () -> Unit,
    onRequestDefaultAssistant: () -> Unit
) {
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val health by viewModel.permissionHealth.collectAsStateWithLifecycle()
    val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()
    val routines by viewModel.routines.collectAsStateWithLifecycle()
    val logs by viewModel.activityLogs.collectAsStateWithLifecycle()
    val sessionState by viewModel.sessionState.collectAsStateWithLifecycle()
    val queueState by viewModel.queueState.collectAsStateWithLifecycle()
    val musicPlaybackState by viewModel.musicPlaybackState.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadState.collectAsStateWithLifecycle()
    val localModelState by viewModel.localModelState.collectAsStateWithLifecycle()
    val pdfReadingState by viewModel.pdfReadingState.collectAsStateWithLifecycle()
    val isFloatingOrbActive by viewModel.isFloatingOrbActive.collectAsStateWithLifecycle()
    val themeMode = AppThemeMode.fromKey(prefs.themeMode)
    val context = androidx.compose.ui.platform.LocalContext.current

    // Auto-refresh Permission Health & Local Model status every time the user returns from Android Settings
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshPermissions() }

    val contactsCallLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { viewModel.refreshPermissions() }

    val audioMediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.refreshPermissions() }

    // Android SAF Pickers (Zero broad storage permissions required)
    val modelImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importLocalModel(uri)
        }
    }

    val pdfPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.pickAndReadPdf(uri)
        }
    }

    val navItems = listOf(
        Triple(OmniTab.CONTROL, stringResource(R.string.tab_control_center), Icons.Filled.Dashboard to Icons.Outlined.Dashboard),
        Triple(OmniTab.ROUTINES, stringResource(R.string.tab_routines), Icons.Filled.AutoFixHigh to Icons.Outlined.AutoFixHigh),
        Triple(OmniTab.ACTIVITY, stringResource(R.string.tab_activity), Icons.Filled.History to Icons.Outlined.History)
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 840.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            floatingActionButton = {
                GlassmorphicFloatingOrb(
                    onClick = onLaunchVoiceOverlay,
                    size = 60.dp,
                    isPulsing = !sessionState.isListening,
                    testTagName = "in_app_floating_glass_orb"
                )
            },
            bottomBar = {
                if (!useNavRail) {
                    NavigationBar {
                        navItems.forEach { (tab, label, icons) ->
                            val selected = selectedTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) icons.first else icons.second,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavRail) {
                    NavigationRail {
                        navItems.forEach { (tab, label, icons) ->
                            val selected = selectedTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) icons.first else icons.second,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("rail_tab_${tab.name.lowercase()}")
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    val contentModifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 720.dp)

                    when (selectedTab) {
                        OmniTab.CONTROL -> ControlCenterTab(
                            health = health,
                            sessionState = sessionState,
                            queueState = queueState,
                            musicPlaybackState = musicPlaybackState,
                            downloadState = downloadState,
                            localModelState = localModelState,
                            pdfReadingState = pdfReadingState,
                            isFloatingOrbActive = isFloatingOrbActive,
                            themeMode = themeMode,
                            onCycleThemeMode = {
                                val next = when (themeMode) {
                                    AppThemeMode.SYSTEM -> AppThemeMode.LIGHT
                                    AppThemeMode.LIGHT -> AppThemeMode.DARK
                                    AppThemeMode.DARK -> AppThemeMode.SYSTEM
                                }
                                viewModel.updateThemeMode(next)
                            },
                            onLaunchVoiceOverlay = onLaunchVoiceOverlay,
                            onToggleFloatingOrb = {
                                val toggled = viewModel.toggleFloatingOrb()
                                if (!toggled) {
                                    PermissionHealth.openOverlaySettings(context)
                                }
                            },
                            onStopAutonomousTask = { viewModel.stopAutonomousTask() },
                            onMusicControl = { viewModel.sendMusicControl(it) },
                            onDownloadSpeechPack = { viewModel.startSpeechPackDownload() },
                            onDownloadLocalModel = { viewModel.startLocalModelDownload() },
                            onImportLocalModel = { modelImportLauncher.launch(arrayOf("*/*")) },
                            onUnloadLocalModel = { viewModel.unloadLocalModel() },
                            onPickPdfToRead = { pdfPickerLauncher.launch(arrayOf("application/pdf")) },
                            onPdfPreviousPage = { viewModel.pdfPreviousPage() },
                            onPdfPauseOrResume = { viewModel.pdfPauseOrResume() },
                            onPdfNextPage = { viewModel.pdfNextPage() },
                            onPdfStopReading = { viewModel.pdfStopReading() },
                            onRunCommand = { viewModel.submitTextCommand(it) },
                            onToggleInlineMic = {
                                if (health.hasMic) {
                                    viewModel.toggleInlineListening()
                                } else {
                                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            onConfirmSafety = { viewModel.confirmPendingAction() },
                            onCancelSafety = { viewModel.cancelPendingAction() },
                            onGrantMic = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                            onGrantContactsAndCall = {
                                contactsCallLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.READ_CONTACTS,
                                        Manifest.permission.CALL_PHONE
                                    )
                                )
                            },
                            onGrantAudioMedia = {
                                audioMediaLauncher.launch(PermissionHealth.requiredAudioPermission())
                            },
                            onSetDefaultAssistant = onRequestDefaultAssistant,
                            onOpenAccessibility = { PermissionHealth.openAccessibilitySettings(context) },
                            onOpenNotificationAccess = { PermissionHealth.openNotificationAccess(context) },
                            onOpenOverlaySettings = { PermissionHealth.openOverlaySettings(context) },
                            onOpenBatteryOptimization = { PermissionHealth.openBatteryOptimizationSettings(context) },
                            modifier = contentModifier
                        )

                        OmniTab.ROUTINES -> RoutinesAndSettingsTab(
                            prefs = prefs,
                            routines = routines,
                            onToggleRoutine = { r, enabled -> viewModel.toggleRoutine(r, enabled) },
                            onAddRoutine = { name, phrase, cmds -> viewModel.addRoutine(name, phrase, cmds) },
                            onDeleteRoutine = { viewModel.deleteRoutine(it) },
                            onRunRoutineNow = { viewModel.runRoutineNow(it) },
                            onPreferredChatAppChange = { viewModel.updatePreferredChatApp(it) },
                            onPreferredMusicAppChange = { viewModel.updatePreferredMusicApp(it) },
                            onLanguageChange = { viewModel.updateDefaultLanguage(it) },
                            onThemeModeChange = { viewModel.updateThemeMode(it) },
                            onToggleAlexaHandsFree = { viewModel.updateAlexaHandsFreeMode(it) },
                            onToggleHighContrast = { viewModel.updateHighContrastBlindMode(it) },
                            onToggleSpokenNarration = { viewModel.updateSpokenNarration(it) },
                            onToggleAutoUnloadModel = { viewModel.updateAutoUnloadIdleModel(it) },
                            onToggleDeepThinking = { viewModel.updateDeepThinking(it) },
                            modifier = contentModifier
                        )

                        OmniTab.ACTIVITY -> ActivityLogTab(
                            logs = logs,
                            onClearLog = { viewModel.clearActivityLog() },
                            modifier = contentModifier
                        )
                    }
                }
            }
        }
    }
}
