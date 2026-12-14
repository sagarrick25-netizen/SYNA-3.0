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
        assertEquals(longHistory.last().second.trim(), trimmed.last().second)
    }

    @Test
    fun `sanitize drops a leading assistant message but keeps user first`() {
        val result = tm.sanitizeHistory(listOf(
            "assistant" to "orphaned reply",
            "user" to "hello",
            "assistant" to "hi",
            "user" to "how are you"
        ))
        assertEquals(listOf("user" to "hello", "assistant" to "hi", "user" to "how are you"), result)
    }

    @Test
    fun `sanitize keeps consecutive user turns so failed legacy turns are not lost`() {
        val result = tm.sanitizeHistory(listOf(
            "user" to "first",
            "user" to "second",
            "assistant" to "reply"
        ))
        assertEquals(listOf("user" to "first", "user" to "second", "assistant" to "reply"), result)
    }

    @Test
    fun `trimming never starts the provider history with an assistant turn`() {
        val history = listOf(
            "user" to "old question " + "x ".repeat(100_000),
            "assistant" to "old answer",
            "user" to "current question"
        )
        val trimmed = tm.trimHistory(history, "System prompt", "groq", 512)
        assertEquals("user", trimmed.first().first)
        assertEquals("user" to "current question", trimmed.last())
    }
}
