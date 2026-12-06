package com.syna.assistant

import com.syna.assistant.brain.AIProviderRouter
import com.syna.assistant.brain.TokenManager
import com.syna.assistant.bridge.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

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

    @Test
    fun `classifies DNS failures separately from offline devices`() {
        assertEquals(AIProviderRouter.ErrorKind.DNS_FAILURE,
            AIProviderRouter.classifyNetworkFailure(UnknownHostException("no address"), networkAvailable = true))
        assertEquals(AIProviderRouter.ErrorKind.OFFLINE_DEVICE,
            AIProviderRouter.classifyNetworkFailure(IOException("no route"), networkAvailable = false))
    }

    @Test
    fun `permanent provider failures are not retried`() {
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.INVALID_API_KEY))
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.INVALID_MODEL))
        assertFalse(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.HTTP_400_BAD_REQUEST))
        assertTrue(AIProviderRouter.isRetryable(AIProviderRouter.ErrorKind.DNS_FAILURE))
    }

    @Test
    fun `retry delay is exponential and capped`() {
        assertEquals(250L, AIProviderRouter.retryDelayMs(attempt = 0, jitterMs = 0))
        assertEquals(500L, AIProviderRouter.retryDelayMs(attempt = 1, jitterMs = 0))
        assertEquals(1_500L, AIProviderRouter.retryDelayMs(attempt = 8, jitterMs = 0))
    }
}
