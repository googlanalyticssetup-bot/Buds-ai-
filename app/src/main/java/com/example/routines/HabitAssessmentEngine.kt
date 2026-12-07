package com.example.routines

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar
import java.util.Locale

enum class TimeOfDayBucket(val displayLabel: String, val guidance: String) {
    MORNING_STUDY(
        displayLabel = "Morning Study",
        guidance = "Prioritize PDFs, notes, alarms, and calm focus apps"
    ),
    DAYTIME_WORK(
        displayLabel = "Daytime Work",
        guidance = "Prioritize messaging, browser research, calls, and files"
    ),
    NIGHT_SLEEP(
        displayLabel = "Night Sleep",
        guidance = "Prioritize gentle audio, alarms, torch, and screen lock"
    );

    companion object {
        fun fromHour(hourOfDay: Int): TimeOfDayBucket = when (hourOfDay) {
            in 5..11 -> MORNING_STUDY
            in 12..20 -> DAYTIME_WORK
            else -> NIGHT_SLEEP
        }
    }
}

data class HabitProfileSnapshot(
    val preferredMusicSource: String = "My Files",
    val preferredPdfApp: String = "My Files",
    val preferredChatApp: String = "WhatsApp",
    val musicMyFilesCount: Int = 0,
    val musicYoutubeCount: Int = 0,
    val appUsageCounts: Map<String, Int> = emptyMap(),
    val frequentFoldersOrQueries: List<String> = emptyList(),
    val morningCommands: Int = 0,
    val daytimeCommands: Int = 0,
    val nightCommands: Int = 0,
    val totalObservedCommands: Int = 0,
    val currentRoutineBucket: TimeOfDayBucket = TimeOfDayBucket.DAYTIME_WORK
) {
    val topApps: List<Pair<String, Int>>
        get() = appUsageCounts.entries
            .sortedByDescending { it.value }
            .take(4)
            .map { it.key to it.value }

    val dominantRoutineBucket: TimeOfDayBucket
        get() = when {
            morningCommands >= daytimeCommands && morningCommands >= nightCommands && morningCommands > 0 ->
                TimeOfDayBucket.MORNING_STUDY
            nightCommands >= daytimeCommands && nightCommands > morningCommands && nightCommands > 0 ->
                TimeOfDayBucket.NIGHT_SLEEP
            else -> currentRoutineBucket
        }
}

/**
 * Personal Routine & Habit Assessment Engine (100% local JSON in SharedPreferences, zero cloud tracking).
 * Learns preferred music source (My Files vs YouTube), PDF/study app, chat app,
 * frequent folders/apps, and time-of-day routines, then supplies personalized defaults
 * and compact prompt context to LocalBrainEngine.
 */
class HabitAssessmentEngine(
    private val store: HabitStorage
) {
    constructor(context: Context) : this(SharedPrefsHabitStorage(context.applicationContext))

    private val lock = Any()
    private val _profile = MutableStateFlow(loadInitialProfile())
    val profile: StateFlow<HabitProfileSnapshot> = _profile.asStateFlow()

    private fun loadInitialProfile(): HabitProfileSnapshot {
        val raw = store.readJson()
        val parsed = if (raw.isNullOrBlank()) HabitProfileSnapshot() else deserializeProfile(raw)
        val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return parsed.copy(currentRoutineBucket = TimeOfDayBucket.fromHour(currentHour))
    }

    fun observeCommand(
        command: String,
        resolvedApp: String = "",
        hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    ) {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return
        val lower = trimmed.lowercase(Locale.ROOT)

        synchronized(lock) {
            val cur = _profile.value
            val bucket = TimeOfDayBucket.fromHour(hourOfDay)

            val updatedAppCounts = cur.appUsageCounts.toMutableMap()
            val normalizedApp = resolvedApp.trim().ifBlank { inferAppFromText(lower) }
            if (normalizedApp.isNotBlank()) {
                updatedAppCounts[normalizedApp] = (updatedAppCounts[normalizedApp] ?: 0) + 1
            }

            // Music source learning (My Files vs YouTube)
            var myFilesMusic = cur.musicMyFilesCount
            var youtubeMusic = cur.musicYoutubeCount
            val isMusicIntent = lower.contains("song") || lower.contains("music") ||
                lower.contains("gaana") || lower.contains("audio") || lower.contains("mp3") ||
                lower.contains("play ")
            if (isMusicIntent) {
                when {
                    lower.contains("youtube") || normalizedApp.equals("YouTube", ignoreCase = true) ->
                        youtubeMusic += 1
                    lower.contains("my files") || lower.contains("local") || lower.contains("offline") ||
                        lower.contains("mp3") || normalizedApp.equals("My Files", ignoreCase = true) ->
                        myFilesMusic += 1
                }
            }
            val prefMusic = when {
                youtubeMusic > myFilesMusic -> "YouTube"
                myFilesMusic > 0 -> "My Files"
                else -> cur.preferredMusicSource
            }

            // PDF / Study app learning
            val prefPdf = when {
                (lower.contains("pdf") || lower.contains("notes") || lower.contains("syllabus")) &&
                    lower.contains("drive") -> "Drive"
                (lower.contains("pdf") || lower.contains("notes") || lower.contains("syllabus")) &&
                    lower.contains("chrome") -> "Chrome"
                (lower.contains("pdf") || lower.contains("notes") || lower.contains("syllabus")) &&
                    (lower.contains("my files") || lower.contains("files")) -> "My Files"
                else -> cur.preferredPdfApp
            }

            // Chat app learning
            val prefChat = when {
                lower.contains("telegram") -> "Telegram"
                lower.contains("whatsapp") -> "WhatsApp"
                lower.contains("sms") || lower.contains("message") -> {
                    if (cur.preferredChatApp == "Telegram") "Telegram" else "WhatsApp"
                }
                else -> cur.preferredChatApp
            }

            // Track frequent folder / document topics
            val extractedTopic = extractFolderOrTopic(lower)
            val updatedTopics = if (extractedTopic.isNotBlank()) {
                (listOf(extractedTopic) + cur.frequentFoldersOrQueries.filterNot {
                    it.equals(extractedTopic, ignoreCase = true)
                }).take(6)
            } else {
                cur.frequentFoldersOrQueries
            }

            val updated = cur.copy(
                preferredMusicSource = prefMusic,
                preferredPdfApp = prefPdf,
                preferredChatApp = prefChat,
                musicMyFilesCount = myFilesMusic,
                musicYoutubeCount = youtubeMusic,
                appUsageCounts = updatedAppCounts,
                frequentFoldersOrQueries = updatedTopics,
                morningCommands = cur.morningCommands + if (bucket == TimeOfDayBucket.MORNING_STUDY) 1 else 0,
                daytimeCommands = cur.daytimeCommands + if (bucket == TimeOfDayBucket.DAYTIME_WORK) 1 else 0,
                nightCommands = cur.nightCommands + if (bucket == TimeOfDayBucket.NIGHT_SLEEP) 1 else 0,
                totalObservedCommands = cur.totalObservedCommands + 1,
                currentRoutineBucket = bucket
            )
            _profile.value = updated
            store.writeJson(serializeProfile(updated))
        }
    }

    fun resolveDefaultAppForCategory(category: String): String {
        val snap = _profile.value
        return when (category.lowercase(Locale.ROOT)) {
            "music", "song", "audio" -> snap.preferredMusicSource
            "pdf", "study", "document" -> snap.preferredPdfApp
            "chat", "message" -> snap.preferredChatApp
            else -> snap.topApps.firstOrNull()?.first ?: "My Files"
        }
    }

    fun applyLearnedPreferenceIfOmitted(rawCommand: String): String {
        val lower = rawCommand.lowercase(Locale.ROOT)
        val snap = _profile.value

        val mentionsSource = lower.contains("youtube") || lower.contains("my files") ||
            lower.contains("spotify") || lower.contains("whatsapp") ||
            lower.contains("telegram") || lower.contains("chrome") || lower.contains("drive")
        if (mentionsSource) return rawCommand

        // Apply learned music source when user just says "play <song>" without specifying source
        val isGenericSongRequest = (lower.startsWith("play ") || lower.contains("gaana") || lower.contains("song")) &&
            !lower.contains("1st") && !lower.contains("2nd") && !lower.contains("3rd") && !lower.contains("video")
        if (isGenericSongRequest && snap.preferredMusicSource == "YouTube" && snap.musicYoutubeCount > snap.musicMyFilesCount) {
            return "$rawCommand on YouTube"
        }

        return rawCommand
    }

    fun asPromptContext(hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): String {
        val snap = _profile.value
        val bucket = TimeOfDayBucket.fromHour(hourOfDay)
        val topAppsText = if (snap.topApps.isEmpty()) {
            "None yet"
        } else {
            snap.topApps.joinToString(", ") { "${it.first}(${it.second})" }
        }
        return "Routine=${bucket.displayLabel}; PreferredMusic=${snap.preferredMusicSource}; " +
            "PreferredPDF=${snap.preferredPdfApp}; PreferredChat=${snap.preferredChatApp}; " +
            "TopApps=$topAppsText"
    }

    fun resetHabits() {
        synchronized(lock) {
            val fresh = HabitProfileSnapshot(
                currentRoutineBucket = TimeOfDayBucket.fromHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
            )
            _profile.value = fresh
            store.writeJson(serializeProfile(fresh))
        }
    }

    private fun inferAppFromText(lower: String): String = when {
        lower.contains("youtube") -> "YouTube"
        lower.contains("my files") || lower.contains("file manager") -> "My Files"
        lower.contains("whatsapp") -> "WhatsApp"
        lower.contains("chrome") -> "Chrome"
        lower.contains("telegram") -> "Telegram"
        lower.contains("gallery") || lower.contains("photos") -> "Gallery"
        lower.contains("settings") -> "Settings"
        lower.contains("play store") -> "Play Store"
        lower.contains("drive") -> "Drive"
        else -> ""
    }

    private fun extractFolderOrTopic(lower: String): String {
        val folderKeywords = listOf("downloads", "documents", "music", "physics", "syllabus", "notes", "pdfs", "camera")
        return folderKeywords.firstOrNull { lower.contains(it) }
            ?.replaceFirstChar { it.titlecase(Locale.ROOT) }
            ?: ""
    }

    companion object {
        private const val PREFS_NAME = "omnivoice_habit_assessment_prefs"
        private const val KEY_HABIT_JSON = "habit_profile_json_v1"

        @Volatile
        private var instance: HabitAssessmentEngine? = null

        fun getInstance(context: Context): HabitAssessmentEngine {
            return instance ?: synchronized(this) {
                instance ?: HabitAssessmentEngine(context.applicationContext).also { instance = it }
            }
        }

        fun serializeProfile(profile: HabitProfileSnapshot): String {
            fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
            val appsJson = profile.appUsageCounts.entries.joinToString(",") { (k, v) ->
                "\"${esc(k)}\":$v"
            }
            val topicsJson = profile.frequentFoldersOrQueries.joinToString(",") { "\"${esc(it)}\"" }
            return "{" +
                "\"preferredMusicSource\":\"${esc(profile.preferredMusicSource)}\"," +
                "\"preferredPdfApp\":\"${esc(profile.preferredPdfApp)}\"," +
                "\"preferredChatApp\":\"${esc(profile.preferredChatApp)}\"," +
                "\"musicMyFilesCount\":${profile.musicMyFilesCount}," +
                "\"musicYoutubeCount\":${profile.musicYoutubeCount}," +
                "\"morningCommands\":${profile.morningCommands}," +
                "\"daytimeCommands\":${profile.daytimeCommands}," +
                "\"nightCommands\":${profile.nightCommands}," +
                "\"totalObservedCommands\":${profile.totalObservedCommands}," +
                "\"appUsageCounts\":{$appsJson}," +
                "\"frequentFoldersOrQueries\":[$topicsJson]" +
                "}"
        }

        fun deserializeProfile(json: String): HabitProfileSnapshot {
            fun strField(key: String, default: String): String {
                val m = Regex(""""$key"\s*:\s*"((?:\\.|[^"])*)"""").find(json) ?: return default
                return m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\").ifBlank { default }
            }

            fun intField(key: String, default: Int = 0): Int {
                val m = Regex(""""$key"\s*:\s*(-?\d+)""").find(json) ?: return default
                return m.groupValues[1].toIntOrNull() ?: default
            }

            val appsMap = mutableMapOf<String, Int>()
            val appsBlock = Regex(""""appUsageCounts"\s*:\s*\{([^}]*)\}""").find(json)?.groupValues?.get(1).orEmpty()
            Regex(""""((?:\\.|[^"])*)"\s*:\s*(\d+)""").findAll(appsBlock).forEach { m ->
                val k = m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
                val v = m.groupValues[2].toIntOrNull() ?: 0
                if (k.isNotBlank() && v > 0) appsMap[k] = v
            }

            val topics = mutableListOf<String>()
            val topicsBlock = Regex(""""frequentFoldersOrQueries"\s*:\s*\[([^\]]*)\]""").find(json)?.groupValues?.get(1).orEmpty()
            Regex(""""((?:\\.|[^"])*)"""").findAll(topicsBlock).forEach { m ->
                val t = m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
                if (t.isNotBlank()) topics += t
            }

            return HabitProfileSnapshot(
                preferredMusicSource = strField("preferredMusicSource", "My Files"),
                preferredPdfApp = strField("preferredPdfApp", "My Files"),
                preferredChatApp = strField("preferredChatApp", "WhatsApp"),
                musicMyFilesCount = intField("musicMyFilesCount"),
                musicYoutubeCount = intField("musicYoutubeCount"),
                appUsageCounts = appsMap,
                frequentFoldersOrQueries = topics,
                morningCommands = intField("morningCommands"),
                daytimeCommands = intField("daytimeCommands"),
                nightCommands = intField("nightCommands"),
                totalObservedCommands = intField("totalObservedCommands")
            )
        }
    }

    interface HabitStorage {
        fun readJson(): String?
        fun writeJson(json: String)
    }

    class InMemoryHabitStorage : HabitStorage {
        private var data: String? = null
        override fun readJson(): String? = data
        override fun writeJson(json: String) {
            data = json
        }
    }

    private class SharedPrefsHabitStorage(context: Context) : HabitStorage {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        override fun readJson(): String? = prefs.getString(KEY_HABIT_JSON, null)
        override fun writeJson(json: String) {
            prefs.edit().putString(KEY_HABIT_JSON, json).apply()
        }
    }
}
