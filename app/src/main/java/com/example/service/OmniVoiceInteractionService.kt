package com.example.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.example.ui.VoiceOverlayActivity

/**
 * Registers OmniVoice Agent as an Android Default Digital Assistant.
 * Uses on-demand activation (Power/Home assist gesture) with zero 24x7 mic wake polling
 * to preserve RAM and battery on 2-3 GB RAM devices.
 */
class OmniVoiceInteractionService : VoiceInteractionService()

class OmniVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return OmniVoiceSession(this)
    }
}

class OmniVoiceSession(private val appContext: Context) : VoiceInteractionSession(appContext) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val intent = Intent(appContext, VoiceOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, true)
        }
        appContext.startActivity(intent)
        hide()
    }
}
