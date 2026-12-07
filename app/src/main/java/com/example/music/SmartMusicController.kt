package com.example.music

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.MediaStore
import android.view.KeyEvent
import com.example.service.OmniAccessibilityService

data class MusicActionOutcome(
    val feedback: String,
    val suppressTts: Boolean = true,
    val dismissOverlayImmediately: Boolean = true
)

/**
 * Smart Dual-Source Music Controller with strict "No-Break Rule":
 * 1) LOCAL / AUTO -> Instant MediaStore.Audio.Media search -> lightweight MediaPlayer queue.
 * 2) Missing local match / missing storage permission / YOUTUBE -> YouTube MEDIA_PLAY_FROM_SEARCH
 *    with automatic Chrome mobile-web + OmniAccessibilityService first-video click fallback.
 * 3) Non-breaking voice controls (next/prev/pause/resume/stop) routed to OmniMusicPlaybackService
 *    or AudioManager.dispatchMediaKeyEvent with ZERO TTS interruption.
 */
class SmartMusicController(context: Context) {

    private val appContext = context.applicationContext

    companion object {
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        private const val CHROME_PACKAGE = "com.android.chrome"
        private const val DEFAULT_YOUTUBE_FALLBACK_QUERY = "top hindi songs"
    }

    fun handle(intent: MusicIntent): MusicActionOutcome {
        return when (intent) {
            is MusicIntent.Play -> handlePlay(intent)
            is MusicIntent.Control -> handleControl(intent.action)
        }
    }

    private fun handlePlay(play: MusicIntent.Play): MusicActionOutcome {
        if (play.source == MusicSource.LOCAL || play.source == MusicSource.AUTO) {
            val tracks = LocalMusicLibrary.searchTracks(appContext, play.query)
            if (tracks.isNotEmpty()) {
                OmniMusicPlaybackService.playQueue(appContext, tracks, startIndex = 0)
                return MusicActionOutcome(
                    feedback = "Playing local (${tracks.size} in queue): ${tracks.first().label}",
                    suppressTts = true,
                    dismissOverlayImmediately = true
                )
            }
        }

        // Fallback to YouTube cleanly (when source is YOUTUBE, no local match found, or storage permission missing)
        val effectiveQuery = play.query.ifBlank { DEFAULT_YOUTUBE_FALLBACK_QUERY }
        if (play.preferBrowser || play.sortMostViewed) {
            launchYouTubeMobileWebFallback(effectiveQuery, sortMostViewed = play.sortMostViewed)
            return MusicActionOutcome(
                feedback = "Playing on YouTube web: $effectiveQuery",
                suppressTts = true,
                dismissOverlayImmediately = true
            )
        }

        val launchedViaApp = launchYouTubeAppAutoPlay(effectiveQuery)
        if (launchedViaApp) {
            return MusicActionOutcome(
                feedback = "Playing on YouTube: $effectiveQuery",
                suppressTts = true,
                dismissOverlayImmediately = true
            )
        }

        // Browser fallback: open https://m.youtube.com/results?search_query=<query> and auto-click 1st video
        launchYouTubeMobileWebFallback(effectiveQuery, sortMostViewed = false)
        return MusicActionOutcome(
            feedback = "Opening YouTube web for: $effectiveQuery",
            suppressTts = true,
            dismissOverlayImmediately = true
        )
    }

    private fun handleControl(action: MediaControlAction): MusicActionOutcome {
        if (OmniMusicPlaybackService.hasActiveLocalSession()) {
            OmniMusicPlaybackService.sendControl(appContext, action)
        } else {
            val keyCode = when (action) {
                MediaControlAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
                MediaControlAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                MediaControlAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
                MediaControlAction.RESUME -> KeyEvent.KEYCODE_MEDIA_PLAY
                MediaControlAction.STOP -> KeyEvent.KEYCODE_MEDIA_STOP
            }
            dispatchHardwareMediaKey(keyCode)
        }

        val label = when (action) {
            MediaControlAction.NEXT -> "Next song"
            MediaControlAction.PREVIOUS -> "Previous song"
            MediaControlAction.PAUSE -> "Music paused"
            MediaControlAction.RESUME -> "Music resumed"
            MediaControlAction.STOP -> "Music stopped"
        }
        return MusicActionOutcome(
            feedback = label,
            suppressTts = true,
            dismissOverlayImmediately = true
        )
    }

    private fun launchYouTubeAppAutoPlay(query: String): Boolean {
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(YOUTUBE_PACKAGE)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, query)
            putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return try {
            appContext.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun launchYouTubeMobileWebFallback(query: String, sortMostViewed: Boolean) {
        val encoded = Uri.encode(query)
        val sortSuffix = if (sortMostViewed) "&sp=CAM%253D" else ""
        val url = "https://m.youtube.com/results?search_query=$encoded$sortSuffix"
        val chromeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage(CHROME_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching {
            appContext.startActivity(chromeIntent)
            true
        }.getOrElse {
            runCatching {
                appContext.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
        }

        if (opened) {
            OmniAccessibilityService.instance?.clickFirstPlayableYouTubeWebVideo(query)
        }
    }

    private fun dispatchHardwareMediaKey(keyCode: Int) {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val downEvent = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val upEvent = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        runCatching {
            audioManager.dispatchMediaKeyEvent(downEvent)
            audioManager.dispatchMediaKeyEvent(upEvent)
        }
    }
}
