package com.omnivoice.agent.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.example.ui.VoiceOverlayActivity

/**
 * Registers OmniVoice Local Agent as an Android Default Digital Assistant (ROLE_ASSISTANT).
 * Linked via res/xml/voice_interaction_service.xml to:
 * - android:recognitionService="com.omnivoice.agent.service.OmniRecognitionService"
 * - android:sessionService="com.omnivoice.agent.service.OmniVoiceSessionService"
 */
class OmniVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        DefaultAssistantEnforcer.onVoiceInteractionServiceReady(applicationContext)
    }
}

class OmniVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return OmniVoiceSession(this)
    }
}

class OmniVoiceSession(private val appContext: Context) : VoiceInteractionSession(appContext) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        // Pause always-on Vosk wake-word mic before Stage 2 voice capture takes focus
        WakeWordService.pauseForCommand(appContext)
        val intent = Intent(appContext, VoiceOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(VoiceOverlayActivity.EXTRA_AUTO_LISTEN, true)
            putExtra(VoiceOverlayActivity.EXTRA_USE_GOOGLE_OFFLINE_STT, true)
        }
        appContext.startActivity(intent)
        hide()
    }
}
