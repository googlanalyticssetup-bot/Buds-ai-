package com.example.brain

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.service.OmniAccessibilityService

/**
 * BroadcastReceiver triggered by the "STOP TASK" button on the active Autonomous Agent notification.
 * Cancels any running multi-step ReAct loop immediately from any screen.
 */
class StopAutonomousTaskReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == AutonomousNotificationHelper.ACTION_STOP_TASK) {
            OmniAccessibilityService.instance?.stopAutonomousTask()
            AutonomousNotificationHelper.cancel(context)
        }
    }
}

/**
 * Lightweight status-bar notification controller for active Autonomous ReAct loops.
 * Shows live step progress and a single-tap "STOP TASK" cancellation action.
 */
object AutonomousNotificationHelper {
    const val CHANNEL_ID = "omnivoice_autonomous_tasks"
    const val NOTIFICATION_ID = 4109
    const val ACTION_STOP_TASK = "com.example.action.STOP_AUTONOMOUS_TASK"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "OmniVoice Autonomous Tasks",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows live step progress and a STOP TASK button while OmniVoice executes multi-step workflows."
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    fun showProgress(
        context: Context,
        step: Int,
        maxSteps: Int,
        statusText: String
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        ensureChannel(context)

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            context,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(context, StopAutonomousTaskReceiver::class.java).apply {
            action = ACTION_STOP_TASK
        }
        val stopPending = PendingIntent.getBroadcast(
            context,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("OmniVoice Agent · Step $step/$maxSteps")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(maxSteps, step.coerceIn(0, maxSteps), false)
            .setContentIntent(openPending)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "STOP TASK",
                stopPending
            )
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    fun cancel(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
    }
}
