package com.syna.assistant.brain

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptContinuityPolicyTest {
    private fun fact(key: String, value: String, category: String = "profile"): JSONObject =
        JSONObject().put("key", key).put("value", value).put("category", category)
            .put("memoryType", "semantic").put("sourceType", "explicit_user")
            .put("verificationStatus", "user_verified").put("confidence", 1.0)
            .put("importance", 8)

    @Test fun `continuity read is skipped for ordinary chat and enabled for profile turns`() {
        assertFalse(PromptContinuityPolicy.needsContinuity("what is the capital of France"))
        assertFalse(PromptContinuityPolicy.needsContinuity("open YouTube"))
        assertTrue(PromptContinuityPolicy.needsContinuity("what do you know about me"))
        assertTrue(PromptContinuityPolicy.needsContinuity("what is my favorite color"))
        assertTrue(PromptContinuityPolicy.needsContinuity("meri pasand kya hai"))
    }

    @Test fun `only query relevant facts are injected and output stays bounded`() {
        val facts = JSONArray()
            .put(fact("favorite_color", "blue"))
            .put(fact("project_atlas_owner", "Asha", "project"))
            .put(fact("home_address", "Mars", "profile"))
        val relevant = PromptContinuityPolicy.selectLines("what is my favorite color", facts, false)
        assertEquals(1, relevant.size)
        assertTrue(relevant.single().contains("favorite_color: blue"))
        assertFalse(relevant.single().contains("project_atlas_owner"))

        val many = JSONArray()
        repeat(30) { many.put(fact("favorite_$it", "value-".repeat(80))) }
        val bounded = PromptContinuityPolicy.selectLines("what do you know about me", many, false)
        assertTrue(bounded.isNotEmpty())
        assertTrue(bounded.sumOf { it.length } <= 2_400)
    }
}
