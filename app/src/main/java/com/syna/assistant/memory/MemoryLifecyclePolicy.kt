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

    // Cleanup ownership guards. Staging cleanup owns only temporary local dataset
    // payloads; retrieval-cache cleanup owns only downloaded Drive cache payloads.
    // Neither cleanup path may touch permanent memories or remote Drive originals.
    const val cacheDeletionMayDeleteSourceArchive = false
    const val stagingCleanupMayDeletePermanentMemories = false
    const val stagingCleanupMayDeleteDriveOriginals = false
    const val cacheCleanupMayDeletePermanentMemories = false
    const val cacheCleanupMayDeleteDriveOriginals = false

    /** Retention timer for the temporary local staging copy starts only at verified upload time. */
    fun datasetExpiry(verifiedAt: Long): Long = verifiedAt + DATASET_TTL_MS

    /** Retention timer for a downloaded Drive cache copy starts only after verified download time. */
    fun cacheExpiry(verifiedAt: Long): Long = verifiedAt + CACHE_TTL_MS

    /** No deletion timer exists before a Drive upload has been read back and verified. */
    fun initialDatasetExpiresAt(): Long = 0L

    /**
     * Duplicate verified callbacks are idempotent and must never extend or reset an
     * existing 7-day staging-retention window.
     */
    fun datasetRetentionAfterVerification(existingStatus: String, existingExpiresAt: Long, verifiedAt: Long): Long =
        if (existingStatus == "archived" && existingExpiresAt > 0L) existingExpiresAt else datasetExpiry(verifiedAt)

    fun isDatasetUploadDue(status: String): Boolean =
        status in setOf("uploading", "failed", "pending_archive", "retry")

    /**
     * Normalizes legacy backup statuses on restore. A non-archived dataset whose
     * local staging payload is missing cannot be uploaded and is marked failed rather
     * than silently queued forever.
     */
    fun normalizeRestoredDatasetStatus(rawStatus: String, contentEmpty: Boolean): String {
        val normalized = when (rawStatus) {
            "pending_archive" -> "uploading"
            "retry" -> "failed"
            "restore_content_missing" -> "failed"
            "" -> "uploading"
            else -> rawStatus
        }
        return if (contentEmpty && normalized != "archived") "failed" else normalized
    }

    /** Only a verified archive keeps an exported local-staging expiry; unverified rows never get a purge timer. */
    fun restoredDatasetExpiresAt(status: String, exportedExpiresAt: Long): Long =
        if (status == "archived" && exportedExpiresAt > 0L) exportedExpiresAt else 0L

    fun restoredDatasetArchiveAt(status: String, exportedArchiveAt: Long, createdAt: Long): Long =
        if (status == "archived") exportedArchiveAt.takeIf { it > 0L } ?: createdAt else 0L

    fun canDeleteDatasetLocalCopy(status: String, contentBytes: Long): Boolean =
        status == "archived" && contentBytes > 0L

    fun shouldPurgeDatasetStagingCopy(status: String, expiresAt: Long, contentBytes: Long, now: Long): Boolean =
        status == "archived" && expiresAt > 0L && contentBytes > 0L && expiresAt <= now

    fun shouldPurgeCloudRetrievalCache(expiresAt: Long, contentBytes: Long, now: Long): Boolean =
        expiresAt > 0L && expiresAt <= now && contentBytes > 0L

    fun privateExpiry(createdAt: Long): Long = createdAt + PRIVATE_TTL_MS
    fun temporaryMemoryExpiry(createdAt: Long): Long = createdAt + TEMPORARY_MEMORY_TTL_MS
    fun isExpired(expiresAt: Long, now: Long): Boolean = expiresAt <= now
    fun cacheExpired(expiresAt: Long, now: Long): Boolean = expiresAt <= now
    fun privateExpired(expiresAt: Long, now: Long): Boolean = expiresAt <= now
    fun remainingDays(expiresAt: Long, now: Long): Int =
        if (expiresAt <= 0L || expiresAt <= now) 0
        else ceil((expiresAt - now).toDouble() / DAY_MS).toInt().coerceIn(1, 3650)
}

/** Small deterministic, on-device feature-hash vectors; source records remain authoritative. */
internal object LocalVectorIndex {
    const val DIMENSIONS = 128
    private val stopWords = setOf("a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "i", "in", "is", "it", "of", "on", "or", "that", "the", "this", "to", "was", "with", "you")

    fun encode(text: String): ByteArray {
        val tokens = Regex("[\\p{L}\\p{M}\\p{N}_]+")
            .findAll(text.lowercase())
            .map { QueryUnderstanding.canonical(it.value) }
            .filter { it.length > 1 && it !in stopWords }
            .distinct()
            .take(256)
            .toList()
        val features = ArrayList<String>(tokens.size * 2)
        features.addAll(tokens)
        tokens.zipWithNext().forEach { (a, b) -> features.add("$a $b") }
        // Add a bounded number of canonical synonyms so Hindi/Hinglish/paraphrases
        // share lexical dimensions with English memory records.
        tokens.take(32).forEach { token ->
            QueryUnderstanding.aliasesFor(token).take(4).forEach { alias ->
                features.add("syn:$alias")
            }
        }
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
