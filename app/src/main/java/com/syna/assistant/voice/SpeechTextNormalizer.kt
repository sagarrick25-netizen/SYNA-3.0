package com.syna.assistant.voice

/** Produces a speech-only copy; the displayed Markdown response is never modified. */
internal object SpeechTextNormalizer {
    private val codeBlock = Regex("```[\\w+-]*\\s*[\\s\\S]*?```")
    private val markdownLink = Regex("\\[([^\\]]+)]\\([^)]+\\)")
    private val rawUrl = Regex("(?i)https?://[^\\s<>]+|www\\.[^\\s<>]+")

    fun normalize(source: String): String {
        if (source.isBlank()) return ""
        var text = source.replace(codeBlock, " Code example omitted. ")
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

    private fun isDecorative(codePoint: Int): Boolean =
        codePoint in 0x1F000..0x1FAFF ||
            codePoint in 0x2600..0x27BF ||
            codePoint in 0x1F1E6..0x1F1FF ||
            codePoint in setOf(0x200D, 0x20E3, 0xFE0E, 0xFE0F, 0x00A9, 0x00AE, 0x2122, 0x266A, 0x266B, 0x266C, 0x266D, 0x266F)
}
