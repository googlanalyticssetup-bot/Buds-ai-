package com.example.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.ArrayDeque

data class SimpleNotification(
    val app: String,
    val title: String,
    val text: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Keeps a fixed 10-item ring buffer of recent messages/notifications in memory
 * so OmniVoice can read incoming notifications aloud without database overhead.
 */
class OmniNotificationListener : NotificationListenerService() {

    companion object {
        private const val MAX_RECENT = 10
        private val recent = ArrayDeque<SimpleNotification>(MAX_RECENT)

        @Synchronized
        fun addNotification(item: SimpleNotification) {
            if (recent.size >= MAX_RECENT) {
                recent.removeFirst()
            }
            recent.addLast(item)
        }

        @Synchronized
        fun getRecentList(): List<SimpleNotification> = recent.toList().reversed()

        @Synchronized
        fun getSummaryText(limit: Int = 3): String {
            if (recent.isEmpty()) {
                return "Abhi koi naya message ya notification nahi hai."
            }
            val latest = recent.toList().takeLast(limit).reversed()
            return latest.joinToString(separator = ". ") { n ->
                "${n.app} par ${n.title} ne likha: ${n.text}"
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val extras = sbn?.notification?.extras ?: return
        val pkg = sbn.packageName.orEmpty()
        if (pkg == packageName) return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isBlank() || text.isBlank()) return

        val appName = when {
            pkg.contains("whatsapp") -> "WhatsApp"
            pkg.contains("messaging") || pkg.contains("mms") -> "SMS"
            pkg.contains("telegram") -> "Telegram"
            pkg.contains("gmail") || pkg.contains("gm") -> "Gmail"
            pkg.contains("instagram") -> "Instagram"
            else -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
        addNotification(SimpleNotification(app = appName, title = title, text = text))
    }
}
