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
    private val learningEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { UnifiedLearningEngine(central) }

    /** Candidate extraction is deliberately review-only; permanent memory changes require approval. */
    fun consolidateUserTurn(userText: String, sourceRef: String): Int {
        return learningEngine.processConversation(userText, "", sourceRef).candidates
    }

    fun learnConversation(userText: String, assistantText: String, sourceRef: String, provider: String, model: String): UnifiedLearningEngine.IntakeResult =
        learningEngine.processConversation(userText, assistantText, sourceRef, provider, model)

    fun ingestUserDataset(datasetId: String, name: String, mimeType: String, bytes: ByteArray): UnifiedLearningEngine.IntakeResult =
        learningEngine.ingestUserDataset(datasetId, name, mimeType, bytes)

    fun ingestRetrievedCloudDataset(datasetId: String, sourceReference: String, text: String): UnifiedLearningEngine.IntakeResult =
        learningEngine.processCloudDataset(datasetId, sourceReference, text)

    /** Local only: explicit temporary-remember wording never goes to a provider as memory content. */
    fun saveTemporaryRequest(text: String, sourceRef: String): String? = learningEngine.saveTemporaryRequest(text, sourceRef)
    fun temporaryMemoryTtlDays(): Int = central.getLearningConfig().optString("temporary_ttl_days", "30").toIntOrNull()?.coerceIn(1, 365) ?: 30

    fun recordFeedback(requestId: String, targetType: String, targetId: String, targetMemoryId: String, query: String, signal: String, correctionText: String = ""): JSONObject =
        learningEngine.processFeedback(requestId, targetType, targetId, targetMemoryId, query, signal, correctionText)

    fun feedbackHistory(limit: Int = 100): JSONArray = central.getCorrectionFeedback(limit)

    fun memoryHistory(key: String, limit: Int = 40): JSONArray = central.getMemoryHistory(key, limit)

    fun openConflicts(query: String = "", limit: Int = 20): JSONArray = if (query.isBlank()) central.openConflictsForQuery("", limit) else central.openConflictsForQuery(query, limit)

    fun listFacts(query: String = "", limit: Int = 60): JSONArray {
        val boundedLimit = limit.coerceIn(1, 80)
        val normalized = query.trim().lowercase().take(500)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$normalized|$boundedLimit".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val cacheKey = "facts:$digest"
        val cached = central.getSearchCache(cacheKey)
        if (cached != null) {
            try { return mergeTemporary(JSONArray(String(cached, Charsets.UTF_8)), query) }
            catch (_: Exception) { /* Rebuild malformed cache entries from the source records. */ }
            finally { cached.fill(0) }
        }
        val facts = central.searchFacts(query, boundedLimit)
        val payload = facts.toString().toByteArray(Charsets.UTF_8)
        try { central.putSearchCache(cacheKey, payload, "permanent_learning_memory") }
        finally { payload.fill(0) }
        return mergeTemporary(facts, query)
    }

    private fun mergeTemporary(permanent: JSONArray, query: String): JSONArray {
        val combined = JSONArray()
        for (i in 0 until permanent.length()) permanent.optJSONObject(i)?.let(combined::put)
        central.findTemporaryMemories(query, 10).let { temporary ->
            for (i in 0 until temporary.length()) {
                temporary.optJSONObject(i)?.let { item ->
                    item.put("category", "temporary").put("temporary", true)
                    combined.put(item)
                }
            }
        }
        return combined
    }

    fun reviewQueue(limit: Int = 100): JSONArray = central.getLearningReviewQueue(limit)

    fun reviewCandidate(id: String, action: String, category: String? = null, key: String? = null, value: String? = null): JSONObject {
        val ok = central.reviewLearningCandidate(id, action, category, key, value)
        return JSONObject().put("ok", ok).put("id", id).put("action", action)
            .put("error", if (ok) "" else "The review item was not changed; it may be stale or invalid.")
    }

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

    fun exportJson(scope: String = DataExportPolicy.PERSONAL): String {
        val complete = central.exportCompleteSnapshot(includeWorkingDatasetContent = false, scope = scope)
        return complete.toString(2)
    }

    fun exportScoped(scope: String = DataExportPolicy.PERSONAL): JSONObject =
        central.exportCompleteSnapshot(includeWorkingDatasetContent = false, scope = scope)

    fun importJson(rawJson: String, targetScope: String = DataExportPolicy.PERSONAL): JSONObject {
        return try {
            val obj = JSONObject(rawJson)
            val snapshotScope = DataExportPolicy.normalizeScope(obj.optString("exportScope", DataExportPolicy.PERSONAL))
            val normalizedTarget = DataExportPolicy.normalizeScope(targetScope)
            if (!DataExportPolicy.isCompatibleRestore(snapshotScope, normalizedTarget)) {
                return JSONObject().put("ok", false).put("error", "Export scope '$snapshotScope' is incompatible with target scope '$normalizedTarget'")
                    .put("snapshotScope", snapshotScope).put("targetScope", normalizedTarget)
            }
            if (obj.has("schemaVersion") || obj.has("sanitizationAudit")) {
                val restored = central.restoreCompleteSnapshot(obj, replace = false, targetScope = normalizedTarget)
                if (restored.optBoolean("ok")) return restored.put("scopeCompatible", true)
                return restored
            }
            val count = central.importSnapshot(obj)
            JSONObject().put("ok", true).put("imported", count).put("scopeCompatible", true)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid memory JSON")
        }
    }

    fun syncCloud(): Result<String> = cloudSync.syncUp()
}
