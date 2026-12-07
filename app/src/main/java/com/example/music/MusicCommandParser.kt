package com.example.music

import java.util.Locale

enum class MusicSource {
    LOCAL,
    YOUTUBE,
    AUTO
}

enum class MediaControlAction {
    NEXT,
    PREVIOUS,
    PAUSE,
    RESUME,
    STOP
}

sealed class MusicIntent {
    data class Play(
        val source: MusicSource,
        val query: String,
        val preferBrowser: Boolean = false,
        val sortMostViewed: Boolean = false
    ) : MusicIntent()

    data class Control(
        val action: MediaControlAction
    ) : MusicIntent()
}

/**
 * Zero-dependency Hinglish/Hindi/English music intent parser.
 * Extracts:
 *  - Non-breaking playback controls (next/previous/pause/resume/stop)
 *  - Source preference (LOCAL, YOUTUBE, or AUTO) plus Chrome/most-viewed flags
 *  - Cleaned song/artist search query (empty when user asks for 1st/any local song)
 */
object MusicCommandParser {

    private val nonMusicActionGuards = listOf(
        "rename ",
        "rename kar",
        "delete ",
        "message bhej",
        "send message",
        "whatsapp",
        "gpay",
        "paise bhej",
        "pay ",
        "alarm",
        "torch",
        "flashlight",
        "battery",
        "call karo",
        "phone lagao",
        "mausam",
        "weather"
    )

    private val musicNouns = listOf(
        "song", "songs", "gaana", "gana", "gaane", "gane",
        "music", "audio", "track", "mp3", "geet", "bhajan", "qawwali"
    )

    private val playVerbs = listOf(
        "play", "chalao", "chala do", "chala", "bajao", "baja do", "baja", "sunao", "suna do"
    )

    private val localHints = listOf(
        "my files", "my file", "files", "local", "offline", "audio search",
        "phone", "device", "storage", "downloaded", "mp3", "audio file", "file manager"
    )

    private val youtubeHints = listOf(
        "youtube", "you tube", "yt ", " yt", "chrome", "online song", "online music", "online gaana"
    )

    private val mostViewedHints = listOf(
        "most viewed", "most-viewed", "sabse jyada", "sabse zyada", "most popular"
    )

    private val stripPhrases = listOf(
        "my files",
        "my file",
        "file manager",
        "audio search",
        "you tube",
        "most viewed",
        "most-viewed",
        "most popular",
        "sabse jyada",
        "sabse zyada",
        "chala do",
        "baja do",
        "suna do",
        "play karo",
        "play kare",
        "play kar",
        "khol kar",
        "kholkar",
        "koi bhi"
    )

    private val fillerTokens = setOf(
        "youtube", "yt", "chrome", "browser", "local", "offline", "online", "phone", "device", "storage", "downloaded",
        "play", "chalao", "chala", "bajao", "baja", "sunao", "suna", "karo", "kar", "kare", "karke",
        "search", "dhundo", "dhoondho", "find", "khol", "kholo", "open", "start",
        "song", "songs", "gaana", "gana", "gaane", "gane", "music", "audio", "track", "tracks",
        "mp3", "file", "files", "video", "most", "viewed",
        "pehla", "pehle", "pahla", "first", "1st", "ek", "koi", "bhi", "any",
        "par", "pe", "per", "me", "mein", "se", "ko", "ka", "ki", "ke",
        "on", "in", "from", "the", "a", "an", "for", "please", "pls", "and", "aur", "to", "do"
    )

    fun parse(rawCommand: String): MusicIntent? {
        val normalized = normalizeText(rawCommand)
        if (normalized.isEmpty()) return null

        // 1. Non-breaking media controls first (zero-latency)
        parseControlAction(normalized)?.let { return MusicIntent.Control(it) }

        // 2. Guard against unrelated automation commands (e.g., My Files rename/delete, WhatsApp)
        if (nonMusicActionGuards.any { normalized.contains(it) }) {
            return null
        }

        // 3. Detect if this is a song / music playback request
        val hasMusicNoun = musicNouns.any { containsWordOrPhrase(normalized, it) }
        val hasPlayVerb = playVerbs.any { containsWordOrPhrase(normalized, it) }
        val hasChrome = containsWordOrPhrase(normalized, "chrome")
        val hasYouTube = youtubeHints.any { normalized.contains(it) }
        val hasLocal = localHints.any { containsWordOrPhrase(normalized, it) }
        val sortMostViewed = mostViewedHints.any { normalized.contains(it) }

        val isMusicRequest = when {
            hasMusicNoun && hasPlayVerb -> true
            hasYouTube && (hasPlayVerb || sortMostViewed) -> true
            hasLocal && (hasMusicNoun || hasPlayVerb) -> true
            normalized.startsWith("play ") && !normalized.contains("store") && !normalized.contains("game") -> true
            else -> false
        }

        if (!isMusicRequest) return null

        val source = when {
            hasYouTube -> MusicSource.YOUTUBE
            hasLocal -> MusicSource.LOCAL
            else -> MusicSource.AUTO
        }

        val cleanQuery = extractCleanQuery(normalized)
        return MusicIntent.Play(
            source = source,
            query = cleanQuery,
            preferBrowser = hasChrome || sortMostViewed,
            sortMostViewed = sortMostViewed
        )
    }

    private fun parseControlAction(cmd: String): MediaControlAction? {
        return when {
            cmd == "next" ||
                cmd.contains("next song") ||
                cmd.contains("next track") ||
                cmd.contains("next music") ||
                cmd.contains("agla gaana") ||
                cmd.contains("agla gana") ||
                cmd.contains("agla song") ||
                cmd.contains("skip song") ||
                cmd.contains("skip track") -> MediaControlAction.NEXT

            cmd == "previous" ||
                cmd.contains("previous song") ||
                cmd.contains("previous track") ||
                cmd.contains("previous music") ||
                cmd.contains("pichla gaana") ||
                cmd.contains("pichla gana") ||
                cmd.contains("pichla song") -> MediaControlAction.PREVIOUS

            cmd == "pause" ||
                cmd.contains("pause song") ||
                cmd.contains("pause music") ||
                cmd.contains("pause audio") ||
                cmd.contains("song pause") ||
                cmd.contains("music pause") ||
                cmd.contains("gaana roko") ||
                cmd.contains("gana roko") ||
                cmd.contains("song roko") ||
                cmd.contains("music roko") -> MediaControlAction.PAUSE

            cmd == "resume" ||
                cmd == "unpause" ||
                cmd.contains("resume song") ||
                cmd.contains("resume music") ||
                cmd.contains("resume audio") ||
                cmd.contains("continue song") ||
                cmd.contains("continue music") ||
                cmd.contains("gaana continue") ||
                cmd.contains("gana continue") ||
                cmd.contains("phir se chalao") ||
                cmd.contains("fir se chalao") -> MediaControlAction.RESUME

            cmd.contains("stop music") ||
                cmd.contains("stop song") ||
                cmd.contains("stop audio") ||
                cmd.contains("music band") ||
                cmd.contains("gaana band") ||
                cmd.contains("gana band") ||
                cmd.contains("song band") -> MediaControlAction.STOP

            else -> null
        }
    }

    fun extractCleanQuery(normalizedCommand: String): String {
        var working = " $normalizedCommand "
        for (phrase in stripPhrases) {
            working = working.replace(" $phrase ", " ")
        }

        val keptTokens = working
            .trim()
            .split(Regex("\\s+"))
            .filter { token ->
                token.isNotBlank() && token !in fillerTokens
            }

        return keptTokens.joinToString(" ").trim()
    }

    private fun normalizeText(input: String): String {
        return input
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u0900-\\u097F\\s'-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun containsWordOrPhrase(text: String, needle: String): Boolean {
        return if (needle.contains(' ')) {
            text.contains(needle)
        } else {
            Regex("(^|\\s)${Regex.escape(needle)}(\\s|$)").containsMatchIn(text)
        }
    }
}
