package com.syna.assistant

import com.syna.assistant.brain.TokenManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenManagerTest {

    private val tm = TokenManager()

    @Test
    fun `never requests 65536 output tokens`() {
        assertTrue(tm.resolveOutputBudget("openrouter", 65536) <= 4096)
        assertTrue(tm.resolveOutputBudget("openai", 65536) <= 4096)
        assertTrue(tm.resolveOutputBudget("groq", 65536) <= 4096)
        assertTrue(tm.resolveOutputBudget("gemini", 65536) <= 8192)
    }

    @Test
    fun `enforces minimum output token budget`() {
        assertEquals(256, tm.resolveOutputBudget("gemini", 10))
    }

    @Test
    fun `trims older history when context grows`() {
        val longHistory = (1..200).map { i ->
            "user" to "Message $i " + "word ".repeat(150)
        }
        val trimmed = tm.trimHistory(longHistory, "System prompt", "groq", 2048)
        assertTrue(trimmed.size < longHistory.size)
        assertTrue(trimmed.isNotEmpty())
        assertEquals(longHistory.last(), trimmed.last())
    }
}
