package com.eva.ai.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.evaDataStore by preferencesDataStore("eva_settings")

const val DEFAULT_MODEL = "gemini-4-hydrogen"
const val DEFAULT_LOCAL_ENDPOINT = "http://127.0.0.1:11434"
const val DEFAULT_LOCAL_MODEL = "llama3.2"

data class Settings(
    val model: String = DEFAULT_MODEL,
    val userName: String = "",
    val onboarded: Boolean = false,
    /** "auto" = detect from speech; otherwise a BCP-47 hint such as hi-IN. */
    val langHint: String = "auto",
    val grounding: Boolean = false,
    val wakeWord: Boolean = false,
    val speakReplies: Boolean = true,
    /** Use an on-device / LAN Ollama or llama.cpp server instead of Gemini (also used automatically when no Gemini key is set). */
    val localLlmEnabled: Boolean = false,
    val localLlmEndpoint: String = DEFAULT_LOCAL_ENDPOINT,
    val localLlmModel: String = DEFAULT_LOCAL_MODEL,
    /** Floating EVA orb drawn over other apps (needs the "Display over other apps" permission). */
    val overlayEnabled: Boolean = false
)

class SettingsStore(private val ctx: Context) {
    private object K {
        val MODEL = stringPreferencesKey("model")
        val NAME = stringPreferencesKey("name")
        val ONBOARDED = booleanPreferencesKey("onboarded")
        val LANG = stringPreferencesKey("lang_hint")
        val GROUND = booleanPreferencesKey("grounding")
        val WAKE = booleanPreferencesKey("wake")
        val SPEAK = booleanPreferencesKey("speak")
        val LOCAL_ON = booleanPreferencesKey("local_llm_on")
        val LOCAL_URL = stringPreferencesKey("local_llm_url")
        val LOCAL_MODEL = stringPreferencesKey("local_llm_model")
        val OVERLAY = booleanPreferencesKey("overlay_on")
    }

    val flow: Flow<Settings> = ctx.evaDataStore.data.map { p ->
        val d = Settings()
        Settings(
            model = p[K.MODEL] ?: d.model,
            userName = p[K.NAME] ?: d.userName,
            onboarded = p[K.ONBOARDED] ?: d.onboarded,
            langHint = p[K.LANG] ?: d.langHint,
            grounding = p[K.GROUND] ?: d.grounding,
            wakeWord = p[K.WAKE] ?: d.wakeWord,
            speakReplies = p[K.SPEAK] ?: d.speakReplies,
            localLlmEnabled = p[K.LOCAL_ON] ?: d.localLlmEnabled,
            localLlmEndpoint = p[K.LOCAL_URL] ?: d.localLlmEndpoint,
            localLlmModel = p[K.LOCAL_MODEL] ?: d.localLlmModel,
            overlayEnabled = p[K.OVERLAY] ?: d.overlayEnabled
        )
    }

    suspend fun setModel(v: String) = ctx.evaDataStore.edit { it[K.MODEL] = v.trim().lowercase() }
    suspend fun setProfile(name: String) = ctx.evaDataStore.edit { it[K.NAME] = name.trim(); it[K.ONBOARDED] = true }
    suspend fun setLangHint(v: String) = ctx.evaDataStore.edit { it[K.LANG] = v }
    suspend fun setGrounding(v: Boolean) = ctx.evaDataStore.edit { it[K.GROUND] = v }
    suspend fun setWake(v: Boolean) = ctx.evaDataStore.edit { it[K.WAKE] = v }
    suspend fun setSpeak(v: Boolean) = ctx.evaDataStore.edit { it[K.SPEAK] = v }
    suspend fun setLocalLlmEnabled(v: Boolean) = ctx.evaDataStore.edit { it[K.LOCAL_ON] = v }
    suspend fun setLocalLlm(endpoint: String, model: String) = ctx.evaDataStore.edit {
        it[K.LOCAL_URL] = endpoint.trim().ifEmpty { DEFAULT_LOCAL_ENDPOINT }
        it[K.LOCAL_MODEL] = model.trim().ifEmpty { DEFAULT_LOCAL_MODEL }
    }
    suspend fun setOverlay(v: Boolean) = ctx.evaDataStore.edit { it[K.OVERLAY] = v }
}
