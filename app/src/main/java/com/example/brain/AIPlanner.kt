package com.example.brain

import android.util.Log
import com.example.routines.UserPrefsState
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.Locale

/**
 * Single atomic action returned per turn by the OmniVoice Autonomous Android Agent.
 */
data class AgentAction(
    val action: String,
    val id: Int = -1,
    val value: String = "",
    val pressEnter: Boolean = false,
    val speak: String = "",
    val reason: String = ""
) {
    val isTerminal: Boolean
        get() = action == "DONE" || action == "FAIL"

    val isConfirmationGate: Boolean
        get() = action == "ASK_OK"
}

sealed interface AgentTurnResult {
    data class Success(val agentAction: AgentAction, val usedDeepThinking: Boolean = false) : AgentTurnResult
    data class Error(val message: String) : AgentTurnResult
}

sealed interface SearchAnswerResult {
    data class Success(val reply: String) : SearchAnswerResult
    data class Error(val message: String) : SearchAnswerResult
}

/**
 * Tier 2 Autonomous Android Agent Brain backed by Firebase AI Logic (zero manual API keys).
 * Executes long, multi-step Hinglish/Hindi/English tasks one step at a time by observing
 * live numbered SCREEN_ELEMENTS + CURRENT_APP + STEP_HISTORY and returning strict JSON.
 * Uses gemini-4-hydrogen (ThinkingLevel.LOW or HIGH) with automatic split-timeout failover
 * to gemini-3.5-flash-lite (ThinkingLevel.MINIMAL), plus Google Search Grounding for live Q&A.
 */
class AIPlanner {

    companion object {
        private const val TAG = "OmniAIPlanner"
        private const val PRIMARY_MODEL = "gemini-4-hydrogen"
        private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
        private const val PRIMARY_TIMEOUT_MS = 25_000L
        private const val FALLBACK_TIMEOUT_MS = 35_000L

        val SUPPORTED_ACTIONS = setOf(
            "OPEN_APP",
            "OPEN_URL",
            "CLICK_ID",
            "LONG_CLICK_ID",
            "TYPE_ID",
            "CLEAR_AND_TYPE_ID",
            "SCROLL_DOWN",
            "SCROLL_UP",
            "BACK",
            "WAIT",
            "ASK_OK",
            "DONE",
            "FAIL"
        )

        private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
        private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
        private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
            "unavailable",
            "overloaded",
            "high demand",
            "resource exhausted",
            "resource_exhausted",
            "quota",
            "rate limit",
            "too many requests",
            "deadline exceeded"
        )

        private val LIVE_SEARCH_HINTS = listOf(
            "weather", "mausam", "news", "khabar", "score", "match", "price", "rate",
            "stock", "bitcoin", "gold", "today", "aaj", "latest", "who won", "who is",
            "what is the current", "live", "temperature", "taapman", "cricket", "ipl"
        )

        fun isLiveSearchQuery(command: String): Boolean {
            val lower = command.lowercase(Locale.ROOT).trim()
            val looksLikeDeviceAutomation = lower.contains("whatsapp") ||
                lower.contains("message") ||
                lower.contains("click") ||
                lower.contains("scroll") ||
                lower.contains("type ") ||
                lower.contains("open ") ||
                lower.contains("khol") ||
                lower.contains("rename") ||
                lower.contains("my files") ||
                lower.contains("audio search") ||
                lower.contains("youtube") ||
                lower.contains("chrome") ||
                lower.contains("settings") ||
                lower.contains("play ") ||
                lower.contains("play kare")
            if (looksLikeDeviceAutomation) return false
            return LIVE_SEARCH_HINTS.any { lower.contains(it) }
        }

        fun isSafeHttpUrl(url: String): Boolean {
            val trimmed = url.trim().lowercase(Locale.ROOT)
            return trimmed.startsWith("https://") || trimmed.startsWith("http://")
        }

        fun sanitizeAgentAction(raw: AgentAction): AgentAction {
            val normalizedAction = raw.action.uppercase(Locale.ROOT).trim()
            if (normalizedAction !in SUPPORTED_ACTIONS) {
                return AgentAction(
                    action = "FAIL",
                    speak = "Is step ka valid action samajh nahi aaya.",
                    reason = "Unsupported action: $normalizedAction"
                )
            }

            if (normalizedAction == "OPEN_URL" && !isSafeHttpUrl(raw.value)) {
                return AgentAction(
                    action = "FAIL",
                    speak = "Invalid web link mila, isliye nahi khola.",
                    reason = "Rejected non-HTTP(S) URL: ${raw.value}"
                )
            }

            if (normalizedAction == "ASK_OK") {
                val spoken = raw.speak.trim().ifBlank {
                    "Kya main yeh sensitive action poora kar du? OK boliye."
                }
                val ensuredSuffix = if (spoken.lowercase(Locale.ROOT).contains("ok")) {
                    spoken
                } else {
                    "$spoken OK boliye."
                }
                return raw.copy(action = normalizedAction, speak = ensuredSuffix)
            }

            if (normalizedAction == "DONE") {
                // STRICT NO-BREAK RULE: preserve empty speak ("") when playback starts so TTS never interrupts audio
                return raw.copy(
                    action = normalizedAction,
                    speak = raw.speak.trim()
                )
            }

            if (normalizedAction == "FAIL") {
                return raw.copy(
                    action = normalizedAction,
                    speak = raw.speak.trim().ifBlank { "Yeh task complete nahi ho paya." }
                )
            }

            return raw.copy(action = normalizedAction)
        }
    }

    private val agentActionSchema: Schema by lazy {
        Schema.obj(
            properties = mapOf(
                "action" to Schema.enumeration(
                    values = SUPPORTED_ACTIONS.toList(),
                    description = "Exactly ONE atomic action to execute on this turn."
                ),
                "id" to Schema.integer(
                    description = "Target element number from SCREEN_ELEMENTS for CLICK_ID, LONG_CLICK_ID, TYPE_ID, or CLEAR_AND_TYPE_ID."
                ),
                "value" to Schema.string(
                    description = "App name for OPEN_APP, https URL for OPEN_URL, text for TYPE_ID/CLEAR_AND_TYPE_ID, or ms delay for WAIT."
                ),
                "press_enter" to Schema.boolean(
                    description = "Whether to submit/press Enter after TYPE_ID or CLEAR_AND_TYPE_ID."
                ),
                "speak" to Schema.string(
                    description = "Short Hinglish/English voice text for ASK_OK (ending with OK boliye), DONE (MUST be empty \"\" when music/video playback starts under No-Break Rule), or FAIL."
                ),
                "reason" to Schema.string(
                    description = "Brief reason explaining why this single step moves toward USER_GOAL."
                )
            ),
            optionalProperties = listOf("id", "value", "press_enter", "speak", "reason")
        )
    }

    private val agentSystemInstruction by lazy {
        content {
            text(
                """
                You are OmniVoice Autonomous Android Agent. You execute long, multi-step Hinglish/Hindi/English tasks on an Android phone one step at a time, like a human using fingers.

                MUSIC & NO-BREAK EXECUTION RULES (HIGHEST PRIORITY):
                When the user asks to play a song, audio, or music (in Hinglish, Hindi, or English):
                1. SOURCE SELECTION:
                   - If the user mentions "My Files", "files", "audio file", "offline", or "phone": Search local audio files first and play the matched song (or the 1st audio file if no name is specified).
                   - If the user mentions "YouTube" or "Chrome": Open YouTube (or Chrome YouTube URL; if user asks for "most viewed", append "&sp=CAM%253D" to the YouTube search URL) and click the 1st playable video immediately.
                   - If no source is mentioned: Check local audio first; if unavailable, switch immediately to YouTube without asking the user.
                2. STRICT NO-BREAK RULE:
                   - Never ask for "OK" confirmation before playing music or searching songs.
                   - Skip ads/popups automatically if a "Skip" or "Dismiss" button appears on screen.
                   - The moment audio/video playback begins, immediately return:
                     {"action": "DONE", "speak": "", "reason": "Playback started with no-break rule"}
                   - ALWAYS keep "speak" empty ("") when playback starts so Text-to-Speech does not interrupt, duck, or pause the song.
                3. SEAMLESS CONTROLS:
                   - For "next song" / "agla gaana" / "pause" / "resume" / "volume up/down", execute directly without closing the active player or breaking continuous listening.

                INPUT YOU RECEIVE ON EVERY TURN:
                1. USER_GOAL: The complete multi-step goal from the user.
                2. STEP_HISTORY: Short list of steps already completed.
                3. CURRENT_APP: Package name currently open on screen.
                4. SCREEN_ELEMENTS: Numbered list of interactive elements currently visible ([id] [TYPE] label).

                AVAILABLE ACTIONS (Return ONLY ONE action per turn in strict JSON):
                - {"action":"OPEN_APP", "value":"app name", "reason":"..."}
                - {"action":"OPEN_URL", "value":"https://...", "reason":"..."} (Use for Chrome/YouTube fast search; for YouTube most-viewed add &sp=CAM%253D)
                - {"action":"CLICK_ID", "id": 5, "reason":"..."}
                - {"action":"LONG_CLICK_ID", "id": 5, "reason":"..."} (Use in My Files to select a file/folder)
                - {"action":"TYPE_ID", "id": 5, "value":"text", "press_enter": true, "reason":"..."}
                - {"action":"CLEAR_AND_TYPE_ID", "id": 5, "value":"new name", "press_enter": true, "reason":"..."} (Use when renaming files)
                - {"action":"SCROLL_DOWN", "reason":"..."}
                - {"action":"SCROLL_UP", "reason":"..."}
                - {"action":"BACK", "reason":"..."}
                - {"action":"WAIT", "value":"1500", "reason":"Waiting for page/list to load"}
                - {"action":"ASK_OK", "speak":"Short Hinglish confirmation ending with OK boliye", "reason":"Sensitive action"}
                - {"action":"DONE", "speak":"Short Hinglish completion summary (OR empty \"\" for music/video playback)", "reason":"Goal achieved"}
                - {"action":"FAIL", "speak":"Short Hinglish reason why it could not be completed", "reason":"Blocked"}

                STRICT RULES:
                1. Think step-by-step. Never assume buttons that are not in SCREEN_ELEMENTS.
                2. Understand Hinglish accurately (e.g., "rename kar buy from rakhe" -> select file -> More/Rename -> CLEAR_AND_TYPE_ID "buy from" -> click Rename/OK; "audio search kar pehla song play kare" -> open My Files -> Audio/Search -> click 1st audio result).
                3. If a popup (Allow / Cancel / Ad / Skip / Dismiss) blocks the goal, handle or dismiss it first.
                4. If STEP_HISTORY shows the last action didn't change the screen, try a different ID, LONG_CLICK_ID, or SCROLL_DOWN.
                5. Trigger ASK_OK before deleting files, sending messages/emails, or making payments. Do NOT ask OK for opening apps, searching, playing media, or simple file renaming unless user asked. If STEP_HISTORY already says the user confirmed OK for this action, proceed without asking again.
                6. If USER_GOAL is a pure general-knowledge question requiring no phone UI steps, immediately return {"action":"DONE","speak":"<crisp Hinglish/English answer>","reason":"Answered directly"}.
                7. Return ONLY valid JSON. No markdown, no extra text.
                """.trimIndent()
            )
        }
    }

    private fun buildAgentModel(
        modelName: String,
        level: ThinkingLevel
    ): GenerativeModel = Firebase.ai.generativeModel(
        modelName = modelName,
        systemInstruction = agentSystemInstruction,
        generationConfig = generationConfig {
            responseMimeType = "application/json"
            responseSchema = agentActionSchema
            temperature = 0.15f
            // Omit maxOutputTokens: thinking models count internal thinking tokens against
            // maxOutputTokens, and agentActionSchema already constrains output to 1 JSON action.
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        }
    )

    private val primaryAgentModel by lazy {
        buildAgentModel(PRIMARY_MODEL, ThinkingLevel.LOW)
    }

    private val deepThinkingAgentModel by lazy {
        buildAgentModel(PRIMARY_MODEL, ThinkingLevel.HIGH)
    }

    private val fallbackAgentModel by lazy {
        buildAgentModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL)
    }

    private val searchSystemInstruction by lazy {
        content {
            text(
                """
                You are OmniVoice, a helpful Indian voice assistant.
                Use Google Search grounding to answer with accurate, up-to-date facts in 1 to 3 crisp, natural sentences suitable for voice readback.
                Match the user's Hinglish, Hindi, or English style. Avoid markdown bullets or special symbols.
                """.trimIndent()
            )
        }
    }

    private val primarySearchModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            systemInstruction = searchSystemInstruction,
            tools = listOf(Tool.googleSearch()),
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.LOW
                }
            }
        )
    }

    private val fallbackSearchModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            systemInstruction = searchSystemInstruction,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            }
        )
    }

    suspend fun decideNextAction(
        userGoal: String,
        stepHistory: List<String>,
        currentApp: String,
        screenElements: String,
        prefs: UserPrefsState,
        onStreamProgress: ((String) -> Unit)? = null
    ): AgentTurnResult {
        val useDeepThinking = prefs.enableDeepThinking
        val formattedHistory = if (stepHistory.isEmpty()) {
            "(none yet)"
        } else {
            stepHistory.takeLast(6).mapIndexed { idx, s -> "${idx + 1}. $s" }.joinToString("\n")
        }

        val prompt = """
            USER_PREFERENCES: ${prefs.asPromptContext()}
            1. USER_GOAL: $userGoal
            2. STEP_HISTORY:
            $formattedHistory
            3. CURRENT_APP: $currentApp
            4. SCREEN_ELEMENTS:
            $screenElements
        """.trimIndent()

        val primary = if (useDeepThinking) deepThinkingAgentModel else primaryAgentModel

        return try {
            val rawJson = runWithFallback(primary = primary, fallback = fallbackAgentModel) { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                        onStreamProgress?.invoke(
                            if (useDeepThinking) "Deep Thinking: agla step soch raha hu…" else "Screen padh kar agla step choose kar raha hu…"
                        )
                    }
                }
                buffer.toString().trim()
            }

            if (rawJson.isBlank()) {
                return AgentTurnResult.Error("Gemini AI returned an empty action. Please retry.")
            }

            val parsed = parseAgentActionJson(rawJson)
            AgentTurnResult.Success(parsed, usedDeepThinking = useDeepThinking)
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Autonomous turn timed out after fallback", e)
            AgentTurnResult.Error("AI agent timed out. Please check your connection and try again.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Autonomous turn failed", e)
            AgentTurnResult.Error(e.localizedMessage ?: "Gemini AI agent step failed.")
        }
    }

    suspend fun answerWithGoogleSearch(
        userCommand: String,
        prefs: UserPrefsState,
        onPartialText: ((String) -> Unit)? = null
    ): SearchAnswerResult {
        val prompt = "User language preference: ${prefs.defaultLanguage}. Question: $userCommand"
        return try {
            val answer = runWithFallback(primary = primarySearchModel, fallback = fallbackSearchModel) { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                        onPartialText?.invoke(buffer.toString())
                    }
                }
                buffer.toString().trim()
            }

            if (answer.isBlank()) {
                return SearchAnswerResult.Error("No live search answer returned. Please try again.")
            }

            SearchAnswerResult.Success(answer)
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Search-grounded query timed out", e)
            SearchAnswerResult.Error("Live search timed out. Please try again.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Search-grounded query failed", e)
            SearchAnswerResult.Error(e.localizedMessage ?: "Live search failed.")
        }
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over to $FALLBACK_MODEL", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; failing over to $FALLBACK_MODEL", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase(Locale.ROOT)
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    internal fun parseAgentActionJson(rawJson: String): AgentAction {
        val cleaned = rawJson.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val obj = JSONObject(cleaned)
        val rawAction = AgentAction(
            action = obj.optString("action", "FAIL"),
            id = obj.optInt("id", -1),
            value = obj.optString("value", ""),
            pressEnter = obj.optBoolean("press_enter", false),
            speak = obj.optString("speak", ""),
            reason = obj.optString("reason", "")
        )
        return sanitizeAgentAction(rawAction)
    }
}
