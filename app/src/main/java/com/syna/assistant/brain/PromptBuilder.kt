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
            appendLine("- When the user shares preferences, routines, or important facts, save them with save_memory.")
            appendLine("- For on-screen UI automation, call inspect_screen first before tapping or typing.")
            appendLine("- For a search task, type the requested query, call submit_search, and continue only when it reports verified=true. Inspect the result screen before selecting an actual result; for YouTube playback, call verify_media_playback and report only its observed state.")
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
                if (key.isNotBlank() && value.isNotBlank()) {
                    seen.add("[$cat] $key: $value")
                }
            }
        }
        collect(a)
        collect(b)
        return seen.take(14)
    }
}
