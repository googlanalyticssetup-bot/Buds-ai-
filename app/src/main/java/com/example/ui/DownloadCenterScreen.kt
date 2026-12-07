package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.brain.LocalModelState
import com.example.brain.LocalModelStatus
import com.example.setup.HardwareProfile
import com.example.setup.HardwareProfiler
import com.example.setup.LocalModelTier
import com.example.ui.theme.LocalOmniColors
import com.omnivoice.agent.setup.AssetDownloadState
import com.omnivoice.agent.setup.DownloadCenter
import com.omnivoice.agent.setup.DownloadCenterState
import com.omnivoice.agent.setup.DownloadStatus
import java.util.Locale

/**
 * Pure helper mapping a [DownloadStatus] + percentage to a concise, user-friendly status badge label.
 */
fun downloadStatusLabel(status: DownloadStatus, progressPercent: Int): String = when (status) {
    DownloadStatus.NOT_INSTALLED -> "Not Installed"
    DownloadStatus.QUEUED -> "Queued"
    DownloadStatus.DOWNLOADING -> "Downloading ${progressPercent.coerceIn(0, 100)}%"
    DownloadStatus.PAUSED -> "Paused (${progressPercent.coerceIn(0, 100)}%)"
    DownloadStatus.VERIFYING -> "Verifying Integrity…"
    DownloadStatus.UNPACKING -> "Unpacking Model…"
    DownloadStatus.READY -> "Installed & Ready"
    DownloadStatus.FAILED -> "Failed"
    DownloadStatus.CANCELLED -> "Cancelled"
}

/**
 * Computes combined offline setup completion fraction (`0f..1f`) across the Vosk Speech Pack
 * and Local LLM Model.
 */
fun overallDownloadProgress(state: DownloadCenterState): Float {
    val speechFraction = when (state.speechPack.status) {
        DownloadStatus.READY -> 1f
        DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED, DownloadStatus.VERIFYING, DownloadStatus.UNPACKING ->
            (state.speechPack.progressPercent.coerceIn(0, 100) / 100f)
        else -> 0f
    }
    val llmFraction = when (state.localLlm.status) {
        DownloadStatus.READY -> 1f
        DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED, DownloadStatus.VERIFYING, DownloadStatus.UNPACKING ->
            (state.localLlm.progressPercent.coerceIn(0, 100) / 100f)
        else -> 0f
    }
    return ((speechFraction + llmFraction) / 2f).coerceIn(0f, 1f)
}

/**
 * Summarizes overall Download Center readiness for header display and TalkBack announcements.
 */
fun overallReadinessSummary(state: DownloadCenterState): String {
    val readyCount = listOf(state.speechPack.status, state.localLlm.status)
        .count { it == DownloadStatus.READY }
    val activeCount = listOf(state.speechPack.status, state.localLlm.status)
        .count { it.isActiveTransfer }
    return when {
        readyCount == 2 -> "All Offline Engines Ready (2/2)"
        activeCount > 0 -> "Downloading in Background ($readyCount/2 Ready)"
        readyCount == 1 -> "1 of 2 Offline Models Ready"
        else -> "Offline Setup Required (0/2 Ready)"
    }
}

/**
 * Dedicated Download Center screen that tracks real-time background progress of downloading
 * the Vosk offline speech recognition pack and quantized Local LLM model files via Android
 * DownloadManager, with animated progress bars, status badges, byte transfer telemetry,
 * hardware quantization recommendations, and hands-free accessibility support.
 */
@Composable
fun DownloadCenterScreen(
    downloadState: DownloadCenterState,
    localModelState: LocalModelState,
    onRefresh: () -> Unit,
    onDownloadSpeechPack: () -> Unit,
    onCancelSpeechDownload: () -> Unit,
    onOpenGoogleOfflineSpeechPack: () -> Unit,
    onDownloadLocalModel: (LocalModelTier) -> Unit,
    onCancelLocalModelDownload: () -> Unit,
    onImportLocalModel: () -> Unit,
    onUnloadLocalModel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val profile = downloadState.hardwareProfile
    var selectedTier by remember(downloadState.selectedTier) {
        mutableStateOf(HardwareProfiler.enforceAllowedTier(downloadState.selectedTier))
    }

    val bothReady = downloadState.speechPack.status == DownloadStatus.READY &&
        downloadState.localLlm.status == DownloadStatus.READY
    val anyActive = downloadState.speechPack.status.isActiveTransfer ||
        downloadState.localLlm.status.isActiveTransfer

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = modifier
            .fillMaxSize()
            .testTag("download_center_screen")
    ) {
        // 1. Hero Header & Overall Background Progress Telemetry
        item {
            DownloadCenterHeroCard(
                downloadState = downloadState,
                profile = profile,
                bothReady = bothReady,
                anyActive = anyActive,
                onRefresh = onRefresh,
                onDownloadAllMissing = {
                    if (downloadState.speechPack.status != DownloadStatus.READY &&
                        !downloadState.speechPack.status.isActiveTransfer
                    ) {
                        onDownloadSpeechPack()
                    }
                    if (downloadState.localLlm.status != DownloadStatus.READY &&
                        !downloadState.localLlm.status.isActiveTransfer
                    ) {
                        onDownloadLocalModel(selectedTier)
                    }
                }
            )
        }

        // 2. Vosk Offline Speech Recognition Pack Card
        item {
            ModelDownloadTrackerCard(
                title = "Vosk Offline Speech Model",
                subtitle = "Hindi & Hinglish wake-word + offline command recognition (~42 MB ZIP)",
                icon = Icons.Filled.RecordVoiceOver,
                assetState = downloadState.speechPack,
                readySubtitleOverride = null,
                primaryDownloadLabel = if (downloadState.speechPack.status == DownloadStatus.READY) {
                    "Re-Download Speech Pack"
                } else {
                    "Download Vosk Model (~42 MB)"
                },
                primaryButtonTag = "dc_download_vosk_button",
                cancelButtonTag = "dc_cancel_vosk_button",
                progressBarTag = "dc_vosk_progress_bar",
                statusLabelTag = "dc_vosk_status_label",
                onStartDownload = onDownloadSpeechPack,
                onCancelDownload = onCancelSpeechDownload,
                extraContent = {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onOpenGoogleOfflineSpeechPack,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("dc_google_offline_speech_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.RecordVoiceOver,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.google_offline_speech_pack),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            )
        }

        // 3. Local LLM Model Card with Quantized Tier Picker
        item {
            ModelDownloadTrackerCard(
                title = "Local LLM Brain (${selectedTier.displayName})",
                subtitle = "100% offline multi-task reasoning & command splitting (${selectedTier.sizeLabel})",
                icon = Icons.Filled.Psychology,
                assetState = downloadState.localLlm,
                readySubtitleOverride = if (downloadState.localLlm.status == DownloadStatus.READY) {
                    localModelState.detail.ifBlank { downloadState.localLlm.statusDetail }
                } else {
                    null
                },
                primaryDownloadLabel = if (downloadState.localLlm.status == DownloadStatus.READY) {
                    "Re-Download ${selectedTier.sizeLabel}"
                } else {
                    "Download ${selectedTier.displayName}"
                },
                primaryButtonTag = "dc_download_llm_button",
                cancelButtonTag = "dc_cancel_llm_button",
                progressBarTag = "dc_llm_progress_bar",
                statusLabelTag = "dc_llm_status_label",
                onStartDownload = { onDownloadLocalModel(selectedTier) },
                onCancelDownload = onCancelLocalModelDownload,
                headerExtraContent = {
                    Spacer(modifier = Modifier.height(10.dp))
                    ModelTierSelectorRow(
                        selectedTier = selectedTier,
                        recommendedTier = profile?.recommendedTier ?: LocalModelTier.GEMMA_3_1B_INT4,
                        enabled = !downloadState.localLlm.status.isActiveTransfer,
                        onSelectTier = { selectedTier = it }
                    )
                },
                extraContent = {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onImportLocalModel,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("dc_import_llm_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Import .task / .bin", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }

                        if (localModelState.status == LocalModelStatus.LOADED_READY) {
                            FilledTonalButton(
                                onClick = onUnloadLocalModel,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("dc_unload_llm_button")
                            ) {
                                Text("Unload (Free RAM)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            )
        }

        // 4. Background Persistence & Accessibility Info Card
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Filled.VerifiedUser,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Background-Safe & Blind-Accessible Transfers",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Downloads run through Android DownloadManager so transfers continue even if you switch apps. Spoken progress alerts announce at 25%, 50%, 75%, and 100%, with automatic file integrity checks.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadCenterHeroCard(
    downloadState: DownloadCenterState,
    profile: HardwareProfile?,
    bothReady: Boolean,
    anyActive: Boolean,
    onRefresh: () -> Unit,
    onDownloadAllMissing: () -> Unit
) {
    val omniColors = LocalOmniColors.current
    val overallProgress by animateFloatAsState(
        targetValue = overallDownloadProgress(downloadState),
        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
        label = "overallDownloadProgress"
    )
    val overallPercent = (overallProgress * 100f).toInt().coerceIn(0, 100)

    GlassmorphicContainer(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("download_center_hero_card")
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.download_center_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = overallReadinessSummary(downloadState),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (bothReady) omniColors.readyAccent else MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("dc_overall_status_label")
                    )
                }

                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("dc_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.cd_refresh_downloads),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Overall Offline Setup Progress Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Overall Offline Readiness",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "$overallPercent%",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = if (bothReady) omniColors.readyAccent else MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { overallProgress },
                color = if (bothReady) omniColors.readyAccent else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                strokeCap = StrokeCap.Round,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .testTag("dc_overall_progress_bar")
            )

            // Hardware & Storage Profile Strip
            if (profile != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = omniColors.glassInnerCard,
                    border = BorderStroke(1.dp, omniColors.glassBorderEdge),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.Memory,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "%.1f GB RAM (%d MB free) · %d cores",
                                        profile.totalRamGb,
                                        profile.availableRamMb,
                                        profile.cpuCores
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.Storage,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = String.format(Locale.US, "%.1f GB free", profile.freeStorageMb / 1024.0),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Profile: ${profile.llmConfig.summaryLabel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (!bothReady && !anyActive) {
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onDownloadAllMissing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("dc_download_all_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Download All Missing Models in Background")
                }
            }
        }
    }
}

@Composable
private fun ModelDownloadTrackerCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    assetState: AssetDownloadState,
    readySubtitleOverride: String?,
    primaryDownloadLabel: String,
    primaryButtonTag: String,
    cancelButtonTag: String,
    progressBarTag: String,
    statusLabelTag: String,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    headerExtraContent: (@Composable () -> Unit)? = null,
    extraContent: (@Composable () -> Unit)? = null
) {
    val omniColors = LocalOmniColors.current
    val status = assetState.status
    val animatedProgress by animateFloatAsState(
        targetValue = when (status) {
            DownloadStatus.READY -> 1f
            DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED, DownloadStatus.VERIFYING, DownloadStatus.UNPACKING ->
                (assetState.progressPercent.coerceIn(0, 100) / 100f)
            else -> 0f
        },
        animationSpec = spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow),
        label = "assetProgress_$primaryButtonTag"
    )

    val (badgeBg, badgeFg, badgeIcon) = statusBadgeColors(status)
    val statusText = downloadStatusLabel(status, assetState.progressPercent)
    val bytesSummary = if (assetState.bytesDownloaded > 0L || assetState.totalBytes > 0L) {
        DownloadCenter.formatProgressMb(assetState.bytesDownloaded, assetState.totalBytes)
    } else {
        ""
    }

    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (status.isActiveTransfer || status == DownloadStatus.READY) 1.5.dp else 1.dp,
            color = when {
                status == DownloadStatus.READY -> omniColors.readyAccent.copy(alpha = 0.55f)
                status == DownloadStatus.FAILED -> MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
                status.isActiveTransfer -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                else -> MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Header Row: Icon + Title + Semantic Status Badge
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = badgeBg.copy(alpha = 0.7f),
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = badgeFg,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Live Status Pill + Bytes Readout Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = badgeBg,
                    border = BorderStroke(1.dp, badgeFg.copy(alpha = 0.3f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = badgeIcon,
                            contentDescription = null,
                            tint = badgeFg,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = badgeFg,
                            modifier = Modifier.testTag(statusLabelTag)
                        )
                    }
                }

                if (bytesSummary.isNotBlank()) {
                    Text(
                        text = bytesSummary,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Progress Bar (Always visible so progress state is immediately scannable)
            val isIndeterminate = status == DownloadStatus.QUEUED ||
                status == DownloadStatus.VERIFYING ||
                (status == DownloadStatus.UNPACKING && assetState.progressPercent <= 0)

            if (isIndeterminate) {
                LinearProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    strokeCap = StrokeCap.Round,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .testTag(progressBarTag)
                )
            } else {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    color = when (status) {
                        DownloadStatus.READY -> omniColors.readyAccent
                        DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
                        DownloadStatus.PAUSED -> omniColors.safetyAccent
                        else -> MaterialTheme.colorScheme.primary
                    },
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    strokeCap = StrokeCap.Round,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .testTag(progressBarTag)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Detailed Live Status Message
            Text(
                text = readySubtitleOverride ?: assetState.statusDetail,
                style = MaterialTheme.typography.bodySmall,
                color = if (status == DownloadStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            headerExtraContent?.invoke()

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Primary Transfer Control Buttons
            AnimatedVisibility(
                visible = status.isActiveTransfer,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                if (status != DownloadStatus.UNPACKING && status != DownloadStatus.VERIFYING) {
                    OutlinedButton(
                        onClick = onCancelDownload,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(cancelButtonTag)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Cancel,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Cancel Background Download")
                    }
                } else {
                    Text(
                        text = "Finishing local file verification and unpacking…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            if (!status.isActiveTransfer) {
                if (status == DownloadStatus.READY) {
                    FilledTonalButton(
                        onClick = onStartDownload,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(primaryButtonTag)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudDone,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(primaryDownloadLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Button(
                        onClick = onStartDownload,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(primaryButtonTag)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudDownload,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(primaryDownloadLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            extraContent?.invoke()
        }
    }
}

@Composable
private fun ModelTierSelectorRow(
    selectedTier: LocalModelTier,
    recommendedTier: LocalModelTier,
    enabled: Boolean,
    onSelectTier: (LocalModelTier) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "4 GB RAM Locked Local Models",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = "Max 384 tokens · 30 UI nodes · 60s LLM auto-unload (Vosk <45 MB & Fast-Path stay active)",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HardwareProfiler.ALLOWED_4GB_LOCKED_TIERS.forEach { tier ->
                val isSelected = tier == selectedTier
                val isRecommended = tier == recommendedTier
                val shortName = when (tier) {
                    LocalModelTier.GEMMA_3_1B_INT4 -> "Gemma-3-1B"
                    LocalModelTier.QWEN_2_5_1_5B_INT4 -> "Qwen2.5-1.5B"
                    LocalModelTier.QWEN_2_5_3B_INT4 -> "Qwen 3B"
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                    },
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = enabled) { onSelectTier(tier) }
                        .testTag("dc_tier_${tier.id}")
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = shortName,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (isRecommended) "${tier.sizeLabel} ★" else tier.sizeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun statusBadgeColors(status: DownloadStatus): Triple<Color, Color, ImageVector> {
    val omniColors = LocalOmniColors.current
    return when (status) {
        DownloadStatus.READY -> Triple(
            omniColors.readyContainer,
            omniColors.readyAccent,
            Icons.Filled.CheckCircle
        )
        DownloadStatus.DOWNLOADING -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.primary,
            Icons.Filled.Downloading
        )
        DownloadStatus.QUEUED -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Filled.Schedule
        )
        DownloadStatus.PAUSED -> Triple(
            omniColors.safetyContainer,
            omniColors.safetyAccent,
            Icons.Filled.PauseCircle
        )
        DownloadStatus.VERIFYING -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Filled.VerifiedUser
        )
        DownloadStatus.UNPACKING -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Filled.Unarchive
        )
        DownloadStatus.FAILED -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.error,
            Icons.Filled.ErrorOutline
        )
        DownloadStatus.CANCELLED, DownloadStatus.NOT_INSTALLED -> Triple(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            Icons.Filled.CloudDownload
        )
    }
}
