package com.syna.assistant

import com.syna.assistant.brain.ApiCredential
import com.syna.assistant.brain.ConfiguredRoutePlanner
import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfiguredRoutePlannerTest {
    private fun catalog(models: String = """{"gemini": ["g1", "g2"], "groq": ["q1"]}"""): ModelsCatalog {
        val providers = org.json.JSONObject(models)
        val config = org.json.JSONObject().put("routing", org.json.JSONObject()
            .put("primaryProvider", "gemini")
            .put("fallbackOrder", org.json.JSONArray(listOf("gemini", "groq", "openai"))))
        val providerConfig = org.json.JSONObject()
        for (provider in providers.keys()) {
            val modelArray = providers.getJSONArray(provider)
            val modelsArray = org.json.JSONArray()
            for (i in 0 until modelArray.length()) {
                modelsArray.put(org.json.JSONObject().put("id", modelArray.getString(i)).put("priority", i + 1))
            }
            providerConfig.put(provider, org.json.JSONObject().put("enabled", provider != "openai")
                .put("models", modelsArray))
        }
        config.put("providers", providerConfig)
        return ModelsCatalog.parse(config.toString())
    }

    private fun credential(provider: String, key: String, suffix: String) =
        ApiCredential(provider, key, "$provider#$suffix", "env")

    @Test
    fun `empty model catalog produces no guessed routes`() {
        val empty = ModelsCatalog.parse("""{"providers":{"gemini":{"enabled":true,"models":[]}}}""")
        val routes = ConfiguredRoutePlanner.plan(empty, "gemini", emptyMap()) { emptyList() }
        assertTrue(routes.isEmpty())
    }

    @Test fun `unverified Zen and future local Hugging Face providers are not remote fallbacks`() {
        val cat = ModelsCatalog.parse("""
          {"version":2,"routing":{"provider_priority":["opencode_zen","huggingface"]},
           "providers":{"opencode_zen":{"enabled":true,"adapter":"unverified"},"huggingface":{"enabled":true,"adapter":"local_model_extension"}},
           "model_catalog":{"opencode_zen::m":{"id":"m","enabled":true,"priority":1,"roles":["CHAT"]},"huggingface::m":{"id":"m","enabled":true,"priority":1,"roles":["CHAT"]}}}
        """)
        val routes = ConfiguredRoutePlanner.plan(cat, "", mapOf(
            "opencode_zen" to listOf(credential("opencode_zen", "zen", "1")),
            "huggingface" to listOf(credential("huggingface", "hf", "1"))
        )) { provider -> cat.enabledModels(provider) }
        assertTrue(routes.isEmpty())
    }

    @Test
    fun `primary credential tries configured models before the next provider`() {
        val cat = catalog()
        val keys = mapOf(
            "gemini" to listOf(credential("gemini", "g-key-1", "1"), credential("gemini", "g-key-2", "2")),
            "groq" to listOf(credential("groq", "q-key-1", "1"))
        )
        val routes = ConfiguredRoutePlanner.plan(cat, "gemini", keys) { provider ->
            cat.enabledModels(provider)
        }
        assertEquals(
            listOf(
                "gemini/g1/g-key-1", "gemini/g2/g-key-1", "groq/q1/q-key-1"
            ),
            routes.map { "${it.provider}/${it.model}/${it.credential.apiKey}" }
        )
    }

    @Test
    fun `provider credentials never cross provider boundaries or include disabled providers`() {
        val cat = catalog("""{"gemini":["g1"],"groq":["q1"],"openai":["o1"]}""")
        val routes = ConfiguredRoutePlanner.plan(cat, "gemini", mapOf(
            "gemini" to listOf(credential("gemini", "gemini-secret", "1")),
            "groq" to listOf(credential("groq", "groq-secret", "1")),
            "openai" to listOf(credential("openai", "openai-secret", "1"))
        )) { provider -> cat.enabledModels(provider) }
        assertEquals(listOf("gemini" to "gemini-secret", "groq" to "groq-secret"), routes.map { it.provider to it.credential.apiKey })
    }

    @Test fun `version two uses configured provider priority and role model ordering`() {
        val cat = ModelsCatalog.parse("""
          {"version":2,"routing":{"provider_priority":["groq","gemini"],"roles":{"CHAT":{"models":["groq::q2","groq::q1","gemini::g1"]}}},
           "providers":{"groq":{"enabled":true,"adapter":"groq"},"gemini":{"enabled":true,"adapter":"gemini"}},
           "model_catalog":{"groq::q1":{"id":"q1","enabled":true,"priority":2,"roles":["CHAT"]},"groq::q2":{"id":"q2","enabled":true,"priority":1,"roles":["CHAT"]},"gemini::g1":{"id":"g1","enabled":true,"priority":1,"roles":["CHAT"]}}}
        """)
        val routes = ConfiguredRoutePlanner.plan(cat, "gemini", mapOf(
            "groq" to listOf(credential("groq", "q-key", "1")),
            "gemini" to listOf(credential("gemini", "g-key", "1"))
        )) { provider -> cat.enabledModels(provider) }
        assertEquals(listOf("groq/q2", "groq/q1", "gemini/g1"), routes.map { "${it.provider}/${it.model}" })
    }
}
