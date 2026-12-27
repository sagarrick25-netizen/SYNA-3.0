package com.syna.assistant.voice

/**
 * Accumulates streamed response deltas and releases speech-sized chunks in order.
 *
 * The displayed/stored response is unchanged: this only decides when a prefix is
 * safe to hand to the existing Android TextToSpeech queue. Chunks never overlap,
 * code fences are held until closed, and [finish] returns only the unspoken tail.
 */
class StreamingSpeechBuffer(
    private val firstMinChars: Int = 6,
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
     * was emitted earlier this is the full response, enabling a single TTS call.
     */
    fun finish(fullText: String = ""): String {
        val complete = fullText.ifBlank { streamedRaw.toString() }
        if (complete.isBlank()) {
            reset()
            return ""
        }
        if (emittedChunkCount == 0) {
            reset()
            return complete.trim()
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
        return tail.trim()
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
            val boundary = findSentenceBoundary(text)
            if (boundary != null) {
                val chunk = emitPrefix(boundary)
                if (chunk.isNotBlank()) emitted += chunk
                continue
            }
            val softLimit = if (emittedChunkCount == 0) firstSoftLimit else subsequentSoftLimit
            val safeLength = safePrefixLengthOutsideOpenFence(text)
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
        val chunk = rawPrefix.trim()
        if (chunk.isNotEmpty()) emittedChunkCount++
        // Drop leading whitespace left behind without shifting the raw consumption map.
        while (pending.isNotEmpty() && pending[0].isWhitespace()) {
            pending.deleteCharAt(0)
            consumedRawChars += 1
        }
        return chunk
    }

    private fun findSentenceBoundary(text: String): Int? {
        val minChars = if (emittedChunkCount == 0) firstMinChars else sentenceMinChars
        var inFence = false
        var i = 0
        while (i < text.length) {
            if (i + 2 < text.length && text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`') {
                inFence = !inFence
                i += 3
                continue
            }
            val c = text[i]
            if (!inFence && (c == '.' || c == '!' || c == '?' || c == '।' || c == '॥' || c == '\n')) {
                var end = i + 1
                while (end < text.length && (text[end] == '"' || text[end] == '\'' || text[end] == ')' || text[end] == ']' || text[end] == '”' || text[end] == '’')) {
                    end++
                }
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

    /** Length of the prefix that is not inside an unclosed triple-backtick code fence. */
    private fun safePrefixLengthOutsideOpenFence(text: String): Int {
        var inFence = false
        var fenceStart = -1
        var i = 0
        while (i < text.length) {
            if (i + 2 < text.length && text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`') {
                if (!inFence) fenceStart = i
                inFence = !inFence
                i += 3
                continue
            }
            i++
        }
        return if (inFence) fenceStart.coerceAtLeast(0) else text.length
    }
}
