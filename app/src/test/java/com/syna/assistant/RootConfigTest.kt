package com.syna.assistant

import com.syna.assistant.config.ModelsCatalog
import com.syna.assistant.config.RootConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for root configuration parsing (.env + models.json).
 * No Android framework classes are used.
 */
class RootConfigTest {

    @Test
    fun `parseEnv ignores comments blanks and malformed lines`() {
        val env = RootConfig.parseEnv(
            """
            # comment
            GEMINI_API_KEY_1=abc123
            GEMINI_API_KEY_2 = 'quoted value'

            INVALID_LINE
            EMPTY=
            =NO_KEY
            """.trimIndent()
        )
        assertEquals("abc123", env["GEMINI_API_KEY_1"])
        assertEquals("quoted value", env["GEMINI_API_KEY_2"])
        assertEquals("", env["EMPTY"])
        assertEquals(2, env.keys.count { it.startsWith("GEMINI_API_KEY_") })
        assertFalse(env.containsKey("INVALID_LINE"))
    }

    @Test
    fun `credentialsFor orders by numeric suffix`() {
        val config = RootConfig.create(
            envText = "GEMINI_API_KEY_2=second\nGEMINI_API_KEY_1=first\nGROQ_API_KEY_1=groq",
            modelsJsonText = """{"providers":{"gemini":{"apiKeyEnvPrefix":"GEMINI_API_KEY"},"groq":{"apiKeyEnvPrefix":"GROQ_API_KEY"}}}"""
        )
        assertEquals(listOf("first", "second"), config.credentialsFor("gemini"))
        assertEquals(listOf("groq"), config.credentialsFor("groq"))
        assertEquals("first", config.firstCredential("gemini"))
        assertTrue(config.credentialsFor("openai").isEmpty())
    }

    @Test
    fun `catalog parses providers models capabilities and routing`() {
        val catalog = ModelsCatalog.parse(
            """
            {
              "providers": {
                "gemini": {
                  "enabled": true,
                  "displayName": "Google Gemini",
                  "apiKeyEnvPrefix": "GEMINI_API_KEY",
                  "models": [
                    {"id": "m-slow", "enabled": true, "priority": 5, "capabilities": {"tools": false}},
                    {"id": "m-fast", "enabled": true, "priority": 1, "capabilities": {"streaming": true, "streamingTools": true, "tools": true, "vision": true}, "tasks": ["simple"]},
                    {"id": "", "enabled": true, "priority": 0},
                    {"id": "m-off", "enabled": false, "priority": 0}
                  ]
                }
              },
              "routing": {
                "fallbackOrder": ["gemini", "groq"],
                "taskPreferences": {"vision": {"requireCapability": "vision"}}
              }
            }
            """.trimIndent()
        )
        // Empty and disabled models are excluded, priority sort applied.
        assertEquals(listOf("m-fast", "m-slow"), catalog.modelIds("gemini"))
        assertEquals("m-fast", catalog.firstModelId("gemini"))
        assertEquals(listOf("m-fast"), catalog.modelsWithCapability("gemini", "vision").map { it.id })
        assertTrue(catalog.enabledModels("gemini").first().capabilities.streamingTools)
        assertEquals(listOf("gemini", "groq"), catalog.routing.fallbackOrder)
        assertEquals("vision", catalog.routing.taskPreferences["vision"]?.requireCapability)
    }

    @Test
    fun `invalid catalog json yields empty catalog instead of throwing`() {
        val catalog = ModelsCatalog.parse("{not valid json")
        assertTrue(catalog.providers.isEmpty())
        assertNull(catalog.firstModelId("gemini"))
    }

    @Test
    fun `primary provider resolution order`() {
        val fromEnv = RootConfig.create(
            "SYNA_PRIMARY_PROVIDER=groq",
            """{"routing":{"primaryProvider":"openai"}}"""
        )
        assertEquals("groq", fromEnv.primaryProvider())

        val fromCatalog = RootConfig.create("", """{"routing":{"primaryProvider":"openai"}}""")
        assertEquals("openai", fromCatalog.primaryProvider())

        val fromFallback = RootConfig.create("", "{}")
        assertEquals("gemini", fromFallback.primaryProvider())
    }

    @Test
    fun `disabled provider exposes no selectable models`() {
        val catalog = ModelsCatalog.parse(
            """
            {"providers":{"opencode_zen":{"enabled":false,"models":[
              {"id":"m", "enabled":true, "priority":1, "roles":["CHAT"]}
            ]}}}
            """.trimIndent()
        )
        assertTrue(catalog.enabledModels("opencode_zen").isEmpty())
        assertNull(catalog.firstModelId("opencode_zen"))
        assertTrue(catalog.enabledProviderIds().isEmpty())
    }

    @Test
    fun `router can be disabled from env`() {
        assertFalse(RootConfig.create("SYNA_ROUTER_ENABLED=false", "{}").routerEnabled())
        assertTrue(RootConfig.create("SYNA_ROUTER_ENABLED=true", "{}").routerEnabled())
        assertTrue(RootConfig.create("", "{}").routerEnabled())
    }
}
