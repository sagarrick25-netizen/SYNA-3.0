package com.syna.assistant.intelligence

import com.syna.assistant.brain.ContextEngine
import com.syna.assistant.bridge.SettingsStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Produces context-aware recommendations in INFORM, RECOMMEND, or ACT_WITH_APPROVAL modes.
 */
class RecommendationEngine(
    private val settings: SettingsStore,
    private val contextEngine: ContextEngine
) {
    fun generateRecommendations(): JSONArray {
        val ctx = contextEngine.evaluateLocalSignals()
        val insights = ctx.optJSONArray("insights") ?: JSONArray()
        val mode = settings.behaviorMode.uppercase()
        val out = JSONArray()

        for (i in 0 until insights.length()) {
            val text = insights.optString(i)
            if (text.isBlank()) continue
            out.put(JSONObject().apply {
                put("mode", mode)
                put("message", text)
                put("requiresApproval", mode == "ACT_WITH_APPROVAL")
            })
        }
        return out
    }
}
