package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole
import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression tests for provider failover, quota handling, and free-only policy.
 */
class ProviderFailoverTest {

    private fun catalogWithRoutes(): ModelsCatalog = ModelsCatalog.parse(
        """
        {
          "version": 3,
          "providers": {
            "groq": {"enabled": true, "baseUrl": "https://example.invalid"},
            "openrouter": {"enabled": true, "baseUrl": "https://example.invalid", "free_only": true},
            "gemini": {"enabled": true, "baseUrl": "https://example.invalid"}
          },
          "routing": {
            "provider_priority": ["groq", "openrouter", "gemini"],
            "roles": {
              "CHAT": {"models": ["groq::chat-1", "openrouter::free-chat", "gemini::chat-disabled"]}
            }
          },
          "model_catalog": {
            "groq::chat-1": {"id": "chat-1", "enabled": true, "priority": 1, "roles": ["CHAT"], "contextWindow": 128000},
            "openrouter::free-chat": {"id": "vendor/free-chat:free", "enabled": true, "priority": 1, "roles": ["CHAT"],
              "pricing": {"prompt": "0", "completion": "0"}, "pricing_verification": "verified", "free_tier_status": "verified"},
            "gemini::chat-disabled": {"id": "chat-disabled", "enabled": false, "priority": 1, "roles": ["CHAT"]}
          }
        }
        """.trimIndent()
    )

    @Test
    fun `429 on preferred route does not retry same target`() {
        // Rate-limited routes must never be retried in the same request.
        assertFalse(AIProviderRouter.shouldRetrySameTarget(AIProviderRouter.ErrorKind.RATE_LIMITED))
        assertFalse(AIProviderRouter.shouldRetrySameTarget(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED))
        // Transient failures may be retried once on the same target.
        assertTrue(AIProviderRouter.shouldRetrySameTarget(AIProviderRouter.ErrorKind.CONNECTION_FAILURE))
        assertTrue(AIProviderRouter.shouldRetrySameTarget(AIProviderRouter.ErrorKind.SERVER_ERROR))
    }

    @Test
    fun `route cooldown honours Retry-After for 429 and daily quota`() {
        assertEquals(30_000L, AIProviderRouter.routeCooldownMs(AIProviderRouter.ErrorKind.RATE_LIMITED, 30))
        assertEquals(3_600_000L, AIProviderRouter.routeCooldownMs(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED, 3600))
        // Unknown Retry-After falls back to a small conservative window.
        assertEquals(20_000L, AIProviderRouter.routeCooldownMs(AIProviderRouter.ErrorKind.RATE_LIMITED, 0))
        assertEquals(86_400_000L, AIProviderRouter.routeCooldownMs(AIProviderRouter.ErrorKind.RATE_LIMITED, 200_000))
        // Non-route failures do not cool the route.
        assertEquals(0L, AIProviderRouter.routeCooldownMs(AIProviderRouter.ErrorKind.INVALID_REQUEST, 30))
    }

    @Test
    fun `provider-wide cooldown is only for service health failures`() {
        assertEquals(15_000L, AIProviderRouter.providerCooldownMs(AIProviderRouter.ErrorKind.PROVIDER_UNAVAILABLE, 0))
        assertEquals(60_000L, AIProviderRouter.providerCooldownMs(AIProviderRouter.ErrorKind.SERVER_ERROR, 60))
        // 429 and quota exhaustion must never disable the whole provider.
        assertEquals(0L, AIProviderRouter.providerCooldownMs(AIProviderRouter.ErrorKind.RATE_LIMITED, 30))
        assertEquals(0L, AIProviderRouter.providerCooldownMs(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED, 3600))
    }

    @Test
    fun `daily quota exhaustion is route scoped not credential scoped`() {
        var now = 10_000L
        val quota = QuotaManager(now = { now })
        quota.recordRateLimit("groq", "chat-1", "groq#primary", 3600, dailyExhausted = true)
        // The exhausted route is ineligible while another model on the same
        // credential remains eligible (daily limits are per-model on Groq).
        assertFalse(quota.isEligible("groq", "chat-1", "groq#primary"))
        assertTrue(quota.isEligible("groq", "chat-2", "groq#primary"))
        val snap = quota.snapshot("groq", "chat-1", "groq#primary")
        assertEquals(0L, snap.requestsPerDayRemaining)
    }

    @Test
    fun `402 never falls back to a paid route`() {
        // PAYMENT_REQUIRED / INSUFFICIENT_CREDITS are classified as fallback-eligible
        // only onto free routes; the free-only final boundary still blocks paid models.
        assertTrue(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.INSUFFICIENT_CREDITS))
        assertTrue(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.PAYMENT_REQUIRED))
        // A paid model is never free-eligible, so fallback cannot reach it.
        val catalog = ModelsCatalog.parse(
            """
            {"version":3,
             "providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid","free_only":true}},
             "routing":{"roles":{"CHAT":{"models":["openrouter::vendor/paid-model"]}}},
             "model_catalog":{"openrouter::vendor/paid-model":{"id":"vendor/paid-model","enabled":true,"roles":["CHAT"],
               "pricing":{"prompt":"0.01","completion":"0.02"},"pricing_verification":"verified","free_tier_status":"paid"}}}
            """.trimIndent()
        )
        val selector = ModelSelector(catalog)
        val selected = selector.selectModels("openrouter", TaskSpec(ModelRole.CHAT, estimatedContextTokens = 1))
        assertTrue("Paid model must never be selected after 402", selected.isEmpty())
    }

    @Test
    fun `unknown price model is rejected by free policy`() {
        val catalog = ModelsCatalog.parse(
            """
            {"version":3,
             "providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid","free_only":true}},
             "routing":{"roles":{"CHAT":{"models":["openrouter::vendor/new-model:free"]}}},
             "model_catalog":{"openrouter::vendor/new-model:free":{"id":"vendor/new-model:free","enabled":true,"roles":["CHAT"],
               "pricing":{"prompt":"0","completion":"0"},"pricing_verification":"unknown"}}}
            """.trimIndent()
        )
        val definition = catalog.providers["openrouter"]
        val model = definition?.models?.firstOrNull()
        assertNotNull(model)
        assertFalse(FreeModelPolicy.isFreeEligible("openrouter", model!!, definition))
    }

    @Test
    fun `paid provider model without verified zero price is rejected`() {
        val catalog = ModelsCatalog.parse(
            """
            {"version":3,
             "providers":{"openai":{"enabled":true,"baseUrl":"https://example.invalid","billing_model":"paid"}},
             "routing":{"roles":{"CHAT":{"models":["openai::gpt-paid"]}}},
             "model_catalog":{"openai::gpt-paid":{"id":"gpt-paid","enabled":true,"roles":["CHAT"]}}}
            """.trimIndent()
        )
        val definition = catalog.providers["openai"]
        val model = definition?.models?.firstOrNull()
        assertNotNull(model)
        assertFalse("Unknown price on a paid provider must be rejected", FreeModelPolicy.isFreeEligible("openai", model!!, definition))
    }

    @Test
    fun `free tier provider allows no-price model but rejects known charge`() {
        val catalog = ModelsCatalog.parse(
            """
            {"version":3,
             "providers":{"groq":{"enabled":true,"baseUrl":"https://example.invalid","billing_model":"free_tier"}},
             "routing":{"roles":{"CHAT":{"models":["groq::chat-1","groq::charged"]}}},
             "model_catalog":{
               "groq::chat-1":{"id":"chat-1","enabled":true,"roles":["CHAT"]},
               "groq::charged":{"id":"charged","enabled":true,"roles":["CHAT"],
                 "pricing":{"prompt":"0.01","completion":"0"},"pricing_verification":"verified"}
             }}
            """.trimIndent()
        )
        val definition = catalog.providers["groq"]
        val freeModel = definition?.models?.firstOrNull { it.id == "chat-1" }
        val chargedModel = definition?.models?.firstOrNull { it.id == "charged" }
        assertTrue(FreeModelPolicy.isFreeEligible("groq", freeModel!!, definition))
        assertFalse(FreeModelPolicy.isFreeEligible("groq", chargedModel!!, definition))
    }

    @Test
    fun `disabled models are never selected`() {
        val catalog = catalogWithRoutes()
        val selector = ModelSelector(catalog)
        val selected = selector.selectModels("gemini", TaskSpec(ModelRole.CHAT, estimatedContextTokens = 1))
        assertTrue("Disabled model must never be selected", selected.isEmpty())
    }

    @Test
    fun `route widening only goes CHAT to HEAVY`() {
        assertEquals(ModelRole.HEAVY, RouteWidening.widerRole(ModelRole.CHAT))
        assertNull(RouteWidening.widerRole(ModelRole.HEAVY))
        assertNull(RouteWidening.widerRole(ModelRole.TASK))
        assertNull(RouteWidening.widerRole(ModelRole.LONG))
        val widened = RouteWidening.widen(TaskSpec(ModelRole.CHAT, estimatedContextTokens = 100))
        assertNotNull(widened)
        assertEquals(ModelRole.HEAVY, widened!!.primaryRole)
    }

    @Test
    fun `widened routes still pass free-only checks`() {
        val catalog = ModelsCatalog.parse(
            """
            {"version":3,
             "providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid","free_only":true}},
             "routing":{"roles":{
               "CHAT":{"models":[]},
               "HEAVY":{"models":["openrouter::vendor/paid-model","openrouter::nvidia/nemotron-3.5-super-vl:free"]}
             }},
             "model_catalog":{
               "openrouter::vendor/paid-model":{"id":"vendor/paid-model","enabled":true,"roles":["HEAVY"],
                 "pricing":{"prompt":"0.01","completion":"0.02"},"pricing_verification":"verified","free_tier_status":"paid"},
               "openrouter::nvidia/nemotron-3.5-super-vl:free":{"id":"nvidia/nemotron-3.5-super-vl:free","enabled":true,"roles":["HEAVY"],
                 "pricing":{"prompt":"0","completion":"0"},"pricing_verification":"verified","free_tier_status":"verified"}
             }}
            """.trimIndent()
        )
        val selector = ModelSelector(catalog)
        val widenedTask = RouteWidening.widen(TaskSpec(ModelRole.CHAT, estimatedContextTokens = 1))!!
        val selected = selector.selectModels("openrouter", widenedTask).map { it.id }
        assertEquals(listOf("nvidia/nemotron-3.5-super-vl:free"), selected)
    }

    @Test
    fun `concurrent cooldown registration keeps longest deadline`() {
        var now = 10_000L
        val quota = QuotaManager(now = { now })
        quota.recordRateLimit("groq", "m", "groq#p", 5)
        // A second, shorter Retry-After observed concurrently must not shorten
        // the existing deadline.
        now += 1_000
        quota.recordRateLimit("groq", "m", "groq#p", 2)
        val remaining = quota.remainingCooldownMs("groq", "m", "groq#p")
        assertTrue("Cooldown must not be shortened by a later short Retry-After: $remaining", remaining >= 4_000L)
    }

    @Test
    fun `cancellation is never fallback eligible`() {
        assertFalse(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.CANCELLED))
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.CANCELLED))
        assertFalse(AIProviderRouter.shouldRetrySameTarget(AIProviderRouter.ErrorKind.CANCELLED))
    }
}
