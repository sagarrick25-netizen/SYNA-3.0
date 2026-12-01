package com.syna.assistant.bridge

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Persistent configuration store for SYNA 3.0 onboarding, API keys, and engine preferences.
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("syna_3_settings", Context.MODE_PRIVATE)

    var userName: String
        get() = prefs.getString("user_name", "") ?: ""
        set(value) = prefs.edit().putString("user_name", value.trim()).apply()

    var isOnboarded: Boolean
        get() = prefs.getBoolean("is_onboarded", false)
        set(value) = prefs.edit().putBoolean("is_onboarded", value).apply()

    var llmProvider: String
        get() = prefs.getString("llm_provider", "gemini") ?: "gemini"
        set(value) = prefs.edit().putString("llm_provider", value.trim().lowercase()).apply()

    var llmApiKey: String
        get() = prefs.getString("llm_api_key", "") ?: ""
        set(value) = prefs.edit().putString("llm_api_key", value.trim()).apply()

    var llmModel: String
        get() = prefs.getString("llm_model", "") ?: ""
        set(value) = prefs.edit().putString("llm_model", value.trim()).apply()

    var memoryProvider: String
        get() = prefs.getString("memory_provider", "local") ?: "local"
        set(value) = prefs.edit().putString("memory_provider", value.trim().lowercase()).apply()

    var memoryApiKey: String
        get() = prefs.getString("memory_api_key", "") ?: ""
        set(value) = prefs.edit().putString("memory_api_key", value.trim()).apply()

    var memoryEndpoint: String
        get() = prefs.getString("memory_endpoint", "") ?: ""
        set(value) = prefs.edit().putString("memory_endpoint", value.trim()).apply()

    var voiceApiKey: String
        get() = prefs.getString("voice_api_key", "") ?: ""
        set(value) = prefs.edit().putString("voice_api_key", value.trim()).apply()

    var voiceLanguage: String
        get() = prefs.getString("voice_language", "hi-IN") ?: "hi-IN"
        set(value) = prefs.edit().putString("voice_language", value.trim()).apply()

    var autoSpeak: Boolean
        get() = prefs.getBoolean("auto_speak", true)
        set(value) = prefs.edit().putBoolean("auto_speak", value).apply()

    fun effectiveModel(): String {
        if (llmModel.isNotBlank()) return llmModel
        return when (llmProvider) {
            "openai" -> "gpt-4o-mini"
            "groq" -> "llama-3.3-70b-versatile"
            "openrouter" -> "google/gemini-2.0-flash-001"
            else -> "gemini-2.0-flash"
        }
    }

    fun hasRequiredKeys(): Boolean = llmApiKey.isNotBlank()

    fun toJson(): JSONObject = JSONObject().apply {
        put("userName", userName)
        put("isOnboarded", isOnboarded)
        put("llmProvider", llmProvider)
        put("llmApiKey", llmApiKey)
        put("llmModel", llmModel)
        put("memoryProvider", memoryProvider)
        put("memoryApiKey", memoryApiKey)
        put("memoryEndpoint", memoryEndpoint)
        put("voiceApiKey", voiceApiKey)
        put("voiceLanguage", voiceLanguage)
        put("autoSpeak", autoSpeak)
    }

    fun updateFromJson(json: JSONObject) {
        if (json.has("userName")) userName = json.optString("userName", userName)
        if (json.has("isOnboarded")) isOnboarded = json.optBoolean("isOnboarded", isOnboarded)
        if (json.has("llmProvider")) llmProvider = json.optString("llmProvider", llmProvider)
        if (json.has("llmApiKey")) llmApiKey = json.optString("llmApiKey", llmApiKey)
        if (json.has("llmModel")) llmModel = json.optString("llmModel", llmModel)
        if (json.has("memoryProvider")) memoryProvider = json.optString("memoryProvider", memoryProvider)
        if (json.has("memoryApiKey")) memoryApiKey = json.optString("memoryApiKey", memoryApiKey)
        if (json.has("memoryEndpoint")) memoryEndpoint = json.optString("memoryEndpoint", memoryEndpoint)
        if (json.has("voiceApiKey")) voiceApiKey = json.optString("voiceApiKey", voiceApiKey)
        if (json.has("voiceLanguage")) voiceLanguage = json.optString("voiceLanguage", voiceLanguage)
        if (json.has("autoSpeak")) autoSpeak = json.optBoolean("autoSpeak", autoSpeak)
    }
}
