package com.syna.assistant.brain

import com.syna.assistant.config.ModelsCatalog
import com.syna.assistant.config.ModelRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteDiagnosisTest {

    private fun catalog() = ModelsCatalog.parse(
        """
        {
          "version": 3,
          "providers": {
            "gemini": {"enabled": true, "baseUrl": "https://example.invalid"},
            "groq": {"enabled": true, "baseUrl": "https://example.invalid"}
          },
          "routing": {
            "roles": {
              "CHAT": {"models": ["gemini::gemini-chat", "groq::gpt-oss-20b"]}
            }
          },
          "model_catalog": {
            "gemini::gemini-chat": {"id": "gemini-chat", "enabled": false, "roles": ["CHAT"], "priority": 1},
            "groq::gpt-oss-20b": {"id": "gpt-oss-20b", "enabled": true, "roles": ["CHAT"], "priority": 1}
          }
        }
        """.trimIndent()
    )

    private fun task() = TaskSpec(
        primaryRole = ModelRole.CHAT,
        estimatedContextTokens = 100,
        minimumOutputTokens = 256
    )

    private fun input(
        quotaCooldownMs: Long = 0L,
        credential: ApiCredential? = ApiCredential("groq", "secret-key", "groq#abc123", "primary")
    ) = RouteDiagnosis.Input(
        catalog = catalog(),
        task = task(),
        routerEnabled = true,
        credentialFor = { provider -> if (provider == "groq") credential else null },
        credentialCooldownMs = { 0L },
        providerCooldownMs = { 0L },
        modelCooling = { _, _ -> false },
        quotaCooldownMs = { _, _, _ -> quotaCooldownMs }
    )

    @Test fun `rate limited single chat route is reported with cooldown and disabled peers`() {
        val message = RouteDiagnosis.explain(input(quotaCooldownMs = 20_000L))
        assertTrue(message.contains("No CHAT route is currently eligible"))
        assertTrue(message.contains("groq::gpt-oss-20b"))
        assertTrue(message.contains("rate-limited for 20s"))
        assertTrue(message.contains("Disabled in models.json"))
        assertTrue(message.contains("gemini::gemini-chat"))
        assertTrue(message.contains("Wait for the cooldown"))
        assertFalse(message.contains("secret-key"))
    }

    @Test fun `missing credential is named instead of guessed`() {
        val message = RouteDiagnosis.explain(input(credential = null))
        assertTrue(message.contains("groq (no API key)"))
        assertTrue(message.contains("add the missing credential"))
    }

    @Test fun `provider cooldown and model cooldown are distinct evidence`() {
        val base = input()
        val provider = RouteDiagnosis.explain(base.copy(providerCooldownMs = { 5_000L }))
        assertTrue(provider.contains("provider cooling for 5s"))
        val model = RouteDiagnosis.explain(base.copy(modelCooling = { _, _ -> true }))
        assertTrue(model.contains("model cooling"))
    }

    @Test fun `routing disabled and empty role pool have explicit messages`() {
        assertTrue(RouteDiagnosis.explain(input().copy(routerEnabled = false)).contains("routing is disabled"))
        val empty = ModelsCatalog.parse("""{"version":3,"providers":{},"routing":{}}""")
        val message = RouteDiagnosis.explain(input().copy(catalog = empty))
        assertTrue(message.contains("no CHAT model pool"))
    }
}
