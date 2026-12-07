package com.example.routines

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.omniDataStore by preferencesDataStore(name = "omnivoice_datastore")

data class UserPrefsState(
    val preferredMusicApp: String = "YouTube",
    val preferredChatApp: String = "WhatsApp",
    val defaultLanguage: String = "en-IN",
    val enableDeepThinking: Boolean = false,
    val alexaHandsFreeMode: Boolean = true,
    val highContrastBlindMode: Boolean = true,
    val spokenNarrationEnabled: Boolean = true,
    val autoUnloadIdleModel: Boolean = true,
    val themeMode: String = "system"
) {
    fun asPromptContext(): String {
        return "Preferred Music App: $preferredMusicApp | Preferred Messaging App: $preferredChatApp | Language: $defaultLanguage (Hinglish/Hindi/English) | Blind-Accessible Offline Mode"
    }
}

data class Routine(
    val id: String,
    val name: String,
    val triggerType: String, // "VOICE", "BATTERY_LOW", "POWER_CONNECTED"
    val triggerPhrase: String,
    val commands: List<String>,
    val enabled: Boolean = true
)

/**
 * Low-RAM DataStore-backed storage for offline Super-Agent preferences and Bixby-style routines.
 * Zero background polling and reactive Compose Flows.
 */
class UserPreferencesRepository(private val context: Context) {

    private object Keys {
        val PREFERRED_MUSIC_APP = stringPreferencesKey("preferred_music_app")
        val PREFERRED_CHAT_APP = stringPreferencesKey("preferred_chat_app")
        val DEFAULT_LANGUAGE = stringPreferencesKey("default_language")
        val ENABLE_DEEP_THINKING = booleanPreferencesKey("enable_deep_thinking")
        val ALEXA_HANDS_FREE_MODE = booleanPreferencesKey("alexa_hands_free_mode")
        val HIGH_CONTRAST_BLIND_MODE = booleanPreferencesKey("high_contrast_blind_mode")
        val SPOKEN_NARRATION_ENABLED = booleanPreferencesKey("spoken_narration_enabled")
        val AUTO_UNLOAD_IDLE_MODEL = booleanPreferencesKey("auto_unload_idle_model")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val ROUTINES_JSON = stringPreferencesKey("routines_json")
    }

    val userPrefsFlow: Flow<UserPrefsState> = context.omniDataStore.data.map { prefs ->
        UserPrefsState(
            preferredMusicApp = prefs[Keys.PREFERRED_MUSIC_APP] ?: "YouTube",
            preferredChatApp = prefs[Keys.PREFERRED_CHAT_APP] ?: "WhatsApp",
            defaultLanguage = prefs[Keys.DEFAULT_LANGUAGE] ?: "en-IN",
            enableDeepThinking = prefs[Keys.ENABLE_DEEP_THINKING] ?: false,
            alexaHandsFreeMode = prefs[Keys.ALEXA_HANDS_FREE_MODE] ?: true,
            highContrastBlindMode = prefs[Keys.HIGH_CONTRAST_BLIND_MODE] ?: true,
            spokenNarrationEnabled = prefs[Keys.SPOKEN_NARRATION_ENABLED] ?: true,
            autoUnloadIdleModel = prefs[Keys.AUTO_UNLOAD_IDLE_MODEL] ?: true,
            themeMode = prefs[Keys.THEME_MODE] ?: "system"
        )
    }

    val routinesFlow: Flow<List<Routine>> = context.omniDataStore.data.map { prefs ->
        parseRoutinesJson(prefs[Keys.ROUTINES_JSON])
    }

    suspend fun getCurrentPrefs(): UserPrefsState = userPrefsFlow.first()

    suspend fun getRoutinesSnapshot(): List<Routine> = routinesFlow.first()

    suspend fun updatePreferredMusicApp(app: String) {
        context.omniDataStore.edit { it[Keys.PREFERRED_MUSIC_APP] = app.trim().ifEmpty { "YouTube" } }
    }

    suspend fun updatePreferredChatApp(app: String) {
        context.omniDataStore.edit { it[Keys.PREFERRED_CHAT_APP] = app.trim().ifEmpty { "WhatsApp" } }
    }

    suspend fun updateDefaultLanguage(lang: String) {
        context.omniDataStore.edit { it[Keys.DEFAULT_LANGUAGE] = lang }
    }

    suspend fun updateDeepThinking(enabled: Boolean) {
        context.omniDataStore.edit { it[Keys.ENABLE_DEEP_THINKING] = enabled }
    }

    suspend fun updateAlexaHandsFreeMode(enabled: Boolean) {
        context.omniDataStore.edit { it[Keys.ALEXA_HANDS_FREE_MODE] = enabled }
    }

    suspend fun updateHighContrastBlindMode(enabled: Boolean) {
        context.omniDataStore.edit { it[Keys.HIGH_CONTRAST_BLIND_MODE] = enabled }
    }

    suspend fun updateSpokenNarration(enabled: Boolean) {
        context.omniDataStore.edit { it[Keys.SPOKEN_NARRATION_ENABLED] = enabled }
    }

    suspend fun updateAutoUnloadIdleModel(enabled: Boolean) {
        context.omniDataStore.edit { it[Keys.AUTO_UNLOAD_IDLE_MODEL] = enabled }
    }

    suspend fun updateThemeMode(mode: String) {
        context.omniDataStore.edit { it[Keys.THEME_MODE] = mode }
    }

    suspend fun addOrUpdateRoutine(routine: Routine) {
        val current = getRoutinesSnapshot().filterNot { it.id == routine.id } + routine
        saveRoutines(current)
    }

    suspend fun deleteRoutine(id: String) {
        val current = getRoutinesSnapshot().filterNot { it.id == id }
        saveRoutines(current)
    }

    suspend fun findVoiceRoutine(spokenCommand: String): Routine? {
        val cmd = spokenCommand.lowercase().trim()
        return getRoutinesSnapshot().firstOrNull { r ->
            r.enabled &&
                r.triggerType == "VOICE" &&
                r.triggerPhrase.isNotBlank() &&
                cmd.contains(r.triggerPhrase.lowercase().trim())
        }
    }

    suspend fun findEventRoutines(triggerType: String): List<Routine> {
        return getRoutinesSnapshot().filter { it.enabled && it.triggerType == triggerType }
    }

    private suspend fun saveRoutines(routines: List<Routine>) {
        val arr = JSONArray()
        routines.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("name", r.name)
                    put("triggerType", r.triggerType)
                    put("triggerPhrase", r.triggerPhrase)
                    put("enabled", r.enabled)
                    put("commands", JSONArray(r.commands))
                }
            )
        }
        context.omniDataStore.edit { it[Keys.ROUTINES_JSON] = arr.toString() }
    }

    companion object {
        fun defaultRoutines(): List<Routine> = listOf(
            Routine(
                id = "preset_study",
                name = "Study Mode",
                triggerType = "VOICE",
                triggerPhrase = "study mode",
                commands = listOf("volume mute", "torch off")
            ),
            Routine(
                id = "preset_night",
                name = "Night Mode",
                triggerType = "VOICE",
                triggerPhrase = "night mode",
                commands = listOf("volume mute", "torch off", "alarm 6:30 subah")
            ),
            Routine(
                id = "preset_commute",
                name = "Ghar Jaa Raha Hu",
                triggerType = "VOICE",
                triggerPhrase = "ghar jaa raha hu",
                commands = listOf("wifi panel", "open maps")
            ),
            Routine(
                id = "preset_battery",
                name = "Low Battery Guard",
                triggerType = "BATTERY_LOW",
                triggerPhrase = "",
                commands = listOf("torch off", "volume down")
            )
        )

        fun parseRoutinesJson(raw: String?): List<Routine> {
            if (raw.isNullOrBlank()) return defaultRoutines()
            return try {
                val arr = JSONArray(raw)
                val list = mutableListOf<Routine>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val cmdsArr = obj.optJSONArray("commands") ?: JSONArray()
                    val cmds = (0 until cmdsArr.length()).map { cmdsArr.getString(it) }
                    list.add(
                        Routine(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            triggerType = obj.getString("triggerType"),
                            triggerPhrase = obj.optString("triggerPhrase", ""),
                            commands = cmds,
                            enabled = obj.optBoolean("enabled", true)
                        )
                    )
                }
                if (list.isEmpty()) defaultRoutines() else list
            } catch (_: Exception) {
                defaultRoutines()
            }
        }
    }
}
