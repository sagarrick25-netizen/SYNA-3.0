package com.syna.assistant.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
