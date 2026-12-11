package com.syna.assistant.brain

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * Regression tests for the shared HTTP transport timeout bug:
 * a millisecond value was applied as NANOSECONDS, so every provider call
 * expired almost instantly.
 */
class ProviderTimeoutUnitTest {

    private var server: ServerSocket? = null

    @After
    fun tearDown() {
        runCatching { server?.close() }
    }

    // --- Deadline math ---------------------------------------------------

    @Test
    fun `full budget keeps the per-call limit`() {
        // 45 s remaining, 18 s per-call limit -> 18 s, not 18 ns.
        assertEquals(18_000L, AIProviderRouter.effectiveCallTimeoutMs(18_000L, 45_000_000_000L))
        assertEquals(90_000L, AIProviderRouter.effectiveCallTimeoutMs(90_000L, 120_000_000_000L))
    }

    @Test
    fun `remaining deadline caps the per-call limit`() {
        // Only 500 ms left -> use 500 ms.
        assertEquals(500L, AIProviderRouter.effectiveCallTimeoutMs(18_000L, 500_000_000L))
        // 1.4 s left -> 1400 ms (truncated toward the deadline).
        assertEquals(1_400L, AIProviderRouter.effectiveCallTimeoutMs(18_000L, 1_400_000_000L))
    }

    @Test
    fun `timeout is never zero or negative`() {
        // Exhausted / tiny deadlines must still yield at least 1 ms so the call
        // is not given a nanosecond-scale budget.
        assertEquals(1L, AIProviderRouter.effectiveCallTimeoutMs(18_000L, 0L))
        assertEquals(1L, AIProviderRouter.effectiveCallTimeoutMs(18_000L, 999_999L))
        assertTrue(AIProviderRouter.effectiveCallTimeoutMs(18_000L, -5L) >= 1L)
    }

    // --- Behavioral proof of millisecond semantics ----------------------

    @Test
    fun `a millisecond call timeout waits for the configured time, not an instant`() {
        // Server accepts the connection but never responds.
        val ss = ServerSocket(0)
        server = ss
        val port = ss.localPort
        val acceptThread = Thread {
            runCatching { ss.accept().use { /* hold open, never respond */ Thread.sleep(5_000) } }
        }
        acceptThread.isDaemon = true
        acceptThread.start()

        val client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url("http://127.0.0.1:$port/never-responds")
            .get()
            .build()

        val started = System.nanoTime()
        val call = client.newCall(request)
        // Exactly the pattern used by the transport, with a 400 ms limit.
        call.timeout().timeout(400L, TimeUnit.MILLISECONDS)
        val failed = runCatching { call.execute().use { it.body?.string() } }.isFailure
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertTrue("call should time out", failed)
        // If 400 were applied as NANOSECONDS it would fail in ~0 ms.
        assertTrue("timed out too early ($elapsedMs ms) - unit regression?", elapsedMs >= 250L)
        assertTrue("timed out too late ($elapsedMs ms)", elapsedMs < 5_000L)
    }
}