package com.syna.assistant.memory

/**
 * Local gate deciding whether a query is likely asking about stored/archive
 * memory before spending a remote Google Drive round trip. Ordinary chat,
 * knowledge questions and device/automation commands stay local.
 */
object MemoryQueryPolicy {
    private val strongCue = Regex(
        "(?i)\\b(?:remember|remembered|memory|memories|recall|archive|archives|" +
            "drive|cloud|backup|restore|dataset|datasets|document|documents|docs|file|files|" +
            "note|notes|milestone|milestones|owner|owners|owned|owns|uploaded|indexed|" +
            "contact|contacts|profile|preference|preferences|address|birthday|favorite|" +
            "deadline|deadlines|meeting|meetings|agenda|decision|decisions|workspace)\\b|" +
            "\\b(?:pariyojana|yaad|faisla|nirnay|malik)\\b|" +
            "(?:प्रोजेक्ट|परियोजना|याद|फाइल|दस्तावेज़|नोट|मालिक|निर्णय|योजना|समय सीमा|पसंद)"
    )
    private val weakCue = Regex(
        "(?i)\\b(?:my|our|mine|mera|meri|mere|hamara|hamari)\\b|(?:मेरा|मेरी|मेरे|हमारा|हमारी)"
    )
    private val actionCommand = Regex(
        "(?i)^\\s*(?:open|launch|play|turn\\s+(?:on|off)|set|send|call|tap|click|scroll|" +
            "swipe|search\\s+(?:for|in)|type|navigate|go\\s+to|start|stop|enable|disable|" +
            "read\\s+(?:the\\s+)?screen|kholo|khol|chalao|chala|bhejo|likho)\\b"
    )
    private val nonMemorySubject = Regex(
        "(?i)\\b(?:battery|wifi|wi-fi|bluetooth|torch|flashlight|volume|brightness|" +
            "storage|space|weather|temperature|camera|screen|app|apps|notification|notifications|" +
            "network|internet|ram|cpu|phone|device|time|date|day|location|gps|alarm|timer|" +
            "music|video|youtube|whatsapp|instagram|chrome)\\b"
    )
    private val memoryQuestionHint = Regex(
        "(?i)\\b(?:remember|recall|saved|stored|what\\s+did\\s+(?:i|we)|where\\s+(?:is|are)\\s+my|" +
            "find\\s+(?:my|our)|what\\s+do\\s+you\\s+(?:know|remember)|do\\s+you\\s+know\\s+my)\\b"
    )

    fun shouldQueryDriveArchive(query: String): Boolean {
        val clean = query.trim()
        if (clean.isBlank()) return false
        val profile = QueryUnderstanding.analyze(clean)
        if (profile.terms.isEmpty()) return false
        val lower = clean.lowercase()
        val hint = memoryQuestionHint.containsMatchIn(lower)
        val isAction = actionCommand.containsMatchIn(lower) && !hint
        if (isAction) return false
        if (hint) return true
        if (strongCue.containsMatchIn(lower)) return true
        if (!weakCue.containsMatchIn(lower)) return false
        if (nonMemorySubject.containsMatchIn(lower)) return false
        return profile.terms.any { it !in genericTerms }
    }

    private val genericTerms = setOf(
        "the", "and", "for", "with", "what", "when", "where", "which", "who", "how", "why",
        "this", "that", "these", "those", "from", "about", "please", "tell", "show", "find",
        "search", "memory", "remember", "could", "would", "should", "have", "has", "had",
        "you", "your", "are", "was", "were", "will", "can", "not", "but", "all", "any"
    )
}
