package com.example.actions

import android.content.Context
import android.content.Intent
import java.util.Locale

/**
 * Indexes launchable apps once (low-RAM lazy cache) and opens any app by fuzzy Hinglish voice match
 * or direct Android package name.
 */
class AppLauncher(private val context: Context) {

    @Volatile
    private var cachedAppMap: Map<String, String>? = null

    private fun getAppMap(): Map<String, String> {
        cachedAppMap?.let { return it }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val map = pm.queryIntentActivities(intent, 0).associate { resolveInfo ->
            val label = resolveInfo.loadLabel(pm).toString().lowercase(Locale.ROOT).trim()
            val pkg = resolveInfo.activityInfo.packageName
            label to pkg
        }
        cachedAppMap = map
        return map
    }

    fun refreshCache() {
        cachedAppMap = null
    }

    fun launchByVoice(command: String): Pair<Boolean, String> {
        val cleaned = extractAppQuery(command)
        if (cleaned.isBlank()) return false to "Kaunsa app kholna hai?"

        val pm = context.packageManager
        // 1. Direct package name launch (useful when Gemini AI returns "com.whatsapp")
        if (cleaned.contains(".")) {
            val directIntent = pm.getLaunchIntentForPackage(cleaned)
            if (directIntent != null) {
                return startLaunchIntent(directIntent, cleaned)
            }
        }

        val appMap = getAppMap()
        val exactPkg = appMap[cleaned]
        val matchedEntry = if (exactPkg != null) {
            cleaned to exactPkg
        } else {
            appMap.entries.firstOrNull { (label, _) ->
                label.startsWith(cleaned) || label.contains(cleaned) || cleaned.contains(label)
            }?.toPair()
        } ?: return false to "$cleaned app phone me nahi mila."

        val launchIntent = pm.getLaunchIntentForPackage(matchedEntry.second)
            ?: return false to "${matchedEntry.first} open nahi ho paya."

        return startLaunchIntent(launchIntent, matchedEntry.first)
    }

    private fun startLaunchIntent(launchIntent: Intent, displayName: String): Pair<Boolean, String> {
        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true to "${displayName.replaceFirstChar { it.uppercase() }} khol raha hu."
        } catch (_: Exception) {
            false to "$displayName open nahi ho paya."
        }
    }

    companion object {
        private val FILLER_REGEX = Regex(
            "\\b(open|launch|start|kholo|khol|chalao|chala|karo|do|please|app|ko|mein|me)\\b"
        )
        private val SPACE_REGEX = Regex("\\s+")

        fun extractAppQuery(command: String): String {
            return command.lowercase(Locale.ROOT)
                .replace(FILLER_REGEX, " ")
                .replace(SPACE_REGEX, " ")
                .trim()
        }
    }
}
