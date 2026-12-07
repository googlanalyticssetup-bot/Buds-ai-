package com.omnivoice.agent.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.service.FloatingAssistantOverlayService
import com.example.util.PermissionHealth
import com.omnivoice.agent.setup.DownloadCenter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class DefaultPersistenceState(
    val keepDefaultAssistantLocked: Boolean = true,
    val isDefaultAssistant: Boolean = false,
    val isDefaultLauncher: Boolean = false,
    val isShizukuInstalled: Boolean = false,
    val wakeWordAutoStartOnBoot: Boolean = false,
    val floatingOrbAutoStartOnBoot: Boolean = false,
    val statusMessage: String = ""
)

data class BootRestorationPlan(
    val shouldNotifyRestoreAssistant: Boolean,
    val shouldStartWakeWord: Boolean,
    val shouldStartFloatingOrb: Boolean
)

/**
 * Manages Default Digital Assistant (`ROLE_ASSISTANT`) and optional Default Launcher (`ROLE_HOME`)
 * persistence across device restarts, app updates, and aggressive OEM background killers.
 *
 * Uses device-protected SharedPreferences so boot-time checks succeed even under Direct Boot,
 * respects explicit user opt-out (never forces once the user turns off the lock toggle),
 * and provides Shizuku / ADB shell lock commands for stubborn OEM ROMs.
 */
object DefaultAssistantEnforcer {

    const val EXTRA_FORCE_ASSISTANT_PROMPT = "extra_force_assistant_prompt"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private const val PREFS_NAME = "omnivoice_persistence_lock_prefs"
    private const val KEY_LOCK_DEFAULT_ASSISTANT = "lock_default_assistant"
    private const val KEY_WAKE_WORD_WANTED = "wake_word_wanted_on_boot"
    private const val KEY_FLOATING_ORB_WANTED = "floating_orb_wanted_on_boot"

    private const val CHANNEL_ID = "omnivoice_assistant_lock_channel"
    private const val NOTIFICATION_ID_RESTORE_ASSISTANT = 4401
    private const val NOTIFICATION_ID_RESUME_WAKE = 4402

    private val _state = MutableStateFlow(DefaultPersistenceState())
    val state: StateFlow<DefaultPersistenceState> = _state.asStateFlow()

    private fun storageContext(context: Context): Context {
        val appCtx = context.applicationContext
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { appCtx.createDeviceProtectedStorageContext() }.getOrDefault(appCtx)
        } else {
            appCtx
        }
    }

    private fun prefs(context: Context) =
        storageContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isDefaultAssistantLockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LOCK_DEFAULT_ASSISTANT, true)

    fun setDefaultAssistantLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LOCK_DEFAULT_ASSISTANT, enabled).apply()
        refreshState(context)
    }

    fun setWakeWordAutoStart(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE_WORD_WANTED, enabled).apply()
        refreshState(context)
    }

    fun isWakeWordAutoStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WAKE_WORD_WANTED, false)

    fun setFloatingOrbAutoStart(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FLOATING_ORB_WANTED, enabled).apply()
        refreshState(context)
    }

    fun isFloatingOrbAutoStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FLOATING_ORB_WANTED, false)

    fun isShizukuInstalled(context: Context): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SHIZUKU_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun refreshState(context: Context, messageOverride: String? = null): DefaultPersistenceState {
        val appCtx = context.applicationContext
        val isAssistant = PermissionHealth.isDefaultAssistant(appCtx)
        val isLauncher = PermissionHealth.isDefaultLauncher(appCtx)
        val lockEnabled = isDefaultAssistantLockEnabled(appCtx)
        val shizukuInstalled = isShizukuInstalled(appCtx)
        val wakeAuto = isWakeWordAutoStartEnabled(appCtx)
        val orbAuto = isFloatingOrbAutoStartEnabled(appCtx)

        val defaultMsg = when {
            isAssistant && isLauncher -> "Locked as Default Assistant & Default Launcher — auto-restores after reboot."
            isAssistant && lockEnabled -> "Active as Default Assistant — survives phone restarts until you change settings."
            !isAssistant && lockEnabled -> "Default Assistant not active yet. Tap 'Set Default Assistant' to lock it."
            else -> "Default Assistant persistence lock is OFF (user disabled)."
        }

        val snapshot = DefaultPersistenceState(
            keepDefaultAssistantLocked = lockEnabled,
            isDefaultAssistant = isAssistant,
            isDefaultLauncher = isLauncher,
            isShizukuInstalled = shizukuInstalled,
            wakeWordAutoStartOnBoot = wakeAuto,
            floatingOrbAutoStartOnBoot = orbAuto,
            statusMessage = messageOverride ?: defaultMsg
        )
        _state.value = snapshot
        return snapshot
    }

    /**
     * Pure boot-time decision engine used by [OmniBootPersistenceReceiver] and unit tests.
     */
    fun evaluateBootRestorationPlan(
        keepDefaultAssistantLocked: Boolean,
        isCurrentlyDefaultAssistant: Boolean,
        wakeWordWanted: Boolean,
        floatingOrbWanted: Boolean,
        hasOverlayPermission: Boolean
    ): BootRestorationPlan {
        return BootRestorationPlan(
            shouldNotifyRestoreAssistant = keepDefaultAssistantLocked && !isCurrentlyDefaultAssistant,
            shouldStartWakeWord = wakeWordWanted,
            shouldStartFloatingOrb = floatingOrbWanted && hasOverlayPermission
        )
    }

    /**
     * Generates exact Shizuku / ADB shell commands to permanently assign OmniVoice as Android's
     * Default Digital Assistant (and optionally Default Launcher) on stubborn OEM ROMs.
     */
    fun buildShizukuLockCommands(
        packageName: String,
        includeDefaultLauncher: Boolean = false
    ): String {
        val voiceInteraction = "$packageName/com.omnivoice.agent.service.OmniVoiceInteractionService"
        val recognitionService = "$packageName/com.omnivoice.agent.service.OmniRecognitionService"
        return buildString {
            appendLine("cmd role add-role-holder android.app.role.ASSISTANT $packageName")
            appendLine("settings put secure voice_interaction_service $voiceInteraction")
            appendLine("settings put secure assistant $voiceInteraction")
            appendLine("settings put secure voice_recognition_service $recognitionService")
            if (includeDefaultLauncher) {
                appendLine("cmd role add-role-holder android.app.role.HOME $packageName")
            }
        }.trim()
    }

    fun copyShizukuCommandsToClipboard(
        context: Context,
        includeDefaultLauncher: Boolean = false
    ): String {
        val commands = buildShizukuLockCommands(context.packageName, includeDefaultLauncher)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("OmniVoice Shizuku Lock Commands", commands))
        _state.update {
            it.copy(statusMessage = "Shizuku / ADB lock commands copied! Paste in Shizuku terminal or ADB shell.")
        }
        return commands
    }

    fun openShizukuApp(context: Context): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    fun createRequestDefaultAssistantIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                return rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
            }
        }
        return Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
    }

    fun createRequestDefaultLauncherIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                return rm.createRequestRoleIntent(RoleManager.ROLE_HOME)
            }
        }
        return Intent(Settings.ACTION_HOME_SETTINGS)
    }

    /**
     * Called when [OmniVoiceInteractionService.onReady] fires after boot or assistant binding.
     */
    fun onVoiceInteractionServiceReady(context: Context) {
        val appCtx = context.applicationContext
        DownloadCenter.registerCompletionReceiver(appCtx)
        refreshState(appCtx)
        if (isWakeWordAutoStartEnabled(appCtx)) {
            val started = WakeWordService.start(appCtx)
            if (!started) {
                postResumeWakeWordNotification(appCtx)
            }
        }
        if (isFloatingOrbAutoStartEnabled(appCtx) && PermissionHealth.hasOverlay(appCtx)) {
            runCatching { FloatingAssistantOverlayService.start(appCtx) }
        }
    }

    /**
     * Called from [OmniBootPersistenceReceiver] on `BOOT_COMPLETED`, `USER_UNLOCKED`, or `MY_PACKAGE_REPLACED`.
     */
    fun onDeviceBootOrUnlock(context: Context) {
        val appCtx = context.applicationContext
        val snapshot = refreshState(appCtx)
        val plan = evaluateBootRestorationPlan(
            keepDefaultAssistantLocked = snapshot.keepDefaultAssistantLocked,
            isCurrentlyDefaultAssistant = snapshot.isDefaultAssistant,
            wakeWordWanted = snapshot.wakeWordAutoStartOnBoot,
            floatingOrbWanted = snapshot.floatingOrbAutoStartOnBoot,
            hasOverlayPermission = PermissionHealth.hasOverlay(appCtx)
        )

        runCatching { DownloadCenter.registerCompletionReceiver(appCtx) }

        if (plan.shouldStartFloatingOrb) {
            runCatching { FloatingAssistantOverlayService.start(appCtx) }
        }

        if (plan.shouldStartWakeWord) {
            val started = runCatching { WakeWordService.start(appCtx) }.getOrDefault(false)
            if (!started) {
                postResumeWakeWordNotification(appCtx)
            }
        }

        if (plan.shouldNotifyRestoreAssistant) {
            postRestoreAssistantNotification(appCtx)
        }
    }

    private fun postRestoreAssistantNotification(context: Context) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val restoreIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_FORCE_ASSISTANT_PROMPT, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_RESTORE_ASSISTANT,
            restoreIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Restore OmniVoice as Default Assistant")
            .setContentText("Device restarted and system reset your assistant. Tap to lock OmniVoice again.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID_RESTORE_ASSISTANT, notification) }
    }

    private fun postResumeWakeWordNotification(context: Context) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_RESUME_WAKE,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("OmniVoice Ready After Restart")
            .setContentText("Tap once to resume always-on 'OK' hands-free voice listening.")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID_RESUME_WAKE, notification) }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Default Assistant Persistence",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts if a phone restart resets your Default Digital Assistant or hands-free listener."
                }
                nm.createNotificationChannel(channel)
            }
        }
    }
}
