package com.example.util

import android.Manifest
import android.annotation.SuppressLint
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.service.OmniAccessibilityService
import com.example.service.OmniNotificationListener

data class PermissionHealthSnapshot(
    val hasMic: Boolean = false,
    val hasContactsAndCall: Boolean = false,
    val hasAudioMedia: Boolean = false,
    val isDefaultAssistant: Boolean = false,
    val hasAccessibility: Boolean = false,
    val hasNotificationAccess: Boolean = false,
    val hasOverlay: Boolean = false,
    val isIgnoringBatteryOptimizations: Boolean = false
) {
    val readyCount: Int
        get() = listOf(
            hasMic,
            hasContactsAndCall,
            hasAudioMedia,
            isDefaultAssistant,
            hasAccessibility,
            hasNotificationAccess,
            hasOverlay,
            isIgnoringBatteryOptimizations
        ).count { it }

    val totalCount: Int = 8
}

object PermissionHealth {

    fun snapshot(ctx: Context): PermissionHealthSnapshot = PermissionHealthSnapshot(
        hasMic = hasMic(ctx),
        hasContactsAndCall = hasContactsAndCall(ctx),
        hasAudioMedia = hasAudioMedia(ctx),
        isDefaultAssistant = isDefaultAssistant(ctx),
        hasAccessibility = hasAccessibility(),
        hasNotificationAccess = hasNotificationAccess(ctx),
        hasOverlay = hasOverlay(ctx),
        isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations(ctx)
    )

    fun hasMic(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun hasContactsAndCall(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Returns READ_MEDIA_AUDIO on Android 13+ (API 33+) and READ_EXTERNAL_STORAGE on Android 10-12.
     */
    fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun hasAudioMedia(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, requiredAudioPermission()) ==
            PackageManager.PERMISSION_GRANTED

    fun isDefaultAssistant(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = ctx.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                if (rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) return true
            }
        }
        val currentAssistant = Settings.Secure.getString(ctx.contentResolver, "assistant").orEmpty()
        val voiceInteraction = Settings.Secure.getString(ctx.contentResolver, "voice_interaction_service").orEmpty()
        return currentAssistant.contains(ctx.packageName) || voiceInteraction.contains(ctx.packageName)
    }

    fun isDefaultLauncher(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = ctx.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                return true
            }
        }
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.resolveActivity(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrNull()
        return resolved?.activityInfo?.packageName == ctx.packageName
    }

    fun hasAccessibility(): Boolean = OmniAccessibilityService.isEnabled()

    fun hasNotificationAccess(ctx: Context): Boolean {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expected = ComponentName(ctx, OmniNotificationListener::class.java).flattenToString()
        val expectedShort = ComponentName(ctx, OmniNotificationListener::class.java).flattenToShortString()
        return enabled.contains(expected) || enabled.contains(expectedShort)
    }

    fun hasOverlay(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    fun openAccessibilitySettings(ctx: Context) {
        safeStartSettings(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    fun openNotificationAccess(ctx: Context) {
        safeStartSettings(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    fun openOverlaySettings(ctx: Context) {
        safeStartSettings(
            ctx,
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${ctx.packageName}")
            )
        )
    }

    fun openVoiceAssistantSettings(ctx: Context) {
        safeStartSettings(ctx, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
    }

    fun openHomeLauncherSettings(ctx: Context) {
        safeStartSettings(ctx, Intent(Settings.ACTION_HOME_SETTINGS))
    }

    /**
     * Opens Google Offline Speech Recognition Pack settings so users can download
     * Hindi + English (India) offline packs in 1 tap for Stage 2 Google Offline STT.
     */
    fun openGoogleOfflineSpeechSettings(ctx: Context) {
        val candidates = listOf(
            Intent().setClassName(
                "com.google.android.tts",
                "com.google.android.apps.speech.tts.googletts.settings.asr.SettingsActivity"
            ),
            Intent().setClassName(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.greco3.languagepack.InstallActivity"
            ),
            Intent("com.google.android.voicesearch.INSTALL_LANGUAGE_PACK"),
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent("com.android.settings.TTS_SETTINGS")
        )
        for (intent in candidates) {
            val started = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                true
            }.getOrDefault(false)
            if (started) return
        }
        safeStartSettings(ctx, Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
    }

    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(ctx: Context) {
        val directIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${ctx.packageName}")
        )
        try {
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(directIntent)
        } catch (_: Exception) {
            safeStartSettings(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun safeStartSettings(ctx: Context, intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (_: Exception) {
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}
