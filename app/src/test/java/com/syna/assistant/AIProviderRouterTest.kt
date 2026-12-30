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

    @Test
    fun `partial streamed output prevents retry while failures before output remain retryable`() {
        assertTrue(AIProviderRouter.canRetryStreamFailure(false, AIProviderRouter.ErrorKind.CONNECTION_FAILURE))
        assertFalse(AIProviderRouter.canRetryStreamFailure(true, AIProviderRouter.ErrorKind.CONNECTION_FAILURE))
        assertFalse(AIProviderRouter.canRetryStreamFailure(false, AIProviderRouter.ErrorKind.CANCELLED))
    }

    @Test
    fun `stream error frames preserve authentication quota model and parameter classifications`() {
        assertEquals(AIProviderRouter.ErrorKind.INVALID_API_KEY,
            AIProviderRouter.classifyStreamFailureKind(401, "invalid_api_key", "authentication_error", "invalid API key"))
        assertEquals(AIProviderRouter.ErrorKind.RATE_LIMITED,
            AIProviderRouter.classifyStreamFailureKind(429, "rate_limit_exceeded", "", "too many requests"))
        assertEquals(AIProviderRouter.ErrorKind.MODEL_NOT_AVAILABLE,
            AIProviderRouter.classifyStreamFailureKind(null, "model_not_found", "", "model not found"))
        assertEquals(AIProviderRouter.ErrorKind.INVALID_REQUEST,
            AIProviderRouter.classifyStreamFailureKind(400, "unsupported_parameter", "invalid_request_error", "unsupported parameter"))
        assertEquals(AIProviderRouter.ErrorKind.PROVIDER_UNAVAILABLE,
            AIProviderRouter.classifyStreamFailureKind(503, "", "server_error", "temporarily unavailable"))
        assertEquals(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED,
            AIProviderRouter.classifyStreamFailureKind(429, "rate_limit_exceeded", "", "daily quota exhausted"))
    }

    @Test
    fun `HTTP 429 distinguishes short rate limits from explicit daily quota`() {
        val minute = AIProviderRouter.classifyRateLimitError("groq", "Quota exceeded for requests per minute", 30)
        assertEquals(AIProviderRouter.ErrorKind.RATE_LIMITED, minute.kind)
        assertEquals(30L, minute.retryAfterSeconds)

        val daily = AIProviderRouter.classifyRateLimitError("groq", "Daily quota exhausted", 0)
        assertEquals(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED, daily.kind)
    }

    @Test fun `Retry-After supports seconds and HTTP date values`() {
        assertEquals(30L, AIProviderRouter.parseRetryAfterSeconds("30", nowMs = 1_000L))
        assertEquals(60L, AIProviderRouter.parseRetryAfterSeconds("Thu, 01 Jan 1970 00:01:01 GMT", nowMs = 1_000L))
        assertEquals(5L, AIProviderRouter.parseRetryAfterSeconds("5, 10", nowMs = 1_000L))
        assertEquals(0L, AIProviderRouter.parseRetryAfterSeconds("", nowMs = 1_000L))
    }

    @Test fun `provider retry hints in error messages are parsed and bounded`() {
        assertEquals(2L, AIProviderRouter.parseRetryAfterFromMessage("Rate limit reached. Please try again in 2s."))
        assertEquals(63L, AIProviderRouter.parseRetryAfterFromMessage("Please try again in 1m2.4s."))
        assertEquals(7L, AIProviderRouter.parseRetryAfterFromMessage("{\"retry_after\": 7}"))
        assertEquals(1L, AIProviderRouter.parseRetryAfterFromMessage("try again in 500ms"))
        assertEquals(90L, AIProviderRouter.parseRetryAfterFromMessage("retry after 1 minute 30 seconds"))
        assertEquals(0L, AIProviderRouter.parseRetryAfterFromMessage("no hint here 12345"))
        assertEquals(0L, AIProviderRouter.parseRetryAfterFromMessage(""))
    }

    @Test fun `rate limit error reports wait and never claims inline retry`() {
        val short = AIProviderRouter.classifyRateLimitError("groq", "Please try again in 12s", 12, "req-1")
        assertEquals(AIProviderRouter.ErrorKind.RATE_LIMITED, short.kind)
        assertEquals(12L, short.retryAfterSeconds)
        assertEquals(429, short.httpCode)
        assertEquals("req-1", short.requestId)
        assertEquals("llama-test", AIProviderRouter.classifyRateLimitError("groq", "slow down", 5, "req-2", "llama-test").model)
        assertTrue(short.message!!.contains("12s"))
        assertFalse(short.message!!.contains("Retrying shortly"))

        val plain429 = AIProviderRouter.classifyRateLimitError("groq", "429 Too Many Requests", 0)
        assertEquals(AIProviderRouter.ErrorKind.RATE_LIMITED, plain429.kind)
        assertFalse(plain429.message!!.contains("reported wait"))

        val daily = AIProviderRouter.classifyRateLimitError("groq", "Daily quota exceeded: 429 Too Many Requests", 0)
        assertEquals(AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED, daily.kind)
        assertTrue(daily.message!!.contains("quota"))
        assertTrue(AIProviderRouter.isFallbackEligible(AIProviderRouter.ErrorKind.RATE_LIMITED))
        assertFalse(AIProviderRouter.shouldRetrySameTarget(AIProviderRouter.ErrorKind.RATE_LIMITED))
        assertFalse(AIProviderRouter.canRetryStreamFailure(false, AIProviderRouter.ErrorKind.RATE_LIMITED))
    }
}
