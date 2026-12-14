package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.saeDataStore: DataStore<Preferences> by preferencesDataStore(name = "sae_tts_prefs")

data class EngineSettings(
    val threadCount: Int = 2,
    val supertonicSteps: Int = 5,
    val preferDarkTheme: Boolean = true,
    val gptSovitsTextLang: String = "en",
    val serverAutoStart: Boolean = true,
    val serverBindAllInterfaces: Boolean = false,
    val serverModelOverride: String = "AUTO",
    val serverSpeakerId: Int = 0,
)

class SettingsStore(private val context: Context) {
    private object Keys {
        val THREAD_COUNT = intPreferencesKey("thread_count")
        val SUPERTONIC_STEPS = intPreferencesKey("supertonic_steps")
        val PREFER_DARK_THEME = booleanPreferencesKey("prefer_dark_theme")
        val GPT_SOVITS_LANG = stringPreferencesKey("gpt_sovits_lang")
        val SERVER_AUTO_START = booleanPreferencesKey("server_auto_start")
        val SERVER_BIND_ALL = booleanPreferencesKey("server_bind_all")
        val SERVER_MODEL_OVERRIDE = stringPreferencesKey("server_model_override")
        val SERVER_SPEAKER_ID = intPreferencesKey("server_speaker_id")
    }

    val settingsFlow: Flow<EngineSettings> = context.saeDataStore.data.map { prefs ->
        EngineSettings(
            threadCount = (prefs[Keys.THREAD_COUNT] ?: 2).coerceIn(1, 4),
            supertonicSteps = (prefs[Keys.SUPERTONIC_STEPS] ?: 5).coerceIn(2, 12),
            preferDarkTheme = prefs[Keys.PREFER_DARK_THEME] ?: true,
            gptSovitsTextLang = prefs[Keys.GPT_SOVITS_LANG] ?: "en",
            serverAutoStart = prefs[Keys.SERVER_AUTO_START] ?: true,
            serverBindAllInterfaces = prefs[Keys.SERVER_BIND_ALL] ?: false,
            serverModelOverride = prefs[Keys.SERVER_MODEL_OVERRIDE] ?: "AUTO",
            serverSpeakerId = (prefs[Keys.SERVER_SPEAKER_ID] ?: 0).coerceAtLeast(0),
        )
    }

    suspend fun setThreadCount(count: Int) {
        context.saeDataStore.edit { it[Keys.THREAD_COUNT] = count.coerceIn(1, 4) }
    }

    suspend fun setSupertonicSteps(steps: Int) {
        context.saeDataStore.edit { it[Keys.SUPERTONIC_STEPS] = steps.coerceIn(2, 12) }
    }

    suspend fun setPreferDarkTheme(dark: Boolean) {
        context.saeDataStore.edit { it[Keys.PREFER_DARK_THEME] = dark }
    }

    suspend fun setGptSovitsTextLang(lang: String) {
        val safe = if (lang in listOf("en", "ja", "zh")) lang else "en"
        context.saeDataStore.edit { it[Keys.GPT_SOVITS_LANG] = safe }
    }

    suspend fun setServerAutoStart(autoStart: Boolean) {
        context.saeDataStore.edit { it[Keys.SERVER_AUTO_START] = autoStart }
    }

    suspend fun setServerBindAllInterfaces(bindAll: Boolean) {
        context.saeDataStore.edit { it[Keys.SERVER_BIND_ALL] = bindAll }
    }

    suspend fun setServerModelOverride(overrideName: String) {
        context.saeDataStore.edit { it[Keys.SERVER_MODEL_OVERRIDE] = overrideName }
    }

    suspend fun setServerSpeakerId(speakerId: Int) {
        context.saeDataStore.edit { it[Keys.SERVER_SPEAKER_ID] = speakerId.coerceAtLeast(0) }
    }
}
