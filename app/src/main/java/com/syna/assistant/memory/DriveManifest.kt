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
    const val SCHEMA_VERSION = 2
    const val OWNER = "SYNA"

    const val FOLDER_ROLE = "dataset_folder"
    const val MANIFEST_ROLE = "dataset_manifest"
    const val DATASET_ROLE = "dataset_file"

    private val SHA256_PATTERN = Regex("[a-fA-F0-9]{64}")

    data class DiscoveredArchive(
        val datasetId: String,
        val fileId: String,
        val sourceReference: String,
        val name: String,
        val mimeType: String,
        val sha256: String,
        val createdAt: Long,
        val archivedAt: Long,
        val metadata: JSONObject
    )

    /** Marker-scoped query: only a SYNA-owned folder can ever be discovered or written. */
    fun folderQuery(): String =
        "appProperties has { key='synaRole' and value='$FOLDER_ROLE' } and " +
            "mimeType='application/vnd.google-apps.folder' and trashed=false"

    /** Marker-scoped manifest discovery; does not depend on folder name or local references. */
    fun manifestQuery(): String =
        "name='${driveQueryLiteral(FILE_NAME)}' and trashed=false and " +
            "appProperties has { key='synaRole' and value='$MANIFEST_ROLE' }"

    fun manifestInFolderQuery(folderId: String): String =
        "${manifestQuery()} and '${driveQueryLiteral(folderId)}' in parents"

    fun folderFilesQuery(folderId: String): String =
        "'${driveQueryLiteral(folderId)}' in parents and trashed=false"

    /** Backward-compatible lookup for the legacy root-level SYNA folder created before markers. */
    fun legacyFolderNameQuery(): String =
        "name='${driveQueryLiteral(FOLDER_NAME)}' and mimeType='application/vnd.google-apps.folder' and " +
            "trashed=false and 'root' in parents"

    /** Only files carrying SYNA's private dataset identity properties can be recovered. */
    fun datasetFilesQuery(folderId: String): String =
        "'${driveQueryLiteral(folderId)}' in parents and trashed=false and " +
            "appProperties has { key='synaDatasetId' }"

    /** Legacy manifest name lookup inside an already verified SYNA-owned folder. */
    fun manifestFileNameInFolderQuery(folderId: String): String =
        "name='${driveQueryLiteral(FILE_NAME)}' and trashed=false and '${driveQueryLiteral(folderId)}' in parents"

    /** Accepts both the current schema and older versioned manifests without owner metadata. */
    fun isValidManifest(manifest: JSONObject?): Boolean {
        if (manifest == null) return false
        val owner = manifest.optString("owner").trim()
        if (owner.isNotBlank() && !owner.equals(OWNER, ignoreCase = true)) return false
        val kind = manifest.optString("manifestKind").trim()
        if (kind.isNotBlank() && kind != "syna_drive_archive_manifest") return false
        val hasSchemaMarker = owner.equals(OWNER, ignoreCase = true) || kind == "syna_drive_archive_manifest"
        val hasDatasets = manifest.optJSONArray("datasets") != null
        val version = maxOf(manifest.optInt("manifestVersion", 0), manifest.optInt("version", 0))
        return hasDatasets && (hasSchemaMarker || version > 0)
    }

    fun isSha256(value: String?): Boolean = value != null && value.trim().matches(SHA256_PATTERN)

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
        val manifest = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("owner", OWNER)
            .put("manifestKind", "syna_drive_archive_manifest")
            .put("manifestVersion", previousVersion + 1)
            .put("updatedAt", updatedAt)
            .put("updatedAtUtc", java.time.Instant.ofEpochMilli(updatedAt).toString())
            .put("entryCount", nextEntries.length())
            .put("datasets", nextEntries)
        val previousManifestId = previous?.optString("manifestId").orEmpty().takeIf { it.isNotBlank() }
        if (previousManifestId != null) manifest.put("manifestId", previousManifestId)
        return manifest
    }

    /** Builds a stable cloud-side archive identity entry for the versioned manifest. */
    fun archiveEntry(
        datasetId: String,
        name: String,
        mimeType: String,
        sha256: String,
        fileId: String,
        account: Int,
        archivedAt: Long,
        createdAt: Long = archivedAt,
        chunkSize: Int = ChunkIntegrity.DRIVE_CHUNK_BYTES,
        chunks: JSONArray = JSONArray(),
        metadata: JSONObject? = null
    ): JSONObject {
        val safeAccount = account.coerceIn(1, 2)
        val safeCreated = if (createdAt > 0L) createdAt else archivedAt
        val entry = JSONObject()
            .put("datasetId", datasetId)
            .put("name", name)
            .put("mimeType", mimeType)
            .put("sha256", sha256.lowercase())
            .put("fileId", fileId)
            .put("remoteId", "drive:$safeAccount:$fileId")
            .put("account", safeAccount)
            .put("createdAt", safeCreated)
            .put("createdAtUtc", java.time.Instant.ofEpochMilli(safeCreated).toString())
            .put("archivedAt", archivedAt)
            .put("archivedAtUtc", java.time.Instant.ofEpochMilli(archivedAt).toString())
            .put("archiveFormatVersion", 1)
            .put("owner", OWNER)
            .put("chunkSize", chunkSize)
            .put("chunks", chunks)
        if (metadata != null && metadata.length() > 0) {
            entry.put("metadata", metadata)
            listOf("keywords", "tags", "summary").forEach { key ->
                val value = metadata.optString(key).trim()
                if (value.isNotBlank()) entry.put(key, value.take(1_000))
            }
        }
        return entry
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
            val rowFileId = fileIdFor(row) ?: continue
            if (rowFileId != fileId) continue
            if (row.optString("sha256").equals(expectedSha256, ignoreCase = true)) return true
        }
        return false
    }

    /** Escapes a value for a single-quoted Google Drive query literal. */
    fun driveQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    /** Current-account reference for a manifest entry; stored account slots are never trusted. */
    fun sourceReferenceFor(entry: JSONObject?, account: Int): String? {
        if (entry == null || account !in 1..2) return null
        if (entry.optString("datasetId").isBlank()) return null
        if (!entry.optString("sha256").matches(SHA256_PATTERN)) return null
        val fileId = fileIdFor(entry) ?: return null
        return "drive:$account:$fileId"
    }

    /**
     * Rebuilds discovery records from cloud manifest metadata alone. This is used after
     * a local reset/database loss and never depends on local dataset IDs or cached refs.
     */
    fun discoverableArchives(manifest: JSONObject?, account: Int): List<DiscoveredArchive> {
        if (manifest == null || account !in 1..2) return emptyList()
        val entries = manifest.optJSONArray("datasets") ?: return emptyList()
        val byDatasetId = LinkedHashMap<String, DiscoveredArchive>()
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            val datasetId = row.optString("datasetId").trim()
            val sourceReference = sourceReferenceFor(row, account) ?: continue
            val fileId = fileIdFor(row) ?: continue
            val sha256 = row.optString("sha256").trim().lowercase()
            val archivedAt = row.optLong("archivedAt", 0L).takeIf { it > 0L }
                ?: parseIsoMillis(row.optString("archivedAtUtc")) ?: 0L
            val createdAt = row.optLong("createdAt", 0L).takeIf { it > 0L }
                ?: parseIsoMillis(row.optString("createdAtUtc")) ?: archivedAt
            val rowMetadata = row.optJSONObject("metadata")
            val metadata = JSONObject()
                .put("cloudOwner", OWNER)
                .put("cloudDatasetId", datasetId)
                .put("cloudFileId", fileId)
                .put("cloudAccount", account)
                .put("cloudCreatedAt", createdAt)
                .put("cloudArchivedAt", archivedAt)
                .put("cloudSha256", sha256)
                .put("cloudFormatVersion", row.optInt("archiveFormatVersion", 1))
                .put("cloudChunkSize", row.optInt("chunkSize", ChunkIntegrity.DRIVE_CHUNK_BYTES))
                .put("cloudChunkCount", row.optJSONArray("chunks")?.length() ?: 0)
            if (rowMetadata?.has("allowInjection") == true) {
                metadata.put("cloudAllowInjection", rowMetadata.optBoolean("allowInjection"))
            }
            listOf("keywords", "tags", "summary").forEach { key ->
                val value = row.optString(key).ifBlank { rowMetadata?.optString(key).orEmpty() }.trim()
                if (value.isNotBlank()) metadata.put("cloud_${key}", value.take(1_000))
            }
            val archive = DiscoveredArchive(
                datasetId = datasetId,
                fileId = fileId,
                sourceReference = sourceReference,
                name = row.optString("name", datasetId).ifBlank { datasetId }.take(240),
                mimeType = row.optString("mimeType", "application/octet-stream").ifBlank { "application/octet-stream" }.take(160),
                sha256 = sha256,
                createdAt = createdAt,
                archivedAt = archivedAt,
                metadata = metadata
            )
            val prior = byDatasetId[datasetId]
            if (prior == null || archive.archivedAt >= prior.archivedAt) byDatasetId[datasetId] = archive
        }
        return byDatasetId.values.sortedByDescending { it.archivedAt }
    }

    /**
     * Recovers a legacy/new archive entry from a SYNA-owned Drive file's metadata when
     * the manifest is missing or unreadable. Only files carrying SYNA dataset identity
     * properties are accepted.
     */
    fun recoveredEntryFromDriveMetadata(meta: JSONObject?, account: Int, fallbackTimestamp: Long = System.currentTimeMillis()): JSONObject? {
        if (meta == null || account !in 1..2 || meta.optBoolean("trashed", false)) return null
        val props = meta.optJSONObject("appProperties") ?: return null
        val datasetId = props.optString("synaDatasetId").trim()
        val sha256 = props.optString("synaSha256").trim().lowercase()
        val fileId = meta.optString("id").trim()
        if (datasetId.isBlank() || !sha256.matches(SHA256_PATTERN) || fileId.isBlank()) return null
        val name = meta.optString("name").takeIf { it.isNotBlank() } ?: datasetId
        val mimeType = meta.optString("mimeType").takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val createdAt = parseIsoMillis(meta.optString("createdTime")) ?: fallbackTimestamp
        val archivedAt = parseIsoMillis(meta.optString("modifiedTime")) ?: createdAt
        return archiveEntry(
            datasetId = datasetId,
            name = name,
            mimeType = mimeType,
            sha256 = sha256,
            fileId = fileId,
            account = account,
            archivedAt = archivedAt,
            createdAt = createdAt,
            chunks = JSONArray(),
            metadata = JSONObject().put("recoveredFromDriveMetadata", true)
        )
    }

    /**
     * Keyword search across manifest metadata without downloading archive payloads.
     * Local/cloud fallback uses this as the Drive index; blank queries list newest first.
     */
    fun searchEntries(manifest: JSONObject?, query: String, limit: Int = 10): List<JSONObject> =
        rankedEntries(manifest, query, limit).map { it.second }

    /** Same ranking as [searchEntries], preserving the match score for cross-account merging. */
    fun rankedEntries(manifest: JSONObject?, query: String, limit: Int = 10): List<Pair<Double, JSONObject>> {
        val entries = manifest?.optJSONArray("datasets") ?: return emptyList()
        val max = limit.coerceIn(1, 50)
        val normalizedQuery = query.trim().lowercase()
        val terms = Regex("[\\p{L}\\p{M}\\p{N}_-]{2,}").findAll(normalizedQuery)
            .map { it.value }.filterNot { it in stopWords }.distinct().take(12).toList()
        val rows = mutableListOf<Pair<Double, JSONObject>>()
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            if (!isSha256(row.optString("sha256"))) continue
            val fileId = fileIdFor(row) ?: continue
            if (fileId.isBlank()) continue
            if (terms.isEmpty()) {
                rows += 1.0 to row
            } else {
                val rowMetadata = row.optJSONObject("metadata")
                val haystack = buildString {
                    append(row.optString("name")).append(' ')
                    append(row.optString("datasetId")).append(' ')
                    append(row.optString("mimeType")).append(' ')
                    append(row.optString("keywords").ifBlank { rowMetadata?.optString("keywords").orEmpty() }).append(' ')
                    append(row.optString("tags").ifBlank { rowMetadata?.optString("tags").orEmpty() }).append(' ')
                    append(row.optString("summary").ifBlank { rowMetadata?.optString("summary").orEmpty() }).append(' ')
                    append(row.optString("remoteId"))
                }.lowercase()
                val score = terms.count { haystack.contains(it) }.toDouble() +
                    (if (normalizedQuery.isNotBlank() && row.optString("name").lowercase().contains(normalizedQuery)) 2.0 else 0.0)
                if (score > 0.0) rows += score to row
            }
        }
        return rows.sortedWith(compareByDescending<Pair<Double, JSONObject>> { it.first }
            .thenByDescending { it.second.optLong("archivedAt", 0L) }
            .thenBy { it.second.optString("datasetId") })
            .take(max)
    }

    /**
     * Merges entries recovered from SYNA-marked Drive file metadata into an existing
     * or missing manifest without replacing already indexed datasets.
     */
    fun mergeRecoveredEntries(previous: JSONObject?, recovered: List<JSONObject>, updatedAt: Long = System.currentTimeMillis()): JSONObject? {
        var current = previous
        val known = mutableMapOf<String, JSONObject>()
        previous?.optJSONArray("datasets")?.let { entries ->
            for (i in 0 until entries.length()) {
                val row = entries.optJSONObject(i) ?: continue
                val id = row.optString("datasetId").trim()
                if (id.isNotBlank()) known[id] = row
            }
        }
        for (entry in recovered) {
            val datasetId = entry.optString("datasetId").trim()
            if (datasetId.isBlank()) continue
            if (!isSha256(entry.optString("sha256")) || fileIdFor(entry) == null) continue
            val existing = known[datasetId]
            if (existing != null) {
                val sameIdentity = existing.optString("sha256").equals(entry.optString("sha256"), ignoreCase = true) &&
                    fileIdFor(existing) == fileIdFor(entry)
                if (sameIdentity) continue
                // The Drive file's own SYNA metadata is authoritative for the current
                // file. Do not downgrade to an older recovered timestamp.
                val existingAt = existing.optLong("archivedAt", 0L)
                val recoveredAt = entry.optLong("archivedAt", 0L)
                if (recoveredAt < existingAt) continue
            }
            current = nextManifest(current, entry, updatedAt)
            known[datasetId] = entry
        }
        return current
    }

    /** Keeps only safe, useful metadata fields for the manifest/index. */
    fun normalizedMetadata(raw: JSONObject?): JSONObject? {
        if (raw == null || raw.length() == 0) return null
        val out = JSONObject()
        val allowed = listOf(
            "allowInjection", "keywords", "tags", "summary", "source",
            "stagingRetention", "normalization", "contentCodec", "contentFormatVersion"
        )
        for (key in allowed) {
            if (!raw.has(key)) continue
            val value = raw.opt(key)
            when (value) {
                is Boolean, is Number -> out.put(key, value)
                is String -> if (value.isNotBlank()) out.put(key, value.take(1_000))
            }
        }
        return out.takeIf { it.length() > 0 }
    }

    /** Optional per-chunk digests stored in the manifest for chunked read verification. */
    fun chunkDescriptorsFor(manifest: JSONObject?, datasetId: String, fileId: String): List<ChunkIntegrity.ByteChunk> {
        val entries = manifest?.optJSONArray("datasets") ?: return emptyList()
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            if (row.optString("datasetId") != datasetId) continue
            val rowFileId = fileIdFor(row) ?: continue
            if (rowFileId != fileId) continue
            val chunks = row.optJSONArray("chunks") ?: return emptyList()
            val out = mutableListOf<ChunkIntegrity.ByteChunk>()
            for (c in 0 until chunks.length()) {
                val item = chunks.optJSONObject(c) ?: continue
                val hash = item.optString("sha256")
                if (!hash.matches(SHA256_PATTERN)) continue
                val length = item.optInt("length", 0)
                if (length <= 0) continue
                out += ChunkIntegrity.ByteChunk(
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

    private fun fileIdFor(entry: JSONObject): String? {
        val direct = entry.optString("fileId").trim()
        val candidate = direct.ifBlank { entry.optString("remoteId").trim().substringAfterLast(':') }
        if (candidate.isBlank() || candidate.length > 256) return null
        if (candidate.any { it.isWhitespace() || it == '/' }) return null
        return candidate
    }

    private fun parseIsoMillis(raw: String): Long? =
        raw.takeIf { it.isNotBlank() }?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }

    private val stopWords = setOf("a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "i", "in", "is", "it", "of", "on", "or", "that", "the", "this", "to", "was", "with", "you")
}
