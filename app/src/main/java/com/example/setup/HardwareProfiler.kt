package com.example.setup

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import java.io.File
import java.util.Locale

enum class LocalModelTier(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val estimatedSizeMb: Long,
    val fileName: String,
    val downloadUrl: String,
    val description: String
) {
    GEMMA_3_1B_INT4(
        id = "gemma3_1b_int4",
        displayName = "Gemma-3 1B INT4 (Lite)",
        sizeLabel = "~550 MB",
        estimatedSizeMb = 550L,
        fileName = "gemma3-1b-it-int4.task",
        downloadUrl = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.task",
        description = "Ultra-lightweight quantized brain optimized for 2–3.5 GB RAM Android phones."
    ),
    GEMMA_2_2B_INT4(
        id = "gemma2_2b_int4",
        displayName = "Gemma-2 2B / Qwen-2.5 3B INT4 (Deep)",
        sizeLabel = "~1.35 GB",
        estimatedSizeMb = 1350L,
        fileName = "gemma2-2b-it-gpu-int4.bin",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        description = "Higher-reasoning quantized brain for 4+ GB RAM Android phones."
    )
}

data class HardwareProfile(
    val totalRamGb: Double,
    val availableRamMb: Long,
    val freeStorageMb: Long,
    val isLowRamDevice: Boolean,
    val recommendedTier: LocalModelTier
) {
    val hasEnoughStorageForSpeechPack: Boolean
        get() = freeStorageMb >= 120L

    val hasEnoughStorageForRecommendedModel: Boolean
        get() = freeStorageMb >= (recommendedTier.estimatedSizeMb + 250L)

    fun spokenSummary(): String {
        val ramFormatted = String.format(Locale.US, "%.1f", totalRamGb)
        val storageGb = String.format(Locale.US, "%.1f", freeStorageMb / 1024.0)
        return "Phone me $ramFormatted GB RAM aur $storageGb GB free storage hai. Best local AI model: ${recommendedTier.displayName}."
    }
}

/**
 * Profiles device RAM (ActivityManager.MemoryInfo) and internal/external free storage (StatFs)
 * so OmniVoice auto-selects the safest quantized local LLM without causing OOM kills on 2-3 GB RAM phones.
 */
object HardwareProfiler {
    const val LOW_RAM_THRESHOLD_GB = 3.5

    fun recommendTier(totalRamGb: Double): LocalModelTier {
        return if (totalRamGb <= LOW_RAM_THRESHOLD_GB) {
            LocalModelTier.GEMMA_3_1B_INT4
        } else {
            LocalModelTier.GEMMA_2_2B_INT4
        }
    }

    fun inspect(context: Context): HardwareProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalBytes = memInfo.totalMem.coerceAtLeast(1024L * 1024L * 1024L)
        val totalRamGb = totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val availableRamMb = memInfo.availMem / (1024L * 1024L)
        val isLowRam = am?.isLowRamDevice == true || totalRamGb <= LOW_RAM_THRESHOLD_GB

        val storageDir = context.getExternalFilesDir("models") ?: context.filesDir
        val freeStorageMb = getFreeStorageMb(storageDir)

        return HardwareProfile(
            totalRamGb = totalRamGb,
            availableRamMb = availableRamMb,
            freeStorageMb = freeStorageMb,
            isLowRamDevice = isLowRam,
            recommendedTier = recommendTier(totalRamGb)
        )
    }

    private fun getFreeStorageMb(dir: File): Long {
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes / (1024L * 1024L)
        }.getOrDefault(0L)
    }
}
