package com.syna.assistant.google

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/** Builds a Gmail search query from structured, validated filters. */
object GmailQueryBuilder {
    data class Filters(
        val keyword: String = "",
        val from: String = "",
        val to: String = "",
        val subject: String = "",
        val after: String = "",
        val before: String = "",
        val unread: Boolean = false,
        val hasAttachment: Boolean = false,
        val label: String = "",
        val mailbox: String = ""
    )

    private val allowedMailboxes = setOf("inbox", "sent", "drafts", "trash", "spam", "all", "starred", "important")
    private val emailPattern = Regex("[A-Za-z0-9._%+'-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val datePattern = Regex("\\d{4}/\\d{2}/\\d{2}")
    private val strictDateFormatter = DateTimeFormatter.ofPattern("uuuu/MM/dd").withResolverStyle(ResolverStyle.STRICT)

    fun build(filters: Filters): String {
        val parts = mutableListOf<String>()
        filters.keyword.trim().takeIf(String::isNotEmpty)?.let { parts += quoteText(it) }
        filters.from.trim().takeIf(String::isNotEmpty)?.let { raw ->
            val clean = validateAddressOrThrow(raw)
            parts += "from:${clean}"
        }
        filters.to.trim().takeIf(String::isNotEmpty)?.let { raw ->
            val clean = validateAddressOrThrow(raw)
            parts += "to:${clean}"
        }
        filters.subject.trim().takeIf(String::isNotEmpty)?.let { parts += "subject:${quoteText(it)}" }
        filters.after.trim().takeIf(String::isNotEmpty)?.let { parts += "after:${validateDateOrThrow(it)}" }
        filters.before.trim().takeIf(String::isNotEmpty)?.let { parts += "before:${validateDateOrThrow(it)}" }
        if (filters.unread) parts += "is:unread"
        if (filters.hasAttachment) parts += "has:attachment"
        filters.label.trim().takeIf(String::isNotEmpty)?.let { parts += "label:${quoteText(it)}" }
        if (filters.mailbox.isNotBlank()) {
            require(filters.mailbox.none { it.isISOControl() }) { "Invalid mailbox filter" }
            val mailbox = filters.mailbox.trim().lowercase()
            require(mailbox in allowedMailboxes) { "Unsupported mailbox filter" }
            parts += if (mailbox == "all") "" else if (mailbox == "starred" || mailbox == "important") "is:$mailbox" else "in:$mailbox"
        }
        return parts.filter(String::isNotBlank).joinToString(" ")
    }

    fun validateDateOrThrow(value: String): String {
        val clean = value.trim()
        require(datePattern.matches(clean)) { "Date must use YYYY/MM/DD format" }
        try {
            LocalDate.parse(clean, strictDateFormatter)
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("Invalid calendar date")
        }
        return clean
    }

    fun validateAddressOrThrow(value: String): String {
        val clean = value.trim()
        require(clean.length <= 254 && !clean.any { it.isISOControl() || it.isWhitespace() || it == '"' || it == '<' || it == '>' }) {
            "Invalid email address"
        }
        require(emailPattern.matches(clean)) { "Invalid email address" }
        return clean
    }

    private fun quoteText(value: String): String {
        val clean = value.filterNot { it.isISOControl() }.take(500).trim()
        require(clean.isNotBlank()) { "Search text cannot be blank" }
        val escaped = clean.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }
}
