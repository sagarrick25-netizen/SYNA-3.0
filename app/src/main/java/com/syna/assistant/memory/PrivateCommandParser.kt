package com.syna.assistant.memory

/**
 * Local command grammar for the Private Mode vault.
 *
 * Supported:
 *  - `/private store <content>`  encrypt locally, optionally archive ciphertext to pCloud
 *  - `/private find <query>`     search decrypted local records / verified remote ciphertext
 *  - `/private get <record_id>`  return one exact record by stable UUID
 *  - `/private`                  show private session status (never a prompt to an AI model)
 *
 * Backward compatibility: `/private <other text>` is preserved as [Legacy] so the host can
 * apply the previous in-vault behavior ("remember ..." stores, anything else searches).
 */
sealed class PrivateCommand {
    data class Store(val content: String) : PrivateCommand()
    data class Find(val query: String) : PrivateCommand()
    data class Get(val recordId: String) : PrivateCommand()
    data class Legacy(val text: String) : PrivateCommand()
    object Status : PrivateCommand()
}

internal object PrivateCommandParser {
    private val prefix = Regex("^/private(?:\\s+(.*))?$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun parse(raw: String): PrivateCommand? {
        val match = prefix.matchEntire(raw.trim()) ?: return null
        val rest = match.groupValues[1].trim()
        if (rest.isEmpty()) return PrivateCommand.Status
        val firstSpace = rest.indexOfFirst(Char::isWhitespace)
        val verb = (if (firstSpace < 0) rest else rest.substring(0, firstSpace)).lowercase()
        val args = if (firstSpace < 0) "" else rest.substring(firstSpace + 1).trim()
        return when (verb) {
            "store" -> PrivateCommand.Store(args)
            "find" -> PrivateCommand.Find(args)
            "get" -> PrivateCommand.Get(args)
            else -> PrivateCommand.Legacy(rest)
        }
    }

    /** Backward-compatible natural-language store wording used inside Private Mode. */
    fun legacyRememberContent(text: String): String? {
        val match = Regex("(?i)^(?:please\\s+)?remember(?:\\s+this)?[: ,]*").find(text.trim()) ?: return null
        return text.trim().substring(match.range.last + 1).trim()
    }
}
