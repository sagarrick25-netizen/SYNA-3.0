package com.syna.assistant

import com.syna.assistant.config.RootConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the .env import parsing layer (no Android storage).
 * Persistence, lock and rollback behavior are covered by SettingsStore on device.
 */
class EnvImportTest {

    private val models = """
        {
          "providers": {
            "gemini": {"apiKeyEnvPrefix": "GEMINI_API_KEY", "credentials": {"primary": "GEMINI_API_KEY", "emergency": "GEMINI_EMERGENCY_API_KEY"}},
            "groq":   {"apiKeyEnvPrefix": "GROQ_API_KEY", "credentials": {"primary": "GROQ_API_KEY", "emergency": "GROQ_EMERGENCY_API_KEY"}}
          }
        }
    """.trimIndent()

    private fun config(env: String) = RootConfig.create(env, models)

    @Test
    fun `recognized provider keys become secret slots`() {
        val slots = config("").recognizedCredentialSlots("GEMINI_API_KEY=abc123\nGROQ_API_KEY=xyz789")
        assertEquals(2, slots.size)
        assertEquals("abc123", slots["provider_gemini_primary"])
        assertEquals("xyz789", slots["provider_groq_primary"])
    }

    @Test
    fun `unknown keys and blank values are ignored`() {
        val slots = config("").recognizedCredentialSlots(
            """
            # comment
            UNKNOWN_KEY=value
            GEMINI_API_KEY=
            GROQ_API_KEY=g-key
            """.trimIndent()
        )
        assertEquals(mapOf("provider_groq_primary" to "g-key"), slots)
    }

    @Test
    fun `quoted values comments and CRLF are handled`() {
        val text = "GEMINI_API_KEY='quoted-key'\r\n# comment\r\nGROQ_API_KEY=\"dq-key\"\r\n"
        val slots = config("").recognizedCredentialSlots(text)
        assertEquals("quoted-key", slots["provider_gemini_primary"])
        assertEquals("dq-key", slots["provider_groq_primary"])
    }

    @Test
    fun `malformed lines do not break parsing`() {
        val text = "NOT_A_PAIR\n=missing-key\nGEMINI_API_KEY=ok-key"
        val slots = config("").recognizedCredentialSlots(text)
        assertEquals(mapOf("provider_gemini_primary" to "ok-key"), slots)
    }

    @Test
    fun `emergency credentials map to their own slot`() {
        val slots = config("").recognizedCredentialSlots("GEMINI_EMERGENCY_API_KEY=em-key")
        assertEquals("em-key", slots["provider_gemini_emergency"])
        assertFalse(slots.containsKey("provider_gemini_primary"))
    }

    @Test
    fun `no recognized keys yields empty slots so import can fail safely`() {
        val slots = config("").recognizedCredentialSlots("FOO=bar\nBAZ=")
        assertTrue(slots.isEmpty())
    }
}