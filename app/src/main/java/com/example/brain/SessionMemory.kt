package com.example.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class VoiceTurnRecord(
    val command: String,
    val resolvedApp: String = "",
    val actionSummary: String = "",
    val timestampMs: Long
)

data class SessionMemorySnapshot(
    val turns: List<VoiceTurnRecord> = emptyList(),
    val activeForegroundPackage: String = "",
    val lastApp: String = "",
    val lastQuery: String = "",
    val lastClickedItem: String = "",
    val lastIntentSummary: String = "",
    val lastFailedNodeIds: Set<Int> = emptySet(),
    val lastFailureReason: String = "",
    val lastActivityMs: Long = 0L
) {
    val activeContextLabel: String
        get() {
            val app = lastApp.ifBlank { SessionMemory.friendlyPackageLabel(activeForegroundPackage) }
            return when {
                app.isNotBlank() && lastQuery.isNotBlank() -> "$app · $lastQuery"
                app.isNotBlank() && turns.isNotEmpty() -> "$app · ${turns.size} turn${if (turns.size == 1) "" else "s"}"
                app.isNotBlank() -> app
                turns.isNotEmpty() -> "Active session · ${turns.size} turns"
                else -> "Ready · Universal Mode"
            }
        }
}

/**
 * Universal Multi-Turn Context Memory.
 * Maintains a sliding window of the last 6 voice turns, active foreground package,
 * last opened app, last search query, last clicked item, and failure history for
 * seamless cross-app follow-up commands and automatic command regeneration.
 * Auto-resets after 3 minutes of inactivity or on "new task" / "fresh start".
 */
class SessionMemory(
    private val maxTurns: Int = MAX_TURNS,
    private val inactivityResetMs: Long = INACTIVITY_RESET_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val _state = MutableStateFlow(SessionMemorySnapshot())
    val state: StateFlow<SessionMemorySnapshot> = _state.asStateFlow()

    fun isResetCommand(rawCommand: String): Boolean {
        val norm = rawCommand.trim().lowercase(Locale.ROOT)
        return RESET_PHRASES.any { norm == it || norm.contains(it) }
    }

    fun isRegenerateCommand(rawCommand: String): Boolean {
        val norm = rawCommand.trim().lowercase(Locale.ROOT)
        return REGENERATE_PHRASES.any { norm == it || norm.contains(it) }
    }

    fun reset(reason: String = "manual") {
        synchronized(lock) {
            _state.value = SessionMemorySnapshot()
        }
    }

    fun checkInactivityExpiry(): Boolean {
        synchronized(lock) {
            val current = _state.value
            if (current.lastActivityMs > 0L && (clock() - current.lastActivityMs) > inactivityResetMs) {
                _state.value = SessionMemorySnapshot()
                return true
            }
            return false
        }
    }

    fun updateForegroundPackage(packageName: String) {
        if (packageName.isBlank()) return
        synchronized(lock) {
            checkInactivityExpiry()
            val cur = _state.value
            val friendly = friendlyPackageLabel(packageName)
            val resolvedLastApp = if (friendly.isNotBlank() && !isSystemLauncherOrOmni(packageName)) {
                friendly
            } else {
                cur.lastApp
            }
            _state.value = cur.copy(
                activeForegroundPackage = packageName,
                lastApp = resolvedLastApp
            )
        }
    }

    fun recordTurn(
        command: String,
        resolvedApp: String = "",
        query: String = "",
        clickedItem: String = "",
        actionSummary: String = ""
    ) {
        synchronized(lock) {
            checkInactivityExpiry()
            val now = clock()
            val cur = _state.value
            val detectedApp = resolvedApp.ifBlank { extractExplicitApp(command) }
                .ifBlank { cur.lastApp }
            val detectedQuery = query.ifBlank { extractQueryFromCommand(command) }
                .ifBlank { cur.lastQuery }
            val updatedTurns = (cur.turns + VoiceTurnRecord(
                command = command.trim(),
                resolvedApp = detectedApp,
                actionSummary = actionSummary,
                timestampMs = now
            )).takeLast(maxTurns)

            _state.value = cur.copy(
                turns = updatedTurns,
                lastApp = detectedApp,
                lastQuery = detectedQuery,
                lastClickedItem = clickedItem.ifBlank { cur.lastClickedItem },
                lastIntentSummary = actionSummary.ifBlank { command.trim() },
                lastFailedNodeIds = emptySet(),
                lastFailureReason = "",
                lastActivityMs = now
            )
        }
    }

    fun recordClickedItem(label: String) {
        if (label.isBlank()) return
        synchronized(lock) {
            val cur = _state.value
            _state.value = cur.copy(
                lastClickedItem = label.trim(),
                lastActivityMs = clock()
            )
        }
    }

    fun recordFailure(nodeId: Int?, reason: String) {
        synchronized(lock) {
            val cur = _state.value
            val updatedFailed = if (nodeId != null && nodeId > 0) {
                cur.lastFailedNodeIds + nodeId
            } else {
                cur.lastFailedNodeIds
            }
            _state.value = cur.copy(
                lastFailedNodeIds = updatedFailed,
                lastFailureReason = reason.trim(),
                lastActivityMs = clock()
            )
        }
    }

    fun clearFailures() {
        synchronized(lock) {
            _state.value = _state.value.copy(
                lastFailedNodeIds = emptySet(),
                lastFailureReason = ""
            )
        }
    }

    /**
     * Enriches short follow-up commands with active session context when the user
     * omits the app or subject (e.g., "Open YouTube" -> "Search kesariya" -> "Play 1st video").
     */
    fun enrichFollowUpCommand(
        rawCommand: String,
        foregroundPackage: String = ""
    ): String {
        synchronized(lock) {
            checkInactivityExpiry()
            if (foregroundPackage.isNotBlank()) {
                updateForegroundPackage(foregroundPackage)
            }
            val cleaned = rawCommand.trim()
            if (cleaned.isBlank()) return cleaned
            val lower = cleaned.lowercase(Locale.ROOT)
            val cur = _state.value

            val explicitApp = extractExplicitApp(cleaned)
            val contextApp = explicitApp.ifBlank {
                cur.lastApp.ifBlank { friendlyPackageLabel(cur.activeForegroundPackage) }
            }

            if (explicitApp.isNotBlank() || contextApp.isBlank()) {
                return cleaned
            }

            // Follow-up patterns that inherit the current app context
            val isFollowUp = lower.startsWith("search ") ||
                lower.startsWith("find ") ||
                lower.startsWith("dhundo ") ||
                lower.startsWith("khojo ") ||
                lower.startsWith("play ") ||
                lower.startsWith("open 1") ||
                lower.startsWith("open 2") ||
                lower.startsWith("open 3") ||
                lower.startsWith("open first") ||
                lower.startsWith("open second") ||
                lower.startsWith("open third") ||
                lower.startsWith("click ") ||
                lower.startsWith("tap ") ||
                lower.startsWith("select ") ||
                lower.startsWith("rename ") ||
                lower.startsWith("type ") ||
                lower.startsWith("likho ") ||
                lower.startsWith("send") ||
                lower.startsWith("bhejo") ||
                lower.startsWith("download") ||
                lower.startsWith("scroll") ||
                lower.contains("1st ") ||
                lower.contains("2nd ") ||
                lower.contains("3rd ") ||
                lower.contains("pehla") ||
                lower.contains("doosra")

            if (!isFollowUp) return cleaned

            // Special enrichment for "rename to X" using lastQuery/lastClickedItem
            if (lower.startsWith("rename to ") && (cur.lastClickedItem.isNotBlank() || cur.lastQuery.isNotBlank())) {
                val targetItem = cur.lastClickedItem.ifBlank { cur.lastQuery }
                val newName = cleaned.replaceFirst(Regex("""^rename\s+to\s+""", RegexOption.IGNORE_CASE), "").trim()
                if (newName.isNotBlank()) {
                    return "In $contextApp, rename $targetItem to $newName"
                }
            }

            // Special enrichment for WhatsApp "send" / "type ..."
            if (contextApp.equals("WhatsApp", ignoreCase = true) && (lower == "send" || lower == "bhejo")) {
                return "In WhatsApp, click send message"
            }

            return "In $contextApp, $cleaned"
        }
    }

    fun asPromptContext(): String {
        synchronized(lock) {
            checkInactivityExpiry()
            val cur = _state.value
            if (cur.turns.isEmpty() && cur.lastApp.isBlank() && cur.activeForegroundPackage.isBlank()) {
                return "None (fresh session)"
            }
            val recentHistory = cur.turns.takeLast(maxTurns).joinToString(" -> ") { turn ->
                val appSuffix = if (turn.resolvedApp.isNotBlank()) "[${turn.resolvedApp}]" else ""
                "${turn.command}$appSuffix"
            }
            return buildString {
                if (cur.lastApp.isNotBlank()) append("LastApp=${cur.lastApp}; ")
                if (cur.activeForegroundPackage.isNotBlank()) append("ForegroundPkg=${cur.activeForegroundPackage}; ")
                if (cur.lastQuery.isNotBlank()) append("LastQuery=${cur.lastQuery}; ")
                if (cur.lastClickedItem.isNotBlank()) append("LastItem=${cur.lastClickedItem}; ")
                if (recentHistory.isNotBlank()) append("RecentTurns=$recentHistory")
            }.trim()
        }
    }

    companion object {
        val shared: SessionMemory by lazy { SessionMemory() }

        const val MAX_TURNS = 6
        const val INACTIVITY_RESET_MS = 180_000L // 3 minutes

        private val RESET_PHRASES = listOf(
            "new task",
            "fresh start",
            "reset context",
            "clear memory",
            "naya kaam",
            "naya task",
            "sab bhool jao"
        )

        private val REGENERATE_PHRASES = listOf(
            "regenerate",
            "galat hai",
            "dubara try karo",
            "dobara try karo",
            "try again",
            "wrong action",
            "fir se try karo",
            "phir se try karo"
        )

        private val KNOWN_APPS = listOf(
            "youtube" to "YouTube",
            "my files" to "My Files",
            "file manager" to "My Files",
            "files" to "My Files",
            "chrome" to "Chrome",
            "browser" to "Chrome",
            "whatsapp" to "WhatsApp",
            "gallery" to "Gallery",
            "photos" to "Photos",
            "play store" to "Play Store",
            "settings" to "Settings",
            "spotify" to "Spotify",
            "telegram" to "Telegram",
            "instagram" to "Instagram",
            "gmail" to "Gmail",
            "maps" to "Maps",
            "drive" to "Drive",
            "pdf" to "PDF Reader"
        )

        fun extractExplicitApp(command: String): String {
            val lower = command.lowercase(Locale.ROOT)
            val matched = KNOWN_APPS.firstOrNull { (key, _) -> lower.contains(key) }
            if (matched != null) return matched.second

            val openRegex = Regex("""(?:open|launch|kholo|start)\s+([a-zA-Z0-9\s]{2,24})""", RegexOption.IGNORE_CASE)
            val m = openRegex.find(command)
            if (m != null) {
                val candidate = m.groupValues[1]
                    .replace(Regex("""\b(karo|kardo|please|app|1st|2nd|3rd|first|second|third|video|file|pdf|link|audio|song)\b""", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (candidate.length in 2..20 && !candidate.matches(Regex("""\d+.*"""))) {
                    return candidate.replaceFirstChar { it.titlecase(Locale.ROOT) }
                }
            }
            return ""
        }

        fun extractQueryFromCommand(command: String): String {
            val regex = Regex("""(?:search|find|dhundo|khojo|play|rename)\s+(.+)""", RegexOption.IGNORE_CASE)
            val m = regex.find(command.trim()) ?: return ""
            return m.groupValues[1]
                .replace(Regex("""\b(karo|kardo|on youtube|in chrome|in my files|in whatsapp|song|video|1st|2nd|3rd)\b""", RegexOption.IGNORE_CASE), "")
                .trim()
                .take(48)
        }

        fun friendlyPackageLabel(packageName: String): String {
            if (packageName.isBlank()) return ""
            val lower = packageName.lowercase(Locale.ROOT)
            return when {
                lower.contains("youtube") -> "YouTube"
                lower.contains("whatsapp") -> "WhatsApp"
                lower.contains("chrome") -> "Chrome"
                lower.contains("myfiles") || lower.contains("documentsui") || lower.contains("filemanager") -> "My Files"
                lower.contains("gallery") || lower.contains("photos") -> "Gallery"
                lower.contains("vending") -> "Play Store"
                lower.contains("settings") -> "Settings"
                lower.contains("spotify") -> "Spotify"
                lower.contains("telegram") -> "Telegram"
                lower.contains("gm") && lower.contains("android") -> "Gmail"
                lower.contains("maps") -> "Maps"
                isSystemLauncherOrOmni(lower) -> ""
                else -> packageName.substringAfterLast('.').replaceFirstChar { it.titlecase(Locale.ROOT) }
            }
        }

        private fun isSystemLauncherOrOmni(pkg: String): Boolean {
            val lower = pkg.lowercase(Locale.ROOT)
            return lower.contains("launcher") ||
                lower.contains("systemui") ||
                lower.contains("omnivoice") ||
                lower == "com.example"
        }
    }
}
