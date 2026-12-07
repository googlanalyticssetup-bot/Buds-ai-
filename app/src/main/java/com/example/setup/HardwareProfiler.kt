package com.example.setup

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale

/**
 * Quantization tier selected by [HardwareProfiler] based on available device RAM and CPU cores
 * to keep on-device MediaPipe LLM inference stable without OOM or thermal throttling.
 */
enum class QuantizationLevel(
    val shortLabel: String,
    val bits: Int,
    val description: String
) {
    INT4_ULTRA_LITE(
        shortLabel = "INT4 Ultra-Lite",
        bits = 4,
        description = "4-bit aggressive quantization for 2–3.5 GB RAM or <=4-core devices."
    ),
    INT4_BALANCED(
        shortLabel = "INT4 Balanced",
        bits = 4,
        description = "4-bit balanced quantization for 4–6 GB RAM multi-core devices."
    ),
    INT8_HIGH_PRECISION(
        shortLabel = "INT8 / Q8 High-Precision",
        bits = 8,
        description = "8-bit high-accuracy quantization for 6+ GB RAM octa-core devices."
    )
}

/**
 * Runtime stability configuration object produced on startup by [HardwareProfiler]
 * that dictates the local LLM quantization level, model tier, context budget, thread count,
 * and idle-unload aggressiveness.
 */
data class LlmRuntimeConfig(
    val quantizationLevel: QuantizationLevel,
    val recommendedTier: LocalModelTier,
    val maxTokens: Int,
    val inferenceThreads: Int,
    val idleUnloadTimeoutMs: Long,
    val preferGpuDelegate: Boolean
) {
    val summaryLabel: String
        get() = "${quantizationLevel.shortLabel} · ${inferenceThreads}T · $maxTokens ctx"
}

enum class LocalModelTier(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val estimatedSizeMb: Long,
    val minValidSizeBytes: Long,
    val expectedSha256: String?,
    val fileName: String,
    val downloadUrl: String,
    val description: String
) {
    GEMMA_3_1B_INT4(
        id = "gemma3_1b_int4",
        displayName = "Gemma-3 1B INT4 (Lite)",
        sizeLabel = "~550 MB",
        estimatedSizeMb = 550L,
        minValidSizeBytes = 200L * 1024L * 1024L,
        expectedSha256 = null,
        fileName = "gemma3-1b-it-int4.task",
        downloadUrl = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.task",
        description = "Ultra-lightweight quantized brain for <=3.5 GB RAM Android phones."
    ),
    QWEN_2_5_1_5B_INT4(
        id = "qwen25_1_5b_int4",
        displayName = "Qwen-2.5 1.5B INT4 (Balanced)",
        sizeLabel = "~980 MB",
        estimatedSizeMb = 980L,
        minValidSizeBytes = 400L * 1024L * 1024L,
        expectedSha256 = null,
        fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        description = "Fast Hinglish multi-task reasoning model for 4–6 GB RAM phones."
    ),
    QWEN_2_5_3B_INT4(
        id = "qwen25_3b_int4",
        displayName = "Qwen-2.5 3B Q4 (Deep)",
        sizeLabel = "~1.9 GB",
        estimatedSizeMb = 1900L,
        minValidSizeBytes = 800L * 1024L * 1024L,
        expectedSha256 = null,
        fileName = "Qwen2.5-3B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-3B-Instruct/resolve/main/Qwen2.5-3B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        description = "Highest accuracy offline Hinglish planner for 6+ GB RAM devices."
    )
}

data class HardwareProfile(
    val totalRamGb: Double,
    val availableRamMb: Long,
    val cpuCores: Int,
    val freeStorageMb: Long,
    val isLowRamDevice: Boolean,
    val recommendedTier: LocalModelTier,
    val llmConfig: LlmRuntimeConfig
) {
    val hasEnoughStorageForSpeechPack: Boolean
        get() = freeStorageMb >= 120L

    val hasEnoughStorageForRecommendedModel: Boolean
        get() = freeStorageMb >= (recommendedTier.estimatedSizeMb + 250L)

    fun spokenSummary(): String {
        val ramFormatted = String.format(Locale.US, "%.1f", totalRamGb)
        val storageGb = String.format(Locale.US, "%.1f", freeStorageMb / 1024.0)
        return "Phone me $ramFormatted GB RAM, $cpuCores CPU cores aur $storageGb GB free storage hai. Best local AI config: ${llmConfig.quantizationLevel.shortLabel}, ${recommendedTier.displayName}."
    }
}

/**
 * Startup Hardware Profiler utility that detects total/available device RAM (`ActivityManager.MemoryInfo`),
 * physical CPU core count, and free storage (`StatFs`) to produce an [LlmRuntimeConfig] dictating
 * the safest quantization level and runtime limits for local MediaPipe LLM stability.
 */
object HardwareProfiler {
    const val LOW_RAM_THRESHOLD_GB = 3.5
    const val HIGH_RAM_THRESHOLD_GB = 6.0
    const val MIN_AVAIL_RAM_BALANCED_MB = 900L
    const val MIN_AVAIL_RAM_HIGH_PRECISION_MB = 1_800L

    private val _startupProfile = MutableStateFlow<HardwareProfile?>(null)
    val startupProfile: StateFlow<HardwareProfile?> = _startupProfile.asStateFlow()

    /**
     * Runs hardware detection once at application startup and caches the resulting [HardwareProfile]
     * and [LlmRuntimeConfig]. Subsequent calls return the cached snapshot unless [forceRefresh] is true.
     */
    fun initializeOnStartup(context: Context, forceRefresh: Boolean = false): HardwareProfile {
        val existing = _startupProfile.value
        if (existing != null && !forceRefresh) return existing
        val inspected = inspect(context)
        _startupProfile.value = inspected
        return inspected
    }

    /**
     * Returns the current [LlmRuntimeConfig], initializing on demand if not yet profiled.
     */
    fun getRuntimeConfig(context: Context): LlmRuntimeConfig {
        return (_startupProfile.value ?: initializeOnStartup(context)).llmConfig
    }

    fun recommendTier(totalRamGb: Double): LocalModelTier = when {
        totalRamGb <= LOW_RAM_THRESHOLD_GB -> LocalModelTier.GEMMA_3_1B_INT4
        totalRamGb < HIGH_RAM_THRESHOLD_GB -> LocalModelTier.QWEN_2_5_1_5B_INT4
        else -> LocalModelTier.QWEN_2_5_3B_INT4
    }

    /**
     * Pure configuration builder combining total RAM, live available RAM, and CPU core count
     * to guarantee OOM-safe quantization and thread budgeting across 2 GB to 12+ GB Android phones.
     */
    fun buildLlmRuntimeConfig(
        totalRamGb: Double,
        availableRamMb: Long,
        cpuCores: Int,
        isLowRamDevice: Boolean = totalRamGb <= LOW_RAM_THRESHOLD_GB
    ): LlmRuntimeConfig {
        val safeCores = cpuCores.coerceAtLeast(1)

        val quantization = when {
            isLowRamDevice ||
                totalRamGb <= LOW_RAM_THRESHOLD_GB ||
                availableRamMb < MIN_AVAIL_RAM_BALANCED_MB ||
                safeCores <= 4 -> QuantizationLevel.INT4_ULTRA_LITE

            totalRamGb >= HIGH_RAM_THRESHOLD_GB &&
                availableRamMb >= MIN_AVAIL_RAM_HIGH_PRECISION_MB &&
                safeCores >= 8 -> QuantizationLevel.INT8_HIGH_PRECISION

            else -> QuantizationLevel.INT4_BALANCED
        }

        val tier = when (quantization) {
            QuantizationLevel.INT4_ULTRA_LITE -> LocalModelTier.GEMMA_3_1B_INT4
            QuantizationLevel.INT4_BALANCED -> LocalModelTier.QWEN_2_5_1_5B_INT4
            QuantizationLevel.INT8_HIGH_PRECISION -> LocalModelTier.QWEN_2_5_3B_INT4
        }

        // Leave CPU headroom for Android UI, AccessibilityService, and Vosk audio capture
        val threads = when {
            safeCores <= 2 -> 1
            safeCores <= 4 -> 2
            safeCores <= 6 -> 3
            else -> 4
        }

        val maxTokens = when (quantization) {
            QuantizationLevel.INT4_ULTRA_LITE -> 256
            QuantizationLevel.INT4_BALANCED -> 512
            QuantizationLevel.INT8_HIGH_PRECISION -> 768
        }

        val idleUnloadMs = when (quantization) {
            QuantizationLevel.INT4_ULTRA_LITE -> 45_000L
            QuantizationLevel.INT4_BALANCED -> 90_000L
            QuantizationLevel.INT8_HIGH_PRECISION -> 180_000L
        }

        val preferGpu = quantization == QuantizationLevel.INT8_HIGH_PRECISION

        return LlmRuntimeConfig(
            quantizationLevel = quantization,
            recommendedTier = tier,
            maxTokens = maxTokens,
            inferenceThreads = threads,
            idleUnloadTimeoutMs = idleUnloadMs,
            preferGpuDelegate = preferGpu
        )
    }

    /**
     * Detects physical/logical CPU core count safely by checking `/sys/devices/system/cpu/cpu[0-9]+`
     * with fallback to `Runtime.getRuntime().availableProcessors()`.
     */
    fun detectCpuCores(): Int {
        val sysCpuCount = runCatching {
            val cpuDir = File("/sys/devices/system/cpu/")
            cpuDir.listFiles { file ->
                file.isDirectory && Regex("^cpu[0-9]+$").matches(file.name)
            }?.size ?: 0
        }.getOrDefault(0)

        val runtimeCores = Runtime.getRuntime().availableProcessors()
        return maxOf(sysCpuCount, runtimeCores, 1)
    }

    fun inspect(context: Context): HardwareProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalBytes = memInfo.totalMem.coerceAtLeast(1024L * 1024L * 1024L)
        val totalRamGb = totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val availableRamMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L)
        val isLowRam = am?.isLowRamDevice == true || totalRamGb <= LOW_RAM_THRESHOLD_GB
        val cpuCores = detectCpuCores()

        val storageDir = context.getExternalFilesDir("models") ?: context.filesDir
        val freeStorageMb = getFreeStorageMb(storageDir)

        val llmConfig = buildLlmRuntimeConfig(
            totalRamGb = totalRamGb,
            availableRamMb = availableRamMb,
            cpuCores = cpuCores,
            isLowRamDevice = isLowRam
        )

        val profile = HardwareProfile(
            totalRamGb = totalRamGb,
            availableRamMb = availableRamMb,
            cpuCores = cpuCores,
            freeStorageMb = freeStorageMb,
            isLowRamDevice = isLowRam,
            recommendedTier = llmConfig.recommendedTier,
            llmConfig = llmConfig
        )
        _startupProfile.value = profile
        return profile
    }

    private fun getFreeStorageMb(dir: File): Long {
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes / (1024L * 1024L)
        }.getOrDefault(0L)
    }
}
