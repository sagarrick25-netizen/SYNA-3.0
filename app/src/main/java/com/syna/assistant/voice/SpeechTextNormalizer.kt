package com.syna.assistant.voice

/** Produces a speech-only copy; the displayed Markdown response is never modified. */
internal object SpeechTextNormalizer {
    private val codeBlock = Regex("```[\\w+-]*\\s*[\\s\\S]*?```")
    private val markdownLink = Regex("\\[([^\\]]+)]\\([^)]+\\)")
    private val rawUrl = Regex("(?i)https?://[^\\s<>]+|www\\.[^\\s<>]+")
    private val toolMarkup = Regex("(?is)<\\s*(tool_call|tool_calls|function_call|function_results?|tool_result|system|developer)\\b[^>]*>.*?<\\s*/\\s*\\1\\s*>")
    private val unclosedToolMarkup = Regex("(?is)<\\s*(?:tool_call|tool_calls|function_call|function_results?|tool_result|system|developer)\\b[^>]*>.*$")
    private val secretToken = Regex("(?i)(?:sk-|gsk_|xox[baprs]-|AIza)[A-Za-z0-9_\\-]{12,}|Bearer\\s+[A-Za-z0-9._\\-]{12,}")

    fun normalize(source: String): String {
        if (source.isBlank()) return ""
        var text = source.replace(codeBlock, " Code example omitted. ")
            .replace(toolMarkup, " ")
            .replace(unclosedToolMarkup, " ")
            .replace(secretToken, " redacted credential ")
            .replace(markdownLink) { it.groupValues[1] }
            .replace(rawUrl, " link ")
            .replace(Regex("(?m)^\\s*#{1,6}\\s+"), "")
            .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
            .replace(Regex("(?m)^\\s*\\d+[.)]\\s+"), "")
            .replace(Regex("(?m)^\\s*>\\s?"), "")
            .replace(Regex("\\*\\*([^*]+)\\*\\*|__([^_]+)__")) { match ->
                match.groups[1]?.value ?: match.groups[2]?.value.orEmpty()
            }
            .replace(Regex("(?<!\\*)\\*([^*]+)\\*(?!\\*)|(?<!_)_([^_]+)_(?!_)")) { match ->
                match.groups[1]?.value ?: match.groups[2]?.value.orEmpty()
            }
            .replace(Regex("`([^`]+)`")) { it.groupValues[1] }
            .replace(Regex("<[^>]+>"), " ")
        text = stripToolJson(text)

        val clean = StringBuilder(text.length)
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            if (!isDecorative(codePoint)) clean.appendCodePoint(codePoint)
            offset += Character.charCount(codePoint)
        }
        text = clean.toString()
        return text.replace(Regex("[\\t\\r\\n ]+"), " ").trim()
    }

    /**
     * Removes complete JSON objects/arrays that are tool-call envelopes rather
     * than natural language. Plain prose braces are preserved.
     */
    private fun stripToolJson(text: String): String {
        if (text.indexOf('{') < 0 && text.indexOf('[') < 0) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '{' || c == '[') {
                val end = matchingJsonEnd(text, i)
                if (end > i) {
                    val segment = text.substring(i, end + 1)
                    if (looksLikeToolJson(segment)) {
                        out.append(' ')
                        i = end + 1
                        continue
                    }
                    out.append(segment)
                    i = end + 1
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun looksLikeToolJson(segment: String): Boolean {
        val lower = segment.lowercase()
        if (!lower.trimStart().startsWith("{")) return false
        return Regex("\"(?:tool_calls|tool_call|function_call|function|arguments|tool_name|tool_id)\"\\s*:").containsMatchIn(lower) ||
            Regex("\"type\"\\s*:\\s*\"function\"").containsMatchIn(lower)
    }

    private fun matchingJsonEnd(text: String, start: Int): Int {
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun isDecorative(codePoint: Int): Boolean =
        codePoint in 0x1F000..0x1FAFF ||
            codePoint in 0x2600..0x27BF ||
            codePoint in 0x1F1E6..0x1F1FF ||
            codePoint in setOf(0x200D, 0x20E3, 0xFE0E, 0xFE0F, 0x00A9, 0x00AE, 0x2122, 0x266A, 0x266B, 0x266C, 0x266D, 0x266F)
}
