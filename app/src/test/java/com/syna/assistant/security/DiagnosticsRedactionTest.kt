package com.syna.assistant.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Redaction regression tests for diagnostics. These run on the JVM because
 * [PrivacyController.sanitizeForLogs] is a pure companion function.
 *
 * Synthetic keys are assembled at runtime so no key-shaped literal is stored
 * in the repository.
 */
class DiagnosticsRedactionTest {

    private fun k(vararg parts: String) = parts.joinToString("")

    private fun redact(raw: String) = PrivacyController.sanitizeForLogs(raw)

    @Test
    fun `known provider key shapes are redacted`() {
        val cases = listOf(
            k("AIza", "SyDummyGeminiKey123456789012345"),
            k("sk-", "proj-abcdef1234567890"),
            k("gsk_", "abcdefghijklmnop1234"),
            k("nvapi-", "abcdefghijklmnop1234"),
            k("hf_", "abcdefghijklmnop1234"),
            k("xai-", "abcdefghijklmnop1234"),
            k("pplx-", "abcdefghijklmnop1234")
        )
        for (secret in cases) {
            val clean = redact("request failed with $secret at endpoint")
            assertFalse("Secret leaked: $secret", clean.contains(secret))
            assertTrue("Expected redaction marker for $secret", clean.contains("[REDACTED]"))
        }
    }

    @Test
    fun `authorization bearer headers are redacted`() {
        val token = k("abc.def.", "ghi123456")
        val clean = redact("Authorization: Bearer $token")
        assertFalse(clean.contains(token))
        assertTrue(clean.contains("[REDACTED]"))
    }

    @Test
    fun `labelled values are redacted but labels stay readable`() {
        val value1 = k("supersecret", "value")
        val value2 = k("hunter", "2")
        val value3 = k("abcdef", "123456")
        val clean = redact("api_key=$value1 password: $value2 token=$value3")
        assertFalse(clean.contains(value1))
        assertFalse(clean.contains(value2))
        assertFalse(clean.contains(value3))
        assertTrue(clean.contains("api_key=[REDACTED]"))
        assertTrue(clean.contains("password=[REDACTED]"))
        assertTrue(clean.contains("token=[REDACTED]"))
    }

    @Test
    fun `ordinary diagnostic text is preserved`() {
        val message = "ProviderMs 486 TotalMs 739 model nvidia/nemotron-3.5-super-vl:free"
        assertEquals(message, redact(message))
    }

    @Test
    fun `empty input stays empty`() {
        assertEquals("", redact(""))
    }
}
