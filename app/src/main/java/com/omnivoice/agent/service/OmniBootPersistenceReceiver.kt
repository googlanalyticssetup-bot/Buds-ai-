package com.omnivoice.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restores OmniVoice Default Assistant monitoring, always-on wake-word, and floating orb
 * automatically after device restart (`BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `USER_UNLOCKED`)
 * or app updates (`MY_PACKAGE_REPLACED`) so OmniVoice stays active until the user changes settings.
 */
class OmniBootPersistenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                DefaultAssistantEnforcer.onDeviceBootOrUnlock(context.applicationContext)
            }
        }
    }
}
