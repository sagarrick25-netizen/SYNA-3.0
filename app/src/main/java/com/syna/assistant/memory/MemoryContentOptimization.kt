package com.syna.assistant.memory

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Pure, lossless storage helpers for the local memory pipeline.
 *
 * The original bytes are always recoverable. Vectors/chunks are only indexes and
 * metadata; they are never treated as a replacement for compressed originals.
 */
internal object TextNormalizer {
    private val zeroWidth = Regex("[\\u200B-\\u200D\\uFEFF]")
    private val horizontalWhitespace = Regex("[\\t\\x0B\\f ]+")
    private val multiSpace = Regex(" {2,}")

    fun normalizeLineEndings(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    /**
     * Canonical text form used for indexing and exact-duplicate detection.
     * Stored originals are not overwritten by this form.
     */
    fun normalizeForStorage(text: String): String {
        val normalized = Normalizer.normalize(normalizeLineEndings(text), Normalizer.Form.NFKC)
            .replace(zeroWidth, "")
            .filter { ch -> ch == '\n' || ch == '\t' || !ch.isISOControl() }
        return normalized.lines().joinToString("\n") { line ->
            line.replace(horizontalWhitespace, " ").replace(multiSpace, " ").trimEnd()
        }.trim()
    }

    fun normalizeForSearch(text: String): String =
        normalizeForStorage(text).lowercase().replace(Regex("\\s+"), " ").trim()

    fun dedupKey(text: String): String = sha256HexBytes(normalizeForSearch(text).toByteArray(Charsets.UTF_8))
}

internal fun sha256HexBytes(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

/**
 * Self-describing, versioned, lossless GZIP container with legacy raw fallback.
 * Header: magic(6) + codec(1) + originalSize(4) + sha256(32) + payload.
 */
internal object LosslessCompressionCodec {
    const val FORMAT_VERSION = 1
    const val CODEC_GZIP = "gzip"
    const val CODEC_RAW = "raw"
    const val CODEC_LEGACY_RAW = "legacy_raw"
    private val MAGIC = byteArrayOf('S'.code.toByte(), 'Y'.code.toByte(), 'N'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), FORMAT_VERSION.toByte())
    private val sha256 = { data: ByteArray -> MessageDigest.getInstance("SHA-256").digest(data) }

    data class Encoded(val bytes: ByteArray, val codec: String, val version: Int, val originalSize: Int, val sha256: String)

    fun encode(raw: ByteArray): Encoded {
        val rawDigest = sha256(raw)
        val compressed = gzip(raw)
        val useGzip = raw.isNotEmpty() && compressed.size < raw.size
        val payload = if (useGzip) compressed else raw
        val out = ByteArrayOutputStream(MAGIC.size + 1 + 4 + 32 + payload.size)
        out.write(MAGIC)
        out.write(if (useGzip) 1 else 0)
        out.write(ByteBuffer.allocate(4).putInt(raw.size).array())
        out.write(rawDigest)
        out.write(payload)
        return Encoded(out.toByteArray(), if (useGzip) CODEC_GZIP else CODEC_RAW, FORMAT_VERSION, raw.size, hex(rawDigest))
    }

    fun isEncoded(stored: ByteArray): Boolean =
        stored.size >= 43 && stored.indices.take(MAGIC.size).all { stored[it] == MAGIC[it] }

    /** Legacy rows without the container header are returned unchanged (backward compatible). */
    fun decode(stored: ByteArray): ByteArray? {
        if (!isEncoded(stored)) return stored.copyOf()
        return runCatching {
            val buffer = ByteBuffer.wrap(stored)
            buffer.position(MAGIC.size)
            val codec = buffer.get().toInt()
            val originalSize = buffer.int
            if (originalSize < 0 || originalSize > 128 * 1024 * 1024) return null
            val expectedDigest = ByteArray(32).also { buffer.get(it) }
            val payload = ByteArray(stored.size - 43)
            buffer.get(payload)
            val raw = when (codec) {
                0 -> payload
                1 -> {
                    GZIPInputStream(ByteArrayInputStream(payload)).use { input ->
                        val out = ByteArrayOutputStream(originalSize.coerceAtLeast(1))
                        val chunk = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            total += read
                            if (total > originalSize) return null
                            out.write(chunk, 0, read)
                        }
                        out.toByteArray()
                    }
                }
                else -> return null
            }
            if (raw.size != originalSize) return null
            if (!MessageDigest.isEqual(sha256(raw), expectedDigest)) return null
            raw
        }.getOrNull()
    }

    fun decodeVerified(stored: ByteArray, expectedSha256: String): ByteArray? {
        val raw = decode(stored) ?: return null
        if (expectedSha256.isNotBlank() && !hex(sha256(raw)).equals(expectedSha256.trim(), ignoreCase = true)) {
            raw.fill(0)
            return null
        }
        return raw
    }

    /** Files written before codec metadata existed are treated as raw bytes. */
    fun decodeStored(stored: ByteArray, codec: String?, version: Int, expectedSha256: String = ""): ByteArray? {
        if (stored.isEmpty()) return ByteArray(0)
        return if (isEncoded(stored)) decodeVerified(stored, expectedSha256)
        else decodeVerified(stored, expectedSha256)
    }

    private fun gzip(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(raw.size.coerceAtLeast(1))
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }
}

internal object ContentChunker {
    const val DEFAULT_MAX_CHARS = 1_200

    data class TextChunk(val index: Int, val start: Int, val end: Int, val text: String, val sha256: String)

    /**
     * Splits on paragraph, line, sentence, then word boundaries while keeping every
     * original character. Concatenating reassembled chunks reproduces the input.
     */
    fun chunk(text: String, maxChars: Int = DEFAULT_MAX_CHARS): List<TextChunk> {
        if (text.isEmpty()) return emptyList()
        val limitChars = maxChars.coerceIn(160, 4_000)
        val chunks = mutableListOf<TextChunk>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + limitChars, text.length)
            if (end < text.length) {
                val boundary = findBoundary(text, start, end)
                if (boundary > start) end = boundary
                if (end < text.length && end > start + 1 && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
            }
            if (end <= start) end = minOf(start + limitChars, text.length)
            val slice = text.substring(start, end)
            chunks += TextChunk(chunks.size, start, end, slice, sha256HexBytes(slice.toByteArray(Charsets.UTF_8)))
            start = end
        }
        return chunks
    }

    private fun findBoundary(text: String, start: Int, limit: Int): Int {
        val minCut = start + ((limit - start) / 3).coerceAtLeast(1)
        val boundaries = listOf("\n\n", "\n", ". ", "! ", "? ", "; ", ", ", " ")
        for (delimiter in boundaries) {
            val idx = text.lastIndexOf(delimiter, limit - delimiter.length)
            if (idx >= minCut) return idx + delimiter.length
        }
        return limit
    }

    fun reassemble(chunks: List<TextChunk>): String =
        chunks.sortedBy { it.start }.joinToString("") { it.text }

    fun verify(chunks: List<TextChunk>): Boolean =
        chunks.all { sha256HexBytes(it.text.toByteArray(Charsets.UTF_8)).equals(it.sha256, true) }
}

/** Selects query-relevant passages without inventing or merging semantically distinct records. */
internal object RelevantChunkSelector {
    private val tokenRegex = Regex("[\\p{L}\\p{M}\\p{N}_]{2,}")
    private val stop = setOf("a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "i", "in", "is", "it", "of", "on", "or", "that", "the", "this", "to", "was", "with", "you")

    fun select(chunks: List<ContentChunker.TextChunk>, query: String, limit: Int = 4): List<Pair<ContentChunker.TextChunk, Double>> {
        if (chunks.isEmpty()) return emptyList()
        val profile = QueryUnderstanding.analyze(query)
        val terms = profile.terms.ifEmpty {
            tokenRegex.findAll(query.lowercase()).map { QueryUnderstanding.canonical(it.value) }.filter { it !in stop }.distinct().take(12).toList()
        }
        val max = limit.coerceIn(1, 20)
        if (terms.isEmpty()) return chunks.take(max).map { it to 1.0 }
        val queryVector = LocalVectorIndex.encode(query)
        val seenHashes = mutableSetOf<String>()
        return chunks.mapNotNull { chunk ->
            if (chunk.text.isBlank()) return@mapNotNull null
            val lower = chunk.text.lowercase()
            val overlap = terms.count { QueryUnderstanding.textMatchesTerm(lower, it) }
            val dateBonus = if (profile.dates.isNotEmpty() && profile.dates.any { it in lower }) 0.8 else 0.0
            val vector = LocalVectorIndex.cosine(queryVector, LocalVectorIndex.encode(chunk.text))
            val score = overlap * 2.0 + vector + dateBonus
            if (score <= 0.05) null else chunk to score
        }.sortedWith(compareByDescending<Pair<ContentChunker.TextChunk, Double>> { it.second }
            .thenBy { it.first.index })
            .filter { (chunk, _) -> seenHashes.add(chunk.sha256) }
            .take(max)
    }
}

/** Byte-range plans and verification for chunked cloud reads. */
internal object ChunkIntegrity {
    const val DRIVE_CHUNK_BYTES = 1024 * 1024

    data class ByteChunk(val index: Int, val offset: Long, val length: Int, val sha256: String)

    fun plan(bytes: ByteArray, chunkSize: Int = DRIVE_CHUNK_BYTES): List<ByteChunk> {
        if (bytes.isEmpty()) return emptyList()
        val size = chunkSize.coerceIn(4_096, 8 * 1024 * 1024)
        val out = mutableListOf<ByteChunk>()
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(size, bytes.size - offset)
            val part = bytes.copyOfRange(offset, offset + length)
            out += ByteChunk(out.size, offset.toLong(), length, sha256HexBytes(part))
            offset += length
        }
        return out
    }

    fun verifyBytes(bytes: ByteArray, expectedSha256: String): Boolean =
        sha256HexBytes(bytes).equals(expectedSha256.trim(), ignoreCase = true)

    fun verifyByteChunk(bytes: ByteArray, expected: ByteChunk): Boolean =
        bytes.size == expected.length && verifyBytes(bytes, expected.sha256)
}
