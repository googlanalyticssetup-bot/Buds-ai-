package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentCallbacks2
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.brain.LocalBrainEngine
import com.example.brain.MemoryManager
import com.example.brain.TaskQueueRunner
import com.example.routines.UserPrefsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ScreenSnapshot(
    val packageName: String,
    val formattedElements: String,
    val fingerprint: String,
    val elementCount: Int
)

/**
 * Lightweight, low-RAM "Human Fingers" engine & live numbered screen-context reader.
 * Every AccessibilityNodeInfo and AccessibilityWindowInfo obtained during observation or
 * interaction is tracked inside an AccessibilityNodeScope and recycled/dereferenced
 * deterministically at scope exit and after every turn to keep RAM strictly under 300MB.
 */
class OmniAccessibilityService : AccessibilityService() {

    companion object {
        const val MAX_SUMMARY_NODES = 30
        private const val MAX_TREE_DEPTH = 15
        private const val LONG_PRESS_DURATION_MS = 600L

        @Volatile
        var instance: OmniAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var taskQueueRunner: TaskQueueRunner
    private var youtubeFallbackJob: Job? = null

    private val nodeCacheLock = Any()
    private val nodeCache = LinkedHashMap<Int, AccessibilityNodeInfo>(MAX_SUMMARY_NODES)
    private val boundsCache = LinkedHashMap<Int, Rect>(MAX_SUMMARY_NODES)

    override fun onServiceConnected() {
        super.onServiceConnected()
        taskQueueRunner = TaskQueueRunner(this, serviceScope)
        instance = this
        MemoryManager.getInstance(applicationContext).startMonitoring()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty for low-RAM performance: screen tree is queried on-demand only.
    }

    override fun onInterrupt() {
        clearNodeCache()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            clearNodeCache()
            LocalBrainEngine.trimMemory()
            MemoryManager.getInstance(applicationContext).checkMemoryNow()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        clearNodeCache()
        LocalBrainEngine.trimMemory()
        MemoryManager.getInstance(applicationContext).checkMemoryNow()
    }

    override fun onDestroy() {
        MemoryManager.getInstance(applicationContext).stopMonitoring()
        youtubeFallbackJob?.cancel()
        youtubeFallbackJob = null
        if (::taskQueueRunner.isInitialized) {
            taskQueueRunner.release()
        }
        clearNodeCache()
        serviceScope.cancel()
        instance = null
        super.onDestroy()
    }

    // --- Sequential Multi-Task Queue & External ReAct Entry Points ---
    fun startAutonomousTask(
        userGoal: String,
        prefs: UserPrefsState,
        onCloseOverlay: () -> Unit = {}
    ) {
        if (::taskQueueRunner.isInitialized) {
            taskQueueRunner.startQueue(userGoal, prefs, onCloseOverlay)
        }
    }

    fun confirmAutonomousSafetyGate(onCloseOverlay: () -> Unit = {}) {
        if (::taskQueueRunner.isInitialized) {
            taskQueueRunner.confirmPendingGate(onCloseOverlay)
        }
    }

    fun cancelAutonomousSafetyGate() {
        if (::taskQueueRunner.isInitialized) {
            taskQueueRunner.cancelPendingGate()
        }
    }

    fun stopAutonomousTask(announce: Boolean = true) {
        if (::taskQueueRunner.isInitialized) {
            taskQueueRunner.stopTask(announce)
        }
    }

    fun regenerateAutonomousTask(onCloseOverlay: () -> Unit = {}) {
        if (::taskQueueRunner.isInitialized) {
            taskQueueRunner.regenerateCurrentGoal(onCloseOverlay)
        }
    }

    /**
     * Deterministically clears and recycles every cached AccessibilityNodeInfo reference
     * after each ReAct turn so zero node objects linger in heap memory.
     */
    fun clearNodeCache() {
        synchronized(nodeCacheLock) {
            nodeCache.values.forEach { node ->
                AccessibilityNodeScope.safeRecycleNode(node)
            }
            nodeCache.clear()
            boundsCache.clear()
        }
    }

    fun retainedNodeCount(): Int = synchronized(nodeCacheLock) { nodeCache.size }

    fun getCurrentPackageName(): String {
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope)
            root?.packageName?.toString()?.ifBlank { "unknown" } ?: "unknown"
        }
    }

    /**
     * Resolves the active target application root node inside [scope] so the root, every
     * inspected AccessibilityWindowInfo, and all non-selected window roots are guaranteed
     * to be recycled when [scope] closes.
     */
    private fun resolveTargetRootNode(scope: AccessibilityNodeScope): AccessibilityNodeInfo? {
        val activeRoot = scope.track(rootInActiveWindow)
        val myPkg = packageName

        if (activeRoot != null && activeRoot.packageName?.toString() != myPkg) {
            return activeRoot
        }

        val appWindows = runCatching { windows }.getOrNull().orEmpty()
        appWindows.forEach { scope.trackWindow(it) }

        val sortedExternalWindows = appWindows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }

        for (win in sortedExternalWindows) {
            val candidateRoot = scope.track(win.root) ?: continue
            val pkg = candidateRoot.packageName?.toString()
            if (!pkg.isNullOrBlank() && pkg != myPkg) {
                return candidateRoot
            }
        }
        return activeRoot
    }

    // --- 1. Global Device Navigation & Power / Lock Control ---
    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    fun openPowerMenu(): Boolean = performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)

    // --- 2. Human-Like Swipe / Scroll / Tap / Long-Press Gestures ---
    fun scrollDown(): Boolean = scroll(ScrollDirection.DOWN)
    fun scrollUp(): Boolean = scroll(ScrollDirection.UP)
    fun swipeLeft(): Boolean = scroll(ScrollDirection.LEFT)
    fun swipeRight(): Boolean = scroll(ScrollDirection.RIGHT)

    /**
     * Performs a scroll in [direction]. For vertical scrolling (`DOWN`/`UP`), tries native
     * `ACTION_SCROLL_FORWARD`/`ACTION_SCROLL_BACKWARD` on the active scrollable container first
     * for maximum accuracy in lists, settings, and WebViews, falling back cleanly to a touch swipe.
     */
    fun scroll(direction: ScrollDirection): Boolean {
        val nativeAction = when (direction) {
            ScrollDirection.DOWN -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            ScrollDirection.UP -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            ScrollDirection.LEFT, ScrollDirection.RIGHT -> null
        }

        if (nativeAction != null) {
            val scrolledViaNode = AccessibilityNodeScope().use { scope ->
                val root = resolveTargetRootNode(scope) ?: return@use false
                val scrollable = findPrimaryScrollableNode(root, scope, depth = 0) ?: return@use false
                scrollable.performAction(nativeAction)
            }
            if (scrolledViaNode) return true
        }

        return swipeScreen(direction.name)
    }

    private fun findPrimaryScrollableNode(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH || !node.isVisibleToUser) return null

        var bestNode: AccessibilityNodeInfo? = null
        var bestArea = 0L

        if (node.isScrollable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                bestNode = node
                bestArea = rect.width().toLong() * rect.height().toLong()
            }
        }

        for (i in 0 until node.childCount) {
            val child = scope.track(node.getChild(i)) ?: continue
            val candidate = findPrimaryScrollableNode(child, scope, depth + 1) ?: continue
            val rect = Rect()
            candidate.getBoundsInScreen(rect)
            val area = rect.width().toLong() * rect.height().toLong()
            if (bestNode == null || area > bestArea) {
                bestNode = candidate
                bestArea = area
            }
        }
        return bestNode
    }

    fun swipeScreen(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        if (w <= 0f || h <= 0f) return false

        val path = Path()
        when (direction.uppercase(Locale.ROOT)) {
            "DOWN", "NEXT" -> {
                path.moveTo(w * 0.5f, h * 0.76f)
                path.lineTo(w * 0.5f, h * 0.24f)
            }
            "UP", "PREVIOUS" -> {
                path.moveTo(w * 0.5f, h * 0.26f)
                path.lineTo(w * 0.5f, h * 0.76f)
            }
            "LEFT" -> {
                path.moveTo(w * 0.85f, h * 0.5f)
                path.lineTo(w * 0.15f, h * 0.5f)
            }
            "RIGHT" -> {
                path.moveTo(w * 0.15f, h * 0.5f)
                path.lineTo(w * 0.85f, h * 0.5f)
            }
            else -> return false
        }

        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 280L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun tapAt(x: Float, y: Float): Boolean {
        if (x < 0f || y < 0f) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 75L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun longPressAt(x: Float, y: Float, durationMs: Long = LONG_PRESS_DURATION_MS): Boolean {
        if (x < 0f || y < 0f) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    // --- 3. Turn-Scoped Numbered Screen Snapshot (`[1] [INPUT] Search\n[2] [BTN] More options`) ---
    fun captureNumberedScreenSnapshot(): ScreenSnapshot {
        clearNodeCache()
        return captureScreenInternal(retainNodesInCache = true)
    }

    /**
     * Zero-retention post-action screen hash capture: computes the current package + fingerprint
     * and recycles 100% of AccessibilityNodeInfo instances immediately without populating nodeCache.
     */
    fun captureScreenFingerprintOnly(): ScreenSnapshot {
        return captureScreenInternal(retainNodesInCache = false)
    }

    private fun captureScreenInternal(retainNodesInCache: Boolean): ScreenSnapshot {
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope)
                ?: return@use ScreenSnapshot(
                    packageName = "unknown",
                    formattedElements = "(no visible interactive elements)",
                    fingerprint = "empty",
                    elementCount = 0
                )

            val pkg = root.packageName?.toString()?.ifBlank { "unknown" } ?: "unknown"
            val lines = StringBuilder()
            val seenRects = mutableListOf<Pair<String, Rect>>()
            var count = 0

            val tempNodeMap = if (retainNodesInCache) LinkedHashMap<Int, AccessibilityNodeInfo>(MAX_SUMMARY_NODES) else null
            val tempBoundsMap = if (retainNodesInCache) LinkedHashMap<Int, Rect>(MAX_SUMMARY_NODES) else null

            try {
                collectIndexedNodes(
                    node = root,
                    scope = scope,
                    seenRects = seenRects,
                    lines = lines,
                    outNodes = tempNodeMap,
                    outBounds = tempBoundsMap,
                    depth = 0
                )
                count = seenRects.size

                if (retainNodesInCache && tempNodeMap != null && tempBoundsMap != null) {
                    synchronized(nodeCacheLock) {
                        nodeCache.putAll(tempNodeMap)
                        boundsCache.putAll(tempBoundsMap)
                    }
                    // Ownership transferred cleanly to nodeCache; do not recycle tempNodeMap in catch
                    tempNodeMap.clear()
                }
            } catch (t: Throwable) {
                // Recycle any partially retained copies if traversal throws
                tempNodeMap?.values?.forEach { AccessibilityNodeScope.safeRecycleNode(it) }
                throw t
            }

            val formatted = if (lines.isEmpty()) "(no visible interactive elements)" else lines.toString()
            val fingerprint = "$pkg|$formatted".hashCode().toString()
            ScreenSnapshot(
                packageName = pkg,
                formattedElements = formatted,
                fingerprint = fingerprint,
                elementCount = count
            )
        }
    }

    private fun collectIndexedNodes(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        seenRects: MutableList<Pair<String, Rect>>,
        lines: StringBuilder,
        outNodes: MutableMap<Int, AccessibilityNodeInfo>?,
        outBounds: MutableMap<Int, Rect>?,
        depth: Int
    ) {
        if (depth > MAX_TREE_DEPTH || seenRects.size >= MAX_SUMMARY_NODES || !node.isVisibleToUser) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.trim().orEmpty()
        } else {
            ""
        }

        val isInteractive = node.isClickable || node.isLongClickable || node.isEditable || node.isCheckable
        val label = buildString {
            when {
                text.isNotEmpty() && desc.isNotEmpty() && !desc.equals(text, ignoreCase = true) -> {
                    append(text.take(65))
                    append(" (")
                    append(desc.take(36))
                    append(")")
                }
                text.isNotEmpty() -> append(text.take(80))
                desc.isNotEmpty() -> append(desc.take(80))
                hint.isNotEmpty() -> append(hint.take(60))
                node.isEditable -> append("Text input")
            }
            if (node.isCheckable) {
                append(if (node.isChecked) " [ON]" else " [OFF]")
            }
        }.replace('\n', ' ').trim()

        if (isInteractive && label.isNotEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.width() > 4 && rect.height() > 4) {
                val duplicate = seenRects.any { (prevLabel, prevRect) ->
                    prevLabel.equals(label, ignoreCase = true) && prevRect == rect
                }
                if (!duplicate) {
                    val className = node.className?.toString().orEmpty()
                    val typeTag = when {
                        node.isEditable || className.contains("EditText", ignoreCase = true) -> "INPUT"
                        node.isCheckable -> "SWITCH"
                        className.contains("Button", ignoreCase = true) ||
                            className.contains("ImageView", ignoreCase = true) ||
                            className.contains("Tab", ignoreCase = true) -> "BTN"
                        else -> "ITEM"
                    }
                    val id = seenRects.size + 1
                    seenRects.add(label to rect)
                    if (outNodes != null && outBounds != null) {
                        outNodes[id] = AccessibilityNodeScope.copyNode(node)
                        outBounds[id] = rect
                    }
                    if (lines.isNotEmpty()) lines.append('\n')
                    lines.append("[$id] [$typeTag] $label")
                }
            }
        }

        for (i in 0 until node.childCount) {
            if (seenRects.size >= MAX_SUMMARY_NODES) return
            val child = scope.track(node.getChild(i)) ?: continue
            collectIndexedNodes(child, scope, seenRects, lines, outNodes, outBounds, depth + 1)
        }
    }

    // --- 4. Node-ID Human Finger Actions (`clickById`, `longClickById`, `clearAndTypeById`) ---
    fun clickById(id: Int): Boolean {
        return AccessibilityNodeScope().use { scope ->
            val (nodeCopy, rect) = synchronized(nodeCacheLock) {
                val cached = nodeCache[id]
                val copied = cached?.let { scope.track(AccessibilityNodeScope.copyNode(it)) }
                copied to boundsCache[id]
            }
            if (nodeCopy != null && runCatching { nodeCopy.refresh() }.getOrDefault(false)) {
                if (performSmartClick(nodeCopy, scope)) return@use true
            }
            if (rect != null && !rect.isEmpty) {
                tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            } else {
                false
            }
        }
    }

    /**
     * Universal Nth-Item Clicker (1-based index): works across ANY app (YouTube videos,
     * My Files documents/PDFs/audio, Chrome search results, WhatsApp chats, Play Store apps).
     * Collects visible clickable list/content items ordered top-to-bottom while skipping
     * small header/navigation chrome.
     */
    fun clickNthItem(index: Int): Boolean {
        if (index <= 0) return false
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use false
            val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(800)
            val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(400)
            val minContentTop = (screenH * 0.14f).toInt()
            val maxContentBottom = (screenH * 0.90f).toInt()
            val skipChrome = setOf(
                "back", "navigate up", "search", "more options", "home", "shorts",
                "subscriptions", "library", "menu", "close", "clear query", "voice search",
                "notifications", "cast", "filter", "filters", "all", "new tab", "tabs"
            )

            data class Candidate(val node: AccessibilityNodeInfo, val rect: Rect, val label: String)

            val contentItems = mutableListOf<Candidate>()
            val allClickable = mutableListOf<Candidate>()

            fun collect(node: AccessibilityNodeInfo, depth: Int) {
                if (depth > MAX_TREE_DEPTH || !node.isVisibleToUser || contentItems.size >= MAX_SUMMARY_NODES) return
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = text.ifBlank { desc }
                val lower = label.lowercase(Locale.ROOT)
                val rect = Rect()
                node.getBoundsInScreen(rect)

                val clickableOrParentClickable = node.isClickable ||
                    (node.parent?.let { p -> scope.track(p)?.isClickable == true } ?: false)

                if (clickableOrParentClickable && !node.isEditable && label.length >= 2 &&
                    !rect.isEmpty && rect.width() > 40 && rect.height() > 24
                ) {
                    val isDup = allClickable.any {
                        kotlin.math.abs(it.rect.top - rect.top) < 28 &&
                            kotlin.math.abs(it.rect.left - rect.left) < 40
                    }
                    if (!isDup) {
                        val candidate = Candidate(node, rect, label)
                        allClickable.add(candidate)
                        val isLikelyContentRow = rect.top >= minContentTop &&
                            rect.bottom <= maxContentBottom &&
                            rect.width() >= (screenW * 0.28f).toInt() &&
                            lower !in skipChrome &&
                            label.length >= 4
                        if (isLikelyContentRow) {
                            contentItems.add(candidate)
                        }
                    }
                }

                for (i in 0 until node.childCount) {
                    val child = scope.track(node.getChild(i)) ?: continue
                    collect(child, depth + 1)
                }
            }

            collect(root, 0)
            val ordered = (if (contentItems.size >= index) contentItems else allClickable)
                .sortedWith(compareBy<Candidate> { it.rect.top / 48 }.thenBy { it.rect.left })

            val target = ordered.getOrNull(index - 1) ?: return@use false
            val clicked = performSmartClick(target.node, scope)
            if (clicked) {
                com.example.brain.SessionMemory.shared.recordClickedItem(target.label)
            }
            clicked
        }
    }

    fun longClickById(id: Int): Boolean {
        return AccessibilityNodeScope().use { scope ->
            val (nodeCopy, rect) = synchronized(nodeCacheLock) {
                val cached = nodeCache[id]
                val copied = cached?.let { scope.track(AccessibilityNodeScope.copyNode(it)) }
                copied to boundsCache[id]
            }
            if (nodeCopy != null && runCatching { nodeCopy.refresh() }.getOrDefault(false)) {
                var current: AccessibilityNodeInfo? = nodeCopy
                var hops = 0
                while (current != null && hops < 8) {
                    if (current.isLongClickable && current.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                        return@use true
                    }
                    current = scope.track(current.parent)
                    hops++
                }
            }
            // Fallback: 600ms GestureDescription human hold at node center (works in My Files & launchers)
            if (rect != null && !rect.isEmpty) {
                longPressAt(rect.centerX().toFloat(), rect.centerY().toFloat(), LONG_PRESS_DURATION_MS)
            } else {
                false
            }
        }
    }

    fun clearAndTypeById(
        id: Int,
        text: String,
        pressEnter: Boolean = false
    ): Boolean = typeById(id = id, text = text, clearFirst = true, pressEnter = pressEnter)

    fun typeById(
        id: Int,
        text: String,
        clearFirst: Boolean = false,
        pressEnter: Boolean = false
    ): Boolean {
        var shouldFallbackClickSearch = false
        val typed = AccessibilityNodeScope().use { scope ->
            val cachedCopy = synchronized(nodeCacheLock) {
                nodeCache[id]?.let { scope.track(AccessibilityNodeScope.copyNode(it)) }
            }
            val root = resolveTargetRootNode(scope)

            val editableNode = cachedCopy?.takeIf { runCatching { it.refresh() }.getOrDefault(false) && it.isEditable }
                ?: cachedCopy?.let { findEditableDescendant(it, scope, 0) }
                ?: scope.track(root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))?.takeIf { it.isEditable && it.isVisibleToUser }
                ?: root?.let { findFirstVisibleEditable(it, scope, 0) }

            if (editableNode == null) {
                if (cachedCopy != null) {
                    performSmartClick(cachedCopy, scope)
                }
                return@use false
            }

            editableNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

            if (clearFirst) {
                val clearArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            }

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val setSuccess = editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

            if (setSuccess && pressEnter) {
                val submittedViaIme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    editableNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
                if (!submittedViaIme) {
                    shouldFallbackClickSearch = true
                }
            }
            setSuccess
        }

        if (typed && shouldFallbackClickSearch) {
            clickByText("Search") || clickByText("Go") || clickByText("Done")
        }
        return typed
    }

    private fun findEditableDescendant(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 6) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = scope.track(node.getChild(i)) ?: continue
            val found = findEditableDescendant(child, scope, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // --- 5. Smart Click Engine (Button-Priority -> Exact -> Partial -> Clickable Parent -> Center Tap) ---
    /**
     * Clicks a button or interactive UI control matching [label] in the foreground app.
     * Prioritizes actual clickable button/action elements before falling back to any text node.
     */
    fun clickButton(label: String): Boolean {
        val cleanQuery = label.lowercase(Locale.ROOT).trim()
        if (cleanQuery.isEmpty()) return false
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use false
            val matched = findBestButtonNode(root, scope, cleanQuery, exactOnly = true, depth = 0)
                ?: findBestButtonNode(root, scope, cleanQuery, exactOnly = false, depth = 0)
                ?: findBestNodeByText(root, scope, cleanQuery, exactOnly = true, depth = 0)
                ?: findBestNodeByText(root, scope, cleanQuery, exactOnly = false, depth = 0)
                ?: return@use false
            performSmartClick(matched, scope)
        }
    }

    fun clickByText(query: String): Boolean {
        val cleanQuery = query.lowercase(Locale.ROOT).trim()
        if (cleanQuery.isEmpty()) return false
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use false
            val matched = findBestNodeByText(root, scope, cleanQuery, exactOnly = true, depth = 0)
                ?: findBestNodeByText(root, scope, cleanQuery, exactOnly = false, depth = 0)
                ?: return@use false
            performSmartClick(matched, scope)
        }
    }

    private fun findBestButtonNode(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        query: String,
        exactOnly: Boolean,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH || !node.isVisibleToUser) return null
        val className = node.className?.toString().orEmpty()
        val isButtonLike = node.isClickable ||
            className.contains("Button", ignoreCase = true) ||
            className.contains("Tab", ignoreCase = true)

        if (isButtonLike) {
            val text = node.text?.toString()?.lowercase(Locale.ROOT)?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT)?.trim().orEmpty()
            val matched = if (exactOnly) {
                (text.isNotEmpty() && text == query) || (desc.isNotEmpty() && desc == query)
            } else {
                (text.isNotEmpty() && text.contains(query)) || (desc.isNotEmpty() && desc.contains(query))
            }
            if (matched) return node
        }

        for (i in 0 until node.childCount) {
            val child = scope.track(node.getChild(i)) ?: continue
            val found = findBestButtonNode(child, scope, query, exactOnly, depth + 1)
            if (found != null) return found
        }
        return null
    }

    fun clickByViewId(viewId: String): Boolean {
        if (viewId.isBlank()) return false
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use false
            val nodes = scope.trackAll(root.findAccessibilityNodeInfosByViewId(viewId))
            for (node in nodes) {
                if (node.isVisibleToUser && performSmartClick(node, scope)) {
                    return@use true
                }
            }
            false
        }
    }

    private fun performSmartClick(node: AccessibilityNodeInfo, scope: AccessibilityNodeScope): Boolean {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 8) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = scope.track(current.parent)
            hops++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            return tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return false
    }

    private fun findBestNodeByText(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        query: String,
        exactOnly: Boolean,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH || !node.isVisibleToUser) return null
        val text = node.text?.toString()?.lowercase(Locale.ROOT)?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT)?.trim().orEmpty()

        val matched = if (exactOnly) {
            (text.isNotEmpty() && text == query) || (desc.isNotEmpty() && desc == query)
        } else {
            (text.isNotEmpty() && text.contains(query)) || (desc.isNotEmpty() && desc.contains(query))
        }
        if (matched) return node

        for (i in 0 until node.childCount) {
            val child = scope.track(node.getChild(i)) ?: continue
            val found = findBestNodeByText(child, scope, query, exactOnly, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // --- 6. Human Typing Engine (Focused -> Hint Match -> First Visible Editable) ---
    fun typeInFocusedOrHint(
        hint: String = "",
        textToType: String,
        pressEnterAfter: Boolean = false
    ): Boolean {
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use false
            val cleanHint = hint.lowercase(Locale.ROOT).trim()

            val targetNode = scope.track(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
                ?.takeIf { it.isEditable && it.isVisibleToUser }
                ?: (if (cleanHint.isNotEmpty()) findEditableByHint(root, scope, cleanHint, 0) else null)
                ?: findFirstVisibleEditable(root, scope, 0)
                ?: return@use false

            targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
            }
            val setSuccess = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

            if (setSuccess && pressEnterAfter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            setSuccess
        }
    }

    private fun findEditableByHint(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        hintQuery: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH || !node.isVisibleToUser) return null
        if (node.isEditable) {
            val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.lowercase(Locale.ROOT).orEmpty()
            } else {
                ""
            }
            val text = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (hintText.contains(hintQuery) || text.contains(hintQuery) || desc.contains(hintQuery)) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val child = scope.track(node.getChild(i)) ?: continue
            val found = findEditableByHint(child, scope, hintQuery, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findFirstVisibleEditable(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH || !node.isVisibleToUser) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = scope.track(node.getChild(i)) ?: continue
            val found = findFirstVisibleEditable(child, scope, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // --- 7. Legacy JSON Screen Summary ---
    fun getScreenSummaryJson(): String {
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use """{"app":"unknown","elements":[]}"""
            val elements = JSONArray()
            collectCompactNodes(root, scope, elements, depth = 0)
            JSONObject().apply {
                put("app", root.packageName?.toString() ?: "unknown")
                put("elements", elements)
            }.toString()
        }
    }

    private fun collectCompactNodes(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        out: JSONArray,
        depth: Int
    ) {
        if (depth > MAX_TREE_DEPTH || out.length() >= MAX_SUMMARY_NODES || !node.isVisibleToUser) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val isInteractive = node.isClickable || node.isEditable
        val hasReadableLabel = text.isNotEmpty() || desc.isNotEmpty()

        if (isInteractive || hasReadableLabel) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                val obj = JSONObject().apply {
                    put("role", if (node.isEditable) "INPUT" else if (node.isClickable) "BTN" else "TEXT")
                    if (text.isNotEmpty()) put("text", text.take(80))
                    if (desc.isNotEmpty()) put("desc", desc.take(80))
                    put("clickable", node.isClickable)
                    put("editable", node.isEditable)
                    put("cx", rect.centerX())
                    put("cy", rect.centerY())
                }
                out.put(obj)
            }
        }

        for (i in 0 until node.childCount) {
            if (out.length() >= MAX_SUMMARY_NODES) return
            val child = scope.track(node.getChild(i)) ?: continue
            collectCompactNodes(child, scope, out, depth + 1)
        }
    }

    // --- 8. Structured Cross-App Text Extraction & Voice UI Action Dispatcher ---
    /**
     * Extracts visible text and clickable button labels from the active foreground app window
     * for voice-controlled automation and screen reading. Recycles 100% of nodes deterministically.
     */
    fun extractVisibleText(maxEntries: Int = MAX_SUMMARY_NODES): ExtractedScreenText {
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope)
                ?: return@use ExtractedScreenText(
                    packageName = "unknown",
                    entries = emptyList(),
                    clickableLabels = emptyList(),
                    fullText = ""
                )

            val pkg = root.packageName?.toString()?.ifBlank { "unknown" } ?: "unknown"
            val rawTexts = mutableListOf<String>()
            val rawClickable = mutableListOf<String>()
            collectVisibleTextsAndButtons(
                node = root,
                scope = scope,
                outTexts = rawTexts,
                outClickable = rawClickable,
                maxLimit = maxEntries * 2,
                depth = 0
            )

            val entries = VoiceUiCommandParser.normalizeExtractedTexts(rawTexts, maxEntries = maxEntries)
            val clickableLabels = VoiceUiCommandParser.normalizeExtractedTexts(rawClickable, maxEntries = 24)
            ExtractedScreenText(
                packageName = pkg,
                entries = entries,
                clickableLabels = clickableLabels,
                fullText = entries.joinToString("\n")
            )
        }
    }

    fun readScreenSummaryOutLoud(): String {
        val extracted = extractVisibleText(maxEntries = 16)
        return if (extracted.packageName == "unknown" && extracted.isEmpty) {
            "Abhi screen par kuch nahi dikh raha."
        } else {
            extracted.toSpokenSummary(maxItems = 8)
        }
    }

    /**
     * Executes a parsed [VoiceUiAction] (click button, scroll, extract text, type, navigate)
     * and returns a structured [UiInteractionResult] for spoken feedback or agent workflows.
     */
    fun executeVoiceUiAction(action: VoiceUiAction): UiInteractionResult {
        return when (action) {
            is VoiceUiAction.ClickButton -> {
                val ok = clickButton(action.label)
                if (ok) com.example.brain.SessionMemory.shared.recordClickedItem(action.label)
                UiInteractionResult(
                    success = ok,
                    message = if (ok) "${action.label} par click kar diya." else "${action.label} screen par nahi mila."
                )
            }
            is VoiceUiAction.ClickNthItem -> {
                val ok = clickNthItem(action.index)
                UiInteractionResult(
                    success = ok,
                    message = if (ok) "Item #${action.index} open kar diya." else "Screen par item #${action.index} nahi mila."
                )
            }
            is VoiceUiAction.ClickByViewId -> {
                val ok = clickByViewId(action.viewId)
                UiInteractionResult(
                    success = ok,
                    message = if (ok) "Button par click kar diya." else "Target button screen par nahi mila."
                )
            }
            is VoiceUiAction.Scroll -> {
                val ok = scroll(action.direction)
                val msg = when (action.direction) {
                    ScrollDirection.DOWN -> if (ok) "Neeche scroll kar diya." else "Scroll nahi ho paya."
                    ScrollDirection.UP -> if (ok) "Upar scroll kar diya." else "Scroll nahi ho paya."
                    ScrollDirection.LEFT -> if (ok) "Left swipe kar diya." else "Swipe nahi ho paya."
                    ScrollDirection.RIGHT -> if (ok) "Right swipe kar diya." else "Swipe nahi ho paya."
                }
                UiInteractionResult(success = ok, message = msg)
            }
            is VoiceUiAction.ExtractText -> {
                val extracted = extractVisibleText(maxEntries = action.maxEntries)
                UiInteractionResult(
                    success = !extracted.isEmpty,
                    message = extracted.toSpokenSummary(maxItems = 8),
                    extractedText = extracted
                )
            }
            is VoiceUiAction.TypeText -> {
                val ok = typeInFocusedOrHint(textToType = action.text, pressEnterAfter = action.pressEnter)
                UiInteractionResult(
                    success = ok,
                    message = if (ok) "Type kar diya: ${action.text}" else "Screen par koi typing box nahi mila."
                )
            }
            VoiceUiAction.GoBack -> {
                val ok = goBack()
                UiInteractionResult(ok, if (ok) "Back kar diya." else "Back nahi ho paya.")
            }
            VoiceUiAction.GoHome -> {
                val ok = goHome()
                UiInteractionResult(ok, if (ok) "Home screen par aa gaya." else "Home nahi khul paya.")
            }
            VoiceUiAction.OpenRecents -> {
                val ok = openRecents()
                UiInteractionResult(ok, if (ok) "Recent apps khol diye." else "Recent apps nahi khul paye.")
            }
            VoiceUiAction.OpenNotifications -> {
                val ok = openNotifications()
                UiInteractionResult(ok, if (ok) "Notifications panel khol diya." else "Notifications nahi khul paye.")
            }
            VoiceUiAction.LockScreen -> {
                val ok = lockScreen()
                UiInteractionResult(ok, if (ok) "Screen lock kar di." else "Screen lock Android 9+ me hi supported hai.")
            }
            VoiceUiAction.OpenPowerMenu -> {
                val ok = openPowerMenu()
                UiInteractionResult(ok, if (ok) "Power menu khol diya." else "Power menu nahi khul paya.")
            }
        }
    }

    private fun collectVisibleTextsAndButtons(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        outTexts: MutableList<String>,
        outClickable: MutableList<String>,
        maxLimit: Int,
        depth: Int
    ) {
        if (depth > MAX_TREE_DEPTH || outTexts.size >= maxLimit || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = text.ifBlank { desc }
        if (label.length > 1) {
            outTexts.add(label)
            if (node.isClickable) {
                outClickable.add(label)
            }
        }
        for (i in 0 until node.childCount) {
            if (outTexts.size >= maxLimit) return
            val child = scope.track(node.getChild(i)) ?: continue
            collectVisibleTextsAndButtons(child, scope, outTexts, outClickable, maxLimit, depth + 1)
        }
    }

    /**
     * Fallback helper for YouTube mobile web (https://m.youtube.com/results?search_query=...).
     * Waits briefly for the browser page to load, locates the first playable video result
     * strictly inside an AccessibilityNodeScope (100% deterministic node recycling), and clicks it.
     */
    fun clickFirstPlayableYouTubeWebVideo(query: String) {
        youtubeFallbackJob?.cancel()
        val queryTokens = query
            .lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }

        youtubeFallbackJob = serviceScope.launch {
            val skipLabels = setOf(
                "search", "sign in", "home", "shorts", "subscriptions", "library",
                "you", "menu", "filters", "filter", "all", "videos", "channels",
                "playlists", "open app", "use app", "accept all", "reject all", "more", "share"
            )
            // Retry up to 5 times while Chrome / browser renders the search results
            var videoClicked = false
            for (attempt in 1..5) {
                delay(if (attempt == 1) 1_900L else 950L)
                // Auto-dismiss any blocking popup/consent/ad Skip or Dismiss button first
                dismissAdOrPopupIfPresent()

                val clicked = AccessibilityNodeScope().use { scope ->
                    val root = resolveTargetRootNode(scope) ?: return@use false
                    val pkg = root.packageName?.toString().orEmpty().lowercase(Locale.ROOT)
                    if (pkg.isBlank() || pkg == packageName.lowercase(Locale.ROOT)) {
                        return@use false
                    }

                    val screenH = resources.displayMetrics.heightPixels
                    val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
                    collectYouTubeVideoCandidates(
                        node = root,
                        scope = scope,
                        minTopPx = (screenH * 0.16f).toInt(),
                        skipLabels = skipLabels,
                        queryTokens = queryTokens,
                        out = candidates,
                        depth = 0
                    )

                    val best = candidates.maxByOrNull { it.second }?.first ?: return@use false
                    performSmartClick(best, scope)
                }
                if (clicked) {
                    videoClicked = true
                    break
                }
            }

            // Brief post-click ad-skipper window (Strict No-Break Rule: skip ads/popups automatically)
            if (videoClicked) {
                repeat(4) {
                    delay(2_200L)
                    if (dismissAdOrPopupIfPresent()) return@launch
                }
            }
        }
    }

    private fun dismissAdOrPopupIfPresent(): Boolean {
        val targets = listOf("skip ad", "skip ads", "skip", "dismiss", "no thanks")
        return AccessibilityNodeScope().use { scope ->
            val root = resolveTargetRootNode(scope) ?: return@use false
            for (label in targets) {
                val node = findBestNodeByText(root, scope, label, exactOnly = true, depth = 0)
                    ?: if (label.contains(" ")) findBestNodeByText(root, scope, label, exactOnly = false, depth = 0) else null
                if (node != null && performSmartClick(node, scope)) {
                    return@use true
                }
            }
            false
        }
    }

    private fun collectYouTubeVideoCandidates(
        node: AccessibilityNodeInfo,
        scope: AccessibilityNodeScope,
        minTopPx: Int,
        skipLabels: Set<String>,
        queryTokens: List<String>,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int
    ) {
        if (depth > MAX_TREE_DEPTH || out.size >= 20 || !node.isVisibleToUser) return

        val label = (node.text?.toString()?.trim().orEmpty())
            .ifBlank { node.contentDescription?.toString()?.trim().orEmpty() }
        val lower = label.lowercase(Locale.ROOT)

        if (label.length >= 8 && !node.isEditable && lower !in skipLabels && !lower.startsWith("http")) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.top >= minTopPx && rect.width() > 80 && rect.height() > 24) {
                val isLikelyClickable = node.isClickable || (node.parent?.let { p ->
                    val tracked = scope.track(p)
                    tracked?.isClickable == true
                } ?: false)
                if (isLikelyClickable) {
                    var score = 10
                    if (queryTokens.any { lower.contains(it) }) score += 40
                    if (lower.contains("minute") || lower.contains("second") || lower.contains("views") || lower.contains(":")) {
                        score += 20
                    }
                    // Prefer higher (earlier) results on screen
                    score += ((2000 - rect.top).coerceAtLeast(0) / 100)
                    out.add(node to score)
                }
            }
        }

        for (i in 0 until node.childCount) {
            if (out.size >= 20) return
            val child = scope.track(node.getChild(i)) ?: continue
            collectYouTubeVideoCandidates(child, scope, minTopPx, skipLabels, queryTokens, out, depth + 1)
        }
    }
}
