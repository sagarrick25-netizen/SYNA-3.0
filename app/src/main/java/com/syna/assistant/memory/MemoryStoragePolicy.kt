package com.syna.assistant.memory

/** Disk-storage policy for the SQLite memory database and its sidecar files. */
internal object MemoryStoragePolicy {
    const val DEFAULT_BUDGET_BYTES = 100L * 1024L * 1024L
    const val MIN_BUDGET_BYTES = 10L * 1024L * 1024L
    const val MAX_BUDGET_BYTES = 512L * 1024L * 1024L

    fun clampBudget(bytes: Long): Long = bytes.coerceIn(MIN_BUDGET_BYTES, MAX_BUDGET_BYTES)

    fun isWithinBudget(storageBytes: Long, budgetBytes: Long): Boolean =
        storageBytes >= 0L && storageBytes <= clampBudget(budgetBytes)

    /** A small FTS expression built only from plain Unicode word tokens. */
    fun ftsMatchExpression(query: String): String? {
        val stopWords = setOf("is", "the", "a", "an", "in", "on", "to", "of", "for", "and", "or")
        val tokens = Regex("[\\p{L}\\p{M}\\p{N}_-]{2,}")
            .findAll(query)
            .map { it.value.take(64) }
            .filterNot { it.lowercase() in stopWords }
            .distinctBy { it.lowercase() }
            .take(8)
            .toList()
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" OR ") { "\"${it.replace("\"", "\"\"")}\"" }
    }

    fun appearsToContainSecret(text: String): Boolean = listOf(
        Regex("AIza[0-9A-Za-z_-]{20,}"),
        Regex("(?i)\\bsk-[A-Za-z0-9_-]{16,}"),
        Regex("(?i)\\bgsk_[A-Za-z0-9_-]{16,}"),
        Regex("(?i)\\b(?:ghp|github_pat|hf|nvapi|xai)-[A-Za-z0-9_-]{16,}"),
        Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{12,}"),
        Regex("(?i)\\b(?:api[_ -]?key|password|passcode|passphrase|pin|(?:access|refresh|auth)?[_ -]?token|secret|credential|private[_ -]?key|seed phrase|recovery code|bank[ _-]?account(?:[ _-]?number)?|card[ _-]?number|cvv|ssn|social security(?:[ _-]?number)?)\\b\\s*[:=]\\s*[\"']?[^\\s,;]{4,}"),
        Regex("(?i)\\b(?:api[_ -]?key|password|passcode|passphrase|pin|(?:access|refresh|auth)?[_ -]?token|secret|credential|private[_ -]?key|seed phrase|recovery code|bank[ _-]?account(?:[ _-]?number)?|card[ _-]?number|cvv|ssn|social security(?:[ _-]?number)?)\\b\\s+(?:is|are)\\s+[\"']?(?=[^\\s,;]{4,})(?=[^\\s,;]*(?:[0-9]|(?-i:[A-Z]{2,})|[!@#$%^&*_+=/-]))[^\\s,;]+")
    ).any { it.containsMatchIn(text) }
}
