package com.syna.assistant.bridge

import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiSetupValidatorTest {
    private fun catalog(modelEnabled: Boolean = true, role: String = "\"CHAT\"", modelId: String = "chat-1"): ModelsCatalog =
        ModelsCatalog.parse(
            """
            {
              "version": 3,
              "providers": {
                "groq": {"enabled": true, "adapter": "groq", "baseUrl": "https://example.invalid"}
              },
              "routing": {
                "provider_priority": ["groq"],
                "roles": {"CHAT": {"models": ["groq::$modelId"]}}
              },
              "model_catalog": {
                "groq::$modelId": {"id": "$modelId", "enabled": $modelEnabled, "roles": [$role], "priority": 1}
              }
            }
            """.trimIndent()
        )

    @Test fun `valid enabled chat route with credential is ready`() {
        val result = AiSetupValidator.evaluate(catalog(), routerEnabled = true) { it == "groq" }
        assertTrue(result.valid)
        assertEquals("ready", result.code)
        assertEquals("groq", result.provider)
        assertEquals("chat-1", result.model)
        assertEquals(1, result.readyRoutes)
    }

    @Test fun `missing credential reports actionable provider guidance without secrets`() {
        val result = AiSetupValidator.evaluate(catalog(), routerEnabled = true) { false }
        assertFalse(result.valid)
        assertEquals("missing_credentials", result.code)
        assertTrue(result.message.contains("groq"))
        assertTrue(result.message.contains(".env"))
        assertTrue(result.missingCredentialProviders.contains("groq"))
    }

    @Test fun `disabled model wrong role paid and routing-off configurations are not valid`() {
        val disabled = AiSetupValidator.evaluate(catalog(modelEnabled = false), true) { true }
        assertFalse(disabled.valid)
        assertEquals("no_eligible_chat_model", disabled.code)

        val wrongRole = AiSetupValidator.evaluate(catalog(role = "\"HEAVY\""), true) { true }
        assertFalse(wrongRole.valid)

        val routingOff = AiSetupValidator.evaluate(catalog(), routerEnabled = false) { true }
        assertFalse(routingOff.valid)
        assertEquals("routing_disabled", routingOff.code)

        val paid = ModelsCatalog.parse(
            """
            {
              "version": 3,
              "providers": {
                "openrouter": {"enabled": true, "adapter": "openrouter", "free_only": true, "baseUrl": "https://example.invalid"}
              },
              "routing": {"roles": {"CHAT": {"models": ["openrouter::paid-model"]}}},
              "model_catalog": {
                "openrouter::paid-model": {"id": "paid-model", "enabled": true, "roles": ["CHAT"],
                  "pricing": {"prompt": "0.01", "completion": "0.02"}, "pricing_verification": "verified", "free_tier_status": "paid"}
              }
            }
            """.trimIndent()
        )
        val paidResult = AiSetupValidator.evaluate(paid, true) { true }
        assertFalse(paidResult.valid)
        assertEquals("no_eligible_chat_model", paidResult.code)
    }
}
