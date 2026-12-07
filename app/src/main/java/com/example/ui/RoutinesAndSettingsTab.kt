package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.OfflineBolt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.routines.Routine
import com.example.routines.UserPrefsState
import com.example.ui.theme.AppThemeMode

@Composable
fun RoutinesAndSettingsTab(
    prefs: UserPrefsState,
    routines: List<Routine>,
    onToggleRoutine: (Routine, Boolean) -> Unit,
    onAddRoutine: (name: String, phrase: String, commands: List<String>) -> Unit,
    onDeleteRoutine: (String) -> Unit,
    onRunRoutineNow: (Routine) -> Unit,
    onPreferredChatAppChange: (String) -> Unit,
    onPreferredMusicAppChange: (String) -> Unit,
    onLanguageChange: (String) -> Unit,
    onThemeModeChange: (AppThemeMode) -> Unit,
    onToggleAlexaHandsFree: (Boolean) -> Unit,
    onToggleHighContrast: (Boolean) -> Unit,
    onToggleSpokenNarration: (Boolean) -> Unit,
    onToggleAutoUnloadModel: (Boolean) -> Unit,
    onToggleDeepThinking: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Routines Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Bixby-Style Routines",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Instant offline multi-action voice shortcuts",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(
                    onClick = { showCreateDialog = true },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("add_routine_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.cd_add_routine),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("New")
                }
            }
        }

        // 2. Routine Cards
        items(routines, key = { it.id }) { routine ->
            RoutineCard(
                routine = routine,
                onToggle = { onToggleRoutine(routine, it) },
                onRunNow = { onRunRoutineNow(routine) },
                onDelete = if (routine.id.startsWith("custom_")) {
                    { onDeleteRoutine(routine.id) }
                } else {
                    null
                }
            )
        }

        // 3. Offline Local AI & Blind Accessibility Preferences
        item {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Local AI & Blind Accessibility",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        item {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Default Speech Language",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = prefs.defaultLanguage == "en-IN",
                            onClick = { onLanguageChange("en-IN") },
                            label = { Text("Hinglish (en-IN)") },
                            modifier = Modifier.testTag("lang_chip_hinglish")
                        )
                        FilterChip(
                            selected = prefs.defaultLanguage == "hi-IN",
                            onClick = { onLanguageChange("hi-IN") },
                            label = { Text("Hindi (hi-IN)") },
                            modifier = Modifier.testTag("lang_chip_hindi")
                        )
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                    Text(
                        text = "Appearance & Glass Overlay Theme",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val activeThemeMode = AppThemeMode.fromKey(prefs.themeMode)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = activeThemeMode == mode,
                                onClick = { onThemeModeChange(mode) },
                                label = { Text(mode.label) },
                                modifier = Modifier.testTag("theme_chip_${mode.storageKey}")
                            )
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                    PreferenceToggleRow(
                        icon = Icons.Filled.Hearing,
                        title = "Alexa Hands-Free Eyes-Free Mode",
                        subtitle = "Haptic buzz cues & spoken Safety Gate prompts",
                        checked = prefs.alexaHandsFreeMode,
                        testTag = "toggle_alexa_hands_free",
                        onCheckedChange = onToggleAlexaHandsFree
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

                    PreferenceToggleRow(
                        icon = Icons.Filled.RecordVoiceOver,
                        title = "Spoken Queue Narration",
                        subtitle = "Announce progress between chained tasks (never breaks music)",
                        checked = prefs.spokenNarrationEnabled,
                        testTag = "toggle_spoken_narration",
                        onCheckedChange = onToggleSpokenNarration
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

                    PreferenceToggleRow(
                        icon = Icons.Filled.AccessibilityNew,
                        title = "High-Contrast TalkBack Mode",
                        subtitle = "Merged screen-reader cards & >=52dp accessible controls",
                        checked = prefs.highContrastBlindMode,
                        testTag = "toggle_high_contrast",
                        onCheckedChange = onToggleHighContrast
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

                    PreferenceToggleRow(
                        icon = Icons.Filled.Memory,
                        title = "Auto-Unload Local AI After 60s Idle",
                        subtitle = "Unloads LLM after 60s idle; Vosk wake-word (<45 MB) & Local Fast-Path stay active",
                        checked = prefs.autoUnloadIdleModel,
                        testTag = "toggle_auto_unload_model",
                        onCheckedChange = onToggleAutoUnloadModel
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

                    PreferenceToggleRow(
                        icon = Icons.Filled.Psychology,
                        title = "Local Deep Thinking (Up to 384 Tokens)",
                        subtitle = "Uses full 384-token budget & 30-node UI map for complex multi-app plans",
                        checked = prefs.enableDeepThinking,
                        testTag = "toggle_deep_thinking",
                        onCheckedChange = onToggleDeepThinking
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                    Text(
                        text = "Preferred Messaging App",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("WhatsApp", "Telegram", "Messages").forEach { app ->
                            FilterChip(
                                selected = prefs.preferredChatApp.equals(app, ignoreCase = true),
                                onClick = { onPreferredChatAppChange(app) },
                                label = { Text(app) }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "Preferred Music App",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("YouTube", "Spotify", "YT Music").forEach { app ->
                            FilterChip(
                                selected = prefs.preferredMusicApp.equals(app, ignoreCase = true),
                                onClick = { onPreferredMusicAppChange(app) },
                                label = { Text(app) }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.OfflineBolt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "100% Offline Local AI Engine (MediaPipe LlmInference + Vosk STT · Zero Cloud API Keys).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateRoutineDialog(
            onDismiss = { showCreateDialog = false },
            onSave = { name, phrase, cmds ->
                onAddRoutine(name, phrase, cmds)
                showCreateDialog = false
            }
        )
    }
}

@Composable
private fun RoutineCard(
    routine: Routine,
    onToggle: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onDelete: (() -> Unit)?
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = routine.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (routine.triggerType == "VOICE") {
                            "Voice trigger: \"${routine.triggerPhrase}\""
                        } else {
                            "Auto event: ${routine.triggerType}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Switch(
                    checked = routine.enabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag("routine_switch_${routine.id}")
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Actions: ${routine.commands.joinToString("  →  ")}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onRunNow,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("routine_run_${routine.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Run Now")
                }

                if (onDelete != null) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Filled.DeleteOutline,
                            contentDescription = "Delete routine",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreferenceToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun CreateRoutineDialog(
    onDismiss: () -> Unit,
    onSave: (name: String, phrase: String, commands: List<String>) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var phrase by remember { mutableStateOf("") }
    var commandsRaw by remember { mutableStateOf("volume mute, torch off") }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Voice Routine") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; errorText = null },
                    label = { Text("Routine Name") },
                    placeholder = { Text("e.g. Office Mode") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = phrase,
                    onValueChange = { phrase = it; errorText = null },
                    label = { Text("Voice Trigger Phrase") },
                    placeholder = { Text("e.g. office mode") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = commandsRaw,
                    onValueChange = { commandsRaw = it; errorText = null },
                    label = { Text("Commands (comma separated)") },
                    placeholder = { Text("volume mute, wifi panel, open maps") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (errorText != null) {
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cmds = commandsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (name.isBlank() || phrase.isBlank() || cmds.isEmpty()) {
                        errorText = "Please enter a name, trigger phrase, and at least one command."
                    } else {
                        onSave(name, phrase, cmds)
                    }
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
