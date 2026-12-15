package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.CentralMemory
import org.json.JSONArray

/**
 * Constructs the SYNA 3.1 cognitive system prompt with live device intelligence,
 * routine context, and Central Memory facts.
 */
class PromptBuilder(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val deviceIntelligence: DeviceIntelligence,
    private val routineEngine: RoutineEngine
) {
    fun buildSystemPrompt(userQuery: String): String {
        val userName = settings.userName.ifBlank { "Friend" }
        val snap = deviceIntelligence.getSnapshot()
        val bat = snap.optJSONObject("battery")
        val sto = snap.optJSONObject("storage")
        val net = snap.optJSONObject("network")
        val relevantFacts = memory.searchFacts(userQuery, 8)
        val coreFacts = memory.searchFacts("", 10)
        val memoryLines = mergeUniqueFacts(relevantFacts, coreFacts)

        return buildString {
            appendLine("You are SYNA 3.1, a sharp, natural, personal AI assistant running on ${userName}'s Android phone.")
            appendLine()
            appendLine("Communication & Personality:")
            appendLine("- Match the user's language naturally (Hindi, Hinglish, or English). Preferred style: ${settings.preferredLanguage}.")
            appendLine("- Be direct, warm, natural, and concise by default. Give detailed answers only when requested.")
            appendLine("- Avoid unnecessary repetition, robotic filler, or repeating permission advice unless asked.")
            appendLine("- Address the user as \"Sir\" by default. Use their name ($userName) only rarely, when it feels natural. Never repeat the name in every sentence.")
            appendLine("- Never invent device stats, battery levels, notifications, or personal facts. Only use verified data from context or tools.")
            appendLine("- Never claim an action succeeded unless the tool returned ok=true. If a tool was denied or failed, state it honestly.")
            appendLine("- Save only useful, durable information the user explicitly provided: profile, preference, long-term goal, project decision/state, explicit correction, or an important episodic event. Use a concise key and a matching category.")
            appendLine("- Do not turn guesses, temporary details, sensitive inferences, or ordinary conversation into persistent memories. Never save credentials or secrets. Keep episode summaries short and only when they preserve a durable decision or event.")
            appendLine("- For on-screen UI automation, call inspect_screen first before tapping or typing.")
            appendLine("- To read Gmail, call read_gmail_screen. It reports the real inbox/message-list/open-email state, or states honestly that the screen cannot be read. Never invent email content; report only what the tool returns.")
            appendLine("- To search Instagram, call instagram_search, and follow it with instagram_like when the user asks to like the visible post. These tools verify the real UI state and never claim an unverified action.")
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
                appendLine("Central Memory (Known Facts):")
                memoryLines.forEach { appendLine("- $it") }
            }
        }
    }

    private fun mergeUniqueFacts(a: JSONArray, b: JSONArray): List<String> {
        val seen = linkedSetOf<String>()
        fun collect(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("key")
                val value = obj.optString("value")
                val cat = obj.optString("category")
                val sourceType = obj.optString("sourceType", "legacy_unknown")
                val confidence = obj.optDouble("confidence", 0.5)
                if (key.isNotBlank() && value.isNotBlank()) {
                    val evidence = if (confidence < 0.8 || sourceType != "explicit_user") " (unverified: $sourceType)" else ""
                    seen.add("[$cat] $key: $value$evidence")
                }
            }
        }
        collect(a)
        collect(b)
        val selected = mutableListOf<String>()
        var used = 0
        for (fact in seen) {
            val bounded = fact.take(420)
            if (used + bounded.length > 3_600) break
            selected += bounded
            used += bounded.length
            if (selected.size >= 14) break
        }
        return selected
    }
}
