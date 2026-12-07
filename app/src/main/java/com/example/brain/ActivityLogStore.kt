package com.example.brain

import com.example.actions.ExecutionTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CommandTrace(
    val id: Long = System.nanoTime(),
    val timeLabel: String,
    val command: String,
    val tier: ExecutionTier,
    val response: String,
    val latencyMs: Long,
    val stepCount: Int = 0,
    val isError: Boolean = false
)

/**
 * Ultra-lightweight in-memory activity trace ring buffer (max 40 entries) shared
 * between the translucent Voice Overlay and the Main Control Center Activity tab.
 */
object ActivityLogStore {
    private const val MAX_ENTRIES = 40
    private val _entries = MutableStateFlow<List<CommandTrace>>(emptyList())
    val entries: StateFlow<List<CommandTrace>> = _entries.asStateFlow()

    fun record(
        command: String,
        tier: ExecutionTier,
        response: String,
        latencyMs: Long,
        stepCount: Int = 0,
        isError: Boolean = false
    ) {
        val formatter = SimpleDateFormat("hh:mm:ss a", Locale.getDefault())
        val entry = CommandTrace(
            timeLabel = formatter.format(Date()),
            command = command,
            tier = tier,
            response = response,
            latencyMs = latencyMs.coerceAtLeast(1L),
            stepCount = stepCount,
            isError = isError
        )
        _entries.update { current ->
            (listOf(entry) + current).take(MAX_ENTRIES)
        }
    }

    fun clear() {
        _entries.value = emptyList()
    }
}
