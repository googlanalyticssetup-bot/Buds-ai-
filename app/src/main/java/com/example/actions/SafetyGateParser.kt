package com.example.actions

import java.util.Locale

enum class SafetyDecision {
    CONFIRM,
    CANCEL,
    UNCLEAR
}

/**
 * Pure Hinglish/Hindi/English confirmation classifier for the Safety Gate.
 * Requires explicit affirmative confirmation before any CALL, SEND_MESSAGE, DELETE, or PAYMENT.
 */
object SafetyGateParser {
    private val CONFIRM_WORDS = listOf(
        "ok", "okay", "haan", "han", "ha", "yes", "confirm", "karo", "kar do",
        "theek hai", "thik hai", "bhej do", "laga do", "proceed"
    )

    private val CANCEL_WORDS = listOf(
        "no", "nahi", "nahin", "na", "cancel", "ruko", "stop", "mat", "band karo", "abort"
    )

    fun parse(spokenText: String): SafetyDecision {
        val normalized = spokenText.lowercase(Locale.ROOT).trim()
        if (normalized.isEmpty()) return SafetyDecision.UNCLEAR

        val tokens = normalized.split(Regex("[\\s,.!?]+")).filter { it.isNotBlank() }

        // Check cancel first for safety (e.g., "nahi ok cancel karo" -> CANCEL)
        if (CANCEL_WORDS.any { word ->
                if (word.contains(" ")) normalized.contains(word) else tokens.contains(word)
            }
        ) {
            return SafetyDecision.CANCEL
        }

        if (CONFIRM_WORDS.any { word ->
                if (word.contains(" ")) normalized.contains(word) else tokens.contains(word)
            }
        ) {
            return SafetyDecision.CONFIRM
        }

        return SafetyDecision.UNCLEAR
    }
}
