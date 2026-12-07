package com.example.brain

import android.os.Debug
import android.util.Log
import java.util.Locale

data class HeapMemorySnapshot(
    val javaHeapMb: Double,
    val nativeHeapMb: Double,
    val maxJavaHeapMb: Double
) {
    val totalAllocatedMb: Double
        get() = javaHeapMb + nativeHeapMb

    val isWithinBudget: Boolean
        get() = totalAllocatedMb < MemoryUsageLogger.RAM_BUDGET_MB
}

/**
 * Lightweight per-turn heap telemetry utility for AutonomousLoopManager.
 * Logs ART Java heap + Native heap after node recycling at the end of every turn
 * to verify the strict < 300 MB RAM budget on 2-3 GB RAM Android phones.
 */
object MemoryUsageLogger {
    const val TAG = "OmniMemory"
    const val RAM_BUDGET_MB = 300.0
    private const val BYTES_PER_MB = 1024.0 * 1024.0

    fun captureSnapshot(): HeapMemorySnapshot {
        val runtime = Runtime.getRuntime()
        val usedJavaBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val maxJavaBytes = runtime.maxMemory().coerceAtLeast(0L)
        val nativeBytes = runCatching { Debug.getNativeHeapAllocatedSize() }
            .getOrDefault(0L)
            .coerceAtLeast(0L)

        return HeapMemorySnapshot(
            javaHeapMb = usedJavaBytes / BYTES_PER_MB,
            nativeHeapMb = nativeBytes / BYTES_PER_MB,
            maxJavaHeapMb = maxJavaBytes / BYTES_PER_MB
        )
    }

    fun formatTurnReport(
        step: Int,
        actionLabel: String,
        retainedNodes: Int,
        snapshot: HeapMemorySnapshot
    ): String {
        val status = if (snapshot.isWithinBudget) "OK (<300MB)" else "OVER_BUDGET (>=300MB)"
        return String.format(
            Locale.US,
            "[Turn %d | %s] Java=%.1fMB Native=%.1fMB Total=%.1fMB (MaxJava=%.0fMB) | RetainedNodes=%d | %s",
            step,
            actionLabel,
            snapshot.javaHeapMb,
            snapshot.nativeHeapMb,
            snapshot.totalAllocatedMb,
            snapshot.maxJavaHeapMb,
            retainedNodes,
            status
        )
    }

    fun currentHeapUsedMb(): Int = captureSnapshot().totalAllocatedMb.toInt()

    fun logTurnHeapUsage(
        step: Int,
        actionLabel: String,
        retainedNodes: Int
    ): HeapMemorySnapshot {
        val snapshot = captureSnapshot()
        val line = formatTurnReport(step, actionLabel, retainedNodes, snapshot)
        if (snapshot.isWithinBudget) {
            Log.i(TAG, line)
        } else {
            Log.w(TAG, line)
        }
        return snapshot
    }

    fun logTurnHeapUsage(
        step: Int,
        retainedNodes: Int
    ): Int {
        return logTurnHeapUsage(step, "REACT_TURN", retainedNodes).totalAllocatedMb.toInt()
    }
}
