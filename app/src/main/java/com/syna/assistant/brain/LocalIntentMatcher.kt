package com.syna.assistant.brain

/** A small allowlisted set of exact commands which need no model planning. */
sealed class LocalIntent {
    data class ToggleTorch(val enable: Boolean) : LocalIntent()
    data class OpenApp(val appName: String) : LocalIntent()
    data class PlayYouTube(val query: String) : LocalIntent()
}

object LocalIntentMatcher {
    private val torchOn = Regex("^(?:please\\s+)?(?:turn\\s+on\\s+(?:the\\s+)?(?:torch|flashlight)|(?:torch|flashlight)\\s+(?:on|chalu)|(?:torch|flashlight)\\s+chalu\\s+karo|टॉर्च\\s+चालू\\s+करो|फ़्लैशलाइट\\s+चालू\\s+करो)[.!]*$", RegexOption.IGNORE_CASE)
    private val torchOff = Regex("^(?:please\\s+)?(?:turn\\s+off\\s+(?:the\\s+)?(?:torch|flashlight)|(?:torch|flashlight)\\s+off|(?:torch|flashlight)\\s+band\\s+karo|टॉर्च\\s+बंद\\s+करो|फ़्लैशलाइट\\s+बंद\\s+करो)[.!]*$", RegexOption.IGNORE_CASE)
    private val appLaunch = Regex("^(?:please\\s+)?(?:open|launch)\\s+([\\p{L}\\p{N}][\\p{L}\\p{N} ._-]{0,38}?)(?:\\s+app)?[.!]*$", RegexOption.IGNORE_CASE)
    private val youtubePlayEnglish = Regex(
        "^(?:please\\s+)?(?:play|start)\\s+(.{2,120}?)\\s+(?:on|in)\\s+youtube(?:\\s+(?:app|video|now))?[.!]*$",
        RegexOption.IGNORE_CASE
    )
    private val youtubePlayHinglish = Regex(
        "^(?:please\\s+)?youtube\\s+(?:pe|par|mein|me)\\s+(.{2,120}?)\\s+" +
            "(?:chalao|chala\\s+do|chala|bajao|baja\\s+do|baja|play\\s+karo|play)[.!]*$",
        RegexOption.IGNORE_CASE
    )

    /** Return only for a complete, unambiguous imperative utterance. */
    fun match(message: String): LocalIntent? {
        val text = message.trim().replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return null
        if (torchOn.matches(text)) return LocalIntent.ToggleTorch(true)
        if (torchOff.matches(text)) return LocalIntent.ToggleTorch(false)
        val youtubeQuery = (youtubePlayEnglish.matchEntire(text) ?: youtubePlayHinglish.matchEntire(text))
            ?.groupValues?.getOrNull(1)?.trim()?.trim('"', '\'', ' ')
        if (!youtubeQuery.isNullOrEmpty() && youtubeQuery.length <= 120 &&
            !youtubeQuery.contains(Regex("(?i)\\b(?:and|then|after|before)\\b"))
        ) {
            return LocalIntent.PlayYouTube(youtubeQuery)
        }
        val app = appLaunch.matchEntire(text)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 40 }
        if (app != null && !app.contains(Regex("(?i)\\b(and|then|after|search|tap|click|type)\\b"))) {
            return LocalIntent.OpenApp(app)
        }
        return null
    }
}
