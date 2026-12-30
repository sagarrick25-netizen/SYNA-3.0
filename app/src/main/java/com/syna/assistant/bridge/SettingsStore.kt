package com.syna.assistant.bridge

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.config.RootConfig
import com.syna.assistant.security.SecureStorage
import com.syna.assistant.brain.QuotaManager
import org.json.JSONObject

/**
 * Persistent configuration store for SYNA 3.2 with Android Keystore-backed secret storage.
 * Raw API keys are never serialized to JavaScript; only masked status is exposed.
 */
class SettingsStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("syna_3_settings", Context.MODE_PRIVATE)

    /** Non-secret models.json catalog packaged as an APK asset. */
    val rootConfig: RootConfig by lazy { RootConfig.get(appContext) }

    val secureStorage = SecureStorage(context)

    fun quotaStore(): QuotaManager.Store = object : QuotaManager.Store {
        override fun read(): String = prefs.getString("provider_quota_state", "").orEmpty()
        override fun write(value: String) { prefs.edit().putString("provider_quota_state", value).apply() }
    }

    fun readProviderCatalogCache(): String = prefs.getString("provider_catalog_cache", "").orEmpty()
    fun writeProviderCatalogCache(value: String) { prefs.edit().putString("provider_catalog_cache", value).apply() }

    // ------------------------------------------------------------------
    // Provider .env import: atomic, verified, lockable
    // ------------------------------------------------------------------

    var providerConfigLocked: Boolean
        get() = prefs.getBoolean("provider_config_locked", false)
        private set(value) = prefs.edit().putBoolean("provider_config_locked", value).apply()

    var providerConfigFileName: String
        get() = prefs.getString("provider_config_file_name", "").orEmpty()
        private set(value) = prefs.edit().putString("provider_config_file_name", value).apply()

    var providerConfigImportedAt: Long
        get() = prefs.getLong("provider_config_imported_at", 0L)
        private set(value) = prefs.edit().putLong("provider_config_imported_at", value).apply()

    private val providerConfigManager: ProviderConfigManager by lazy {
        ProviderConfigManager(
            rootConfig = rootConfig,
            secrets = object : ProviderSecretStore {
                override fun get(key: String): String = secureStorage.getSecret(key)
                override fun put(key: String, value: String) = secureStorage.putSecret(key, value)
                override fun delete(key: String) = secureStorage.deleteSecret(key)
            },
            state = object : ProviderConfigStateStore {
                override var locked: Boolean
                    get() = providerConfigLocked
                    set(value) { providerConfigLocked = value }
                override var fileName: String
                    get() = providerConfigFileName
                    set(value) { providerConfigFileName = value }
                override var importedAt: Long
                    get() = providerConfigImportedAt
                    set(value) { providerConfigImportedAt = value }
            }
        )
    }

    /**
     * Import only configured provider secret slots.
     * Atomic and verified: a failed replacement preserves existing credentials.
     */
    fun importProviderEnvironment(text: String, fileName: String = ""): Int =
        providerConfigManager.import(text, fileName)

    /** Unlock the picker. Credentials are preserved until a replacement import succeeds. */
    fun unlockProviderConfiguration() = providerConfigManager.unlock()

    /** Remove all imported provider credentials and reset the lock. */
    fun removeProviderConfiguration() = providerConfigManager.remove()

    /** Non-secret status for the Settings panel. */
    fun providerConfigurationStatus(): JSONObject = providerConfigManager.status()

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

    /** Config-file provider wins; the stored value remains a migration fallback. */
    var llmProvider: String
        get() = rootConfig.primaryProvider(legacyLlmProvider).trim().lowercase()
        set(value) = prefs.edit().putString("llm_provider", value.trim().lowercase()).apply()

    internal val legacyLlmProvider: String
        get() = prefs.getString("llm_provider", "").orEmpty().trim().lowercase()

    var llmApiKey: String
        // Keep old settings compatible without ever applying an unscoped key
        // to a different provider after configuration changes.
        get() = rootConfig.firstCredential(llmProvider)
            .ifBlank { secureStorage.getSecret("llm_api_key_$llmProvider") }
            .ifBlank {
                if (legacyLlmProvider == llmProvider) secureStorage.getSecret("llm_api_key") else ""
            }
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

    fun effectiveModel(): String = defaultModelForProvider(llmProvider)

    /** No model fallback exists outside the manually maintained catalog. */
    fun defaultModelForProvider(provider: String): String =
        rootConfig.catalog.firstModelId(provider).orEmpty()

    private fun hasProviderCredential(provider: String): Boolean {
        val id = provider.lowercase()
        return rootConfig.credentialsFor(id).isNotEmpty() ||
            secureStorage.getSecret("provider_${id}_primary").isNotBlank() ||
            secureStorage.getSecret("provider_${id}_emergency").isNotBlank() ||
            secureStorage.getSecret("llm_api_key_$id").isNotBlank() ||
            (legacyLlmProvider == id && secureStorage.getSecret("llm_api_key").isNotBlank())
    }

    /** Non-secret setup validation result used by the banner and diagnostics. */
    internal fun aiSetupStatus(): AiSetupValidator.Result = AiSetupValidator.evaluate(
        catalog = rootConfig.catalog,
        routerEnabled = rootConfig.routerEnabled(),
        hasCredential = ::hasProviderCredential
    )

    val hasConfiguredAiRoute: Boolean
        get() = aiSetupStatus().valid

    fun hasRequiredKeys(): Boolean = hasConfiguredAiRoute

    /**
     * Safe JSON representation for WebView UI: API keys are masked, never returned in plaintext.
     */
    fun toJson(): JSONObject = JSONObject().apply {
        put("userName", userName)
        put("isOnboarded", isOnboarded)
        put("llmProvider", llmProvider)
        put("hasLlmApiKey", llmApiKey.isNotBlank())
        val setup = aiSetupStatus()
        put("hasConfiguredAiRoute", setup.valid)
        put("aiSetupValid", setup.valid)
        put("aiSetupCode", setup.code)
        put("aiSetupMessage", setup.message)
        put("aiSetupProvider", setup.provider)
        put("aiSetupModel", setup.model)
        put("aiSetupReadyRoutes", setup.readyRoutes)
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
