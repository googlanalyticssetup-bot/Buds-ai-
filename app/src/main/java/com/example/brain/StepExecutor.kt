package com.example.brain

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.example.actions.AppLauncher
import com.example.service.OmniAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

data class SingleActionOutcome(
    val success: Boolean,
    val historyEntry: String,
    val missingAccessibility: Boolean = false,
    val checkScreenChange: Boolean = true
)

/**
 * Atomic single-step executor for the OmniVoice Autonomous Android Agent.
 * Executes one human-finger or Chrome/App intent action per ReAct turn with 900-1400ms
 * UI settle delays tailored for 2-3 GB RAM Android phones.
 */
class StepExecutor(context: Context) {

    companion object {
        const val UI_SETTLE_DELAY_MS = 950L
        const val APP_LAUNCH_DELAY_MS = 1350L
        const val URL_LAUNCH_DELAY_MS = 1350L
        private const val CHROME_PACKAGE = "com.android.chrome"
    }

    private val appContext = context.applicationContext
    private val appLauncher = AppLauncher(appContext)

    suspend fun executeSingleAction(action: AgentAction): SingleActionOutcome {
        currentCoroutineContext().ensureActive()
        val acc = OmniAccessibilityService.instance

        return when (action.action) {
            "OPEN_APP" -> {
                val (ok, msg) = withContext(Dispatchers.Main) {
                    appLauncher.launchByVoice(action.value)
                }
                delay(APP_LAUNCH_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "OPEN_APP(${action.value}) -> ${if (ok) "opened" else msg}",
                    checkScreenChange = false
                )
            }

            "OPEN_URL" -> {
                val url = action.value.trim()
                if (!LocalBrainEngine.isSafeHttpUrl(url)) {
                    return SingleActionOutcome(
                        success = false,
                        historyEntry = "OPEN_URL rejected unsafe URL: $url",
                        checkScreenChange = false
                    )
                }
                val ok = withContext(Dispatchers.Main) {
                    launchUrlInChromeOrDefault(url)
                }
                delay(URL_LAUNCH_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "OPEN_URL($url) -> ${if (ok) "opened" else "failed"}",
                    checkScreenChange = false
                )
            }

            "CLICK_ID" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.clickById(action.id) }
                delay(UI_SETTLE_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "CLICK_ID(${action.id}) [${action.reason}] -> ${if (ok) "clicked" else "failed"}"
                )
            }

            "CLICK_NTH_ITEM" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val idx = (if (action.id > 0) action.id else action.value.toIntOrNull() ?: 1).coerceAtLeast(1)
                val ok = withContext(Dispatchers.Main) { acc.clickNthItem(idx) }
                delay(UI_SETTLE_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "CLICK_NTH_ITEM($idx) [${action.reason}] -> ${if (ok) "clicked" else "failed"}"
                )
            }

            "LONG_CLICK_ID" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.longClickById(action.id) }
                delay(1000L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "LONG_CLICK_ID(${action.id}) [${action.reason}] -> ${if (ok) "long-clicked" else "failed"}"
                )
            }

            "TYPE_ID" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) {
                    acc.typeById(
                        id = action.id,
                        text = action.value,
                        clearFirst = false,
                        pressEnter = action.pressEnter
                    )
                }
                delay(1000L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "TYPE_ID(${action.id}, \"${action.value}\", enter=${action.pressEnter}) -> ${if (ok) "typed" else "failed"}"
                )
            }

            "CLEAR_AND_TYPE_ID" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) {
                    acc.clearAndTypeById(
                        id = action.id,
                        text = action.value,
                        pressEnter = action.pressEnter
                    )
                }
                delay(1000L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "CLEAR_AND_TYPE_ID(${action.id}, \"${action.value}\", enter=${action.pressEnter}) -> ${if (ok) "replaced" else "failed"}"
                )
            }

            "SCROLL_DOWN" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.scrollDown() }
                delay(UI_SETTLE_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "SCROLL_DOWN -> ${if (ok) "scrolled" else "failed"}"
                )
            }

            "SCROLL_UP" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.scrollUp() }
                delay(UI_SETTLE_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "SCROLL_UP -> ${if (ok) "scrolled" else "failed"}"
                )
            }

            "SWIPE_LEFT" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.swipeLeft() }
                delay(UI_SETTLE_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "SWIPE_LEFT -> ${if (ok) "swiped left" else "failed"}"
                )
            }

            "SWIPE_RIGHT" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.swipeRight() }
                delay(UI_SETTLE_DELAY_MS)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "SWIPE_RIGHT -> ${if (ok) "swiped right" else "failed"}"
                )
            }

            "BACK" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.goBack() }
                delay(900L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "BACK -> ${if (ok) "navigated back" else "failed"}"
                )
            }

            "HOME" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.goHome() }
                delay(900L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "HOME -> ${if (ok) "went home" else "failed"}"
                )
            }

            "RECENTS" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.openRecents() }
                delay(900L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "RECENTS -> ${if (ok) "opened recents" else "failed"}"
                )
            }

            "NOTIFICATIONS" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.openNotifications() }
                delay(900L)
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "NOTIFICATIONS -> ${if (ok) "opened notifications" else "failed"}"
                )
            }

            "LOCK_SCREEN" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.lockScreen() }
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "LOCK_SCREEN -> ${if (ok) "screen locked" else "failed"}",
                    checkScreenChange = false
                )
            }

            "POWER_MENU" -> {
                if (acc == null) return missingAccessibilityOutcome(action.action)
                val ok = withContext(Dispatchers.Main) { acc.openPowerMenu() }
                SingleActionOutcome(
                    success = ok,
                    historyEntry = "POWER_MENU -> ${if (ok) "opened power menu" else "failed"}",
                    checkScreenChange = false
                )
            }

            "WAIT" -> {
                val ms = action.value.toLongOrNull()?.coerceIn(400L, 4000L) ?: 1200L
                delay(ms)
                SingleActionOutcome(
                    success = true,
                    historyEntry = "WAIT(${ms}ms)",
                    checkScreenChange = false
                )
            }

            else -> SingleActionOutcome(
                success = false,
                historyEntry = "Unknown action: ${action.action}",
                checkScreenChange = false
            )
        }
    }

    private fun launchUrlInChromeOrDefault(url: String): Boolean {
        val uri = Uri.parse(url)
        val isYouTubeUrl = url.lowercase(Locale.ROOT).contains("youtube.com") ||
            url.lowercase(Locale.ROOT).contains("youtu.be")

        // Prefer Chrome directly for web search URLs; let YouTube links open in YouTube app or Chrome
        if (!isYouTubeUrl) {
            val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(CHROME_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { appContext.startActivity(chromeIntent); true }.getOrDefault(false)) {
                return true
            }
        }

        val defaultIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(defaultIntent)
            true
        }.getOrDefault(false)
    }

    private fun missingAccessibilityOutcome(actionName: String): SingleActionOutcome {
        return SingleActionOutcome(
            success = false,
            historyEntry = "$actionName blocked: Accessibility Fingers Engine is OFF",
            missingAccessibility = true,
            checkScreenChange = false
        )
    }
}
