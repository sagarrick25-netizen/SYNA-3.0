package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.CentralMemory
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
        // Ordinary chat does not pay for another full memory/conflict scan here;
        // continuity facts are loaded only for explicit profile/preference turns
        // and filtered to query-relevant, evidence-tagged records.
        val includeContinuity = PromptContinuityPolicy.needsContinuity(userQuery)
        val needFallbackFacts = includeContinuity && (
            retrievedContext.isBlank() || PromptContinuityPolicy.isBroadMemoryQuery(userQuery)
        )
        val memoryLines = if (needFallbackFacts) {
            val coreFacts = memory.searchFacts("", 12)
            PromptContinuityPolicy.selectLines(userQuery, coreFacts, retrievedContext.isNotBlank())
        } else emptyList()
        val conflicts = if (includeContinuity) memory.openConflictsForQuery(userQuery, 3) else JSONArray()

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
            appendLine("- For Gmail, use the gmail_* tools. If a tool returns state=account_selection_required with accounts, ask exactly: \"Which Gmail account should I use?\" and list the connected emails; do not guess or switch accounts. If the user already named the account or only one is connected, do not ask.")
            appendLine("- Gmail sending and trash are destructive: always prepare a draft first, then call gmail_send_draft (or gmail_trash_message) only when the user explicitly asks; the native app shows its own confirmation prompt. Never claim a message was sent unless the tool returns ok=true. If a send result is unknown, tell the user to check Gmail Sent and do not retry automatically.")
            appendLine("- Never paste an entire mailbox or unrelated emails into a response; summarize only the specific messages requested. Do not save email content to memory or Drive unless the user explicitly asks.")
            appendLine("- For YouTube discovery and public metadata use youtube_search, youtube_video_info, youtube_channel_info and youtube_comments. Only report links and statistics returned by the tool; never invent URLs, view counts or comments.")
            appendLine("- YouTube Analytics reports require the connected account's owner permission; if unavailable metrics or permission_required are returned, state that honestly rather than guessing. YouTube Reporting jobs download bulk CSV reports asynchronously and are distinct from real-time Analytics.")
            appendLine("- If a Google tool returns not_connected, permission_required or not_configured, explain what is missing and point the user to Settings > Cloud Connections; never fabricate results.")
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
}
