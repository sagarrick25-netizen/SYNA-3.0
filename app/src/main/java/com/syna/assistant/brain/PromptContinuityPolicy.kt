package com.syna.assistant.brain

import com.syna.assistant.memory.QueryUnderstanding
import com.syna.assistant.memory.RetrievalEvidencePolicy
import org.json.JSONArray

/**
 * Selects only query-relevant, evidence-tagged continuity facts for the system
 * prompt. AutomaticMemoryRetriever already supplies query-relevant retrieved
 * context; this prevents dumping unrelated stored facts into every provider turn
 * and lets PromptBuilder skip memory reads for ordinary non-memory chat.
 */
internal object PromptContinuityPolicy {
    private const val MAX_CONTEXT_CHARS = 2_400
    private val broadMemoryQuery = Regex(
        "(?i)\\b(?:what do you (?:know|remember)|my (?:memory|profile|facts|details)|" +
            "all (?:my )?(?:facts|memories|preferences)|memory summary|about me)\\b"
    )
    private val personalRecallCue = Regex(
        "(?i)\\b(?:my|our|mine|mera|meri|mere|hamara|hamari)\\b|(?:मेरा|मेरी|मेरे|हमारा|हमारी)"
    )
    private val continuitySubject = Regex(
        "(?i)\\b(?:preference|prefer|profile|remember|memory|allergy|allergies|birthday|" +
            "address|favorite|favourite|name|about me|note|notes|contact|routine|procedure|style|" +
            "pasand|naam|janmdin|yaad|pata)\\b"
    )

    /** True for broad "what do you know about me" style recall turns. */
    fun isBroadMemoryQuery(query: String): Boolean {
        val clean = query.trim()
        return clean.isNotBlank() && broadMemoryQuery.containsMatchIn(clean.lowercase())
    }

    /** True only when the turn likely benefits from generic continuity facts. */
    fun needsContinuity(query: String): Boolean {
        val clean = query.trim()
        if (clean.isBlank()) return false
        if (isBroadMemoryQuery(clean)) return true
        return personalRecallCue.containsMatchIn(clean.lowercase()) &&
            continuitySubject.containsMatchIn(clean.lowercase())
    }

    fun selectLines(
        query: String,
        facts: JSONArray,
        hasRetrievedContext: Boolean
    ): List<String> {
        val maxFacts = if (hasRetrievedContext) 8 else 12
        val terms = QueryUnderstanding.analyze(query).terms.toSet()
        val broad = broadMemoryQuery.containsMatchIn(query.lowercase()) ||
            terms.any { it in setOf("memory", "memories", "remember", "profile", "fact", "facts") }
        if (!broad && terms.isEmpty()) return emptyList()

        val continuity = mutableListOf<String>()
        val other = mutableListOf<String>()
        val seen = linkedSetOf<String>()
        for (i in 0 until facts.length()) {
            val obj = facts.optJSONObject(i) ?: continue
            val key = obj.optString("key")
            val value = obj.optString("value")
            val cat = obj.optString("category")
            val type = obj.optString("memoryType", "semantic")
            if (key.isBlank() || value.isBlank()) continue
            val haystack = "$cat $key $value $type ${obj.optString("tags")} ${obj.optString("entities")}".lowercase()
            val factTokens = Regex("[\\p{L}\\p{M}\\p{N}]+").findAll(haystack)
                .map { QueryUnderstanding.canonical(it.value) }
                .filter { it.length >= 2 }
                .toSet()
            val relevant = broad || terms.any { it in factTokens }
            if (!relevant) continue
            val sourceType = obj.optString("sourceType", "legacy_unknown")
            val confidence = obj.optDouble("confidence", 0.5)
            val verification = obj.optString("verificationStatus", "unknown")
            val authoritative = sourceType in setOf(
                "explicit_user", "explicit_correction", "user_supplied",
                "user_verified", "user_approved_ai", "user_approved_cloud"
            )
            val evidence = if (!authoritative || verification == "unverified" || confidence < 0.8) {
                " (unverified provenance=$sourceType, verification=$verification, confidence=${"%.2f".format(confidence)})"
            } else {
                " (source=$sourceType, confidence=${"%.2f".format(confidence)})"
            }
            val evidenceTags = obj.optJSONArray("evidenceTags")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.joinToString(",")
            }.orEmpty()
            val tagText = if (evidenceTags.isBlank()) "structured" else evidenceTags.take(40)
            val line = "[$type/$cat · priority=${obj.optInt("importance", 5)} · evidence=$tagText] $key: $value$evidence".take(420)
            if (!seen.add(line)) continue
            if (RetrievalEvidencePolicy.isContinuityFact(cat, key, type)) continuity += line else other += line
        }

        val selected = mutableListOf<String>()
        var used = 0
        for (line in continuity + other) {
            if (used + line.length > MAX_CONTEXT_CHARS) break
            selected += line
            used += line.length
            if (selected.size >= maxFacts) break
        }
        return selected
    }
}
