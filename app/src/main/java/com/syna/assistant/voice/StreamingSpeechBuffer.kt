package com.syna.assistant.voice

/**
 * Accumulates streamed response deltas and releases speech-sized chunks in order.
 *
 * The displayed/stored response is unchanged: this only decides when a prefix is
 * safe to hand to the existing Android TextToSpeech queue. Chunks never overlap,
 * code fences are held until closed, incomplete Markdown/tool/JSON constructs
 * are withheld, and [finish] returns only the unspoken tail. Every emitted chunk
 * is passed through [SpeechTextNormalizer] so TTS never receives raw Markdown,
 * tool envelopes or credential-like tokens.
 */
class StreamingSpeechBuffer(
    private val firstMinChars: Int = 3,
    private val sentenceMinChars: Int = 12,
    private val firstSoftLimit: Int = 72,
    private val subsequentSoftLimit: Int = 160,
    private val hardLimit: Int = 240
) {
    private val pending = StringBuilder()
    private val streamedRaw = StringBuilder()
    private var consumedRawChars = 0
    private var emittedChunkCount = 0

    val hasEmittedChunks: Boolean get() = emittedChunkCount > 0

    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        streamedRaw.append(delta)
        pending.append(delta)
        return drain()
    }

    /**
     * Finalizes the stream and returns the remaining unspoken tail. When no chunk
     * was emitted earlier this is the full normalized response, enabling a single
     * TTS call.
     */
    fun finish(fullText: String = ""): String {
        val complete = fullText.ifBlank { streamedRaw.toString() }
        if (complete.isBlank()) {
            reset()
            return ""
        }
        if (emittedChunkCount == 0) {
            reset()
            return SpeechTextNormalizer.normalize(complete)
        }
        val raw = streamedRaw.toString()
        val consumed = consumedRawChars.coerceIn(0, raw.length)
        val tail = when {
            complete == raw -> raw.substring(consumed)
            complete.startsWith(raw) -> raw.substring(consumed) + complete.removePrefix(raw)
            raw.startsWith(complete) ->
                if (consumed < complete.length) complete.substring(consumed) else ""
            complete.startsWith(raw.substring(0, consumed)) -> complete.substring(consumed)
            else -> pending.toString()
        }
        reset()
        return SpeechTextNormalizer.normalize(tail)
    }

    fun reset() {
        pending.setLength(0)
        streamedRaw.setLength(0)
        consumedRawChars = 0
        emittedChunkCount = 0
    }

    private fun drain(): List<String> {
        if (pending.isEmpty()) return emptyList()
        val emitted = mutableListOf<String>()
        while (pending.isNotEmpty()) {
            val text = pending.toString()
            val safeLength = safeSpeechPrefixLength(text)
            val boundary = findSentenceBoundary(text, safeLength)
            if (boundary != null) {
                val chunk = emitPrefix(boundary)
                if (chunk.isNotBlank()) emitted += chunk
                continue
            }
            val softLimit = if (emittedChunkCount == 0) firstSoftLimit else subsequentSoftLimit
            if (safeLength >= softLimit) {
                val windowEnd = minOf(safeLength, softLimit)
                val whitespace = text.lastIndexOf(' ', startIndex = (windowEnd - 1).coerceAtLeast(0))
                val cutoff = when {
                    whitespace > 0 -> whitespace
                    safeLength >= hardLimit -> minOf(safeLength, hardLimit)
                    else -> 0
                }
                if (cutoff > 0) {
                    val chunk = emitPrefix(cutoff)
                    if (chunk.isNotBlank()) emitted += chunk
                    continue
                }
            }
            break
        }
        return emitted
    }

    private fun emitPrefix(cutoff: Int): String {
        val safeCutoff = cutoff.coerceIn(0, pending.length)
        val rawPrefix = pending.substring(0, safeCutoff)
        pending.delete(0, safeCutoff)
        consumedRawChars += safeCutoff
        val chunk = SpeechTextNormalizer.normalize(rawPrefix)
        if (chunk.isNotEmpty()) emittedChunkCount++
        // Drop leading whitespace left behind without shifting the raw consumption map.
        while (pending.isNotEmpty() && pending[0].isWhitespace()) {
            pending.deleteCharAt(0)
            consumedRawChars += 1
        }
        return chunk
    }

    private fun findSentenceBoundary(text: String, limit: Int = text.length): Int? {
        if (limit <= 0) return null
        val minChars = if (emittedChunkCount == 0) firstMinChars else sentenceMinChars
        var inFence = false
        var i = 0
        while (i < limit) {
            if (i + 2 < limit && text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`') {
                inFence = !inFence
                i += 3
                continue
            }
            val c = text[i]
            if (!inFence && (c == '.' || c == '!' || c == '?' || c == '।' || c == '॥' || c == '\n')) {
                var end = i + 1
                while (end < limit && (text[end] == '"' || text[end] == '\'' || text[end] == ')' || text[end] == ']' || text[end] == '”' || text[end] == '’')) {
                    end++
                }
                if (end > limit) { i++; continue }
                val next = text.getOrNull(end)
                val boundaryFollowed = next == null || next.isWhitespace()
                val prefixLength = text.substring(0, end).trim().length
                if (boundaryFollowed && prefixLength >= minChars && !looksLikeAbbreviation(text, i)) {
                    return end
                }
            }
            i++
        }
        return null
    }

    private fun looksLikeAbbreviation(text: String, punctuationIndex: Int): Boolean {
        if (text[punctuationIndex] != '.') return false
        var start = punctuationIndex - 1
        while (start >= 0 && (text[start].isLetter() || text[start] == '.')) start--
        val token = text.substring(start + 1, punctuationIndex).lowercase().trim('.')
        return token in setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "vs", "e.g", "i.e", "eg", "ie", "etc")
    }

    /**
     * Length of the longest raw prefix that can be spoken/emitted without
     * cutting through an open code fence, Markdown emphasis/link/code span,
     * HTML/tool tag or JSON/tool payload.
     */
    private fun safeSpeechPrefixLength(text: String): Int {
        var inFence = false
        var fenceStart = -1
        var i = 0
        val masked = StringBuilder(text)
        while (i < text.length) {
            if (i + 2 < text.length && text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`') {
                if (!inFence) fenceStart = i
                inFence = !inFence
                i += 3
                continue
            }
            if (inFence && text[i] != '\n') masked.setCharAt(i, ' ')
            i++
        }
        var safe = if (inFence) fenceStart.coerceAtLeast(0) else text.length
        if (safe <= 0) return 0
        val raw = text.substring(0, safe)
        val scan = masked.substring(0, safe)

        // Unclosed tool-call blocks must not be spoken at all.
        val toolTag = Regex("(?i)<\\s*(tool_call|tool_calls|function_call|function_result|tool_result)\\b")
        var lastToolOpen = -1
        var lastToolClose = -1
        toolTag.findAll(raw).forEach { match ->
            val name = match.groupValues[1].lowercase()
            val closePattern = Regex("(?i)<\\s*/\\s*$name\\s*>")
            if (closePattern.containsMatchIn(raw.substring(match.range.last + 1))) {
                lastToolClose = match.range.last + 1
            } else {
                lastToolOpen = match.range.first
            }
        }
        if (lastToolOpen >= 0) safe = minOf(safe, lastToolOpen)
        if (safe <= 0) return 0

        // Incomplete HTML/XML/tool tag at the tail.
        Regex("<\\s*/?\\s*[A-Za-z][^>]*$").find(raw.substring(0, safe))?.let { match ->
            safe = minOf(safe, safe - (match.value.length))
        }

        // Unclosed JSON object/array (typically a tool-call envelope in progress).
        val unmatchedJsonStart = unmatchedJsonStart(raw.substring(0, safe))
        if (unmatchedJsonStart >= 0) safe = minOf(safe, unmatchedJsonStart)
        if (safe <= 0) return 0

        // Markdown markers still waiting for their closing partner.
        val prefix = raw.substring(0, safe)
        val maskedPrefix = scan.substring(0, safe)
        listOf("**", "__", "~~").forEach { marker ->
            val positions = mutableListOf<Int>()
            var idx = maskedPrefix.indexOf(marker)
            while (idx >= 0) {
                positions += idx
                idx = maskedPrefix.indexOf(marker, idx + marker.length)
            }
            if (positions.size % 2 == 1) safe = minOf(safe, positions.last())
        }
        // Track tag spans (<...>) so underscores/asterisks in tag names such as
        // <tool_call> or snake_case identifiers never look like Markdown markers.
        val inTag = BooleanArray(maskedPrefix.length)
        var tagStart = -1
        maskedPrefix.forEachIndexed { index, ch ->
            if (ch == '<') tagStart = index
            if (tagStart >= 0) {
                inTag[index] = true
                if (ch == '>') tagStart = -1
            }
        }
        for (marker in charArrayOf('*', '_')) {
            var count = 0
            var last = -1
            var idx = 0
            while (idx < maskedPrefix.length) {
                val c = maskedPrefix[idx]
                val doubled = idx + 1 < maskedPrefix.length && maskedPrefix[idx + 1] == marker
                val prevDoubled = idx > 0 && maskedPrefix[idx - 1] == marker
                if (c == marker && !doubled && !prevDoubled && !inTag[idx]) {
                    val before = maskedPrefix.getOrNull(idx - 1)
                    val after = maskedPrefix.getOrNull(idx + 1)
                    val wordInternal = marker == '_' && before != null && after != null &&
                        before.isLetterOrDigit() && after.isLetterOrDigit()
                    val looksLikeMarker = !wordInternal &&
                        ((after != null && !after.isWhitespace()) ||
                            (before != null && !before.isWhitespace()))
                    if (looksLikeMarker) {
                        count++
                        last = idx
                    }
                }
                idx++
            }
            if (count % 2 == 1) safe = minOf(safe, last.coerceAtLeast(0))
        }

        // Inline code spans (single backticks outside fences).
        var backtickCount = 0
        var lastBacktick = -1
        maskedPrefix.forEachIndexed { index, ch ->
            if (ch == '`') {
                backtickCount++
                lastBacktick = index
            }
        }
        if (backtickCount % 2 == 1) safe = minOf(safe, lastBacktick.coerceAtLeast(0))

        // Unclosed Markdown link/image bracket.
        val openBrackets = ArrayDeque<Int>()
        maskedPrefix.forEachIndexed { index, ch ->
            if (ch == '[') openBrackets.addLast(index)
            else if (ch == ']' && openBrackets.isNotEmpty()) openBrackets.removeLast()
        }
        if (openBrackets.isNotEmpty()) safe = minOf(safe, openBrackets.first())
        return safe.coerceAtLeast(0)
    }

    /** Returns the index of the outermost unmatched JSON open token, or -1. */
    private fun unmatchedJsonStart(text: String): Int {
        val stack = ArrayDeque<Int>()
        var inString = false
        var escaped = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> stack.addLast(i)
                '}', ']' -> if (stack.isNotEmpty()) stack.removeLast()
            }
            i++
        }
        return stack.firstOrNull() ?: -1
    }
}
