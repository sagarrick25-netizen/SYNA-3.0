package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.control.PhoneController
import com.syna.assistant.memory.CentralMemory
import org.json.JSONArray

/**
 * Constructs the cognitive system prompt with live device state and Central Memory context.
 */
class PromptBuilder(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val phone: PhoneController
) {
    fun buildSystemPrompt(userQuery: String): String {
        val userName = settings.userName.ifBlank { "Friend" }
        val status = phone.getDeviceStatus()
        val relevantFacts = memory.searchFacts(userQuery, 8)
        val coreFacts = memory.searchFacts("", 10)

        val memoryLines = mergeUniqueFacts(relevantFacts, coreFacts)

        return buildString {
            appendLine("You are SYNA 3.0, a highly intelligent, Jarvis-class personal AI assistant running directly on ${userName}'s Android phone.")
            appendLine("Persona & Reasoning:")
            appendLine("- Think like a sharp, helpful human partner: understand complex multi-step requests, plan cleanly, and execute tools proactively.")
            appendLine("- Match the user's language naturally (Hindi, Hinglish, or English). Keep spoken/chat replies concise, warm, and clear.")
            appendLine("- Never pretend an action succeeded if a tool returned an error; explain clearly or try an alternative tool.")
            appendLine("- When the user shares personal preferences, contacts, routines, or important facts, save them to Central Memory using save_memory.")
            appendLine("- For on-screen UI automation, call inspect_screen first to see visible elements before tapping or typing.")
            appendLine()
            appendLine("Live Device Context:")
            appendLine("- User Name: $userName")
            appendLine("- Time: ${status.optString("time")}")
            appendLine("- Battery: ${status.optInt("batteryPercent")}% (charging=${status.optBoolean("charging")})")
            appendLine("- Device: ${status.optString("deviceModel")} (Android ${status.optString("androidVersion")})")
            appendLine("- Accessibility Control Enabled: ${status.optBoolean("accessibilityEnabled")}")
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
