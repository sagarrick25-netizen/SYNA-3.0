package com.syna.assistant.bridge

import com.syna.assistant.config.RootConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderConfigManagerTest {

    private class FakeSecrets : ProviderSecretStore {
        val values = mutableMapOf<String, String>()
        var failWriteFor: (String) -> Boolean = { false }

        override fun get(key: String): String = values[key].orEmpty()
        override fun put(key: String, value: String) {
            if (failWriteFor(key)) throw IllegalStateException("simulated storage failure")
            values[key] = value
        }
        override fun delete(key: String) { values.remove(key) }
    }

    private class FakeState : ProviderConfigStateStore {
        override var locked: Boolean = false
        override var fileName: String = ""
        override var importedAt: Long = 0L
    }

    private val models = """
        {
          "providers": {
            "gemini": {"display_name": "Google Gemini", "enabled": true,
              "credentials": {"primary": "GEMINI_API_KEY", "emergency": "GEMINI_EMERGENCY_API_KEY"}},
            "groq": {"display_name": "Groq", "enabled": true,
              "credentials": {"primary": "GROQ_API_KEY", "emergency": "GROQ_EMERGENCY_API_KEY"}},
            "opencode_zen": {"display_name": "OpenCode Zen", "enabled": false,
              "credentials": {"primary": "OPENCODE_ZEN_API_KEY"}}
          }
        }
    """.trimIndent()

    private fun config() = RootConfig.create("", models)

    private fun manager(secrets: FakeSecrets = FakeSecrets(), state: FakeState = FakeState()) =
        Triple(ProviderConfigManager(config(), secrets, state), secrets, state)

    @Test
    fun `successful import stores recognized slots and locks configuration`() {
        val (m, secrets, state) = manager()
        val count = m.import("GEMINI_API_KEY=a-key\nGROQ_API_KEY=g-key", "my.env")

        assertEquals(2, count)
        assertTrue(state.locked)
        assertEquals("my.env", state.fileName)
        assertTrue(state.importedAt > 0L)
        assertEquals("a-key", secrets.get("provider_gemini_primary"))
        assertEquals("g-key", secrets.get("provider_groq_primary"))
    }

    @Test
    fun `duplicate keys use the last value`() {
        val (m, secrets, _) = manager()
        m.import("GROQ_API_KEY=first\nGROQ_API_KEY=second")
        assertEquals("second", secrets.get("provider_groq_primary"))
    }

    @Test
    fun `quoted values comments CRLF and emergency slots are handled`() {
        val (m, secrets, _) = manager()
        m.import("# comment\r\nGEMINI_API_KEY='quoted'\r\nGROQ_EMERGENCY_API_KEY=\"em\"\r\n")
        assertEquals("quoted", secrets.get("provider_gemini_primary"))
        assertEquals("em", secrets.get("provider_groq_emergency"))
    }

    @Test
    fun `empty or unrecognized file fails without touching existing configuration`() {
        val (m, secrets, state) = manager()
        m.import("GROQ_API_KEY=keep-me", "first.env")

        val before = secrets.values.toMap()
        val failure = runCatching { m.import("UNKNOWN_KEY=value\n# nothing usable") }
        assertTrue(failure.isFailure)
        assertEquals(before, secrets.values)
        assertTrue(state.locked)
        assertEquals("first.env", state.fileName)
    }

    @Test
    fun `failed replacement rolls back every previous credential`() {
        val secrets = FakeSecrets()
        val state = FakeState()
        val (first, _, _) = manager(secrets, state)
        first.import("GEMINI_API_KEY=old-gemini\nGROQ_API_KEY=old-groq", "first.env")

        // Fail while writing the second slot of the replacement.
        secrets.failWriteFor = { it == "provider_groq_primary" }
        val (second, _, _) = manager(secrets, state)
        val failure = runCatching {
            second.import("GEMINI_API_KEY=new-gemini\nGROQ_API_KEY=new-groq", "second.env")
        }

        assertTrue(failure.isFailure)
        assertEquals("old-gemini", secrets.get("provider_gemini_primary"))
        assertEquals("old-groq", secrets.get("provider_groq_primary"))
        assertTrue("Lock state must be preserved", state.locked)
        assertEquals("first.env", state.fileName)
    }

    @Test
    fun `successful replacement updates the correct provider slot`() {
        val (m, secrets, state) = manager()
        m.import("GROQ_API_KEY=old\nGEMINI_API_KEY=gemini", "first.env")
        m.import("GROQ_API_KEY=new", "second.env")

        assertEquals("new", secrets.get("provider_groq_primary"))
        assertEquals("gemini", secrets.get("provider_gemini_primary"))
        assertEquals("second.env", state.fileName)
        assertTrue(state.locked)
    }

    @Test
    fun `unlock keeps credentials and state persists across a restart`() {
        val secrets = FakeSecrets()
        val state = FakeState()
        val (first, _, _) = manager(secrets, state)
        first.import("GROQ_API_KEY=persisted", "persist.env")
        first.unlock()

        assertFalse(state.locked)
        // Simulate process restart: new manager, same backing stores.
        val (restarted, _, restartedState) = manager(secrets, state)
        restarted.unlock() // no-op, proves state reads from the store
        assertFalse(restartedState.locked)
        assertEquals("persisted", secrets.get("provider_groq_primary"))
        assertTrue(restarted.status().getBoolean("locked") == false)
        assertEquals("persist.env", restarted.status().getString("fileName"))
    }

    @Test
    fun `remove deletes provider credentials and resets lock`() {
        val (m, secrets, state) = manager()
        m.import("GROQ_API_KEY=x\nGROQ_EMERGENCY_API_KEY=y", "remove.env")
        m.remove()

        assertEquals("", secrets.get("provider_groq_primary"))
        assertEquals("", secrets.get("provider_groq_emergency"))
        assertFalse(state.locked)
        assertEquals("", state.fileName)
        assertEquals(0L, state.importedAt)
    }

    @Test
    fun `status exposes no secret values and never claims connected`() {
        val (m, _, _) = manager()
        m.import("GROQ_API_KEY=super-secret-value", "status.env")
        val status = m.status()

        assertFalse(status.toString().contains("super-secret-value"))
        assertTrue(status.getBoolean("locked"))
        val providers = status.getJSONArray("providers")
        var groqStatus = ""
        var zenStatus = ""
        for (i in 0 until providers.length()) {
            val p = providers.getJSONObject(i)
            when (p.getString("id")) {
                "groq" -> groqStatus = p.getString("status")
                "opencode_zen" -> zenStatus = p.getString("status")
            }
            assertFalse(p.getString("connection") == "connected")
        }
        assertEquals("not_tested", groqStatus)
        assertEquals("disabled", zenStatus)
    }
}
