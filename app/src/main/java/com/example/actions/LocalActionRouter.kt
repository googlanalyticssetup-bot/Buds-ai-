package com.example.actions

import android.content.Context
import android.media.AudioManager
import com.example.brain.LocalBrainEngine
import com.example.music.MusicCommandParser
import com.example.music.OmniMusicPlaybackService
import com.example.music.SmartMusicController
import com.example.service.OmniAccessibilityService
import com.example.service.OmniNotificationListener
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
        routeFingerCommand(rawCommand, cmd)?.let { return it }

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

    private fun routeFingerCommand(rawCommand: String, cmd: String): ActionResult? {
        val acc = OmniAccessibilityService.instance

        if (cmd == "back" || cmd == "go back" || cmd.contains("back jao") ||
            cmd.contains("peeche jao") || cmd.contains("wapas jao")
        ) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.goBack()) "Back kar diya." else "Back nahi ho paya.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd == "home" || cmd == "go home" || cmd == "home screen" || cmd.contains("home jao")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.goHome()) "Home screen par aa gaya." else "Home nahi khul paya.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd == "recents" || cmd == "recent apps" || cmd.contains("recent apps kholo")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.openRecents()) "Recent apps khol diye." else "Recent apps nahi khul paye.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd == "notifications" || cmd.contains("notifications kholo") || cmd.contains("notification panel")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.openNotifications()) "Notifications panel khol diya." else "Notifications nahi khul paye.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd.contains("scroll down") || cmd.contains("neeche scroll") || cmd.contains("niche scroll") ||
            cmd.contains("neeche karo") || cmd.contains("next reel") || cmd.contains("agla video")
        ) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.scrollDown()) "Neeche scroll kar diya." else "Scroll nahi ho paya.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd.contains("scroll up") || cmd.contains("upar scroll") || cmd.contains("upar karo") ||
            cmd.contains("pichla video") || cmd.contains("previous reel")
        ) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.scrollUp()) "Upar scroll kar diya." else "Scroll nahi ho paya.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd.contains("swipe left") || cmd.contains("left swipe")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.swipeLeft()) "Left swipe kar diya." else "Swipe nahi ho paya.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd.contains("swipe right") || cmd.contains("right swipe")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, if (acc.swipeRight()) "Right swipe kar diya." else "Swipe nahi ho paya.", ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd.contains("screen padho") || cmd.contains("read screen") || cmd.contains("screen par kya hai")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            return ActionResult(true, acc.readScreenSummaryOutLoud(), ExecutionTier.FINGERS_ENGINE)
        }

        if (cmd.startsWith("click ") || cmd.startsWith("tap ") || cmd.endsWith(" par click karo") ||
            cmd.endsWith(" par click") || cmd.endsWith(" daba do")
        ) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            val target = cmd
                .removePrefix("click ")
                .removePrefix("tap ")
                .removeSuffix(" par click karo")
                .removeSuffix(" par click")
                .removeSuffix(" daba do")
                .trim()
            if (target.isNotEmpty()) {
                return ActionResult(
                    true,
                    if (acc.clickByText(target)) "$target par click kar diya." else "$target screen par nahi mila.",
                    ExecutionTier.FINGERS_ENGINE
                )
            }
        }

        if (cmd.startsWith("type ") || cmd.startsWith("likho ") || cmd.endsWith(" likho")) {
            if (acc == null) return ActionResult(true, "Pehle Accessibility Fingers Engine on karein.", ExecutionTier.FINGERS_ENGINE)
            val textToType = when {
                cmd.startsWith("type ") || cmd.startsWith("likho ") -> rawCommand.substringAfter(" ", "").trim()
                else -> rawCommand.dropLast(" likho".length).trim()
            }
            if (textToType.isNotEmpty()) {
                return ActionResult(
                    true,
                    if (acc.typeInFocusedOrHint(textToType = textToType)) "Type kar diya: $textToType" else "Screen par koi typing box nahi mila.",
                    ExecutionTier.FINGERS_ENGINE
                )
            }
        }

        return null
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
