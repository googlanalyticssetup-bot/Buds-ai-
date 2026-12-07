package com.example.util

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
    val hasOverlay: Boolean = false
) {
    val readyCount: Int
        get() = listOf(
            hasMic,
            hasContactsAndCall,
            hasAudioMedia,
            isDefaultAssistant,
            hasAccessibility,
            hasNotificationAccess,
            hasOverlay
        ).count { it }

    val totalCount: Int = 7
}

object PermissionHealth {

    fun snapshot(ctx: Context): PermissionHealthSnapshot = PermissionHealthSnapshot(
        hasMic = hasMic(ctx),
        hasContactsAndCall = hasContactsAndCall(ctx),
        hasAudioMedia = hasAudioMedia(ctx),
        isDefaultAssistant = isDefaultAssistant(ctx),
        hasAccessibility = hasAccessibility(),
        hasNotificationAccess = hasNotificationAccess(ctx),
        hasOverlay = hasOverlay(ctx)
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
                return rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            }
        }
        val currentAssistant = Settings.Secure.getString(ctx.contentResolver, "assistant").orEmpty()
        return currentAssistant.contains(ctx.packageName)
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
