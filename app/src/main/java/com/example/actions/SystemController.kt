package com.example.actions

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import java.util.Locale

data class ParsedAlarmTime(
    val hour24: Int,
    val minute: Int
)

/**
 * Tier-1 Bixby/Siri offline device controller: Flashlight, Wi-Fi/Bluetooth panels,
 * Media/Ring volume, AlarmClock intents, and Battery check.
 */
class SystemController(private val context: Context) {

    fun setFlashlight(enable: Boolean): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return "Camera service available nahi hai."
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Is device me flashlight hardware nahi mila."

            cm.setTorchMode(cameraId, enable)
            if (enable) "Flashlight on kar di." else "Flashlight band kar di."
        } catch (_: Exception) {
            "Flashlight control karne me error aaya."
        }
    }

    fun openWifiPanel(): String {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            "Wi-Fi panel khol raha hu."
        } catch (_: Exception) {
            "Wi-Fi settings open nahi ho payi."
        }
    }

    fun openBluetoothSettings(): String {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            "Bluetooth settings khol raha hu."
        } catch (_: Exception) {
            "Bluetooth settings open nahi ho payi."
        }
    }

    fun adjustVolume(
        direction: Int,
        streamType: Int = AudioManager.STREAM_MUSIC,
        mute: Boolean = false,
        maxVolume: Boolean = false
    ): String {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "Audio service available nahi hai."
        val streamLabel = if (streamType == AudioManager.STREAM_RING) "Ring" else "Media"

        return try {
            when {
                mute -> {
                    audio.adjustStreamVolume(streamType, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    "$streamLabel volume mute kar diya."
                }
                maxVolume -> {
                    val max = audio.getStreamMaxVolume(streamType)
                    audio.setStreamVolume(streamType, max, AudioManager.FLAG_SHOW_UI)
                    "$streamLabel volume full kar diya."
                }
                else -> {
                    audio.adjustStreamVolume(streamType, direction, AudioManager.FLAG_SHOW_UI)
                    if (direction == AudioManager.ADJUST_RAISE) {
                        "$streamLabel volume badha diya."
                    } else {
                        "$streamLabel volume kam kar diya."
                    }
                }
            }
        } catch (_: SecurityException) {
            "Do Not Disturb mode ki wajah se ring volume change nahi ho paya."
        } catch (_: Exception) {
            "Volume adjust karne me error aaya."
        }
    }

    fun setAlarmFromVoice(command: String): String {
        val parsed = parseAlarmTime(command)
            ?: return "Alarm ka time clear nahi tha, jaise '7 baje subah ka alarm lagao'."

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, parsed.hour24)
            putExtra(AlarmClock.EXTRA_MINUTES, parsed.minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            val formattedMin = parsed.minute.toString().padStart(2, '0')
            "${parsed.hour24}:$formattedMin ka alarm set kar diya."
        } catch (_: Exception) {
            "Clock app nahi mila, alarm set nahi ho paya."
        }
    }

    fun getBatteryStatus(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            ?: return "Battery info available nahi hai."
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 0..100) {
            "Phone me abhi $level percent battery hai."
        } else {
            "Battery level read nahi ho paya."
        }
    }

    companion object {
        private val TIME_REGEX = Regex("(\\d{1,2})(?:[:.](\\d{2}))?")

        fun parseAlarmTime(command: String): ParsedAlarmTime? {
            val text = command.lowercase(Locale.ROOT)
            val match = TIME_REGEX.find(text) ?: return null

            var hour = match.groupValues[1].toIntOrNull() ?: return null
            val minute = match.groupValues[2].toIntOrNull() ?: 0

            val isPm = text.contains("pm") || text.contains("sham") ||
                text.contains("shaam") || text.contains("raat") || text.contains("dopahar")
            val isAm = text.contains("am") || text.contains("subah") || text.contains("morning")

            if (isPm && hour in 1..11) hour += 12
            if (isAm && hour == 12) hour = 0

            if (hour !in 0..23 || minute !in 0..59) return null
            return ParsedAlarmTime(hour24 = hour, minute = minute)
        }
    }
}
