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
}
