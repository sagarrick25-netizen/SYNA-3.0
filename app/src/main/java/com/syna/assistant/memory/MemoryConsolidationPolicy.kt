package com.syna.assistant.memory

/** Deterministic source precedence; it never infers facts or treats extracted guesses as explicit. */
internal object MemoryConsolidationPolicy {
    enum class Decision { REPLACE, KEEP_EXISTING, DUPLICATE }

    private fun rank(source: String): Int = when (source.lowercase()) {
        "explicit_correction" -> 4
        "explicit_user", "user_approved_ai", "user_approved_cloud" -> 3
        "assistant_extracted" -> 2
        "imported_unverified" -> 1
        "legacy_unknown", "unverified" -> 0
        else -> 1
    }

    fun isExplicitCorrection(userMessage: String, proposedValue: String): Boolean {
        val message = userMessage.trim().lowercase()
        val marked = listOf("correction:", "please correct", "i meant", "that's incorrect", "that is incorrect", "please remember instead")
            .any(message::startsWith)
        val value = proposedValue.trim().lowercase()
        return marked && value.length >= 2 && message.contains(value)
    }

    fun decide(
        existingSource: String,
        existingConfidence: Double,
        existingValue: String,
        incomingSource: String,
        incomingConfidence: Double,
        incomingValue: String
    ): Decision {
        if (existingValue.trim() == incomingValue.trim()) return Decision.DUPLICATE
        val sourceGap = rank(incomingSource) - rank(existingSource)
        return when {
            sourceGap > 0 -> Decision.REPLACE
            sourceGap < 0 -> Decision.KEEP_EXISTING
            incomingConfidence + 1e-9 >= existingConfidence -> Decision.REPLACE
            else -> Decision.KEEP_EXISTING
        }
    }
}
