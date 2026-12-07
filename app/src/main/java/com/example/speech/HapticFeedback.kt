package com.example.speech

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Eyes-free tactile and audio earcon feedback for blind and low-vision accessibility:
 * - 1 short buzz (45ms)  = Listening started
 * - 2 short buzzes       = Task or Queue Complete
 * - 1 long buzz (280ms)  = Safety "OK" Confirmation required
 */
object HapticFeedback {

    fun buzzWakeWord(context: Context) {
        vibrateOneShot(context, durationMs = 50L, amplitude = 190)
    }

    fun buzzListening(context: Context, playEarcon: Boolean = true) {
        vibrateOneShot(context, durationMs = 45L, amplitude = 170)
        if (playEarcon) {
            playShortTone(ToneGenerator.TONE_PROP_BEEP, durationMs = 70)
        }
    }

    fun buzzQueueComplete(context: Context, playEarcon: Boolean = true) {
        vibratePattern(context, timings = longArrayOf(0L, 50L, 85L, 60L))
        if (playEarcon) {
            playShortTone(ToneGenerator.TONE_PROP_ACK, durationMs = 110)
        }
    }

    fun buzzSafetyGate(context: Context, playEarcon: Boolean = true) {
        vibrateOneShot(context, durationMs = 280L, amplitude = 240)
        if (playEarcon) {
            playShortTone(ToneGenerator.TONE_PROP_PROMPT, durationMs = 160)
        }
    }

    fun buzzError(context: Context) {
        vibratePattern(context, timings = longArrayOf(0L, 90L, 70L, 90L, 70L, 90L))
        playShortTone(ToneGenerator.TONE_PROP_NACK, durationMs = 130)
    }

    private fun vibrateOneShot(context: Context, durationMs: Long, amplitude: Int) {
        runCatching {
            val vibrator = getVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude.coerceIn(1, 255)))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }
    }

    private fun vibratePattern(context: Context, timings: LongArray) {
        runCatching {
            val vibrator = getVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, -1)
            }
        }
    }

    private fun getVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun playShortTone(toneType: Int, durationMs: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tg.startTone(toneType, durationMs)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { runCatching { tg.release() } },
                (durationMs + 140).toLong()
            )
        }
    }
}
