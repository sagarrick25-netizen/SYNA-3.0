package com.syna.assistant.bridge

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.security.SecureStorage
import org.json.JSONObject

/**
 * Persistent configuration store for SYNA 3.1 with Android Keystore-backed secret storage.
 * Raw API keys are never serialized to JavaScript; only masked status is exposed.
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("syna_3_settings", Context.MODE_PRIVATE)

    val secureStorage = SecureStorage(context)

    init {
        secureStorage.migrateFromPlainPrefs(
            prefs,
            listOf("llm_api_key", "memory_api_key", "voice_api_key")
        )
    }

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
        get() = secureStorage.getSecret("llm_api_key")
        set(value) = secureStorage.putSecret("llm_api_key", value)

    var llmModel: String
        get() = prefs.getString("llm_model", "") ?: ""
        set(value) = prefs.edit().putString("llm_model", value.trim()).apply()

    var fallbackProvidersEnabled: Boolean
        get() = prefs.getBoolean("fallback_providers_enabled", true)
        set(value) = prefs.edit().putBoolean("fallback_providers_enabled", value).apply()

    var maxOutputTokens: Int
        get() = prefs.getInt("max_output_tokens", 1024).coerceIn(256, 8192)
        set(value) = prefs.edit().putInt("max_output_tokens", value.coerceIn(256, 8192)).apply()

    var memoryProvider: String
        get() = prefs.getString("memory_provider", "local") ?: "local"
        set(value) = prefs.edit().putString("memory_provider", value.trim().lowercase()).apply()

    var memoryApiKey: String
        get() = secureStorage.getSecret("memory_api_key")
        set(value) = secureStorage.putSecret("memory_api_key", value)

    var memoryEndpoint: String
        get() = prefs.getString("memory_endpoint", "") ?: ""
        set(value) = prefs.edit().putString("memory_endpoint", value.trim()).apply()

    var voiceApiKey: String
        get() = secureStorage.getSecret("voice_api_key")
        set(value) = secureStorage.putSecret("voice_api_key", value)

    var voiceLanguage: String
        get() = prefs.getString("voice_language", "hi-IN") ?: "hi-IN"
        set(value) = prefs.edit().putString("voice_language", value.trim()).apply()

    var preferredLanguage: String
        get() = prefs.getString("preferred_language", "hinglish") ?: "hinglish"
        set(value) = prefs.edit().putString("preferred_language", value.trim().lowercase()).apply()

    var autoSpeak: Boolean
        get() = prefs.getBoolean("auto_speak", true)
        set(value) = prefs.edit().putBoolean("auto_speak", value).apply()

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean("wake_word_enabled", false)
        set(value) = prefs.edit().putBoolean("wake_word_enabled", value).apply()

    var reducedMotion: Boolean
        get() = prefs.getBoolean("reduced_motion", false)
        set(value) = prefs.edit().putBoolean("reduced_motion", value).apply()

    var soundEffects: Boolean
        get() = prefs.getBoolean("sound_effects", true)
        set(value) = prefs.edit().putBoolean("sound_effects", value).apply()

    var vibrationFeedback: Boolean
        get() = prefs.getBoolean("vibration_feedback", true)
        set(value) = prefs.edit().putBoolean("vibration_feedback", value).apply()

    var behaviorMode: String
        get() = prefs.getString("behavior_mode", "recommend") ?: "recommend"
        set(value) = prefs.edit().putString("behavior_mode", value.trim().lowercase()).apply()

    var quietHoursStart: Int
        get() = prefs.getInt("quiet_hours_start", 23).coerceIn(0, 23)
        set(value) = prefs.edit().putInt("quiet_hours_start", value.coerceIn(0, 23)).apply()

    var quietHoursEnd: Int
        get() = prefs.getInt("quiet_hours_end", 7).coerceIn(0, 23)
        set(value) = prefs.edit().putInt("quiet_hours_end", value.coerceIn(0, 23)).apply()

    fun effectiveModel(): String {
        if (llmModel.isNotBlank()) return llmModel
        return defaultModelForProvider(llmProvider)
    }

    fun defaultModelForProvider(provider: String): String = when (provider.lowercase()) {
        "openai" -> "gpt-4o-mini"
        "groq" -> "llama-3.3-70b-versatile"
        "openrouter" -> "google/gemini-2.0-flash-001"
        else -> "gemini-2.0-flash"
    }

    fun getModelSuggestions(provider: String): List<String> = when (provider.lowercase()) {
        "gemini" -> listOf(
            "gemini-2.0-flash",
            "gemini-2.0-flash-lite",
            "gemini-1.5-flash",
            "gemini-1.5-flash-8b",
            "gemini-1.5-pro"
        )
        "openai" -> listOf(
            "gpt-4o-mini",
            "gpt-4o",
            "gpt-4-turbo",
            "gpt-3.5-turbo"
        )
        "groq" -> listOf(
            "llama-3.3-70b-versatile",
            "llama-3.1-70b-versatile",
            "llama-3.1-8b-instant",
            "mixtral-8x7b-32768",
            "gemma2-9b-it"
        )
        "openrouter" -> listOf(
            "google/gemini-2.0-flash-001",
            "google/gemini-2.0-flash-lite-001",
            "anthropic/claude-3.5-sonnet",
            "openai/gpt-4o-mini",
            "meta-llama/llama-3.3-70b-instruct"
        )
        else -> emptyList()
    }

    fun hasRequiredKeys(): Boolean = llmApiKey.isNotBlank()

    /**
     * Safe JSON representation for WebView UI: API keys are masked, never returned in plaintext.
     */
    fun toJson(): JSONObject = JSONObject().apply {
        put("userName", userName)
        put("isOnboarded", isOnboarded)
        put("llmProvider", llmProvider)
        put("hasLlmApiKey", llmApiKey.isNotBlank())
        put("llmApiKeyMasked", secureStorage.getMaskedSecret("llm_api_key"))
        put("llmModel", llmModel)
        put("effectiveModel", effectiveModel())
        put("fallbackProvidersEnabled", fallbackProvidersEnabled)
        put("maxOutputTokens", maxOutputTokens)
        put("memoryProvider", memoryProvider)
        put("hasMemoryApiKey", memoryApiKey.isNotBlank())
        put("memoryApiKeyMasked", secureStorage.getMaskedSecret("memory_api_key"))
        put("memoryEndpoint", memoryEndpoint)
        put("hasVoiceApiKey", voiceApiKey.isNotBlank())
        put("voiceApiKeyMasked", secureStorage.getMaskedSecret("voice_api_key"))
        put("voiceLanguage", voiceLanguage)
        put("preferredLanguage", preferredLanguage)
        put("autoSpeak", autoSpeak)
        put("wakeWordEnabled", wakeWordEnabled)
        put("reducedMotion", reducedMotion)
        put("soundEffects", soundEffects)
        put("vibrationFeedback", vibrationFeedback)
        put("behaviorMode", behaviorMode)
        put("quietHoursStart", quietHoursStart)
        put("quietHoursEnd", quietHoursEnd)
    }

    fun updateFromJson(json: JSONObject) {
        if (json.has("userName")) userName = json.optString("userName", userName)
        if (json.has("isOnboarded")) isOnboarded = json.optBoolean("isOnboarded", isOnboarded)
        if (json.has("llmProvider")) llmProvider = json.optString("llmProvider", llmProvider)
        if (json.has("llmApiKey")) {
            val k = json.optString("llmApiKey", "").trim()
            if (k.isNotEmpty() && !k.contains("••••")) llmApiKey = k
        }
        if (json.optBoolean("clearLlmApiKey", false)) secureStorage.deleteSecret("llm_api_key")
        if (json.has("llmModel")) llmModel = json.optString("llmModel", llmModel)
        if (json.has("fallbackProvidersEnabled")) {
            fallbackProvidersEnabled = json.optBoolean("fallbackProvidersEnabled", fallbackProvidersEnabled)
        }
        if (json.has("maxOutputTokens")) maxOutputTokens = json.optInt("maxOutputTokens", maxOutputTokens)
        if (json.has("memoryProvider")) memoryProvider = json.optString("memoryProvider", memoryProvider)
        if (json.has("memoryApiKey")) {
            val k = json.optString("memoryApiKey", "").trim()
            if (k.isNotEmpty() && !k.contains("••••")) memoryApiKey = k
        }
        if (json.optBoolean("clearMemoryApiKey", false)) secureStorage.deleteSecret("memory_api_key")
        if (json.has("memoryEndpoint")) memoryEndpoint = json.optString("memoryEndpoint", memoryEndpoint)
        if (json.has("voiceApiKey")) {
            val k = json.optString("voiceApiKey", "").trim()
            if (k.isNotEmpty() && !k.contains("••••")) voiceApiKey = k
        }
        if (json.has("voiceLanguage")) voiceLanguage = json.optString("voiceLanguage", voiceLanguage)
        if (json.has("preferredLanguage")) preferredLanguage = json.optString("preferredLanguage", preferredLanguage)
        if (json.has("autoSpeak")) autoSpeak = json.optBoolean("autoSpeak", autoSpeak)
        if (json.has("wakeWordEnabled")) wakeWordEnabled = json.optBoolean("wakeWordEnabled", wakeWordEnabled)
        if (json.has("reducedMotion")) reducedMotion = json.optBoolean("reducedMotion", reducedMotion)
        if (json.has("soundEffects")) soundEffects = json.optBoolean("soundEffects", soundEffects)
        if (json.has("vibrationFeedback")) vibrationFeedback = json.optBoolean("vibrationFeedback", vibrationFeedback)
        if (json.has("behaviorMode")) behaviorMode = json.optString("behaviorMode", behaviorMode)
        if (json.has("quietHoursStart")) quietHoursStart = json.optInt("quietHoursStart", quietHoursStart)
        if (json.has("quietHoursEnd")) quietHoursEnd = json.optInt("quietHoursEnd", quietHoursEnd)
    }

    fun resetAll() {
        prefs.edit().clear().apply()
        secureStorage.clearAll()
    }
}
