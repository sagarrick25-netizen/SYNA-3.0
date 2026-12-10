package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole
import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoleRoutingTest {
    private fun catalog() = ModelsCatalog.parse("""
      {"version":2,"routing":{"provider_priority":["gemini","groq"],"roles":{
        "CHAT":{"models":["gemini::chat-1","groq::chat-2"]},
        "HEAVY":{"models":["gemini::heavy-1","groq::heavy-2"]},
        "TASK":{"models":["groq::tool-1"]},
        "LONG":{"minimum_context_tokens":200000,"models":["groq::long-1"]}},"fallbackOrder":["groq"]},
       "providers":{"gemini":{"enabled":true,"baseUrl":"https://example.invalid"},"groq":{"enabled":true,"baseUrl":"https://example.invalid"}},
       "model_catalog":{
         "gemini::chat-1":{"id":"chat-1","enabled":true,"priority":1,"roles":["CHAT"]},
         "gemini::heavy-1":{"id":"heavy-1","enabled":true,"priority":1,"roles":["HEAVY"]},
         "groq::chat-2":{"id":"chat-2","enabled":true,"priority":1,"roles":["CHAT"]},
         "groq::heavy-2":{"id":"heavy-2","enabled":true,"priority":1,"roles":["HEAVY"]},
         "groq::tool-1":{"id":"tool-1","enabled":true,"priority":1,"roles":["TASK"],"contextWindow":32000,"capabilities":{"tools":true},"capability_verification":{"tools":"verified"}},
         "groq::long-1":{"id":"long-1","enabled":true,"priority":1,"roles":["LONG"],"contextWindow":256000}
       }}
    """.trimIndent())

    @Test fun `chat and heavy candidate pools remain isolated`() {
        val selector = ModelSelector(catalog())
        assertEquals(listOf("chat-1"), selector.selectModels("gemini", TaskClassifier.classify("hello")).map { it.id })
        assertEquals(listOf("heavy-1"), selector.selectModels("gemini", TaskClassifier.classify("write Kotlin code")).map { it.id })
        assertEquals(listOf("chat-1"), selector.selectModels("gemini", TaskSpec(
            primaryRole = ModelRole.CHAT, estimatedContextTokens = 1
        )).map { it.id })
    }

    @Test fun `task requires verified declared capability`() {
        val selector = ModelSelector(catalog())
        val task = TaskSpec(ModelRole.TASK, requiredCapabilities = setOf("tool_calling"), estimatedContextTokens = 500)
        assertEquals(listOf("tool-1"), selector.selectModels("groq", task).map { it.id })
        assertTrue(selector.selectModels("gemini", task).isEmpty())
    }

    @Test fun `long route enforces known context capacity`() {
        val selector = ModelSelector(catalog())
        val long = TaskSpec(ModelRole.LONG, estimatedContextTokens = 220_000, minimumOutputTokens = 4_000)
        assertEquals(listOf("long-1"), selector.selectModels("groq", long).map { it.id })
    }

    @Test fun `task tiers select only their configured task candidates`() {
        val selector = ModelSelector(tierCatalog())
        fun task(tier: TaskTier) = TaskSpec(ModelRole.TASK, estimatedContextTokens = 500, taskTier = tier)
        assertEquals(listOf("normal-tool"), selector.selectModels("groq", task(TaskTier.NORMAL)).map { it.id })
        assertEquals(listOf("medium-tool"), selector.selectModels("groq", task(TaskTier.MEDIUM)).map { it.id })
        assertEquals(listOf("heavy-tool"), selector.selectModels("groq", task(TaskTier.HEAVY)).map { it.id })
    }

    @Test fun `configured empty tier never falls back to task role pool`() {
        val selector = ModelSelector(tierCatalog(emptyNormalTier = true))
        val normal = TaskSpec(ModelRole.TASK, estimatedContextTokens = 500, taskTier = TaskTier.NORMAL)
        assertTrue(selector.selectModels("groq", normal).isEmpty())
    }

    @Test fun `schema three requires both role and tier allowlists`() {
        val catalog = ModelsCatalog.parse("""
          {"version":3,"routing":{"roles":{"TASK":{"models":[]}},
           "task_tiers":{"normal":["groq::only-tier-list"],"medium":[],"heavy":[]}},
           "providers":{"groq":{"enabled":true,"baseUrl":"https://example.invalid"}},
           "model_catalog":{"groq::only-tier-list":{"id":"only-tier-list","enabled":true,"roles":["TASK"]}}}
        """.trimIndent())
        val task = TaskSpec(ModelRole.TASK, estimatedContextTokens = 1)
        assertTrue(ModelSelector(catalog).selectModels("groq", task).isEmpty())
    }

    @Test fun `tier configuration preserves exact case sensitive model identity`() {
        val catalog = ModelsCatalog.parse("""
          {"version":3,"routing":{"roles":{"TASK":{"models":["groq::MiXeD-Model"]}},
           "task_tiers":{"normal":["GROQ::MiXeD-Model"],"medium":[],"heavy":[]}},
           "providers":{"groq":{"enabled":true,"baseUrl":"https://example.invalid"}},
           "model_catalog":{"groq::MiXeD-Model":{"id":"MiXeD-Model","enabled":true,"roles":["TASK"]}}}
        """.trimIndent())
        val task = TaskSpec(ModelRole.TASK, estimatedContextTokens = 1)
        assertEquals(listOf("MiXeD-Model"), ModelSelector(catalog).selectModels("groq", task).map { it.id })
    }

    private fun tierCatalog(emptyNormalTier: Boolean = false) = ModelsCatalog.parse("""
      {"version":3,"routing":{"provider_priority":["groq"],"roles":{"TASK":{"models":["groq::normal-tool","groq::medium-tool","groq::heavy-tool"]}},
       "task_tiers":{"normal":${if (emptyNormalTier) "[]" else "[\"groq::normal-tool\"]"},"medium":["groq::medium-tool"],"heavy":["groq::heavy-tool"]}},
       "providers":{"groq":{"enabled":true,"baseUrl":"https://example.invalid"}},
       "model_catalog":{
         "groq::normal-tool":{"id":"normal-tool","enabled":true,"priority":1,"roles":["TASK"],"capabilities":{"tools":true},"capability_verification":{"tools":"verified"}},
         "groq::medium-tool":{"id":"medium-tool","enabled":true,"priority":1,"roles":["TASK"],"capabilities":{"tools":true},"capability_verification":{"tools":"verified"}},
         "groq::heavy-tool":{"id":"heavy-tool","enabled":true,"priority":1,"roles":["TASK"],"capabilities":{"tools":true},"capability_verification":{"tools":"verified"}}
       }}
    """.trimIndent())
}
