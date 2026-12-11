package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole
import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class OpenRouterFreeOnlyPolicyTest {
    private fun select(id: String, pricing: String, pricingStatus: String = "verified"): List<String> {
        val catalog = ModelsCatalog.parse("""
          {"version":3,"routing":{"provider_priority":["openrouter"],"roles":{"CHAT":{"models":["openrouter::$id"]}},
            "task_tiers":{"normal":[],"medium":[],"heavy":[]}},
           "providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid"}},
           "model_catalog":{"openrouter::$id":{"id":"$id","enabled":true,"priority":1,"roles":["CHAT"],
             "verification_status":"verified","availability_status":"available","free_tier_status":"verified",
             "pricing_verification":"$pricingStatus","pricing":$pricing}}}
        """.trimIndent())
        return ModelSelector(catalog).selectModels("openrouter", TaskSpec(ModelRole.CHAT, estimatedContextTokens = 1)).map { it.id }
    }

    @Test fun `verified zero price allowlisted model is selectable`() {
        assertEquals(listOf("nvidia/nemotron-3.5-super-vl:free"), select(
            "nvidia/nemotron-3.5-super-vl:free", "{\"prompt\":\"0\",\"completion\":\"0\"}"
        ))
    }

    @Test fun `paid price is rejected even when model ID looks free`() {
        assertTrue(select("nvidia/nemotron-3.5-super-vl:free", "{\"prompt\":\"0.000001\",\"completion\":\"0\"}").isEmpty())
    }

    @Test fun `unknown price is rejected`() {
        assertTrue(select("nvidia/nemotron-3.5-super-vl:free", "null", "unknown").isEmpty())
    }

    @Test fun `unlisted future catalog model cannot bypass immutable allowlist`() {
        assertTrue(select("vendor/new-model:free", "{\"prompt\":\"0\",\"completion\":\"0\"}").isEmpty())
    }

    @Test fun `dynamic free router is rejected because routed model identity is unknown`() {
        assertTrue(select("openrouter/free", "{\"prompt\":\"0\",\"completion\":\"0\"}").isEmpty())
    }

    @Test fun `paid fallback stays blocked after verified free route cools down`() {
        val catalog = ModelsCatalog.parse("""
          {"version":3,"routing":{"provider_priority":["openrouter"],"roles":{"HEAVY":{"models":[
            "openrouter::nvidia/nemotron-3.5-super-vl:free","openrouter::vendor/paid-model"]}},
            "task_tiers":{"normal":[],"medium":[],"heavy":[]}},
           "providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid"}},
           "model_catalog":{
             "openrouter::nvidia/nemotron-3.5-super-vl:free":{"id":"nvidia/nemotron-3.5-super-vl:free","enabled":true,"roles":["HEAVY"],"pricing":{"prompt":"0","completion":"0"},"pricing_verification":"verified","free_tier_status":"verified"},
             "openrouter::vendor/paid-model":{"id":"vendor/paid-model","enabled":true,"roles":["HEAVY"],"pricing":{"prompt":"0.01","completion":"0.02"},"pricing_verification":"verified","free_tier_status":"paid"}
           }}
        """.trimIndent())
        val selector = ModelSelector(catalog)
        val task = TaskSpec(ModelRole.HEAVY, estimatedContextTokens = 1)
        assertEquals(listOf("nvidia/nemotron-3.5-super-vl:free"), selector.selectModels("openrouter", task).map { it.id })
        selector.markModelFailed("openrouter", "nvidia/nemotron-3.5-super-vl:free", cooldownMs = 60_000)
        assertTrue("No paid fallback may be selected", selector.selectModels("openrouter", task).isEmpty())
    }

    @Test fun `request guard accepts only model metadata matching its exact identity`() {
        val catalog = ModelsCatalog.parse("""
          {"version":3,"providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid"}},
           "model_catalog":{"openrouter::nvidia/nemotron-3.5-super-vl:free":{"id":"nvidia/nemotron-3.5-super-vl:free","enabled":true,"roles":["HEAVY"],"pricing":{"prompt":"0","completion":"0"},"pricing_verification":"verified","free_tier_status":"verified"}}}
        """.trimIndent())
        val free = catalog.providers.getValue("openrouter").models.single()
        assertTrue(OpenRouterFreeOnlyPolicy.isAllowed("openrouter", free.id, free))
        assertFalse(OpenRouterFreeOnlyPolicy.isAllowed("openrouter", "vendor/paid-model", free))
    }

    @Test fun `a catalog containing only paid models selects nothing`() {
        val catalog = ModelsCatalog.parse("""
          {"version":3,"routing":{"provider_priority":["openrouter"],"roles":{"CHAT":{"models":["openrouter::vendor/paid-model"]}},
            "task_tiers":{"normal":[],"medium":[],"heavy":[]}},
           "providers":{"openrouter":{"enabled":true,"baseUrl":"https://example.invalid"}},
           "model_catalog":{"openrouter::vendor/paid-model":{"id":"vendor/paid-model","enabled":true,"roles":["CHAT"],
             "pricing":{"prompt":"0.001","completion":"0.002"},"pricing_verification":"verified","free_tier_status":"paid"}}}
        """.trimIndent())
        val selected = ModelSelector(catalog).selectModels("openrouter", TaskSpec(ModelRole.CHAT, estimatedContextTokens = 1))
        assertTrue("Paid-only catalog must never be selected", selected.isEmpty())
    }

    @Test fun `missing or negative pricing is rejected even for an allowlisted ID`() {
        assertTrue(select("nvidia/nemotron-3.5-super-vl:free", "{\"prompt\":\"-0.1\",\"completion\":\"0\"}").isEmpty())
        assertTrue(select("nvidia/nemotron-3.5-super-vl:free", "{\"prompt\":\"0\"}").isEmpty())
    }
}
