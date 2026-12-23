package com.syna.assistant.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure, deterministic versioned-manifest builder for SYNA's dedicated Google Drive folder.
 * Kept free of Android dependencies so it can be unit-tested on the JVM.
 */
internal object DriveManifest {
    const val FILE_NAME = "syna-manifest.json"
    const val FOLDER_NAME = "SYNA"
    const val MIME_TYPE = "application/json"

    /**
     * Returns the next manifest with [entry] inserted or replacing the entry with the
     * same datasetId. Versions are monotonic and never decrease.
     */
    fun nextManifest(previous: JSONObject?, entry: JSONObject, updatedAt: Long = System.currentTimeMillis()): JSONObject {
        val previousVersion = previous?.let { maxOf(it.optInt("manifestVersion", 0), it.optInt("version", 0)) } ?: 0
        val entries = previous?.optJSONArray("datasets") ?: JSONArray()
        val datasetId = entry.optString("datasetId")
        val nextEntries = JSONArray()
        var replaced = false
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            if (datasetId.isNotBlank() && row.optString("datasetId") == datasetId) {
                nextEntries.put(entry)
                replaced = true
            } else {
                nextEntries.put(row)
            }
        }
        if (!replaced) nextEntries.put(entry)
        return JSONObject()
            .put("manifestVersion", previousVersion + 1)
            .put("updatedAt", updatedAt)
            .put("updatedAtUtc", java.time.Instant.ofEpochMilli(updatedAt).toString())
            .put("entryCount", nextEntries.length())
            .put("datasets", nextEntries)
    }

    /**
     * Verifies that the downloaded manifest contains a matching entry for this
     * dataset file and SHA-256. Retrieval fails closed when the manifest is missing
     * or does not corroborate the file metadata/hash.
     */
    fun verifiedEntry(manifest: JSONObject?, datasetId: String, fileId: String, expectedSha256: String): Boolean {
        if (manifest == null || datasetId.isBlank() || fileId.isBlank() || expectedSha256.isBlank()) return false
        val entries = manifest.optJSONArray("datasets") ?: return false
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            if (row.optString("datasetId") != datasetId) continue
            val rowFileId = row.optString("fileId").ifBlank { row.optString("remoteId").substringAfterLast(':') }
            if (rowFileId != fileId) continue
            if (row.optString("sha256").equals(expectedSha256, ignoreCase = true)) return true
        }
        return false
    }

    /** Escapes a value for a single-quoted Google Drive query literal. */
    fun driveQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    /**
     * Keyword search across manifest metadata without downloading archive payloads.
     * Local/cloud fallback uses this as the Drive index; blank queries list newest first.
     */
    fun searchEntries(manifest: JSONObject?, query: String, limit: Int = 10): List<JSONObject> {
        val entries = manifest?.optJSONArray("datasets") ?: return emptyList()
        val max = limit.coerceIn(1, 50)
        val terms = Regex("[\\p{L}\\p{N}_-]{2,}").findAll(query.lowercase())
            .map { it.value }.filterNot { it in stopWords }.distinct().take(12).toList()
        val rows = mutableListOf<Pair<Double, JSONObject>>()
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            if (row.optString("sha256").isBlank()) continue
            val remote = row.optString("remoteId")
            val fileId = row.optString("fileId").ifBlank { remote.substringAfterLast(':') }
            if (fileId.isBlank()) continue
            if (terms.isEmpty()) {
                rows += 1.0 to row
            } else {
                val haystack = buildString {
                    append(row.optString("name")).append(' ')
                    append(row.optString("datasetId")).append(' ')
                    append(row.optString("mimeType")).append(' ')
                    append(row.optString("keywords")).append(' ')
                    append(row.optString("tags")).append(' ')
                    append(row.optString("summary"))
                }.lowercase()
                val score = terms.count { haystack.contains(it) }.toDouble() +
                    (if (row.optString("name").lowercase().contains(query.trim().lowercase())) 2.0 else 0.0)
                if (score > 0.0) rows += score to row
            }
        }
        return rows.sortedWith(compareByDescending<Pair<Double, JSONObject>> { it.first }
            .thenByDescending { it.second.optLong("archivedAt", 0L) })
            .take(max).map { it.second }
    }

    /** Optional per-chunk digests stored in the manifest for chunked read verification. */
    fun chunkDescriptorsFor(manifest: JSONObject?, datasetId: String, fileId: String): List<com.syna.assistant.memory.ChunkIntegrity.ByteChunk> {
        val entries = manifest?.optJSONArray("datasets") ?: return emptyList()
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            if (row.optString("datasetId") != datasetId) continue
            val rowFileId = row.optString("fileId").ifBlank { row.optString("remoteId").substringAfterLast(':') }
            if (rowFileId != fileId) continue
            val chunks = row.optJSONArray("chunks") ?: return emptyList()
            val out = mutableListOf<com.syna.assistant.memory.ChunkIntegrity.ByteChunk>()
            for (c in 0 until chunks.length()) {
                val item = chunks.optJSONObject(c) ?: continue
                val hash = item.optString("sha256")
                if (!hash.matches(Regex("[a-fA-F0-9]{64}"))) continue
                val length = item.optInt("length", 0)
                if (length <= 0) continue
                out += com.syna.assistant.memory.ChunkIntegrity.ByteChunk(
                    item.optInt("index", out.size).coerceAtLeast(0),
                    item.optLong("offset", 0L).coerceAtLeast(0L),
                    length,
                    hash
                )
            }
            return out.sortedBy { it.index }
        }
        return emptyList()
    }

    private val stopWords = setOf("a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "i", "in", "is", "it", "of", "on", "or", "that", "the", "this", "to", "was", "with", "you")
}
