package com.syna.assistant.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * High-level Memory Intelligence coordinator for structured facts, search, editing, export/import, and sync.
 */
class MemoryManager(
    val central: CentralMemory,
    val cloudSync: CloudMemorySync
) {
    fun listFacts(query: String = "", limit: Int = 60): JSONArray = central.searchFacts(query, limit)

    fun saveOrUpdateFact(
        category: String,
        key: String,
        value: String,
        importance: Int = 5,
        pinned: Boolean = false
    ): JSONObject {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "Key and value are required")
        }
        central.saveFact(category, cleanKey, cleanVal, importance, pinned)
        return JSONObject().put("ok", true).put("key", cleanKey)
    }

    fun deleteFact(key: String): JSONObject {
        val deleted = central.deleteFact(key)
        return JSONObject().put("ok", deleted).put("key", key)
    }

    fun exportJson(): String = central.exportSnapshot().toString(2)

    fun importJson(rawJson: String): JSONObject {
        return try {
            val obj = JSONObject(rawJson)
            val count = central.importSnapshot(obj)
            JSONObject().put("ok", true).put("imported", count)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid memory JSON")
        }
    }

    fun syncCloud(): Result<String> = cloudSync.syncUp()
}
