package com.syna.assistant

import com.syna.assistant.brain.AIProviderRouter
import com.syna.assistant.brain.CredentialManager
import com.syna.assistant.brain.ModelSelector
import com.syna.assistant.config.ModelsCatalog
import com.syna.assistant.config.RootConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Batch 3: credential rotation/cooldowns and model selection.
 * No Android framework classes are used.
 */
class RouterSelectionTest {

    private var clock = 1_000_000L

    private fun catalog(): ModelsCatalog = ModelsCatalog.parse(
        """
        {
          "providers": {
            "gemini": {
              "apiKeyEnvPrefix": "GEMINI_API_KEY",
              "models": [
                {"id": "g-slow", "priority": 5, "latency": "normal", "capabilities": {"tools": true}},
                {"id": "g-fast", "priority": 1, "latency": "fast", "capabilities": {"tools": true, "vision": true}},
                {"id": "g-reason", "priority": 2, "latency": "slow", "capabilities": {"reasoning": true}}
              ]
            },
            "groq": {
              "apiKeyEnvPrefix": "GROQ_API_KEY",
              "models": [{"id": "q-fast", "priority": 1, "capabilities": {"tools": true}}]
            }
          },
          "routing": {
            "taskPreferences": {
              "vision": {"requireCapability": "vision"},
              "complex": {"preferReasoning": true},
              "simple": {"preferLatency": "fast"}
            }
          }
        }
        """.trimIndent()
    )

    private fun credentials(env: String, legacy: Map<String, String> = emptyMap()): CredentialManager =
        CredentialManager(
            rootConfig = RootConfig.create(env, "{}"),
            legacyKeys = { legacy[it] ?: "" },
            now = { clock }
        )

    @Test
    fun `uses one primary credential and exposes emergency separately`() {
        val cm = credentials(
            env = "GEMINI_API_KEY_1=env-one\nGEMINI_API_KEY_2=env-two\nGEMINI_EMERGENCY_API_KEY=env-emergency",
            legacy = mapOf("llm_api_key" to "env-one") // duplicate of the configured primary
        )
        val ids = cm.credentialsFor("gemini").map { it.id }
        assertEquals(1, ids.size)
        assertEquals(ids.distinct().size, ids.size)
        assertEquals("gemini#${CredentialManager.fingerprint("env-emergency")}", cm.emergencyCredentialFor("gemini")?.id)
    }

    @Test
    fun `credential id never contains the raw key`() {
        val key = "super-secret-key-value"
        val cm = credentials("GEMINI_API_KEY_1=$key")
        val cred = cm.credentialsFor("gemini").first()
        assertFalse(cred.id.contains(key))
        assertTrue(cred.id.startsWith("gemini#"))
        assertEquals(CredentialManager.fingerprint(key), cred.id.substringAfter("#"))
    }

    @Test
    fun `failed primary is cooled and emergency remains a separate credential`() {
        val cm = credentials("GEMINI_API_KEY_1=key-one\nGEMINI_API_KEY_2=key-two\nGEMINI_EMERGENCY_API_KEY=emergency")
        val first = cm.eligibleCredentials("gemini").first()
        cm.markFailure(first.id, AIProviderRouter.ErrorKind.INVALID_API_KEY)

        assertTrue(cm.isOnCooldown(first.id))
        assertTrue(cm.eligibleCredentials("gemini").isEmpty())
        assertFalse(cm.hasUsableCredential("gemini"))
        assertEquals("gemini#${CredentialManager.fingerprint("emergency")}", cm.emergencyCredentialFor("gemini")?.id)
        // Other providers are unaffected.
        assertTrue(cm.eligibleCredentials("groq").isEmpty())
    }

    @Test
    fun `cooldown expires after its duration`() {
        val cm = credentials("GEMINI_API_KEY_1=key-one")
        val cred = cm.eligibleCredentials("gemini").first()
        cm.markFailure(cred.id, AIProviderRouter.ErrorKind.CONNECTION_ERROR)

        assertTrue(cm.isOnCooldown(cred.id))
        clock += 9_000L
        assertTrue(cm.isOnCooldown(cred.id))
        clock += 2_000L
        assertFalse(cm.isOnCooldown(cred.id))
        assertEquals(1, cm.eligibleCredentials("gemini").size)
    }

    @Test
    fun `permanent auth errors cool longer than transient errors`() {
        val auth = CredentialManager.cooldownFor(AIProviderRouter.ErrorKind.INVALID_API_KEY)!!
        val transient = CredentialManager.cooldownFor(AIProviderRouter.ErrorKind.CONNECTION_ERROR)!!
        assertTrue(auth > transient)
        // Model-level errors are not credential errors.
        assertEquals(null, CredentialManager.cooldownFor(AIProviderRouter.ErrorKind.INVALID_MODEL))
    }

    @Test
    fun `success clears a credential cooldown`() {
        val cm = credentials("GEMINI_API_KEY_1=key-one")
        val cred = cm.eligibleCredentials("gemini").first()
        cm.markFailure(cred.id, AIProviderRouter.ErrorKind.SERVER_ERROR)
        assertTrue(cm.isOnCooldown(cred.id))
        cm.markSuccess(cred.id)
        assertFalse(cm.isOnCooldown(cred.id))
    }

    @Test
    fun `models are ordered by priority`() {
        val selector = ModelSelector(catalog()) { clock }
        assertEquals(listOf("g-fast", "g-reason", "g-slow"), selector.selectModels("gemini", "normal").map { it.id })
    }

    @Test
    fun `vision task prefers vision capable model`() {
        val selector = ModelSelector(catalog()) { clock }
        assertEquals("g-fast", selector.selectModels("gemini", "vision").first().id)
    }

    @Test
    fun `does not select a model when the requested capability is not configured`() {
        val onlyTextModel = ModelsCatalog.parse(
            """{"providers":{"gemini":{"models":[{"id":"configured-text-only","priority":1,"capabilities":{"tools":false}}]}},"routing":{"taskPreferences":{"automation":{"requireCapability":"tools"}}}}"""
        )
        assertTrue(ModelSelector(onlyTextModel) { clock }.selectModels("gemini", "automation").isEmpty())
    }

    @Test
    fun `complex task prefers reasoning model`() {
        val selector = ModelSelector(catalog()) { clock }
        assertEquals("g-reason", selector.selectModels("gemini", "complex").first().id)
    }

    @Test
    fun `model cooldown skips the model until expiry`() {
        val selector = ModelSelector(catalog()) { clock }
        selector.markModelFailed("gemini", "g-fast", cooldownMs = 60_000L)
        assertTrue(selector.isModelCooling("gemini", "g-fast"))
        assertEquals("g-reason", selector.selectModels("gemini", "normal").first().id)
        clock += 61_000L
        assertFalse(selector.isModelCooling("gemini", "g-fast"))
        assertEquals("g-fast", selector.selectModels("gemini", "normal").first().id)
    }

    @Test
    fun `unknown provider yields no models`() {
        val selector = ModelSelector(catalog()) { clock }
        assertTrue(selector.selectModels("nope", "normal").isEmpty())
    }

    @Test
    fun `retry policy separates temporary from permanent errors`() {
        assertTrue(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.RATE_LIMITED))
        assertTrue(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.SERVER_ERROR))
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.INVALID_API_KEY))
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.INVALID_MODEL))
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.INVALID_REQUEST))
    }

    @Test
    fun `fallback eligibility stops on non-recoverable errors`() {
        assertTrue(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.INVALID_API_KEY))
        assertTrue(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.RATE_LIMITED))
        assertFalse(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.OFFLINE_DEVICE))
        assertFalse(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.CANCELLED))
        assertFalse(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.TOKEN_LIMIT_EXCEEDED))
    }

    @Test
    fun `rate limit cooldown is scoped to a model and credential route, not all provider models`() {
        assertEquals(null, CredentialManager.cooldownFor(AIProviderRouter.ErrorKind.RATE_LIMITED, 30))
    }
}
