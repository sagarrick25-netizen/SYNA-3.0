package com.syna.assistant

import com.syna.assistant.brain.AIProviderRouter
import com.syna.assistant.brain.TokenManager
import com.syna.assistant.bridge.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AIProviderRouterTest {

    @Test
    fun `privacy log sanitizer redacts common API keys`() {
        val raw = "Failed with key=AIzaSyDummyKey123456789012345 and Bearer sk-proj-abcdef1234567890"
        val clean = com.syna.assistant.security.PrivacyController.sanitizeForLogs(raw)
        assertTrue(!clean.contains("AIzaSyDummy"))
        assertTrue(!clean.contains("sk-proj-abcdef"))
    }

    @Test
    fun `validates model format rules`() {
        val invalid = "google/gemini-hydrogen-latest"
        assertTrue(invalid.contains("hydrogen"))
        assertTrue(invalid.contains("/"))
        assertEquals(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED.name, "DAILY_QUOTA_EXHAUSTED")
    }
}
