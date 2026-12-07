package com.example.actions

import android.content.Context
import android.media.AudioManager
import com.example.brain.LocalBrainEngine
import com.example.music.MusicCommandParser
import com.example.music.OmniMusicPlaybackService
import com.example.music.SmartMusicController
import com.example.service.OmniAccessibilityService
import com.example.service.OmniNotificationListener
import com.example.service.VoiceUiCommandParser
import java.util.Locale

enum class ExecutionTier(val badgeLabel: String) {
    IDLE("Ready"),
    LOCAL_FAST_PATH("Tier 1 · Offline"),
    FINGERS_ENGINE("Tier 1 · Fingers"),
    ROUTINE("Tier 1 · Routine"),
    SAFETY_GATE("Safety Gate"),
    LOCAL_BRAIN("Tier 2 · Local AI"),
    TASK_QUEUE("Multi-Task Queue"),
    DEEP_THINK("Local Deep Think")
}

data class ActionResult(
    val handled: Boolean,
    val feedback: String,
    val tier: ExecutionTier = ExecutionTier.LOCAL_FAST_PATH,
    val suppressTts: Boolean = false,
    val dismissOverlayImmediately: Boolean = false
)

/**
 * Tier 1 Offline Fast-Path Router (<0.2s, ZERO UI taps, ZERO cloud calls).
 * Handles single-step Music (Dual-Source + No-Break), PDF Open/Read-Aloud/Page controls,
 * File URL Downloads, Torch, Wi-Fi/BT, Volume, Alarm, Battery, Notifications, Fingers, and App Launch.
 * Compound multi-task commands automatically bypass to Tier 2 LocalBrainEngine + TaskQueueRunner.
 */
class LocalActionRouter(
    private val context: Context,
    private val speakerCallback: ((String, (() -> Unit)?) -> Unit)? = null,
    private val stopSpeakerCallback: (() -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val appLauncher = AppLauncher(appContext)
    private val systemController = SystemController(appContext)
    private val smartMusicController = SmartMusicController(appContext)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    fun route(rawCommand: String, allowCompoundBypass: Boolean = true): ActionResult {
        val cmd = rawCommand.lowercase(Locale.ROOT).trim()
        if (cmd.isEmpty()) {
            return ActionResult(false, "")
        }

        // 0a. Compound multi-task guard: e.g., "Torch off karo, 6 baje alarm lagao, physics PDF kholo aur song play karo"
        // Routes directly to LocalBrainEngine.decomposeCommand -> TaskQueueRunner so ALL subtasks run in order!
        if (allowCompoundBypass && isCompoundMultiTask(rawCommand)) {
            return ActionResult(false, "")
        }

        // 0b. Direct File URL Download ("file download https://...")
        val downloadUrl = BlindFileAssistant.parseFileDownloadUrl(rawCommand)
        if (downloadUrl != null) {
            val msg = BlindFileAssistant.downloadFileFromUrl(appContext, downloadUrl) { completion ->
                speakerCallback?.invoke(completion, null)
            }
            return ActionResult(true, msg, ExecutionTier.LOCAL_FAST_PATH)
        }

        // 0c. Blind-Accessible PDF Search / Open / Page-by-Page TTS Reader
        val pdfCmd = BlindFileAssistant.parsePdfCommand(rawCommand)
        if (pdfCmd != null) {
            return when (pdfCmd) {
                is PdfVoiceCommand.OpenPdf -> ActionResult(
                    handled = true,
                    feedback = BlindFileAssistant.openPdfByQuery(appContext, pdfCmd.query),
                    tier = ExecutionTier.LOCAL_FAST_PATH
                )
                is PdfVoiceCommand.ReadPdfAloud -> {
                    val speaker = speakerCallback
                    val msg = if (speaker != null) {
                        BlindFileAssistant.startReadingPdfByQuery(appContext, pdfCmd.query, speaker)
                    } else {
                        BlindFileAssistant.openPdfByQuery(appContext, pdfCmd.query)
                    }
                    ActionResult(
                        handled = true,
                        feedback = msg,
                        tier = ExecutionTier.LOCAL_FAST_PATH,
                        suppressTts = speaker != null
                    )
                }
                PdfVoiceCommand.NextPage -> ActionResult(
                    handled = true,
                    feedback = BlindFileAssistant.nextPage(appContext, speakerCallback),
                    tier = ExecutionTier.LOCAL_FAST_PATH,
                    suppressTts = true
                )
                PdfVoiceCommand.PreviousPage -> ActionResult(
                    handled = true,
                    feedback = BlindFileAssistant.previousPage(appContext, speakerCallback),
                    tier = ExecutionTier.LOCAL_FAST_PATH,
                    suppressTts = true
                )
                PdfVoiceCommand.PauseReading -> ActionResult(
                    handled = true,
                    feedback = BlindFileAssistant.pauseReading { stopSpeakerCallback?.invoke() },
                    tier = ExecutionTier.LOCAL_FAST_PATH
                )
                PdfVoiceCommand.ResumeReading -> ActionResult(
                    handled = true,
                    feedback = BlindFileAssistant.resumeReading(appContext, speakerCallback),
                    tier = ExecutionTier.LOCAL_FAST_PATH,
                    suppressTts = true
                )
                PdfVoiceCommand.StopReading -> ActionResult(
                    handled = true,
                    feedback = BlindFileAssistant.stopReading { stopSpeakerCallback?.invoke() },
                    tier = ExecutionTier.LOCAL_FAST_PATH
                )
            }
        }

        // 0d. Smart Dual-Source Music & "No-Break Playback" (Local MediaStore -> YouTube Fallback + Controls)
        val musicIntent = MusicCommandParser.parse(rawCommand)
        if (musicIntent != null) {
            val outcome = smartMusicController.handle(musicIntent)
            return ActionResult(
                handled = true,
                feedback = outcome.feedback,
                tier = ExecutionTier.LOCAL_FAST_PATH,
                suppressTts = outcome.suppressTts,
                dismissOverlayImmediately = outcome.dismissOverlayImmediately
            )
        }

        // Complex single-app UI workflows (e.g., "WhatsApp khol kar Rahul ko message bhejo")
        // go to LocalBrainEngine + TaskQueueRunner instead of prematurely matching "khol".
        if (allowCompoundBypass && isMultiStepWorkflow(cmd)) {
            return ActionResult(false, "")
        }

        // 1. Flashlight / Torch
        if (cmd.contains("torch") || cmd.contains("flashlight") || cmd.contains("flash light")) {
            return when {
                cmd.contains("off") || cmd.contains("band") || cmd.contains("bujha") ->
                    ActionResult(true, systemController.setFlashlight(false), ExecutionTier.LOCAL_FAST_PATH)
                cmd.contains("on") || cmd.contains("jala") || cmd.contains("chalu") || cmd.contains("khol") ->
                    ActionResult(true, systemController.setFlashlight(true), ExecutionTier.LOCAL_FAST_PATH)
                else -> ActionResult(false, "")
            }
        }

        // 2. Wi-Fi & Bluetooth Panels
        if (cmd.contains("wifi") || cmd.contains("wi-fi")) {
            return ActionResult(true, systemController.openWifiPanel(), ExecutionTier.LOCAL_FAST_PATH)
        }
        if (cmd.contains("bluetooth")) {
            return ActionResult(true, systemController.openBluetoothSettings(), ExecutionTier.LOCAL_FAST_PATH)
        }

        // 3. Volume (Media or Ring) — Non-Breaking when music is actively playing
        if (cmd.contains("volume") || cmd.contains("awaaz") || cmd.contains("aawaz") ||
            cmd.contains("sound") || cmd.contains("mute") || cmd.contains("ringtone")
        ) {
            val stream = if (cmd.contains("ring")) AudioManager.STREAM_RING else AudioManager.STREAM_MUSIC
            val musicPlaying = OmniMusicPlaybackService.isLocallyPlaying() || (audioManager?.isMusicActive == true)
            return when {
                cmd.contains("mute") || cmd.contains("chup") || cmd.contains("silent") || cmd.contains("zero") ->
                    ActionResult(
                        handled = true,
                        feedback = systemController.adjustVolume(0, stream, mute = true),
                        tier = ExecutionTier.LOCAL_FAST_PATH,
                        suppressTts = musicPlaying,
                        dismissOverlayImmediately = musicPlaying
                    )
                cmd.contains("full") || cmd.contains("max") ->
                    ActionResult(
                        handled = true,
                        feedback = systemController.adjustVolume(0, stream, maxVolume = true),
                        tier = ExecutionTier.LOCAL_FAST_PATH,
                        suppressTts = musicPlaying,
                        dismissOverlayImmediately = musicPlaying
                    )
                cmd.contains("up") || cmd.contains("badha") || cmd.contains("tej") ||
                    cmd.contains("tez") || cmd.contains("zyada") || cmd.contains("increase") ->
                    ActionResult(
                        handled = true,
                        feedback = systemController.adjustVolume(AudioManager.ADJUST_RAISE, stream),
                        tier = ExecutionTier.LOCAL_FAST_PATH,
                        suppressTts = musicPlaying,
                        dismissOverlayImmediately = musicPlaying
                    )
                cmd.contains("down") || cmd.contains("kam") || cmd.contains("slow") ||
                    cmd.contains("decrease") || cmd.contains("dheere") ->
                    ActionResult(
                        handled = true,
                        feedback = systemController.adjustVolume(AudioManager.ADJUST_LOWER, stream),
                        tier = ExecutionTier.LOCAL_FAST_PATH,
                        suppressTts = musicPlaying,
                        dismissOverlayImmediately = musicPlaying
                    )
                else -> ActionResult(false, "")
            }
        }

        // 4. Alarm
        if (cmd.contains("alarm") || cmd.contains("utha dena")) {
            return ActionResult(true, systemController.setAlarmFromVoice(cmd), ExecutionTier.LOCAL_FAST_PATH)
        }

        // 5. Battery Status
        if (cmd.contains("battery")) {
            return ActionResult(true, systemController.getBatteryStatus(), ExecutionTier.LOCAL_FAST_PATH)
        }

        // 6. Read Latest Notifications / Messages Aloud
        if (cmd.contains("message padho") || cmd.contains("messages padho") ||
            cmd.contains("notification padho") || cmd.contains("notifications sunao") ||
            cmd.contains("read messages") || cmd.contains("read notifications")
        ) {
            val summary = OmniNotificationListener.getSummaryText(limit = 3)
            return ActionResult(true, summary, ExecutionTier.LOCAL_FAST_PATH)
        }

        // 7. Direct Accessibility Finger Controls (Offline Zero-Latency)
        routeFingerCommand(rawCommand)?.let { return it }

        // 8. Open Any Installed App (Single-step app launch)
        if (cmd.startsWith("open ") || cmd.startsWith("launch ") || cmd.startsWith("start ") ||
            cmd.endsWith(" kholo") || cmd.endsWith(" khol") || cmd.endsWith(" chalao") ||
            cmd.endsWith(" chalu karo")
        ) {
            val (ok, msg) = appLauncher.launchByVoice(cmd)
            return ActionResult(ok, msg, ExecutionTier.LOCAL_FAST_PATH)
        }

        return ActionResult(false, "")
    }

    private fun routeFingerCommand(rawCommand: String): ActionResult? {
        val action = VoiceUiCommandParser.parse(rawCommand) ?: return null
        val acc = OmniAccessibilityService.instance
            ?: return ActionResult(
                handled = true,
                feedback = "Pehle Accessibility Fingers Engine on karein.",
                tier = ExecutionTier.FINGERS_ENGINE
            )
        val result = acc.executeVoiceUiAction(action)
        return ActionResult(
            handled = true,
            feedback = result.message,
            tier = ExecutionTier.FINGERS_ENGINE
        )
    }

    companion object {
        fun isCompoundMultiTask(rawCommand: String): Boolean {
            return LocalBrainEngine.splitCompoundCommandHeuristic(rawCommand).size > 1
        }

        fun isMultiStepWorkflow(lowerCmd: String): Boolean {
            return lowerCmd.contains("khol kar") ||
                lowerCmd.contains("kholkar") ||
                lowerCmd.contains("open ") && (lowerCmd.contains(" and ") || lowerCmd.contains(" aur ") || lowerCmd.contains(" send ") || lowerCmd.contains(" play ") || lowerCmd.contains(" search ") || lowerCmd.contains(" rename ")) ||
                lowerCmd.contains("rename ") ||
                lowerCmd.contains("audio search") ||
                lowerCmd.contains("song play") ||
                lowerCmd.contains("most viewed") ||
                lowerCmd.contains("message bhej") ||
                lowerCmd.contains("send message") ||
                lowerCmd.contains("whatsapp par") ||
                lowerCmd.contains("youtube par") ||
                lowerCmd.contains("chrome par") ||
                lowerCmd.contains("my files") && (lowerCmd.contains("search") || lowerCmd.contains("rename") || lowerCmd.contains("play") || lowerCmd.contains("delete")) ||
                lowerCmd.contains("pay ") ||
                lowerCmd.contains("paise bhej") ||
                lowerCmd.contains("delete ")
        }
    }
}
