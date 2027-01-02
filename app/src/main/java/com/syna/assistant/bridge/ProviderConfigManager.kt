package com.syna.assistant.bridge

import com.syna.assistant.config.RootConfig
import org.json.JSONArray
import org.json.JSONObject

/** Storage seam for provider credential slots (implemented by SecureStorage). */
interface ProviderSecretStore {
    fun get(key: String): String
    fun put(key: String, value: String)
    fun delete(key: String)
}

/** Non-secret state seam for the configuration lock (implemented by prefs). */
interface ProviderConfigStateStore {
    var locked: Boolean
    var fileName: String
    var importedAt: Long
}

/**
 * Atomic, verified, lockable provider `.env` configuration.
 *
 * Kept free of Android types so the import/rollback/lock behavior can be unit
 * tested on the JVM. Credential values never leave this class except through
 * the injected secret store; [status] exposes booleans only.
 */
class ProviderConfigManager(
    private val rootConfig: RootConfig,
    private val secrets: ProviderSecretStore,
    private val state: ProviderConfigStateStore
) {

    private fun primaryKey(providerId: String) = "provider_${providerId}_primary"
    private fun emergencyKey(providerId: String) = "provider_${providerId}_emergency"

    /**
     * Import only recognized provider slots.
     *
     * Writes are read back and verified before the configuration is marked
     * imported. On any failure the previous values are restored, so a failed
     * replacement never destroys working credentials.
     */
    fun import(text: String, fileName: String = ""): Int {
        require(text.length <= 128 * 1024) { "Configuration file is too large." }

        val slots = rootConfig.recognizedCredentialSlots(text)
        require(slots.isNotEmpty()) {
            "No recognized provider credentials were found in the selected file."
        }

        val previous = slots.keys.associateWith { secrets.get(it) }
        try {
            slots.forEach { (key, value) -> secrets.put(key, value) }
            for ((key, value) in slots) {
                require(secrets.get(key) == value) {
                    "Credential verification failed after saving ($key)."
                }
            }
            state.fileName = fileName
            state.importedAt = System.currentTimeMillis()
            state.locked = true
            return slots.size
        } catch (e: Exception) {
            previous.forEach { (key, oldValue) ->
                runCatching {
                    if (oldValue.isBlank()) secrets.delete(key) else secrets.put(key, oldValue)
                }
            }
            throw e
        }
    }

    /** Unlock the picker. Existing credentials remain valid. */
    fun unlock() {
        state.locked = false
    }

    /** Delete every imported provider credential and reset the lock. */
    fun remove() {
        rootConfig.catalog.providers.values.forEach { provider ->
            secrets.delete(primaryKey(provider.id))
            secrets.delete(emergencyKey(provider.id))
        }
        secrets.delete("cloud_google_drive_client_id")
        secrets.delete("cloud_pcloud_client_id")
        secrets.delete(com.syna.assistant.google.GoogleOAuthConfig.SECRET_ANDROID_CLIENT_ID)
        secrets.delete(com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_WEB_CLIENT_ID)
        secrets.delete(com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_REDIRECT_URI)
        secrets.delete(com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_BROKER_URL)
        // Defensive: ensure a Web client secret is never left in device storage.
        secrets.delete("google_gmail_web_client_secret")
        state.fileName = ""
        state.importedAt = 0L
        state.locked = false
    }

    /**
     * Non-secret status for the Settings panel. A configured credential is
     * reported as `not_tested`; "connected" is never claimed without a test.
     */
    fun status(): JSONObject = JSONObject().apply {
        put("locked", state.locked)
        put("fileName", state.fileName)
        put("importedAt", state.importedAt)
        val providers = JSONArray()
        rootConfig.catalog.providers.values.forEach { provider ->
            val configured = secrets.get(primaryKey(provider.id)).isNotBlank() ||
                secrets.get(emergencyKey(provider.id)).isNotBlank()
            providers.put(JSONObject().apply {
                put("id", provider.id)
                put("name", provider.displayName)
                put("enabled", provider.enabled)
                put("configured", configured)
                put("connection", if (configured) "not_tested" else "not_configured")
                put("status", when {
                    !provider.enabled -> "disabled"
                    configured -> "not_tested"
                    else -> "not_configured"
                })
            })
        }
        put("providers", providers)
    }
}
