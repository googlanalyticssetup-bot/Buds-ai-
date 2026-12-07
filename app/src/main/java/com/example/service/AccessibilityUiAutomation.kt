package com.example.service

import java.util.Locale

enum class ScrollDirection {
    DOWN,
    UP,
    LEFT,
    RIGHT
}

/**
 * Structured text extracted from the currently active foreground app window.
 */
data class ExtractedScreenText(
    val packageName: String,
    val entries: List<String>,
    val clickableLabels: List<String>,
    val fullText: String
) {
    val isEmpty: Boolean
        get() = entries.isEmpty()

    fun toSpokenSummary(maxItems: Int = 8): String {
        if (entries.isEmpty()) {
            return "Screen par koi readable text nahi mila."
        }
        return "Screen par dikh raha hai: " + entries.take(maxItems).joinToString(", ")
    }
}

/**
 * Result of executing a voice-triggered UI interaction through [OmniAccessibilityService].
 */
data class UiInteractionResult(
    val success: Boolean,
    val message: String,
    val extractedText: ExtractedScreenText? = null
)

/**
 * Typed voice-controlled UI interactions executed by [OmniAccessibilityService].
 */
sealed class VoiceUiAction {
    data class ClickButton(val label: String) : VoiceUiAction()
    data class ClickNthItem(val index: Int) : VoiceUiAction()
    data class ClickByViewId(val viewId: String) : VoiceUiAction()
    data class Scroll(val direction: ScrollDirection) : VoiceUiAction()
    data class ExtractText(val maxEntries: Int = 40) : VoiceUiAction()
    data class TypeText(val text: String, val pressEnter: Boolean = false) : VoiceUiAction()
    data object GoBack : VoiceUiAction()
    data object GoHome : VoiceUiAction()
    data object OpenRecents : VoiceUiAction()
    data object OpenNotifications : VoiceUiAction()
    data object LockScreen : VoiceUiAction()
    data object OpenPowerMenu : VoiceUiAction()
}

/**
 * Pure-Kotlin parser & text normalizer for voice-controlled Accessibility UI automation.
 * Supports English and Hinglish commands for clicking buttons, scrolling, extracting text
 * from other apps, typing, and system navigation.
 */
object VoiceUiCommandParser {

    fun parse(rawCommand: String): VoiceUiAction? {
        val trimmed = rawCommand.trim()
        val cmd = trimmed.lowercase(Locale.ROOT)
        if (cmd.isEmpty()) return null

        // 1. Global navigation
        if (cmd == "back" || cmd == "go back" || cmd.contains("back jao") ||
            cmd.contains("peeche jao") || cmd.contains("wapas jao")
        ) {
            return VoiceUiAction.GoBack
        }
        if (cmd == "home" || cmd == "go home" || cmd == "home screen" || cmd.contains("home jao")) {
            return VoiceUiAction.GoHome
        }
        if (cmd == "recents" || cmd == "recent apps" || cmd.contains("recent apps kholo")) {
            return VoiceUiAction.OpenRecents
        }
        if (cmd == "notifications" || cmd.contains("notifications kholo") || cmd.contains("notification panel")) {
            return VoiceUiAction.OpenNotifications
        }

        // 1b. Power Lock & Power Menu
        if (cmd.contains("phone lock") || cmd.contains("screen lock") || cmd.contains("lock screen") ||
            cmd.contains("lock phone") || cmd.contains("device lock") || cmd == "lock"
        ) {
            return VoiceUiAction.LockScreen
        }
        if (cmd.contains("power menu") || cmd.contains("power dialog") || cmd.contains("restart menu") ||
            cmd.contains("shutdown menu")
        ) {
            return VoiceUiAction.OpenPowerMenu
        }

        // 2. Scrolling / Swiping
        if (cmd.contains("scroll down") || cmd.contains("neeche scroll") || cmd.contains("niche scroll") ||
            cmd.contains("neeche karo") || cmd.contains("next reel") || cmd.contains("agla video")
        ) {
            return VoiceUiAction.Scroll(ScrollDirection.DOWN)
        }
        if (cmd.contains("scroll up") || cmd.contains("upar scroll") || cmd.contains("upar karo") ||
            cmd.contains("pichla video") || cmd.contains("previous reel")
        ) {
            return VoiceUiAction.Scroll(ScrollDirection.UP)
        }
        if (cmd.contains("swipe left") || cmd.contains("left swipe") || cmd.contains("scroll left")) {
            return VoiceUiAction.Scroll(ScrollDirection.LEFT)
        }
        if (cmd.contains("swipe right") || cmd.contains("right swipe") || cmd.contains("scroll right")) {
            return VoiceUiAction.Scroll(ScrollDirection.RIGHT)
        }

        // 3. Extracting / Reading text from other apps
        if (cmd.contains("extract text") || cmd.contains("read text") || cmd.contains("get screen text") ||
            cmd.contains("screen text") || cmd.contains("screen padho") || cmd.contains("read screen") ||
            cmd.contains("screen par kya hai") || cmd.contains("screen ka text")
        ) {
            return VoiceUiAction.ExtractText()
        }

        // 3b. Click Nth visible item (e.g., "open 1st video", "open 2nd file", "click 3rd result", "pehla video")
        val nthIndex = extractNthItemIndex(cmd)
        if (nthIndex != null) {
            return VoiceUiAction.ClickNthItem(nthIndex)
        }

        // 4. Clicking buttons by label
        val buttonTarget = extractClickTarget(cmd)
        if (buttonTarget != null) {
            return VoiceUiAction.ClickButton(buttonTarget)
        }

        // 5. Typing into active input box
        if (cmd.startsWith("type ") || cmd.startsWith("likho ") || cmd.endsWith(" likho")) {
            val textToType = when {
                cmd.startsWith("type ") || cmd.startsWith("likho ") -> trimmed.substringAfter(" ", "").trim()
                else -> trimmed.dropLast(" likho".length).trim()
            }
            if (textToType.isNotEmpty()) {
                return VoiceUiAction.TypeText(textToType)
            }
        }

        return null
    }

    internal fun extractNthItemIndex(lowerCmd: String): Int? {
        val hasAction = lowerCmd.contains("open") || lowerCmd.contains("play") ||
            lowerCmd.contains("click") || lowerCmd.contains("tap") ||
            lowerCmd.contains("select") || lowerCmd.contains("khol") || lowerCmd.contains("chalao")
        val hasItemNoun = lowerCmd.contains("video") || lowerCmd.contains("file") ||
            lowerCmd.contains("result") || lowerCmd.contains("link") ||
            lowerCmd.contains("item") || lowerCmd.contains("option") ||
            lowerCmd.contains("chat") || lowerCmd.contains("pdf") ||
            lowerCmd.contains("audio") || lowerCmd.contains("photo") || lowerCmd.contains("image")
        if (!hasAction || !hasItemNoun) return null

        val numericOrdinal = Regex("""\b(\d+)(?:st|nd|rd|th)?\b""").find(lowerCmd)
        if (numericOrdinal != null) {
            return numericOrdinal.groupValues[1].toIntOrNull()?.takeIf { it in 1..20 }
        }

        return when {
            lowerCmd.contains("first") || lowerCmd.contains("pehla") || lowerCmd.contains("pehle") -> 1
            lowerCmd.contains("second") || lowerCmd.contains("doosra") || lowerCmd.contains("dusra") -> 2
            lowerCmd.contains("third") || lowerCmd.contains("teesra") || lowerCmd.contains("tisra") -> 3
            lowerCmd.contains("fourth") || lowerCmd.contains("chautha") -> 4
            lowerCmd.contains("fifth") || lowerCmd.contains("panchwa") -> 5
            else -> null
        }
    }

    internal fun extractClickTarget(lowerCmd: String): String? {
        val hasPrefix = lowerCmd.startsWith("click ") ||
            lowerCmd.startsWith("tap ") ||
            lowerCmd.startsWith("press ")
        val hasSuffix = lowerCmd.endsWith(" par click karo") ||
            lowerCmd.endsWith(" par click") ||
            lowerCmd.endsWith(" click karo") ||
            lowerCmd.endsWith(" button dabao") ||
            lowerCmd.endsWith(" button daba do") ||
            lowerCmd.endsWith(" dabao") ||
            lowerCmd.endsWith(" daba do")

        if (!hasPrefix && !hasSuffix) return null

        val cleaned = lowerCmd
            .removePrefix("click on ")
            .removePrefix("click ")
            .removePrefix("tap on ")
            .removePrefix("tap ")
            .removePrefix("press ")
            .removeSuffix(" par click karo")
            .removeSuffix(" par click")
            .removeSuffix(" click karo")
            .removeSuffix(" button dabao")
            .removeSuffix(" button daba do")
            .removeSuffix(" dabao")
            .removeSuffix(" daba do")
            .removeSuffix(" button")
            .trim()

        return cleaned.takeIf { it.isNotEmpty() }
    }

    /**
     * Cleans and deduplicates raw text snippets extracted from an external app's Accessibility tree.
     */
    fun normalizeExtractedTexts(
        rawTexts: List<String>,
        maxEntries: Int = 40,
        maxCharsPerEntry: Int = 120
    ): List<String> {
        if (rawTexts.isEmpty() || maxEntries <= 0) return emptyList()
        val seenLower = LinkedHashSet<String>()
        val result = ArrayList<String>(minOf(rawTexts.size, maxEntries))
        for (raw in rawTexts) {
            val cleaned = raw
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(maxCharsPerEntry)
            if (cleaned.length < 2) continue
            val key = cleaned.lowercase(Locale.ROOT)
            if (seenLower.add(key)) {
                result.add(cleaned)
                if (result.size >= maxEntries) break
            }
        }
        return result
    }
}
