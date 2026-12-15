package com.syna.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaManagerTest {
    @Test fun `429 cooldown is scoped to provider model and credential identity`() {
        var now = 10_000L
        val quota = QuotaManager(now = { now })
        quota.recordRateLimit("groq", "model-a", "groq#primary", retryAfterSeconds = 5)
        assertFalse(quota.isEligible("groq", "model-a", "groq#primary"))
        assertTrue(quota.isEligible("groq", "model-b", "groq#primary"))
        assertTrue(quota.isEligible("groq", "model-a", "groq#emergency"))
        now += 5_001
        assertTrue(quota.isEligible("groq", "model-a", "groq#primary"))
    }

    @Test fun `rate limit metadata is parsed without assigning unknown quota`() {
        val quota = QuotaManager(now = { 1_000L })
        quota.observeHeaders("openrouter", "m", "openrouter#p", mapOf(
            "x-ratelimit-limit-requests" to "50", "x-ratelimit-remaining-requests" to "12",
            "x-ratelimit-reset-requests" to "2s"
        ))
        val state = quota.snapshot("openrouter", "m", "openrouter#p")
        assertEquals(50L, state.requestsPerMinuteLimit)
        assertEquals(12L, state.requestsPerMinuteRemaining)
        assertEquals(QuotaManager.Evidence.HEADER, state.evidence)
        assertEquals(null, state.tokensPerDayRemaining)
    }

    @Test fun `quota cooldown state persists across manager recreation`() {
        var stored = ""
        val store = object : QuotaManager.Store {
            override fun read() = stored
            override fun write(value: String) { stored = value }
        }
        val first = QuotaManager(store = store, now = { 1_000L })
        first.recordRateLimit("gemini", "model-x", "gemini#primary", 60)
        val restored = QuotaManager(store = store, now = { 2_000L })
        assertFalse(restored.isEligible("gemini", "model-x", "gemini#primary"))
        assertTrue(restored.isEligible("gemini", "model-y", "gemini#primary"))
    }

    @Test fun `remaining cooldown reports only the active route cooldown`() {
        var now = 10_000L
        val quota = QuotaManager(now = { now })
        assertEquals(0L, quota.remainingCooldownMs("groq", "model-a", "groq#primary"))
        quota.recordRateLimit("groq", "model-a", "groq#primary", retryAfterSeconds = 5)
        assertEquals(5_000L, quota.remainingCooldownMs("groq", "model-a", "groq#primary"))
        assertEquals(0L, quota.remainingCooldownMs("groq", "model-b", "groq#primary"))
        now += 2_000L
        assertEquals(3_000L, quota.remainingCooldownMs("groq", "model-a", "groq#primary"))
        now += 4_000L
        assertEquals(0L, quota.remainingCooldownMs("groq", "model-a", "groq#primary"))
    }

    @Test fun `Groq reset durations are parsed instead of guessed`() {
        val now = 10_000L
        assertEquals(now + 7_660L, QuotaManager.parseResetMillis("7.66s", now))
        assertEquals(now + 62_400L, QuotaManager.parseResetMillis("1m2.4s", now))
        assertEquals(now + 1_500L, QuotaManager.parseResetMillis("1.5", now))
        assertEquals(now + 3_000L, QuotaManager.parseResetMillis("3", now))
        assertEquals(1_700_000_000_000L, QuotaManager.parseResetMillis("1700000000000", now))
    }

    @Test fun `unknown reset values remain unknown`() {
        assertEquals(null, QuotaManager.parseResetMillis("", 1_000L))
        assertEquals(null, QuotaManager.parseResetMillis("soon", 1_000L))
        assertEquals(null, QuotaManager.parseResetMillis("1m2s trailing", 1_000L))
    }

    @Test fun `header reset duration influences eligibility`() {
        var now = 5_000L
        val quota = QuotaManager(now = { now })
        quota.observeHeaders("groq", "m", "groq#p", mapOf(
            "x-ratelimit-remaining-requests" to "0",
            "x-ratelimit-reset-requests" to "2.5s"
        ))
        assertFalse(quota.isEligible("groq", "m", "groq#p"))
        now += 2_501L
        assertTrue(quota.isEligible("groq", "m", "groq#p"))
    }
}
