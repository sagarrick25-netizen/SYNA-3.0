package com.syna.assistant.memory

import com.syna.assistant.diagnostics.DiagnosticsManager
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Automatic normal-chat retrieval cascade:
 * 1. Permanent Learning Memory (local lexical/semantic/vector/metadata search),
 * 2. local rebuildable indexes and verified 3-day Drive cache/working-dataset staging copies,
 * 3. Google Drive versioned manifest/index search with chunked SHA-256 verified reads.
 *
 * Only verified/explicitly attributed context is formatted for the model. Failures
 * at any stage degrade gracefully and never touch authoritative remote or local memory.
 */
class AutomaticMemoryRetriever internal constructor(
    private val localFactsSearch: (String) -> List<RetrievedFact>,
    private val localChunksSearch: (String) -> List<CentralMemory.LocalRetrievedChunk>,
    private val cloudSearch: (suspend (String) -> List<CloudArchiveService.RetrievedChunk>)?,
    private val diagnostics: DiagnosticsManager?
) {
    constructor(
        memory: CentralMemory,
        cloudSearch: (suspend (String) -> List<CloudArchiveService.RetrievedChunk>)? = null,
        diagnostics: DiagnosticsManager? = null
    ) : this(
        localFactsSearch = { query -> searchLocalPermanent(memory, query) },
        localChunksSearch = { query -> searchLocalIndexes(memory, query) },
        cloudSearch = cloudSearch,
        diagnostics = diagnostics
    )
    data class RetrievedFact(
        val category: String,
        val key: String,
        val value: String,
        val sourceType: String,
        val confidence: Double,
        val verificationStatus: String
    )

    data class Context(
        val localFacts: List<RetrievedFact>,
        val localChunks: List<CentralMemory.LocalRetrievedChunk>,
        val driveChunks: List<CloudArchiveService.RetrievedChunk>,
        val promptContext: String
    ) {
        val hasVerifiedContext: Boolean
            get() = localFacts.isNotEmpty() || localChunks.isNotEmpty() || driveChunks.isNotEmpty()
    }

    suspend fun retrieve(query: String, requestId: String = ""): Context {
        val cleanQuery = query.trim().take(2_000)
        if (cleanQuery.isBlank()) return Context(emptyList(), emptyList(), emptyList(), "")
        val localFacts = localFactsSearch(cleanQuery)
        val localChunks = localChunksSearch(cleanQuery)
        var driveChunks = emptyList<CloudArchiveService.RetrievedChunk>()
        val meaningful = hasInformativeTerms(cleanQuery)
        // Drive is a fallback: only contact it when local permanent memory and
        // local/rebuildable cache could not answer, avoiding latency on most turns.
        if (meaningful && localFacts.isEmpty() && localChunks.isEmpty() && cloudSearch != null) {
            driveChunks = try {
                cloudSearch.invoke(cleanQuery).take(8)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                diagnostics?.recordEvent(
                    "EVENT", "WARNING", "AutomaticMemoryRetriever", "DriveFallbackUnavailable",
                    "Google Drive index fallback was unavailable; local verified context was still used",
                    metadata = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
                    sessionId = requestId, correlationId = requestId, outcome = "degraded"
                )
                emptyList()
            }
            if (driveChunks.isNotEmpty()) diagnostics?.recordEvent(
                "EVENT", "INFO", "AutomaticMemoryRetriever", "DriveFallbackUsed",
                "Verified Google Drive archive chunks were retrieved after local indexes had no match",
                metadata = JSONObject().put("chunks", driveChunks.size)
                    .put("fromCache", driveChunks.count { it.fromCache }).toString(),
                sessionId = requestId, correlationId = requestId, outcome = "success"
            )
        }
        val prompt = formatPromptContext(localFacts, localChunks, driveChunks)
        diagnostics?.recordEvent(
            "EVENT", "INFO", "AutomaticMemoryRetriever", "RetrievalCascadeCompleted",
            "Automatic local/cache/Drive retrieval cascade finished",
            metadata = JSONObject().put("localFacts", localFacts.size)
                .put("localChunks", localChunks.size).put("driveChunks", driveChunks.size)
                .put("promptChars", prompt.length).toString(),
            sessionId = requestId, correlationId = requestId,
            outcome = if (prompt.isNotEmpty()) "matched" else "no_match"
        )
        return Context(localFacts, localChunks, driveChunks, prompt)
    }

    private fun hasInformativeTerms(query: String): Boolean {
        val terms = Regex("[\\p{L}\\p{N}_]{3,}").findAll(query.lowercase())
            .map { it.value }.filterNot { it in genericTerms }.toList()
        return terms.isNotEmpty()
    }

    companion object {
        private const val MAX_CONTEXT_CHARS = 4_000
        private const val MAX_CHUNKS = 6
        private val genericTerms = setOf(
            "the", "and", "for", "with", "what", "when", "where", "which", "who", "how", "why",
            "this", "that", "these", "those", "from", "about", "please", "tell", "show", "find",
            "search", "memory", "remember", "could", "would", "should", "have", "has", "had",
            "you", "your", "are", "was", "were", "will", "can", "not", "but", "all", "any",
            "mera", "meri", "mujhe", "kya", "hai", "hain", "ka", "ki", "ke", "ko", "se", "mein",
            "और", "क्या", "है", "हैं", "मेरा", "मेरी", "मुझे", "का", "की", "के", "को", "से", "में"
        )

    private fun searchLocalPermanent(memory: CentralMemory, query: String): List<RetrievedFact> {
        val result = memory.searchFacts(query, 8)
        val out = mutableListOf<RetrievedFact>()
        for (i in 0 until result.length()) {
            val item = result.optJSONObject(i) ?: continue
            val key = item.optString("key")
            val value = item.optString("value")
            if (key.isBlank() || value.isBlank()) continue
            if (MemoryStoragePolicy.appearsToContainSecret("$key\n$value")) continue
            val sourceType = item.optString("sourceType", "legacy_unknown")
            val verification = item.optString("verificationStatus", "unknown")
            // Generated model claims stay in the review queue and never pose as verified memory here.
            if (sourceType == "ai_response_unverified" || verification == "unverified") continue
            out += RetrievedFact(
                category = item.optString("category", "general"),
                key = key.trim().take(160),
                value = value.trim().take(800),
                sourceType = sourceType,
                confidence = item.optDouble("confidence", 0.5),
                verificationStatus = verification
            )
        }
        // Explicit temporary memories are local-only and expire automatically;
        // include them after permanent facts without overriding them.
        runCatching { memory.findTemporaryMemories(query, 4) }.getOrNull()?.let { temporary ->
            for (i in 0 until temporary.length()) {
                val item = temporary.optJSONObject(i) ?: continue
                val key = item.optString("key")
                val value = item.optString("value")
                if (key.isBlank() || value.isBlank()) continue
                if (MemoryStoragePolicy.appearsToContainSecret("$key\n$value")) continue
                if (out.any { it.key == key.trim() && it.value == value.trim() }) continue
                out += RetrievedFact(
                    category = "temporary",
                    key = "temporary:${key.trim().take(120)}",
                    value = value.trim().take(800),
                    sourceType = "explicit_user",
                    confidence = 0.9,
                    verificationStatus = "user_supplied"
                )
            }
        }
        return out.distinctBy { it.key to it.value }
    }

    private fun searchLocalIndexes(memory: CentralMemory, query: String): List<CentralMemory.LocalRetrievedChunk> {
        val combined = mutableListOf<CentralMemory.LocalRetrievedChunk>()
        combined += memory.searchCloudRetrievalCache(query, 4)
        combined += memory.searchLocalWorkingDatasetChunks(query, 3)
        return combined.distinctBy { it.chunkSha256 }
    }


        internal fun formatPromptContext(
            facts: List<RetrievedFact>,
            localChunks: List<CentralMemory.LocalRetrievedChunk>,
            driveChunks: List<CloudArchiveService.RetrievedChunk>,
            maxChars: Int = MAX_CONTEXT_CHARS
        ): String {
            if (maxChars <= 0 || (facts.isEmpty() && localChunks.isEmpty() && driveChunks.isEmpty())) return ""
            val header = buildString {
                appendLine("Verified Retrieved Memory (automatic local/cache/Drive retrieval):")
                appendLine("Use only the context below for personal/archive questions. If it does not contain the answer, say so plainly; never invent a memory, fact, source, or archive detail.")
            }
            if (header.length >= maxChars) return header.take(maxChars).trim()
            val selectedFacts = facts.take(8)
            val chunks = mutableListOf<Pair<String, String>>()
            for (chunk in localChunks) {
                if (chunks.size >= MAX_CHUNKS) break
                val origin = if (chunk.fromCloudCache) "local 3-day Drive cache, SHA-256 verified"
                else "local working-dataset staging copy, decompressed and verified"
                val cleaned = chunk.text.replace(Regex("\\s+"), " ").trim().take(950)
                if (cleaned.isNotBlank()) chunks += "[${chunk.name}#${chunk.chunkIndex} · $origin]" to cleaned
            }
            for (chunk in driveChunks) {
                if (chunks.size >= MAX_CHUNKS + 2) break
                val origin = if (chunk.fromCache) "3-day verified cache" else "Drive manifest + chunk SHA-256 verified"
                val cleaned = chunk.text.replace(Regex("\\s+"), " ").trim().take(950)
                if (cleaned.isNotBlank()) chunks += "[${chunk.name}#${chunk.chunkIndex} · $origin]" to cleaned
            }
            return buildString {
                append(header)
                var used = header.length
                if (selectedFacts.isNotEmpty()) {
                    val heading = "Permanent Learning Memory (local):\n"
                    if (used + heading.length <= maxChars) { append(heading); used += heading.length }
                    for (fact in selectedFacts) {
                        val verifiedTypes = setOf(
                            "explicit_user", "explicit_correction", "user_supplied",
                            "user_approved_ai", "user_approved_cloud", "user_injected_dataset"
                        )
                        val verifiedStatuses = setOf("user_verified", "user_supplied", "explicit", "verified")
                        val trust = if (fact.confidence < 0.5 || fact.sourceType == "ai_response_unverified" ||
                            fact.verificationStatus == "unverified" ||
                            (fact.sourceType !in verifiedTypes && fact.verificationStatus !in verifiedStatuses)
                        ) {
                            " · unverified provenance=${fact.sourceType.take(40)}"
                        } else " · ${fact.sourceType}"
                        val line = "- [${fact.category.take(40)}] ${fact.key.take(120)}: ${fact.value.take(420)}$trust\n"
                        if (used + line.length > maxChars) break
                        append(line); used += line.length
                    }
                }
                if (chunks.isNotEmpty()) {
                    val heading = "Archive excerpts (verified chunks):\n"
                    if (used + heading.length <= maxChars) { append(heading); used += heading.length }
                    for ((label, text) in chunks) {
                        val line = "- $label ${text.take(900)}\n"
                        if (used + line.length > maxChars) break
                        append(line); used += line.length
                    }
                }
            }.trim()
        }
    }
}
