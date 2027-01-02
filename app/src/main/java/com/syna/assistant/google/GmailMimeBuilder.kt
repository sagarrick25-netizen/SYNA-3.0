package com.syna.assistant.google

import java.nio.charset.StandardCharsets
import java.util.Base64

/** Builds a bounded RFC 2822 message for Gmail drafts. Header injection is impossible. */
object GmailMimeBuilder {
    data class Message(
        val to: List<String>,
        val cc: List<String> = emptyList(),
        val bcc: List<String> = emptyList(),
        val subject: String = "",
        val body: String = "",
        val inReplyTo: String = "",
        val references: List<String> = emptyList()
    ) {
        fun allRecipients(): List<String> = (to + cc + bcc).map { it.trim().lowercase() }.distinct()
    }

    fun buildRaw(message: Message): String {
        require(message.to.isNotEmpty()) { "At least one To recipient is required" }
        require(message.body.length <= 100_000) { "Email body exceeds the supported limit" }
        require(message.subject.length <= 500) { "Subject exceeds the supported limit" }
        val to = message.to.map(GmailQueryBuilder::validateAddressOrThrow)
        val cc = message.cc.map(GmailQueryBuilder::validateAddressOrThrow)
        val bcc = message.bcc.map(GmailQueryBuilder::validateAddressOrThrow)
        val lines = mutableListOf<String>()
        lines += "To: ${to.joinToString(", ")}"
        if (cc.isNotEmpty()) lines += "Cc: ${cc.joinToString(", ")}"
        if (bcc.isNotEmpty()) lines += "Bcc: ${bcc.joinToString(", ")}"
        lines += "Subject: ${encodeHeader(message.subject)}"
        if (message.inReplyTo.isNotBlank()) {
            val cleanRef = sanitizeMessageId(message.inReplyTo)
            lines += "In-Reply-To: $cleanRef"
        }
        val refs = (message.references + message.inReplyTo).map { it.trim() }.filter(String::isNotBlank)
            .distinctBy { it.lowercase() }.map(::sanitizeMessageId)
        if (refs.isNotEmpty()) lines += "References: ${refs.joinToString(" ")}"
        lines += "MIME-Version: 1.0"
        lines += "Content-Type: text/plain; charset=UTF-8"
        lines += "Content-Transfer-Encoding: base64"
        lines += ""
        lines += encodeBodyLines(message.body)
        val raw = lines.joinToString("\r\n")
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
    }

    private fun encodeHeader(value: String): String {
        val clean = value.filterNot { it == '\r' || it == '\n' || it == '\u0000' }.trim()
        if (clean.all { it.code in 32..126 }) return clean
        val encoded = Base64.getEncoder().encodeToString(clean.toByteArray(StandardCharsets.UTF_8))
        return "=?UTF-8?B?$encoded?="
    }

    private fun sanitizeMessageId(value: String): String {
        val clean = value.trim().filterNot { it.isISOControl() || it.isWhitespace() || it == '<' || it == '>' }
        require(clean.isNotBlank() && clean.length <= 300) { "Invalid Message-ID reference" }
        return "<$clean>"
    }

    private fun encodeBodyLines(body: String): String {
        if (body.isEmpty()) return ""
        // Wrap raw UTF-8 before base64 so encoded lines stay comfortably bounded.
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val builder = StringBuilder()
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + 45, bytes.size)
            // Avoid splitting a UTF-8 continuation byte in the middle of a line.
            var safeEnd = end
            while (safeEnd > offset + 1 && safeEnd < bytes.size && (bytes[safeEnd].toInt() and 0xC0) == 0x80) {
                safeEnd--
            }
            if (safeEnd == offset) safeEnd = end
            val line = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, safeEnd))
            builder.append(if (builder.isEmpty()) line else "\r\n$line")
            offset = safeEnd
        }
        return builder.toString()
    }
}
