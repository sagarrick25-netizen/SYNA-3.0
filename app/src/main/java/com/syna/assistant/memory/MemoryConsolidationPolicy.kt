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
        // Uncertain/unverified conflicts are never auto-resolved in either direction.
        if (isUncertainConflict(existingSource, existingConfidence, incomingSource, incomingConfidence)) {
            return Decision.KEEP_EXISTING
        }
        return when {
            sourceGap > 0 -> Decision.REPLACE
            sourceGap < 0 -> Decision.KEEP_EXISTING
            incomingConfidence + 1e-9 >= existingConfidence -> Decision.REPLACE
            else -> Decision.KEEP_EXISTING
        }
    }

    /** True when both sides lack authoritative provenance and confidence is not decisive. */
    fun isUncertainConflict(
        existingSource: String,
        existingConfidence: Double,
        incomingSource: String,
        incomingConfidence: Double
    ): Boolean {
        val authoritative = setOf("explicit_user", "explicit_correction", "user_approved_ai", "user_approved_cloud", "user_supplied", "user_verified")
        val existingAuthoritative = existingSource.lowercase() in authoritative
        val incomingAuthoritative = incomingSource.lowercase() in authoritative
        if (existingAuthoritative && incomingAuthoritative) return false
        if (existingAuthoritative || incomingAuthoritative) return false
        return incomingConfidence < 0.85 || existingConfidence < 0.85 ||
            setOf(existingSource.lowercase(), incomingSource.lowercase()).any {
                it in setOf("assistant_extracted", "ai_response_unverified", "unverified", "legacy_unknown")
            }
    }

    fun isAuthoritativeSource(source: String): Boolean =
        source.lowercase() in setOf("explicit_user", "explicit_correction", "user_approved_ai", "user_approved_cloud", "user_supplied", "user_verified")
}
