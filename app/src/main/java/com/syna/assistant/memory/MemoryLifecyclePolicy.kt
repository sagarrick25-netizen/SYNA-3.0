package com.syna.assistant.memory

import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.sqrt

/** Time boundaries shared by durable lifecycle reconciliation and its UI. */
internal object MemoryLifecyclePolicy {
    const val DAY_MS = 24L * 60L * 60L * 1000L
    const val DATASET_TTL_MS = 7L * DAY_MS
    const val CACHE_TTL_MS = 3L * DAY_MS
    const val PRIVATE_TTL_MS = 12L * 60L * 60L * 1000L
    const val TEMPORARY_MEMORY_TTL_MS = 30L * DAY_MS
    const val cacheDeletionMayDeleteSourceArchive = false

    fun datasetExpiry(persistedAt: Long): Long = persistedAt + DATASET_TTL_MS
    fun cacheExpiry(createdAt: Long): Long = createdAt + CACHE_TTL_MS
    fun privateExpiry(createdAt: Long): Long = createdAt + PRIVATE_TTL_MS
    fun temporaryMemoryExpiry(createdAt: Long): Long = createdAt + TEMPORARY_MEMORY_TTL_MS
    fun isExpired(expiresAt: Long, now: Long): Boolean = expiresAt <= now
    fun cacheExpired(expiresAt: Long, now: Long): Boolean = isExpired(expiresAt, now)
    fun privateExpired(expiresAt: Long, now: Long): Boolean = isExpired(expiresAt, now)
    fun remainingDays(expiresAt: Long, now: Long): Int =
        if (expiresAt <= now) 0 else ceil((expiresAt - now).toDouble() / DAY_MS).toInt().coerceIn(1, 7)
}

/** Small deterministic, on-device feature-hash vectors; source records remain authoritative. */
internal object LocalVectorIndex {
    const val DIMENSIONS = 128
    private val stopWords = setOf("a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "i", "in", "is", "it", "of", "on", "or", "that", "the", "this", "to", "was", "with", "you")

    fun encode(text: String): ByteArray {
        val tokens = Regex("[\\p{L}\\p{N}_]+")
            .findAll(text.lowercase())
            .map { it.value }
            .filter { it.length > 1 && it !in stopWords }
            .take(512)
            .toList()
        val features = ArrayList<String>(tokens.size * 2)
        features.addAll(tokens)
        tokens.zipWithNext().forEach { (a, b) -> features.add("$a $b") }
        if (features.isEmpty()) return ByteArray(DIMENSIONS)
        val values = DoubleArray(DIMENSIONS)
        val digest = MessageDigest.getInstance("SHA-256")
        features.forEach { feature ->
            val hash = digest.digest(feature.toByteArray(Charsets.UTF_8))
            val index = ((hash[0].toInt() and 0xff) shl 8 or (hash[1].toInt() and 0xff)) % DIMENSIONS
            val sign = if ((hash[2].toInt() and 1) == 0) 1.0 else -1.0
            values[index] += sign
        }
        val norm = sqrt(values.sumOf { it * it }).takeIf { it > 0.0 } ?: return ByteArray(DIMENSIONS)
        return ByteArray(DIMENSIONS) { i -> ((values[i] / norm * 127.0).toInt()).coerceIn(-127, 127).toByte() }
    }

    fun cosine(left: ByteArray, right: ByteArray): Double {
        if (left.size != DIMENSIONS || right.size != DIMENSIONS) return 0.0
        var dot = 0.0
        var ln = 0.0
        var rn = 0.0
        for (i in 0 until DIMENSIONS) {
            val a = left[i].toInt().toDouble()
            val b = right[i].toInt().toDouble()
            dot += a * b
            ln += a * a
            rn += b * b
        }
        if (ln == 0.0 || rn == 0.0) return 0.0
        return dot / sqrt(ln * rn)
    }
}
