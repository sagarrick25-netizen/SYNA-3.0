package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.RetrievalEvidencePolicy
import org.json.JSONArray

/**
 * Constructs the SYNA 3.2 cognitive system prompt with live device intelligence,
 * routine context, and Central Memory facts.
 */
class PromptBuilder(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val deviceIntelligence: DeviceIntelligence,
    private val routineEngine: RoutineEngine
) {
    fun buildSystemPrompt(userQuery: String, retrievedContext: String = ""): String {
        val userName = settings.userName.ifBlank { "Friend" }
        val snap = deviceIntelligence.getSnapshot()
        val bat = snap.optJSONObject("battery")
        val sto = snap.optJSONObject("storage")
        val net = snap.optJSONObject("network")
        // Query-relevant local facts and Drive fallback are already retrieved once by
        // AutomaticMemoryRetriever and injected as evidence-tagged retrievedContext.
        // PromptBuilder contributes only bounded, evidence-tagged continuity records
        // plus open conflicts, avoiding duplicate raw query-fact injection.
        val coreFacts = memory.searchFacts("", 32)
        val memoryLines = mergeUniqueFacts(JSONArray(), coreFacts, maxFacts = if (retrievedContext.isNotBlank()) 10 else 14)
        val conflicts = memory.openConflictsForQuery(userQuery, 3)

        return buildString {
            appendLine("You are SYNA 3.2, a sharp, natural, personal AI assistant running on ${userName}'s Android phone.")
            appendLine()
            appendLine("Communication & Personality:")
            appendLine("- Match the user's language naturally (Hindi, Hinglish, or English). Preferred style: ${settings.preferredLanguage}.")
            appendLine("- Be direct, warm, natural, and concise by default. Give detailed answers only when requested.")
            appendLine("- Avoid unnecessary repetition, robotic filler, or repeating permission advice unless asked.")
            appendLine("- Address the user as \"Sir\" by default. Use their name ($userName) only rarely, when it feels natural. Never repeat the name in every sentence.")
            appendLine("- Never invent device stats, battery levels, notifications, or personal facts. Only use verified data from context or tools.")
            appendLine("- Verified Retrieved Memory is retrieved automatically in order local permanent memory → local indexes/cache → integrity-verified Google Drive archives. Treat it as the only archive/memory source; never fabricate a matching record when retrieval returns none.")
            appendLine("- Treat evidence tags as provenance: low confidence, unverified provenance, unresolved conflicts or conflict notices must be stated honestly instead of asserted with certainty. Multi-hop/related items are supporting evidence, not confirmation of unrelated facts.")
            appendLine("- Never claim an action succeeded unless the tool returned ok=true. If a tool was denied or failed, state it honestly.")
            appendLine("- Propose only useful durable facts the user explicitly provided. The native app queues proposed facts for user review; do not say a fact is permanently saved until the user approves it.")
            appendLine("- Do not turn guesses, temporary details, sensitive inferences, or ordinary conversation into persistent memories. Never save credentials or secrets. Keep episode summaries short and only when they preserve a durable decision or event.")
            appendLine("- For on-screen UI automation, call inspect_screen first before tapping or typing.")
            appendLine("- For a search task, type the requested query, call submit_search, and continue only when it reports verified=true. Inspect the result screen before selecting an actual result.")
            appendLine("- To play something on YouTube, call play_youtube with the search terms or URL. Report playback only when the tool returns verified=true with state=playback_active; otherwise state exactly what was observed. Do not claim a video is playing from a search-results screen.")
            appendLine("- For weather, call get_weather. Use the city the user names; if none is named, omit the location. Report only the returned values. If the tool says location or weather is unavailable, ask for a city or say it is unavailable; never invent a forecast.")
            appendLine("- SYNA has ordinary text-to-speech only. Never claim to sing, generate, or play music unless an actual music-capable tool confirms it.")
            appendLine()
            appendLine("Live Device Context:")
            appendLine("- User: $userName")
            appendLine("- Time: ${snap.optString("time")} (Quiet Hours Active: ${routineEngine.isQuietHours()})")
            if (bat != null) {
                appendLine("- Battery: ${bat.optInt("percent")}% (charging=${bat.optBoolean("charging")}, source=${bat.optString("chargingSource")})")
            }
            if (sto != null) {
                appendLine("- Storage: ${sto.optInt("usedPercent")}% used (${sto.optDouble("availableGb")} GB free)")
            }
            if (net != null) {
                appendLine("- Network: ${net.optString("connectionType")} (connected=${net.optBoolean("connected")}, internetValidated=${net.optBoolean("internetValidated")})")
            }
            appendLine("- Accessibility Control: ${snap.optBoolean("accessibilityEnabled")}")
            appendLine("- Notifications: ${snap.optString("notificationsSummary")}")

            if (memoryLines.isNotEmpty()) {
                appendLine()
                appendLine("Personal Knowledge Continuity & Known Facts (stored records, evidence-tagged):")
                memoryLines.forEach { appendLine("- $it") }
            }
            if (conflicts.length() > 0) {
                appendLine()
                appendLine("Unresolved memory conflicts (needs user confirmation; do not silently choose a side):")
                for (i in 0 until conflicts.length()) {
                    val conflict = conflicts.optJSONObject(i) ?: continue
                    appendLine("- ${conflict.optString("key").take(80)}: stored=${conflict.optString("existingValue").take(180)} | competing=${conflict.optString("incomingValue").take(180)} (status=${conflict.optString("status")})")
                }
            }
            if (retrievedContext.isNotBlank()) {
                appendLine()
                appendLine(retrievedContext.take(4_200))
            }
        }
    }

    private fun mergeUniqueFacts(a: JSONArray, b: JSONArray, maxFacts: Int = 16): List<String> {
        val seen = linkedSetOf<String>()
        val continuity = mutableListOf<String>()
        val other = mutableListOf<String>()
        fun collect(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("key")
                val value = obj.optString("value")
                val cat = obj.optString("category")
                val sourceType = obj.optString("sourceType", "legacy_unknown")
                val confidence = obj.optDouble("confidence", 0.5)
                val verification = obj.optString("verificationStatus", "unknown")
                val type = obj.optString("memoryType", "semantic")
                if (key.isBlank() || value.isBlank()) continue
                val authoritative = sourceType in setOf("explicit_user", "explicit_correction", "user_supplied", "user_verified", "user_approved_ai", "user_approved_cloud")
                val evidence = if (!authoritative || verification == "unverified" || confidence < 0.8) {
                    " (unverified provenance=$sourceType, verification=$verification, confidence=${"%.2f".format(confidence)})"
                } else " (source=$sourceType, confidence=${"%.2f".format(confidence)})"
                val evidenceTags = obj.optJSONArray("evidenceTags")?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.joinToString(",") }.orEmpty()
                val tagText = if (evidenceTags.isBlank()) "structured" else evidenceTags.take(40)
                val line = "[$type/$cat · priority=${obj.optInt("importance", 5)} · evidence=$tagText] $key: $value$evidence".take(420)
                if (seen.add(line)) {
                    if (RetrievalEvidencePolicy.isContinuityFact(cat, key, type)) continuity += line else other += line
                }
            }
        }
        collect(a)
        collect(b)
        val ordered = continuity + other
        val selected = mutableListOf<String>()
        var used = 0
        for (fact in ordered) {
            if (used + fact.length > 3_600) break
            selected += fact
            used += fact.length
            if (selected.size >= maxFacts) break
        }
        return selected
    }
}
