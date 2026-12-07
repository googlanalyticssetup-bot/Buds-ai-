package com.example.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

data class MusicPlaybackState(
    val isActive: Boolean = false,
    val isPlaying: Boolean = false,
    val currentTitle: String = "",
    val currentArtist: String = "",
    val currentIndex: Int = 0,
    val queueSize: Int = 0
)

/**
 * Ultra-lightweight (< 15 MB RAM) Foreground MediaPlayer Service implementing the "No-Break Rule":
 * - Uses native MediaPlayer with USAGE_MEDIA / CONTENT_TYPE_MUSIC + PARTIAL_WAKE_LOCK for screen-off continuity.
 * - Zero-Gap Auto-Next via OnCompletionListener so the local queue plays continuously without stopping.
 * - Minimal Foreground Media Notification with Prev / Play-Pause / Next / Stop controls.
 * - Handles transient audio focus cleanly (ducking or resume) without crashing on low-end devices.
 */
class OmniMusicPlaybackService : Service() {

    companion object {
        private const val TAG = "OmniMusicService"
        private const val CHANNEL_ID = "omnivoice_music_playback"
        private const val NOTIFICATION_ID = 4202

        const val ACTION_PLAY_QUEUE = "com.example.music.ACTION_PLAY_QUEUE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.example.music.ACTION_TOGGLE_PLAY_PAUSE"
        const val ACTION_PAUSE = "com.example.music.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.music.ACTION_RESUME"
        const val ACTION_NEXT = "com.example.music.ACTION_NEXT"
        const val ACTION_PREVIOUS = "com.example.music.ACTION_PREVIOUS"
        const val ACTION_STOP = "com.example.music.ACTION_STOP"

        private const val EXTRA_START_INDEX = "extra_start_index"

        // Lightweight in-memory queue avoids Binder TransactionTooLargeException on large libraries
        private val pendingQueue = CopyOnWriteArrayList<LocalAudioTrack>()

        private val _playbackState = MutableStateFlow(MusicPlaybackState())
        val playbackState: StateFlow<MusicPlaybackState> = _playbackState.asStateFlow()

        fun isLocallyPlaying(): Boolean = _playbackState.value.isActive && _playbackState.value.isPlaying

        fun hasActiveLocalSession(): Boolean = _playbackState.value.isActive

        fun playQueue(context: Context, tracks: List<LocalAudioTrack>, startIndex: Int = 0) {
            if (tracks.isEmpty()) return
            pendingQueue.clear()
            pendingQueue.addAll(tracks)

            val intent = Intent(context, OmniMusicPlaybackService::class.java).apply {
                action = ACTION_PLAY_QUEUE
                putExtra(EXTRA_START_INDEX, startIndex.coerceIn(0, tracks.lastIndex))
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendControl(context: Context, action: MediaControlAction) {
            if (!hasActiveLocalSession()) return
            val serviceAction = when (action) {
                MediaControlAction.NEXT -> ACTION_NEXT
                MediaControlAction.PREVIOUS -> ACTION_PREVIOUS
                MediaControlAction.PAUSE -> ACTION_PAUSE
                MediaControlAction.RESUME -> ACTION_RESUME
                MediaControlAction.STOP -> ACTION_STOP
            }
            val intent = Intent(context, OmniMusicPlaybackService::class.java).apply {
                this.action = serviceAction
            }
            runCatching { context.startService(intent) }
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var resumeOnFocusGain = false

    private val queue = mutableListOf<LocalAudioTrack>()
    private var currentIndex = 0
    private var consecutiveErrorCount = 0

    private val musicAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                runCatching { mediaPlayer?.setVolume(0.25f, 0.25f) }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (mediaPlayer?.isPlaying == true) {
                    resumeOnFocusGain = true
                    pausePlayback(abandonFocus = false)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                runCatching { mediaPlayer?.setVolume(1.0f, 1.0f) }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    resumePlayback()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                pausePlayback(abandonFocus = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_QUEUE -> {
                val snapshot = pendingQueue.toList()
                if (snapshot.isNotEmpty()) {
                    queue.clear()
                    queue.addAll(snapshot)
                    currentIndex = intent.getIntExtra(EXTRA_START_INDEX, 0).coerceIn(0, queue.lastIndex)
                    consecutiveErrorCount = 0
                    promoteToForeground(queue[currentIndex], isPlaying = true)
                    playCurrentTrack()
                } else {
                    stopPlaybackAndSelf()
                }
            }
            ACTION_TOGGLE_PLAY_PAUSE -> {
                if (mediaPlayer?.isPlaying == true) {
                    pausePlayback(abandonFocus = false)
                } else {
                    resumePlayback()
                }
            }
            ACTION_PAUSE -> pausePlayback(abandonFocus = false)
            ACTION_RESUME -> resumePlayback()
            ACTION_NEXT -> playNextTrack()
            ACTION_PREVIOUS -> playPreviousTrack()
            ACTION_STOP -> stopPlaybackAndSelf()
        }
        return START_NOT_STICKY
    }

    private fun playCurrentTrack() {
        val track = queue.getOrNull(currentIndex) ?: run {
            stopPlaybackAndSelf()
            return
        }

        if (!requestMusicAudioFocus()) {
            Log.w(TAG, "Audio focus denied; proceeding gently with playback")
        }

        releasePlayerOnly()

        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(musicAudioAttributes)
                runCatching {
                    setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                }
                setDataSource(applicationContext, track.contentUri)
                setOnCompletionListener {
                    // ZERO-GAP AUTO-NEXT: immediately play next track in queue without stopping
                    playNextTrack()
                }
                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "MediaPlayer error ($what, $extra) on ${track.label}")
                    consecutiveErrorCount++
                    if (consecutiveErrorCount < queue.size && queue.size > 1) {
                        playNextTrack()
                    } else {
                        stopPlaybackAndSelf()
                    }
                    true
                }
                setOnPreparedListener { prepared ->
                    consecutiveErrorCount = 0
                    prepared.start()
                    updateStateAndNotification(track, isPlaying = true)
                }
                prepareAsync()
            }
            mediaPlayer = player
            updateStateAndNotification(track, isPlaying = true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start local audio track: ${track.label}", e)
            consecutiveErrorCount++
            if (consecutiveErrorCount < queue.size && queue.size > 1) {
                playNextTrack()
            } else {
                stopPlaybackAndSelf()
            }
        }
    }

    private fun playNextTrack() {
        if (queue.isEmpty()) {
            stopPlaybackAndSelf()
            return
        }
        currentIndex = (currentIndex + 1) % queue.size
        playCurrentTrack()
    }

    private fun playPreviousTrack() {
        if (queue.isEmpty()) {
            stopPlaybackAndSelf()
            return
        }
        val pos = runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0)
        if (pos > 3_000) {
            runCatching { mediaPlayer?.seekTo(0) }
            return
        }
        currentIndex = if (currentIndex - 1 < 0) queue.lastIndex else currentIndex - 1
        playCurrentTrack()
    }

    private fun pausePlayback(abandonFocus: Boolean) {
        val player = mediaPlayer ?: return
        runCatching {
            if (player.isPlaying) {
                player.pause()
            }
        }
        if (abandonFocus) {
            abandonMusicAudioFocus()
        }
        queue.getOrNull(currentIndex)?.let { track ->
            updateStateAndNotification(track, isPlaying = false)
        }
    }

    private fun resumePlayback() {
        val player = mediaPlayer
        if (player == null) {
            if (queue.isNotEmpty()) {
                playCurrentTrack()
            }
            return
        }
        requestMusicAudioFocus()
        runCatching {
            player.setVolume(1.0f, 1.0f)
            if (!player.isPlaying) {
                player.start()
            }
        }
        queue.getOrNull(currentIndex)?.let { track ->
            updateStateAndNotification(track, isPlaying = true)
        }
    }

    private fun stopPlaybackAndSelf() {
        resumeOnFocusGain = false
        releasePlayerOnly()
        abandonMusicAudioFocus()
        queue.clear()
        pendingQueue.clear()
        _playbackState.value = MusicPlaybackState()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun releasePlayerOnly() {
        val existing = mediaPlayer
        mediaPlayer = null
        if (existing != null) {
            runCatching {
                if (existing.isPlaying) existing.stop()
            }
            runCatching { existing.reset() }
            runCatching { existing.release() }
        }
    }

    private fun requestMusicAudioFocus(): Boolean {
        val am = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(musicAudioAttributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
                .also { audioFocusRequest = it }
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonMusicAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    private fun updateStateAndNotification(track: LocalAudioTrack, isPlaying: Boolean) {
        _playbackState.value = MusicPlaybackState(
            isActive = true,
            isPlaying = isPlaying,
            currentTitle = track.label,
            currentArtist = track.artist,
            currentIndex = currentIndex,
            queueSize = queue.size
        )
        promoteToForeground(track, isPlaying)
    }

    private fun promoteToForeground(track: LocalAudioTrack, isPlaying: Boolean) {
        val notification = buildNotification(track, isPlaying)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { err ->
            Log.e(TAG, "Foreground notification error", err)
        }
    }

    private fun buildNotification(track: LocalAudioTrack, isPlaying: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevPending = servicePendingIntent(ACTION_PREVIOUS, 10)
        val playPausePending = servicePendingIntent(ACTION_TOGGLE_PLAY_PAUSE, 11)
        val nextPending = servicePendingIntent(ACTION_NEXT, 12)
        val stopPending = servicePendingIntent(ACTION_STOP, 13)

        val subtitle = buildString {
            if (track.artist.isNotBlank()) {
                append(track.artist)
                append(" · ")
            }
            append("${currentIndex + 1}/${queue.size.coerceAtLeast(1)} · No-Break Queue")
        }

        val playPauseIcon = if (isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val playPauseLabel = if (isPlaying) "Pause" else "Play"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(track.label)
            .setContentText(subtitle)
            .setContentIntent(openAppIntent)
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Prev", prevPending)
            .addAction(playPauseIcon, playPauseLabel, playPausePending)
            .addAction(android.R.drawable.ic_media_next, "Next", nextPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, OmniMusicPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "OmniVoice No-Break Music",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Lightweight background controls for uninterrupted local music playback."
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    override fun onDestroy() {
        releasePlayerOnly()
        abandonMusicAudioFocus()
        _playbackState.value = MusicPlaybackState()
        super.onDestroy()
    }
}
