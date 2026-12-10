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
    /**
     * Background-safe consolidation of a user's turn. Only explicit fact-shaped statements are
     * promoted; assistant prose and uncertain conversation remain ordinary chat history.
     */
    fun consolidateUserTurn(userText: String, sourceRef: String): Int {
        val result = MemoryConsolidationPipeline(
            save = { fact, ref -> central.saveFact(
                    category = fact.category,
                    key = fact.key,
                    value = fact.value,
                    importance = fact.importance,
                    sourceType = fact.sourceType,
                    sourceRef = ref,
                    confidence = fact.confidence
                ) },
            onFailure = { central.recordConsolidationFailure(it) }
        ).run(userText, sourceRef)
        return result.saved
    }

    fun listFacts(query: String = "", limit: Int = 60): JSONArray = central.searchFacts(query, limit)

    fun saveOrUpdateFact(
        category: String,
        key: String,
        value: String,
        importance: Int = 5,
        pinned: Boolean = false,
        sourceType: String = "explicit_user",
        sourceRef: String = "",
        confidence: Double = 1.0
    ): JSONObject {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "Key and value are required")
        }
        if (MemoryStoragePolicy.appearsToContainSecret("$cleanKey\n$cleanVal")) {
            return JSONObject().put("ok", false).put("error", "Credential-like content cannot be saved as memory")
        }
        val saved = central.saveFact(category, cleanKey, cleanVal, importance, pinned, sourceType, sourceRef, confidence)
        return if (saved) JSONObject().put("ok", true).put("key", cleanKey)
        else JSONObject().put("ok", false).put("error", "Memory was not saved; check storage budget or diagnostics")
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
