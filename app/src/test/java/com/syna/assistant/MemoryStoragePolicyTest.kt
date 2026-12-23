package com.syna.assistant

import com.syna.assistant.memory.MemoryStoragePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryStoragePolicyTest {
    @Test
    fun `default disk budget is 100 MiB and requested budgets are bounded`() {
        assertEquals(100L * 1024 * 1024, MemoryStoragePolicy.DEFAULT_BUDGET_BYTES)
        assertEquals(MemoryStoragePolicy.MIN_BUDGET_BYTES, MemoryStoragePolicy.clampBudget(1))
        assertEquals(MemoryStoragePolicy.MAX_BUDGET_BYTES, MemoryStoragePolicy.clampBudget(Long.MAX_VALUE))
    }

    @Test
    fun `budget check includes over-limit sidecar storage amount`() {
        val budget = MemoryStoragePolicy.DEFAULT_BUDGET_BYTES
        assertTrue(MemoryStoragePolicy.isWithinBudget(budget - 1, budget))
        assertFalse(MemoryStoragePolicy.isWithinBudget(budget + 1, budget))
    }

    @Test
    fun `fts query treats punctuation as data and bounds tokens`() {
        assertEquals("\"What\" OR \"AI\"", MemoryStoragePolicy.ftsMatchExpression("What is AI?"))
        assertNull(MemoryStoragePolicy.ftsMatchExpression("! ?"))
        assertTrue(MemoryStoragePolicy.ftsMatchExpression((1..20).joinToString(" ") { "term$it" })!!.split(" OR ").size <= 8)
    }

    @Test
    fun `secret-shaped content is rejected before memory persistence`() {
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("api_key=very_secret_token_123456"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("Bearer abcdefghijklmnopq"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("This is my password: ABC123"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("My password is ABC123"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("My PIN is 4821"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("token=abcdef123456"))
        assertFalse(MemoryStoragePolicy.appearsToContainSecret("I prefer short code examples"))
        assertFalse(MemoryStoragePolicy.appearsToContainSecret("My password is weak"))
        assertFalse(MemoryStoragePolicy.appearsToContainSecret("The secret is wonderful"))
    }
}
