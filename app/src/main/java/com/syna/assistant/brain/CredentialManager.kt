package com.syna.assistant.brain

import com.syna.assistant.config.RootConfig
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * A single API credential.
 *
 * [id] is a short, non-reversible fingerprint of the key. It is safe to log and
 * is the only identifier used in cooldown and diagnostics bookkeeping.
 * [apiKey] is the secret and must never be logged or serialized.
 */
data class ApiCredential(
    val provider: String,
    val apiKey: String,
    val id: String,
    val source: String
)

/**
 * Resolves one primary credential and one optional emergency credential per
 * provider. Emergency credentials never participate in the normal route chain.
 *
 * Sources, in priority order:
 *  1. development/test environment value from the configured primary ref
 *  2. imported provider-scoped primary in Android Keystore storage
 *  3. provider-scoped legacy SecureStorage key
 *  3. the legacy unscoped key, but only for the provider it was saved against
 *
 * Cooldowns are keyed by credential [ApiCredential.id], so one exhausted key
 * never disables the other keys of the same provider.
 */
class CredentialManager(
    private val rootConfig: RootConfig,
    private val legacyKeys: (String) -> String,
    private val legacyProvider: () -> String = { "" },
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    private data class Cooldown(val untilMs: Long, val reason: String)

    private val cooldowns = ConcurrentHashMap<String, Cooldown>()

    companion object {
        /** Short SHA-256 fingerprint. Never reversible to the key. */
        fun fingerprint(apiKey: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray())
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }

        fun credentialId(provider: String, apiKey: String): String =
            "${provider.lowercase()}#${fingerprint(apiKey)}"

        /**
         * Cooldown for a failure kind, in milliseconds, or null when the error
         * is not credential-related (e.g. model errors are tracked per model).
         */
        fun cooldownFor(kind: AIProviderRouter.ErrorKind, retryAfterSeconds: Long = 0L): Long? =
            when (kind) {
                AIProviderRouter.ErrorKind.INVALID_API_KEY,
                AIProviderRouter.ErrorKind.HTTP_401_UNAUTHORIZED,
                AIProviderRouter.ErrorKind.HTTP_403_FORBIDDEN -> 10 * 60_000L

                AIProviderRouter.ErrorKind.PAYMENT_REQUIRED -> 30 * 60_000L

                AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED ->
                    if (retryAfterSeconds in 1..86_400L) retryAfterSeconds * 1_000L else 15 * 60_000L

                AIProviderRouter.ErrorKind.REQUEST_TIMEOUT,
                AIProviderRouter.ErrorKind.CONNECTION_TIMEOUT,
                AIProviderRouter.ErrorKind.READ_TIMEOUT,
                AIProviderRouter.ErrorKind.CALL_TIMEOUT,
                AIProviderRouter.ErrorKind.CONNECTION_ERROR,
                AIProviderRouter.ErrorKind.CONNECTION_FAILURE -> 10_000L

                AIProviderRouter.ErrorKind.SERVER_ERROR -> 15_000L

                else -> null
            }
    }

    /** One configured primary credential for [provider], never a normal rotation pool. */
    fun credentialsFor(provider: String): List<ApiCredential> {
        val p = provider.lowercase()
        val primary = rootConfig.importedPrimaryCredential(p).ifBlank { rootConfig.firstCredential(p) }
            .ifBlank { legacyKeys("provider_${p}_primary") }
            .ifBlank { legacyKeys("llm_api_key_$p") }
            .ifBlank { if (legacyProvider().trim().equals(p, ignoreCase = true)) legacyKeys("llm_api_key") else "" }
            .trim()
        if (primary.isBlank()) return emptyList()
        return listOf(ApiCredential(p, primary, credentialId(p, primary), "primary"))
    }

    fun emergencyCredentialFor(provider: String): ApiCredential? {
        val p = provider.lowercase()
        if (!rootConfig.catalog.routing.allowEmergencyCredentials) return null
        val key = rootConfig.importedEmergencyCredential(p)
            .ifBlank { legacyKeys("provider_${p}_emergency") }
            .trim()
        if (key.isBlank()) return null
        val primary = credentialsFor(p).firstOrNull()?.id
        val id = credentialId(p, key)
        if (id == primary || isOnCooldown(id)) return null
        return ApiCredential(p, key, id, "emergency")
    }

    fun isOnCooldown(credentialId: String): Boolean {
        val cd = cooldowns[credentialId] ?: return false
        if (now() >= cd.untilMs) {
            cooldowns.remove(credentialId, cd)
            return false
        }
        return true
    }

    /** Credentials that are not currently cooling down. */
    fun eligibleCredentials(provider: String): List<ApiCredential> =
        credentialsFor(provider).filterNot { isOnCooldown(it.id) }

    fun hasUsableCredential(provider: String): Boolean = eligibleCredentials(provider).isNotEmpty()

    fun markFailure(
        credentialId: String,
        kind: AIProviderRouter.ErrorKind,
        retryAfterSeconds: Long = 0L
    ) {
        if (credentialId.isBlank()) return
        val ms = cooldownFor(kind, retryAfterSeconds) ?: return
        cooldowns[credentialId] = Cooldown(now() + ms, kind.name)
    }

    fun markSuccess(credentialId: String) {
        if (credentialId.isNotBlank()) cooldowns.remove(credentialId)
    }

    /** Remaining cooldown in ms for diagnostics, or 0. */
    fun remainingCooldownMs(credentialId: String): Long {
        val cd = cooldowns[credentialId] ?: return 0L
        return (cd.untilMs - now()).coerceAtLeast(0L)
    }

    fun clearAll() = cooldowns.clear()
}
