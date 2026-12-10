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
}
