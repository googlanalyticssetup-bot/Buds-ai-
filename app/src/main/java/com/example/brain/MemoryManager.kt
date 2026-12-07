package com.example.brain

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.service.OmniAccessibilityService
import com.example.setup.LocalModelTier
import com.omnivoice.agent.setup.DownloadCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

enum class MemoryPressureLevel {
    HEALTHY,
    MODERATE,
    CRITICAL
}

data class SystemMemorySnapshot(
    val availableRamMb: Long = 0L,
    val totalRamMb: Long = 0L,
    val lowMemoryThresholdMb: Long = 0L,
    val isLowMemoryFlag: Boolean = false,
    val appHeapMb: Int = 0,
    val pressureLevel: MemoryPressureLevel = MemoryPressureLevel.HEALTHY,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val availableRatio: Double
        get() = if (totalRamMb > 0L) availableRamMb.toDouble() / totalRamMb.toDouble() else 1.0

    val formattedSummary: String
        get() = "${availableRamMb} MB free / ${totalRamMb} MB RAM (${pressureLevel.name})"
}

data class MemoryManagerState(
    val isMonitoring: Boolean = false,
    val lastSnapshot: SystemMemorySnapshot = SystemMemorySnapshot(),
    val cleanupCount: Int = 0,
    val lastCleanupReason: String = "",
    val suggestedDownscaleTier: LocalModelTier? = null,
    val downscaleNoticeMessage: String = ""
)

/**
 * Periodic system RAM monitor using `ActivityManager.MemoryInfo` that prevents OOM crashes
 * during on-device MediaPipe LLM inference on low-RAM (2-3 GB) Android devices.
 *
 * When RAM drops into [MemoryPressureLevel.CRITICAL]:
 * 1. Triggers immediate cleanup (`LocalBrainEngine.trimMemory()` + `OmniAccessibilityService.clearNodeCache()`).
 * 2. Evaluates whether a smaller quantized [LocalModelTier] is recommended and posts a cooldown-gated
 *    Android notification + reactive UI state banner prompting cleanup or model downscaling.
 */
class MemoryManager(
    context: Context,
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onCleanupAction: (() -> Unit)? = null,
    private val onDownscaleSuggested: ((LocalModelTier?, SystemMemorySnapshot) -> Unit)? = null
) {
    companion object {
        private const val TAG = "OmniMemoryManager"
        private const val CHANNEL_ID = "omnivoice_memory_guard"
        private const val NOTIFICATION_ID = 4302
        private const val BYTES_PER_MB = 1024L * 1024L

        const val DEFAULT_CHECK_INTERVAL_MS = 15_000L
        const val CRITICAL_AVAILABLE_RAM_MB = 300L
        const val WARNING_AVAILABLE_RAM_MB = 550L
        const val CRITICAL_RATIO_THRESHOLD = 0.12
        const val WARNING_RATIO_THRESHOLD = 0.22
        const val NOTIFICATION_COOLDOWN_MS = 180_000L
        const val EXTRA_DOWNSCALE_TIER_ID = "extra_downscale_tier_id"

        @Volatile
        private var sharedInstance: MemoryManager? = null

        fun getInstance(context: Context): MemoryManager {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: MemoryManager(context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }

        /**
         * Pure classifier for system memory pressure based on `ActivityManager.MemoryInfo` metrics.
         */
        fun evaluatePressure(
            availableRamMb: Long,
            totalRamMb: Long,
            lowMemoryThresholdMb: Long,
            isLowMemoryFlag: Boolean
        ): MemoryPressureLevel {
            val ratio = if (totalRamMb > 0L) availableRamMb.toDouble() / totalRamMb.toDouble() else 1.0
            val nearSystemThreshold = lowMemoryThresholdMb > 0L && availableRamMb <= (lowMemoryThresholdMb + 64L)
            return when {
                isLowMemoryFlag ||
                    availableRamMb <= CRITICAL_AVAILABLE_RAM_MB ||
                    nearSystemThreshold ||
                    ratio <= CRITICAL_RATIO_THRESHOLD -> MemoryPressureLevel.CRITICAL

                availableRamMb <= WARNING_AVAILABLE_RAM_MB ||
                    ratio <= WARNING_RATIO_THRESHOLD -> MemoryPressureLevel.MODERATE

                else -> MemoryPressureLevel.HEALTHY
            }
        }

        /**
         * Recommends a lighter quantized [LocalModelTier] when RAM is critically low.
         * Returns `null` if the device is already using the lightest [LocalModelTier.GEMMA_3_1B_INT4].
         */
        fun recommendDownscaleTier(
            currentTier: LocalModelTier?,
            availableRamMb: Long,
            pressure: MemoryPressureLevel
        ): LocalModelTier? {
            if (pressure != MemoryPressureLevel.CRITICAL) return null
            return when (currentTier) {
                LocalModelTier.QWEN_2_5_3B_INT4 -> {
                    if (availableRamMb < 450L) LocalModelTier.GEMMA_3_1B_INT4 else LocalModelTier.QWEN_2_5_1_5B_INT4
                }
                LocalModelTier.QWEN_2_5_1_5B_INT4 -> LocalModelTier.GEMMA_3_1B_INT4
                LocalModelTier.GEMMA_3_1B_INT4, null -> null
            }
        }

        /**
         * Infers the currently installed [LocalModelTier] from its model file name or size.
         */
        fun inferTierFromModelName(fileName: String, fileSizeMb: Long = 0L): LocalModelTier? {
            val lower = fileName.lowercase(Locale.ROOT)
            return when {
                lower.isBlank() -> null
                lower.contains("3b") || fileSizeMb >= 1_500L -> LocalModelTier.QWEN_2_5_3B_INT4
                lower.contains("1.5b") || lower.contains("2b") || fileSizeMb >= 800L -> LocalModelTier.QWEN_2_5_1_5B_INT4
                lower.contains("1b") || lower.contains("0.5b") || fileSizeMb > 0L -> LocalModelTier.GEMMA_3_1B_INT4
                else -> null
            }
        }
    }

    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(MemoryManagerState())
    val state: StateFlow<MemoryManagerState> = _state.asStateFlow()

    private val activeClients = AtomicInteger(0)
    private var monitorJob: Job? = null
    @Volatile
    private var lastNotificationMs: Long = 0L

    /**
     * Starts periodic RAM monitoring. Reference-counted so multiple lifecycle owners
     * (e.g., AccessibilityService + MainViewModel) can safely share one lightweight loop.
     */
    fun startMonitoring() {
        activeClients.incrementAndGet()
        if (monitorJob?.isActive == true) return
        ensureNotificationChannel()
        _state.update { it.copy(isMonitoring = true) }

        monitorJob = scope.launch {
            while (isActive) {
                checkMemoryNow()
                delay(checkIntervalMs)
            }
        }
    }

    /**
     * Releases one monitoring client; cancels the periodic coroutine when no active clients remain.
     */
    fun stopMonitoring() {
        val remaining = activeClients.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            monitorJob?.cancel()
            monitorJob = null
            _state.update { it.copy(isMonitoring = false) }
        }
    }

    /**
     * Dismisses the in-app low-RAM downscale banner after the user acknowledges or switches models.
     */
    fun clearDownscaleNotice() {
        _state.update {
            it.copy(
                suggestedDownscaleTier = null,
                downscaleNoticeMessage = ""
            )
        }
    }

    /**
     * Immediately inspects `ActivityManager.MemoryInfo`, updates reactive telemetry,
     * and triggers emergency cleanup + notification if RAM is critically low.
     */
    fun checkMemoryNow(): SystemMemorySnapshot {
        val snapshot = readSystemMemoryInfo()
        val installedModel = DownloadCenter.getInstalledLocalModelFile(appContext)
        val currentTier = installedModel?.let {
            inferTierFromModelName(it.name, it.length() / BYTES_PER_MB)
        }
        val downscaleTier = recommendDownscaleTier(
            currentTier = currentTier,
            availableRamMb = snapshot.availableRamMb,
            pressure = snapshot.pressureLevel
        )

        if (snapshot.pressureLevel == MemoryPressureLevel.CRITICAL) {
            handleCriticalMemoryPressure(snapshot, downscaleTier)
        } else {
            _state.update { current ->
                current.copy(
                    lastSnapshot = snapshot,
                    // Clear stale critical alert once RAM recovers cleanly to HEALTHY
                    suggestedDownscaleTier = if (snapshot.pressureLevel == MemoryPressureLevel.HEALTHY) null else current.suggestedDownscaleTier,
                    downscaleNoticeMessage = if (snapshot.pressureLevel == MemoryPressureLevel.HEALTHY) "" else current.downscaleNoticeMessage
                )
            }
        }
        return snapshot
    }

    /**
     * Fast pre-inference gate called right before loading a local LLM model.
     * Returns `true` if there is enough available RAM to safely attempt inference.
     */
    fun canSafelyRunLlmInference(): Boolean {
        val snapshot = checkMemoryNow()
        return snapshot.pressureLevel != MemoryPressureLevel.CRITICAL
    }

    private fun readSystemMemoryInfo(): SystemMemorySnapshot {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val availMb = (memInfo.availMem / BYTES_PER_MB).coerceAtLeast(0L)
        val totalMb = (memInfo.totalMem / BYTES_PER_MB).coerceAtLeast(1L)
        val thresholdMb = (memInfo.threshold / BYTES_PER_MB).coerceAtLeast(0L)
        val appHeapMb = MemoryUsageLogger.currentHeapUsedMb()

        val pressure = evaluatePressure(
            availableRamMb = availMb,
            totalRamMb = totalMb,
            lowMemoryThresholdMb = thresholdMb,
            isLowMemoryFlag = memInfo.lowMemory
        )

        return SystemMemorySnapshot(
            availableRamMb = availMb,
            totalRamMb = totalMb,
            lowMemoryThresholdMb = thresholdMb,
            isLowMemoryFlag = memInfo.lowMemory,
            appHeapMb = appHeapMb,
            pressureLevel = pressure,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun handleCriticalMemoryPressure(
        snapshot: SystemMemorySnapshot,
        downscaleTier: LocalModelTier?
    ) {
        Log.w(TAG, "Critical RAM pressure detected: ${snapshot.formattedSummary}. Triggering cleanup.")

        // 1. Free Accessibility node references and unload MediaPipe LLM weights immediately
        runCatching { OmniAccessibilityService.instance?.clearNodeCache() }
        runCatching { LocalBrainEngine.trimMemory() }
        onCleanupAction?.invoke()

        val noticeText = if (downscaleTier != null) {
            "RAM critically low (${snapshot.availableRamMb} MB free). Local AI model unloaded (Vosk <45 MB & Fast-Path stay active) — switch to ${downscaleTier.displayName} (${downscaleTier.sizeLabel})."
        } else {
            "RAM critically low (${snapshot.availableRamMb} MB free). Local AI model unloaded to prevent OOM; Vosk wake-word (<45 MB) & Local Fast-Path remain active."
        }

        _state.update { current ->
            current.copy(
                lastSnapshot = snapshot,
                cleanupCount = current.cleanupCount + 1,
                lastCleanupReason = noticeText,
                suggestedDownscaleTier = downscaleTier,
                downscaleNoticeMessage = noticeText
            )
        }

        onDownscaleSuggested?.invoke(downscaleTier, snapshot)
        postLowRamNotificationIfAllowed(snapshot, downscaleTier, noticeText)
    }

    private fun postLowRamNotificationIfAllowed(
        snapshot: SystemMemorySnapshot,
        downscaleTier: LocalModelTier?,
        message: String
    ) {
        val now = System.currentTimeMillis()
        if (now - lastNotificationMs < NOTIFICATION_COOLDOWN_MS) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        ensureNotificationChannel()
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (downscaleTier != null) {
                putExtra(EXTRA_DOWNSCALE_TIER_ID, downscaleTier.id)
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            4302,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (downscaleTier != null) {
            "Low RAM (${snapshot.availableRamMb} MB) — Downscale AI Model"
        } else {
            "Low RAM Cleanup Triggered (${snapshot.availableRamMb} MB free)"
        }

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            nm.notify(NOTIFICATION_ID, notification)
            lastNotificationMs = now
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "OmniVoice Memory Guard",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when RAM is critically low during Local LLM inference and suggests model downscaling."
                }
                nm.createNotificationChannel(channel)
            }
        }
    }
}
