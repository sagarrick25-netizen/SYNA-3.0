package com.syna.assistant.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DiagnosticFingerprintTest {

    @Test
    fun `errors deduplicate across requests by root cause`() {
        val first = DiagnosticFingerprint.compute(
            category = "ERROR",
            type = "AIProvider:READ_TIMEOUT",
            message = "The provider timed out",
            source = "groq",
            correlationId = "request-a"
        )
        val second = DiagnosticFingerprint.compute(
            category = "ERROR",
            type = "AIProvider:READ_TIMEOUT",
            message = "The provider timed out",
            source = "groq",
            correlationId = "request-b"
        )
        assertEquals(first, second)
    }

    @Test
    fun `different root causes remain separate`() {
        val timeout = DiagnosticFingerprint.compute("ERROR", "Timeout", "Read timed out", "groq", "r")
        val rejected = DiagnosticFingerprint.compute("ERROR", "Auth", "Read timed out", "groq", "r")
        assertNotEquals(timeout, rejected)
    }

    @Test
    fun `timeline events keep request identity`() {
        val first = DiagnosticFingerprint.compute(
            category = "EVENT", type = "RequestCancelled", message = "Stopped", source = "WebAppBridge",
            correlationId = "request-a", metadata = "{\"outcome\":\"cancelled\"}"
        )
        val second = DiagnosticFingerprint.compute(
            category = "EVENT", type = "RequestCancelled", message = "Stopped", source = "WebAppBridge",
            correlationId = "request-b", metadata = "{\"outcome\":\"cancelled\"}"
        )
        assertNotEquals(first, second)
    }
}
