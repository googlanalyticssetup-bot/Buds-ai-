package com.example.service

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.IdentityHashMap

/**
 * Pure-Kotlin identity-tracked resource scope that guarantees every tracked handle
 * is disposed/recycled exactly once when the scope exits (normal return or exception),
 * unless ownership was explicitly detached to a bounded cache.
 */
class ScopedResourceTracker<T : Any>(
    private val onRelease: (T) -> Unit
) : AutoCloseable {
    private val tracked = IdentityHashMap<T, Boolean>()

    fun <R : T> track(resource: R?): R? {
        if (resource != null) {
            tracked[resource] = java.lang.Boolean.TRUE
        }
        return resource
    }

    fun detach(resource: T?) {
        if (resource != null) {
            tracked.remove(resource)
        }
    }

    val trackedCount: Int
        get() = tracked.size

    override fun close() {
        val snapshot = tracked.keys.toList()
        tracked.clear()
        for (item in snapshot) {
            runCatching { onRelease(item) }
        }
    }
}

/**
 * Android Accessibility-specific AutoCloseable scope that tracks and safely recycles
 * all transient AccessibilityNodeInfo and AccessibilityWindowInfo instances acquired
 * during a single UI inspection or finger-action call.
 *
 * On Android 10-12 (API 29-32), explicitly calls recycle() so binder/pool memory is
 * immediately returned. On Android 13+ (API 33+), recycle() is a framework no-op, so
 * clearing all strong references lets ART GC reclaim every object immediately.
 */
class AccessibilityNodeScope : AutoCloseable {
    private val nodes = ScopedResourceTracker<AccessibilityNodeInfo> { safeRecycleNode(it) }
    private val windows = ScopedResourceTracker<AccessibilityWindowInfo> { safeRecycleWindow(it) }

    fun track(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? = nodes.track(node)

    fun trackAll(list: List<AccessibilityNodeInfo>?): List<AccessibilityNodeInfo> {
        if (list == null) return emptyList()
        list.forEach { nodes.track(it) }
        return list
    }

    fun trackWindow(window: AccessibilityWindowInfo?): AccessibilityWindowInfo? = windows.track(window)

    fun detach(node: AccessibilityNodeInfo?) = nodes.detach(node)

    override fun close() {
        nodes.close()
        windows.close()
    }

    companion object {
        fun safeRecycleNode(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
        }

        fun safeRecycleWindow(window: AccessibilityWindowInfo?) {
            if (window == null) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { window.recycle() }
            }
        }

        fun copyNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                AccessibilityNodeInfo(node)
            } else {
                @Suppress("DEPRECATION")
                AccessibilityNodeInfo.obtain(node)
            }
        }
    }
}
