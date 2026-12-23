package com.syna.assistant.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveManifestTest {
    private fun entry(id: String, name: String = "dataset") = JSONObject()
        .put("datasetId", id)
        .put("name", name)
        .put("sha256", "abc123")
        .put("remoteId", "drive:1:file-$id")

    @Test fun `first manifest is version one and contains the dataset`() {
        val manifest = DriveManifest.nextManifest(null, entry("id-1"), updatedAt = 1_700_000_000_000L)
        assertEquals(1, manifest.getInt("manifestVersion"))
        assertEquals(1, manifest.getInt("entryCount"))
        assertEquals("2023-11-14T22:13:20Z", manifest.getString("updatedAtUtc"))
        assertEquals("id-1", manifest.getJSONArray("datasets").getJSONObject(0).getString("datasetId"))
    }

    @Test fun `version increases and same dataset id is replaced idempotently`() {
        val first = DriveManifest.nextManifest(null, entry("id-1", "first"), updatedAt = 10L)
        val second = DriveManifest.nextManifest(first, entry("id-2", "second"), updatedAt = 20L)
        val retried = DriveManifest.nextManifest(second, entry("id-1", "first-updated"), updatedAt = 30L)
        assertEquals(3, retried.getInt("manifestVersion"))
        val datasets = retried.getJSONArray("datasets")
        assertEquals(2, datasets.length())
        val names = (0 until datasets.length()).map { datasets.getJSONObject(it).getString("name") }.toSet()
        assertEquals(setOf("first-updated", "second"), names)
        val ids = (0 until datasets.length()).map { datasets.getJSONObject(it).getString("datasetId") }
        assertEquals(1, ids.count { it == "id-1" })
    }

    @Test fun `accepts prior manifest version field for compatibility`() {
        val legacy = JSONObject().put("version", 4).put("datasets", JSONArray())
        val next = DriveManifest.nextManifest(legacy, entry("id-9"), updatedAt = 1L)
        assertEquals(5, next.getInt("manifestVersion"))
        assertFalse(next.getString("updatedAtUtc").isBlank())
    }

    @Test fun `drive query literal escapes quote and backslash`() {
        assertEquals("name\\'s \\\\ folder", DriveManifest.driveQueryLiteral("name's \\ folder"))
    }

    @Test fun `retrieval verification accepts only matching dataset id file id and sha256`() {
        val hash = "a".repeat(64)
        val manifest = DriveManifest.nextManifest(null, JSONObject()
            .put("datasetId", "dataset-1")
            .put("name", "notes")
            .put("sha256", hash)
            .put("fileId", "file-1")
            .put("remoteId", "drive:1:file-1"))
        assertTrue(DriveManifest.verifiedEntry(manifest, "dataset-1", "file-1", hash))
        assertTrue(DriveManifest.verifiedEntry(manifest, "dataset-1", "file-1", hash.uppercase()))
        assertFalse(DriveManifest.verifiedEntry(manifest, "dataset-2", "file-1", hash))
        assertFalse(DriveManifest.verifiedEntry(manifest, "dataset-1", "file-2", hash))
        assertFalse(DriveManifest.verifiedEntry(manifest, "dataset-1", "file-1", "b".repeat(64)))
        assertFalse(DriveManifest.verifiedEntry(null, "dataset-1", "file-1", hash))
    }

    @Test fun `duplicate manifest entry replacement is idempotent and does not duplicate hashes`() {
        val hash = "c".repeat(64)
        val first = DriveManifest.nextManifest(null, JSONObject()
            .put("datasetId", "same-id").put("sha256", hash).put("fileId", "file-1"))
        val second = DriveManifest.nextManifest(first, JSONObject()
            .put("datasetId", "same-id").put("sha256", hash).put("fileId", "file-1"), updatedAt = 20L)
        assertEquals(2, second.getInt("manifestVersion"))
        assertEquals(1, second.getJSONArray("datasets").length())
        assertEquals(1, second.getInt("entryCount"))
    }

    @Test fun `manifest search matches metadata keywords and skips invalid entries`() {
        val manifest = DriveManifest.nextManifest(null, JSONObject()
            .put("datasetId", "d1").put("name", "Project Atlas notes").put("sha256", "a".repeat(64))
            .put("fileId", "file-1").put("remoteId", "drive:1:file-1").put("keywords", "alpha beta").put("archivedAt", 10L))
        val second = DriveManifest.nextManifest(manifest, JSONObject()
            .put("datasetId", "d2").put("name", "Recipes").put("sha256", "b".repeat(64))
            .put("fileId", "file-2").put("remoteId", "drive:1:file-2").put("archivedAt", 20L))
        assertEquals(1, DriveManifest.searchEntries(second, "atlas").size)
        assertEquals("d2", DriveManifest.searchEntries(second, "recipes").first().getString("datasetId"))
        assertTrue(DriveManifest.searchEntries(second, "unrelated-term").isEmpty())
        assertEquals(2, DriveManifest.searchEntries(second, "", 10).size)
    }

    @Test fun `chunk descriptors are filtered to valid sha256 and usable ranges`() {
        val bytes = ByteArray(9_000) { (it % 200).toByte() }
        val plan = ChunkIntegrity.plan(bytes, 4_096)
        val chunks = JSONArray()
        plan.forEach { chunk ->
            chunks.put(JSONObject().put("index", chunk.index).put("offset", chunk.offset)
                .put("length", chunk.length).put("sha256", chunk.sha256))
        }
        chunks.put(JSONObject().put("index", 99).put("offset", 0L).put("length", -1).put("sha256", "not-a-hash"))
        val manifest = DriveManifest.nextManifest(null, JSONObject()
            .put("datasetId", "d1").put("fileId", "file-1").put("sha256", "a".repeat(64)).put("chunks", chunks))
        val descriptors = DriveManifest.chunkDescriptorsFor(manifest, "d1", "file-1")
        assertEquals(plan.size, descriptors.size)
        assertEquals(plan.map { it.sha256 }, descriptors.map { it.sha256 })
        assertTrue(DriveManifest.chunkDescriptorsFor(manifest, "d1", "wrong-file").isEmpty())
    }
}
