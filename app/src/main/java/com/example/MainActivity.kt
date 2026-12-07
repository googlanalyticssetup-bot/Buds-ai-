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
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.CloudDownload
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import com.example.ui.DownloadCenterScreen
import com.example.ui.GlassmorphicFloatingOrb
import com.example.ui.OmniMainViewModel
import com.example.ui.OmniTab
import com.example.ui.RoutinesAndSettingsTab
import com.example.ui.VoiceOverlayActivity
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.OmniVoiceTheme
import com.example.setup.HardwareProfiler
import com.example.util.PermissionHealth
import com.omnivoice.agent.service.DefaultAssistantEnforcer
import com.omnivoice.agent.service.WakeWordService

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Detect device RAM + CPU cores on startup to lock in a stable local LLM quantization config
        HardwareProfiler.initializeOnStartup(applicationContext)

        // Handle both android.intent.action.ASSIST and android.intent.action.VOICE_COMMAND
        if (isVoiceAssistLaunchIntent(intent)) {
            launchVoiceOverlay(autoListen = true, preferGoogleOfflineStt = true)
            finish()
            return
        }

        enableEdgeToEdge()

        val forceAssistantPromptFromBoot = intent?.getBooleanExtra(
            DefaultAssistantEnforcer.EXTRA_FORCE_ASSISTANT_PROMPT,
            false
        ) ?: false

        setContent {
            val viewModel: OmniMainViewModel = viewModel()
            val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()
            OmniVoiceTheme(themeMode = AppThemeMode.fromKey(prefs.themeMode)) {
                OmniVoiceAppShell(
                    viewModel = viewModel,
                    forceAssistantPromptOnStart = forceAssistantPromptFromBoot,
                    onLaunchVoiceOverlay = { launchVoiceOverlay(autoListen = true, preferGoogleOfflineStt = true) },
                    onRequestDefaultAssistant = { launchDefaultAssistantSetup() },
                    onRequestDefaultLauncher = { launchDefaultLauncherSetup() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isVoiceAssistLaunchIntent(intent)) {
            launchVoiceOverlay(autoListen = true, preferGoogleOfflineStt = true)
        } else if (intent.getBooleanExtra(DefaultAssistantEnforcer.EXTRA_FORCE_ASSISTANT_PROMPT, false)) {
            launchDefaultAssistantSetup()
        }
    }

    private fun isVoiceAssistLaunchIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == Intent.ACTION_ASSIST || action == Intent.ACTION_VOICE_COMMAND
    }

    private fun launchVoiceOverlay(autoListen: Boolean, preferGoogleOfflineStt: Boolean = true) {
        WakeWordService.pauseForCommand(this)
        val overlayIntent = Intent(this, VoiceOverlayActivity::class.java).apply {
            putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, autoListen)
            putExtra(VoiceOverlayActivity.EXTRA_USE_GOOGLE_OFFLINE_STT, preferGoogleOfflineStt)
        }
        startActivity(overlayIntent)
    }

    private fun launchDefaultAssistantSetup() {
        val intent = DefaultAssistantEnforcer.createRequestDefaultAssistantIntent(this)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            PermissionHealth.openVoiceAssistantSettings(this)
        }
    }

    private fun launchDefaultLauncherSetup() {
        val intent = DefaultAssistantEnforcer.createRequestDefaultLauncherIntent(this)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            PermissionHealth.openHomeLauncherSettings(this)
        }
    }
}

@Composable
private fun OmniVoiceAppShell(
    viewModel: OmniMainViewModel,
    forceAssistantPromptOnStart: Boolean,
    onLaunchVoiceOverlay: () -> Unit,
    onRequestDefaultAssistant: () -> Unit,
    onRequestDefaultLauncher: () -> Unit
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
    val memoryState by viewModel.memoryState.collectAsStateWithLifecycle()
    val persistenceState by viewModel.persistenceState.collectAsStateWithLifecycle()
    val habitProfile by viewModel.habitProfile.collectAsStateWithLifecycle()
    val sessionMemoryState by viewModel.sessionMemoryState.collectAsStateWithLifecycle()
    val pdfReadingState by viewModel.pdfReadingState.collectAsStateWithLifecycle()
    val isFloatingOrbActive by viewModel.isFloatingOrbActive.collectAsStateWithLifecycle()
    val wakeWordState by viewModel.wakeWordState.collectAsStateWithLifecycle()
    val themeMode = AppThemeMode.fromKey(prefs.themeMode)
    val context = androidx.compose.ui.platform.LocalContext.current

    val roleRequestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
    }

    val requestAssistantRole: () -> Unit = {
        val roleIntent = DefaultAssistantEnforcer.createRequestDefaultAssistantIntent(context)
        try {
            roleRequestLauncher.launch(roleIntent)
        } catch (_: Exception) {
            onRequestDefaultAssistant()
        }
    }

    val requestLauncherRole: () -> Unit = {
        val roleIntent = DefaultAssistantEnforcer.createRequestDefaultLauncherIntent(context)
        try {
            roleRequestLauncher.launch(roleIntent)
        } catch (_: Exception) {
            onRequestDefaultLauncher()
        }
    }

    // Auto-enforce Default Assistant prompt once on startup when persistence lock is enabled
    // and Android does not currently hold OmniVoice as ROLE_ASSISTANT.
    var promptedAssistantOnce by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(forceAssistantPromptOnStart, persistenceState.keepDefaultAssistantLocked, persistenceState.isDefaultAssistant) {
        if (!persistenceState.isDefaultAssistant &&
            (forceAssistantPromptOnStart || (persistenceState.keepDefaultAssistantLocked && !promptedAssistantOnce))
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                    promptedAssistantOnce = true
                    runCatching {
                        roleRequestLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                    }
                }
            } else if (forceAssistantPromptOnStart && !promptedAssistantOnce) {
                promptedAssistantOnce = true
                onRequestDefaultAssistant()
            }
        }
    }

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
        Triple(OmniTab.DOWNLOADS, stringResource(R.string.tab_downloads), Icons.Filled.CloudDownload to Icons.Outlined.CloudDownload),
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
                            memoryState = memoryState,
                            persistenceState = persistenceState,
                            habitProfile = habitProfile,
                            activeContextLabel = sessionMemoryState.activeContextLabel,
                            pdfReadingState = pdfReadingState,
                            isFloatingOrbActive = isFloatingOrbActive,
                            wakeWordState = wakeWordState,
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
                            onToggleWakeWord = {
                                if (!health.hasMic) {
                                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    viewModel.toggleWakeWordService()
                                }
                            },
                            onToggleFloatingOrb = {
                                val toggled = viewModel.toggleFloatingOrb()
                                if (!toggled) {
                                    PermissionHealth.openOverlaySettings(context)
                                }
                            },
                            onToggleDefaultAssistantLock = { viewModel.setDefaultAssistantLock(it) },
                            onSetDefaultLauncher = requestLauncherRole,
                            onCopyShizukuCommands = { includeLauncher -> viewModel.copyShizukuLockCommands(includeLauncher) },
                            onOpenShizuku = { viewModel.openShizukuApp() },
                            onResetHabits = { viewModel.resetHabitProfile() },
                            onResetSession = { viewModel.resetSessionContext() },
                            onRegenerateCommand = { viewModel.regenerateLastCommand() },
                            onStopAutonomousTask = { viewModel.stopAutonomousTask() },
                            onMusicControl = { viewModel.sendMusicControl(it) },
                            onDownloadSpeechPack = { viewModel.startSpeechPackDownload() },
                            onCancelSpeechDownload = { viewModel.cancelSpeechPackDownload() },
                            onOpenGoogleOfflineSpeechPack = { PermissionHealth.openGoogleOfflineSpeechSettings(context) },
                            onDownloadLocalModel = { viewModel.startLocalModelDownload() },
                            onDownscaleLocalModel = { viewModel.downscaleLocalModel(it) },
                            onDismissMemoryAlert = { viewModel.dismissMemoryAlert() },
                            onCancelLocalModelDownload = { viewModel.cancelLocalModelDownload() },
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
                            onSetDefaultAssistant = requestAssistantRole,
                            onOpenAccessibility = { PermissionHealth.openAccessibilitySettings(context) },
                            onOpenNotificationAccess = { PermissionHealth.openNotificationAccess(context) },
                            onOpenOverlaySettings = { PermissionHealth.openOverlaySettings(context) },
                            onOpenBatteryOptimization = { PermissionHealth.openBatteryOptimizationSettings(context) },
                            modifier = contentModifier
                        )

                        OmniTab.DOWNLOADS -> DownloadCenterScreen(
                            downloadState = downloadState,
                            localModelState = localModelState,
                            onRefresh = { viewModel.refreshSystemSetup() },
                            onDownloadSpeechPack = { viewModel.startSpeechPackDownload() },
                            onCancelSpeechDownload = { viewModel.cancelSpeechPackDownload() },
                            onOpenGoogleOfflineSpeechPack = { PermissionHealth.openGoogleOfflineSpeechSettings(context) },
                            onDownloadLocalModel = { tier -> viewModel.startLocalModelDownload(tier) },
                            onCancelLocalModelDownload = { viewModel.cancelLocalModelDownload() },
                            onImportLocalModel = { modelImportLauncher.launch(arrayOf("*/*")) },
                            onUnloadLocalModel = { viewModel.unloadLocalModel() },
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
