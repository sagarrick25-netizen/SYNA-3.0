package com.syna.assistant.google

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Bounded Gmail message/thread parser. Decodes base64url MIME bodies, extracts
 * plain text and safely strips HTML (never returns executable markup), lists
 * attachments, and caps every body to avoid dumping a full mailbox into a prompt.
 */
object GmailMessageParser {
    private val scriptStyle = Regex("(?is)<(script|style|noscript|iframe|object|embed)[^>]*>.*?</\\1>")
    private val comments = Regex("(?s)<!--.*?-->")
    private val tags = Regex("(?s)<[^>]+>")
    private val whitespace = Regex("[ \\t\\x0B\\f\\r]+")
    private val blankLines = Regex("\\n{3,}")
    private val entity = Regex("&(#x?[0-9A-Fa-f]+|[A-Za-z]+);")

    fun parseMessage(
        json: JSONObject,
        maxBodyChars: Int = 8_000,
        includeHtmlText: Boolean = false
    ): JSONObject {
        val id = json.optString("id").trim()
        val threadId = json.optString("threadId").trim()
        val labelIds = json.optJSONArray("labelIds") ?: JSONArray()
        val payload = json.optJSONObject("payload") ?: JSONObject()
        val headers = parseHeaders(payload.optJSONArray("headers"))
        val body = BodyCollector(maxBodyChars.coerceIn(500, 50_000), includeHtmlText)
        body.visit(payload, depth = 0)
        val attachments = body.attachments
        val out = JSONObject()
            .put("id", id)
            .put("threadId", threadId)
            .put("labelIds", labelIds)
            .put("from", headers.optString("from"))
            .put("to", headers.optString("to"))
            .put("cc", headers.optString("cc"))
            .put("bcc", headers.optString("bcc"))
            .put("subject", headers.optString("subject"))
            .put("date", headers.optString("date"))
            .put("messageId", headers.optString("message-id"))
            .put("inReplyTo", headers.optString("in-reply-to"))
            .put("references", headers.optString("references"))
            .put("snippet", sanitizeSnippet(json.optString("snippet")))
            .put("internalDate", json.optString("internalDate"))
            .put("sizeEstimate", json.optLong("sizeEstimate", 0L))
            .put("unread", labelContains(labelIds, "UNREAD"))
            .put("bodyText", body.plain.toString().trim().take(maxBodyChars))
            .put("bodyTruncated", body.plainTruncated || body.plain.length > maxBodyChars)
        if (includeHtmlText && body.htmlPlain.isNotBlank()) {
            out.put("bodyHtmlAsText", body.htmlPlain.toString().trim().take(maxBodyChars))
        }
        out.put("attachments", JSONArray().apply { attachments.forEach { put(it) } })
        out.put("attachmentCount", attachments.size)
        return out
    }

    fun parseMetadataSummary(json: JSONObject): JSONObject {
        val payload = json.optJSONObject("payload") ?: JSONObject()
        val headers = parseHeaders(payload.optJSONArray("headers"))
        val labels = json.optJSONArray("labelIds") ?: JSONArray()
        return JSONObject()
            .put("id", json.optString("id"))
            .put("threadId", json.optString("threadId"))
            .put("from", headers.optString("from"))
            .put("to", headers.optString("to"))
            .put("subject", headers.optString("subject"))
            .put("date", headers.optString("date"))
            .put("snippet", sanitizeSnippet(json.optString("snippet")))
            .put("labelIds", labels)
            .put("unread", labelContains(labels, "UNREAD"))
            .put("hasAttachment", hasAttachment(json))
    }

    fun parseMessageList(json: JSONObject, summaries: List<JSONObject> = emptyList()): JSONObject {
        val ids = mutableListOf<JSONObject>()
        val arr = json.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), 100)) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isBlank()) continue
            ids += JSONObject().put("id", id).put("threadId", item.optString("threadId").trim())
        }
        return JSONObject()
            .put("messages", JSONArray(ids))
            .put("summaries", JSONArray(summaries))
            .put("resultSizeEstimate", json.optInt("resultSizeEstimate", ids.size))
            .put("nextPageToken", json.optString("nextPageToken"))
    }

    fun parseThread(json: JSONObject, maxMessages: Int = 20, maxBodyChars: Int = 6_000): JSONObject {
        val messages = JSONArray()
        val arr = json.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), maxMessages.coerceIn(1, 50))) {
            val msg = arr.optJSONObject(i) ?: continue
            messages.put(parseMessage(msg, maxBodyChars))
        }
        return JSONObject()
            .put("id", json.optString("id"))
            .put("historyId", json.optString("historyId"))
            .put("messageCount", arr.length())
            .put("messages", messages)
    }

    fun parseLabels(json: JSONObject): JSONArray {
        val out = JSONArray()
        val arr = json.optJSONArray("labels") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), 200)) {
            val label = arr.optJSONObject(i) ?: continue
            out.put(JSONObject()
                .put("id", label.optString("id"))
                .put("name", label.optString("name"))
                .put("type", label.optString("type"))
                .put("messagesTotal", label.optInt("messagesTotal", 0))
                .put("messagesUnread", label.optInt("messagesUnread", 0)))
        }
        return out
    }

    fun parseHeaders(headers: JSONArray?): JSONObject {
        val map = JSONObject()
        if (headers == null) return map
        val keep = setOf("from", "to", "cc", "bcc", "subject", "date", "message-id", "in-reply-to", "references", "content-disposition")
        for (i in 0 until headers.length()) {
            val header = headers.optJSONObject(i) ?: continue
            val name = header.optString("name").trim().lowercase()
            if (name in keep) {
                map.put(name, header.optString("value").filterNot { it == '\u0000' }.take(2_000))
            }
        }
        return map
    }

    fun hasAttachment(json: JSONObject): Boolean {
        val payload = json.optJSONObject("payload") ?: return false
        val collector = BodyCollector(1, false)
        collector.visit(payload, 0)
        return collector.attachments.isNotEmpty()
    }

    fun decodeBase64Url(data: String): ByteArray? {
        if (data.isBlank() || data.length > 12_000_000) return null
        return runCatching { Base64.getUrlDecoder().decode(data) }.getOrNull()
    }

    fun sanitizeHtml(html: String, maxChars: Int = 8_000): String {
        var text = html.take(64_000)
        text = comments.replace(text, " ")
        text = scriptStyle.replace(text, " ")
        text = text.replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|li|tr|h[1-6])>"), "\n")
        text = tags.replace(text, " ")
        text = decodeEntities(text)
        text = text.replace('\u00A0', ' ')
        text = whitespace.replace(text, " ")
        text = text.lines().joinToString("\n") { it.trim() }.trim()
        text = blankLines.replace(text, "\n\n")
        return text.take(maxChars.coerceAtLeast(100))
    }

    private fun sanitizeSnippet(value: String): String =
        value.filterNot { it.isISOControl() && it != '\n' && it != '\t' }.take(500)

    private fun decodeEntities(input: String): String = entity.replace(input) { match ->
        val token = match.groupValues[1]
        when {
            token.startsWith("#x", true) || token.startsWith("#X", true) ->
                token.drop(2).toIntOrNull(16)?.takeIf { it in 0x20..0x10FFFF }?.let { code ->
                    runCatching { String(Character.toChars(code)) }.getOrDefault("")
                } ?: ""
            token.startsWith("#") ->
                token.drop(1).toIntOrNull()?.takeIf { it in 0x20..0x10FFFF }?.let { code ->
                    runCatching { String(Character.toChars(code)) }.getOrDefault("")
                } ?: ""
            else -> when (token.lowercase()) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos", "#39" -> "'"
                "nbsp" -> " "
                "ndash" -> "–"
                "mdash" -> "—"
                "hellip" -> "…"
                else -> ""
            }
        }
    }

    private fun labelContains(labels: JSONArray, wanted: String): Boolean {
        for (i in 0 until labels.length()) if (labels.optString(i) == wanted) return true
        return false
    }

    private class BodyCollector(private val maxChars: Int, private val includeHtml: Boolean) {
        val plain = StringBuilder()
        val htmlPlain = StringBuilder()
        val attachments = mutableListOf<JSONObject>()
        var plainTruncated = false
        private var visited = 0

        fun visit(part: JSONObject, depth: Int) {
            if (depth > 8 || visited > 80) return
            visited++
            val mime = part.optString("mimeType").lowercase()
            val filename = part.optString("filename").trim()
            val body = part.optJSONObject("body")
            val attachmentId = body?.optString("attachmentId").orEmpty()
            val size = body?.optLong("size", 0L) ?: 0L
            val partHeaders = parseHeaders(part.optJSONArray("headers"))
            val disposition = partHeaders.optString("content-disposition").lowercase()
            val isAttachment = attachmentId.isNotBlank() || filename.isNotBlank() && (disposition.startsWith("attachment") || mime != "text/plain" && mime != "text/html" && mime != "multipart/alternative" && mime != "multipart/mixed" && mime != "multipart/related")
            if (isAttachment) {
                if (attachments.size < 30) {
                    attachments += JSONObject()
                        .put("attachmentId", attachmentId.take(300))
                        .put("filename", filename.take(240))
                        .put("mimeType", mime.ifBlank { "application/octet-stream" })
                        .put("size", size)
                }
                if (part.optJSONArray("parts") == null) return
            }
            val children = part.optJSONArray("parts")
            if (children != null && children.length() > 0) {
                for (i in 0 until minOf(children.length(), 80)) {
                    children.optJSONObject(i)?.let { visit(it, depth + 1) }
                }
                return
            }
            if (attachmentId.isNotBlank()) return
            val data = body?.optString("data")?.takeIf(String::isNotBlank) ?: return
            if (mime == "text/plain" || mime == "text/html") {
                val decoded = decodeBase64Url(data) ?: return
                if (decoded.size > 2_000_000) return
                val text = runCatching { String(decoded, StandardCharsets.UTF_8) }.getOrDefault("")
                if (mime == "text/html") {
                    if (includeHtml) htmlPlain.append(sanitizeHtml(text, maxChars)).append('\n')
                } else if (plain.length < maxChars * 2) {
                    val clean = text.filterNot { it == '\u0000' }.trim()
                    if (plain.isNotEmpty()) plain.append('\n')
                    plain.append(clean.take(maxChars * 2))
                    if (clean.length > maxChars * 2) plainTruncated = true
                }
            }
        }
    }
}
