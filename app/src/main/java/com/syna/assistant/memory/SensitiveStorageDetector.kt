package com.syna.assistant.memory

/**
 * Local-only detection/extraction for requests such as
 * "This is my password: ABC123. Store it privately."
 *
 * The detector runs before any provider routing. It never logs, echoes or
 * transmits the extracted value; callers store it only through PrivateModeManager.
 */
data class PrivateStorageRequest(
    val label: String,
    val content: String,
    val sensitive: Boolean,
    val explicitPrivate: Boolean,
    /** False for secret-like input that did not explicitly request local storage. */
    val storeRequested: Boolean = true
)

internal object SensitiveStorageDetector {
    private const val LABEL_PATTERN =
        "(?:password|passcode|passphrase|pin|api[ _-]?key|access[ _-]?token|refresh[ _-]?token|auth[ _-]?token|token|secret(?:[ _-]?key)?|credential|private[ _-]?key|seed phrase|recovery code|bank account(?: number)?|card number|cvv|ssn|social security(?: number)?)"

    private val labelValue = Regex(
        "(?i)\\b(?:my\\s+|the\\s+|this\\s+|our\\s+)?($LABEL_PATTERN)\\b\\s*(?::|=|\\bis\\b|\\bare\\b|\\bshould be\\b)\\s*[\"']?([^\\n]+?)[\"']?(?=\\s*(?:[.!?](?:\\s|$)|$|\\b(?:store|save|keep|remember|put)\\b))"
    )
    private val explicitPrivateIntent = Regex(
        "(?i)(?:\\b(?:store|save|keep|remember|put)\\b.{0,90}\\b(?:privately|in private mode|in my private (?:vault|archive|notes?)|private|securely|encrypted)\\b)|(?:\\b(?:private mode|privately)\\b.{0,50}\\b(?:store|save|keep|remember|put)\\b)"
    )
    private val storageIntent = Regex("(?i)\\b(?:remember|save|store|keep|record|put)\\b")
    private val trailingDirective = Regex(
        "(?i)[.!?]?\\s*(?:please\\s+)?(?:store|save|keep|remember|put)\\s+(?:this|it|that|the above|the following)?\\s*(?:privately|in private mode|in my private (?:vault|archive|notes?)|private|securely|encrypted)\\s*[.!?]*\\s*$"
    )
    private val leadingDirective = Regex(
        "(?i)^\\s*(?:please\\s+)?(?:store|save|keep|remember|put)\\s+(?:this|it|that|the following)?\\s*(?:privately|in private mode|in my private (?:vault|archive|notes?)|private|securely|encrypted)?\\s*[:\\-]?\\s*"
    )
    private val trailingPrivateWord = Regex("(?i)[,;]?\\s*(?:privately|in private mode|private|securely)\\s*[.!?]*\\s*$")

    private val nonValueWords = setOf(
        "weak", "strong", "safe", "unsafe", "changed", "reset", "required", "incorrect", "wrong",
        "correct", "unknown", "important", "private", "hidden", "secretive", "missing", "expired"
    )

    fun detect(text: String): PrivateStorageRequest? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val explicitPrivate = explicitPrivateIntent.containsMatchIn(clean)
        val hasStorageIntent = storageIntent.containsMatchIn(clean)
        val labeled = labelValue.find(clean)
        if (labeled != null) {
            val label = normalizeLabel(labeled.groupValues[1])
            val value = labeled.groupValues[2].trim().trim('"', '\'', '.', '!', '?', ',', ';')
            val looksLikeValue = value.length >= 4 && value.lowercase() !in nonValueWords
            if (looksLikeValue && (explicitPrivate || hasStorageIntent || MemoryStoragePolicy.appearsToContainSecret(clean))) {
                return PrivateStorageRequest(
                    label = label,
                    content = "$label: $value",
                    sensitive = true,
                    explicitPrivate = explicitPrivate,
                    storeRequested = explicitPrivate || hasStorageIntent
                )
            }
        }
        if (explicitPrivate) {
            val stripped = stripDirective(clean)
            if (stripped.isNotBlank()) {
                val label = Regex("(?i)\\b($LABEL_PATTERN)\\b").find(stripped)?.groupValues?.getOrNull(1)?.let(::normalizeLabel)
                    ?: "private note"
                return PrivateStorageRequest(
                    label = label,
                    content = stripped,
                    sensitive = MemoryStoragePolicy.appearsToContainSecret(stripped) || label != "private note",
                    explicitPrivate = true
                )
            }
        }
        if (MemoryStoragePolicy.appearsToContainSecret(clean)) {
            val label = Regex("(?i)\\b($LABEL_PATTERN)\\b").find(clean)?.groupValues?.getOrNull(1)?.let(::normalizeLabel) ?: "secret"
            return PrivateStorageRequest(
                label = label, content = clean, sensitive = true,
                explicitPrivate = explicitPrivate, storeRequested = explicitPrivate || hasStorageIntent
            )
        }
        return null
    }

    /** Redacted marker safe for encrypted private chat metadata and diagnostics. */
    fun safePlaceholder(request: PrivateStorageRequest): String =
        "[private storage request: ${request.label.take(40)}]"

    private fun stripDirective(text: String): String {
        var value = trailingDirective.replace(text, "").trim()
        value = leadingDirective.replace(value, "").trim()
        value = trailingPrivateWord.replace(value, "").trim()
        return value.trim(' ', '.', '!', '?', ',', ';', ':')
    }

    private fun normalizeLabel(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ").take(40)
}

internal object PrivateSecretRedactor {
    private val patterns = listOf(
        Regex("AIza[0-9A-Za-z_-]{20,}"),
        Regex("(?i)\\bsk-[A-Za-z0-9_-]{16,}"),
        Regex("(?i)\\bgsk_[A-Za-z0-9_-]{16,}"),
        Regex("(?i)\\b(?:ghp|github_pat|hf|nvapi|xai)-[A-Za-z0-9_-]{16,}"),
        Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{12,}"),
        Regex("(?i)\\b(?:password|passcode|passphrase|pin|api[ _-]?key|(?:access[ _-]?|refresh[ _-]?|auth[ _-]?)?token|secret|credential|private[ _-]?key|seed phrase|recovery code|bank[ _-]?account(?:[ _-]?number)?|card[ _-]?number|cvv|ssn|social security(?:[ _-]?number)?)\\b\\s*(?::|=|\\bis\\b|\\bare\\b)\\s*[\"']?\\S{4,}")
    )

    fun redact(text: String): String {
        var out = text
        patterns.forEach { pattern -> out = pattern.replace(out, "[redacted]") }
        return out
    }
}
