package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveStorageDetectorTest {
    @Test fun `explicit private password request extracts secret and safe acknowledgement`() {
        val request = SensitiveStorageDetector.detect("This is my password: ABC123. Store it privately.")
        assertNotNull(request)
        request!!
        assertEquals("password", request.label)
        assertEquals("password: ABC123", request.content)
        assertTrue(request.sensitive)
        assertTrue(request.explicitPrivate)
        assertTrue(request.storeRequested)
        val placeholder = SensitiveStorageDetector.safePlaceholder(request)
        assertFalse(placeholder.contains("ABC123"))
        assertTrue(placeholder.contains("password"))
    }

    @Test fun `secret shaped messages without storage intent are detected but not stored`() {
        val request = SensitiveStorageDetector.detect("My password is ABC123")
        assertNotNull(request)
        assertEquals("password: ABC123", request!!.content)
        assertFalse(request.storeRequested)
    }

    @Test fun `ordinary questions and statements are not flagged`() {
        assertNull(SensitiveStorageDetector.detect("What is my password?"))
        assertNull(SensitiveStorageDetector.detect("My password is weak"))
        assertNull(SensitiveStorageDetector.detect("Remember that my favourite colour is blue"))
        assertNull(SensitiveStorageDetector.detect("Explain how SQLite transactions work"))
    }

    @Test fun `explicit private note is stripped of directives and sensitive flag is honest`() {
        val privateNote = SensitiveStorageDetector.detect("Save this privately: my bank account number is 123456789")
        assertNotNull(privateNote)
        assertTrue(privateNote!!.sensitive)
        assertFalse(privateNote.content.contains("Save this privately"))
        assertTrue(privateNote.content.contains("123456789"))
        assertFalse(SensitiveStorageDetector.detect("Keep this private: remember to buy milk for breakfast")!!.sensitive)
    }

    @Test fun `redactor removes common secret shapes from excerpts`() {
        val redacted = PrivateSecretRedactor.redact("password: ABC123 token=abcdef123456 sk-abcdefghijklmnop bank account number: 123456789")
        assertFalse(redacted.contains("ABC123"))
        assertFalse(redacted.contains("abcdef123456"))
        assertFalse(redacted.contains("sk-abcdefghijklmnop"))
        assertFalse(redacted.contains("123456789"))
        assertTrue(redacted.contains("[redacted]"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("bank account number: 123456789"))
        assertTrue(MemoryStoragePolicy.appearsToContainSecret("SSN: 123-45-6789"))
    }
}
