package com.syna.assistant.memory

import java.security.MessageDigest

/** A normalized learning item with source identity and an explicit trust state. */
data class LearningCandidate(
    val stableId: String,
    val category: String,
    val key: String,
    val value: String,
    val sourceType: String,
    val sourceReference: String,
    val confidence: Double,
    val verificationStatus: String,
    val candidateType: String,
    val datasetId: String = "",
    val memoryType: String = "semantic",
    val tags: String = "[]"
)

/** Conservative local extraction: API output becomes attributed review candidates, never verified facts. */
internal object LearningCandidateExtractor {
    private const val MAX_RESPONSE_CHARS = 24_000
    private const val MAX_CANDIDATES = 12
    private val declarative = Regex("(?i).+\\b(?:is|are|was|were|has|have|contains|consists of|means|refers to|uses|stores|allows|enables|supports|requires|provides|includes|defines|should|recommend|may be|might be|could be|appears to be|likely)\\b.+")
    private val sentences = Regex("(?<=[.!?])\\s+|\\n+")

    fun fromAiResponse(response: String, provider: String, model: String, conversationRef: String): List<LearningCandidate> {
        val bounded = response.take(MAX_RESPONSE_CHARS)
        if (bounded.isBlank() || MemoryStoragePolicy.appearsToContainSecret(bounded)) return emptyList()
        val source = "conversation:$conversationRef|provider:${safeLabel(provider)}|model:${safeLabel(model)}"
        return sentences.split(bounded.replace(Regex("```[\\s\\S]*?```"), " "))
            .asSequence()
            .map { it.replace(Regex("[*_`>#]"), " ").replace(Regex("\\s+"), " ").trim().take(1_200) }
            .filter { it.length in 24..1_200 && it.none(Char::isISOControl) }
            .filter { declarative.matches(it) && !it.endsWith('?') }
            .filterNot(MemoryStoragePolicy::appearsToContainSecret)
            .take(MAX_CANDIDATES)
            .map { claim ->
                val id = stableHash("$source|$claim")
                val kind = responseKind(claim)
                LearningCandidate(
                    stableId = id,
                    category = "ai_response_claim",
                    key = "ai_claim_$id",
                    value = claim,
                    sourceType = "ai_response_unverified",
                    sourceReference = source,
                    confidence = kind.second,
                    verificationStatus = "unverified",
                    candidateType = "generated_${kind.first}"
                )
            }.toList()
    }

    private fun responseKind(claim: String): Pair<String, Double> {
        val text = claim.lowercase()
        return when {
            Regex("^(?:assuming|if|provided that|on the assumption)").containsMatchIn(text) -> "assumption" to 0.2
            Regex("^(?:you should|i recommend|we recommend|consider|it is recommended)").containsMatchIn(text) -> "recommendation" to 0.3
            Regex("\\b(?:may|might|could|possibly|perhaps|probably|likely|appears to|seems to)\\b").containsMatchIn(text) -> "uncertain" to 0.25
            Regex("\\b(?:means|refers to|because|therefore|as a result|works by|is caused by)\\b").containsMatchIn(text) -> "explanation" to 0.4
            else -> "fact" to 0.35
        }
    }

    fun fromUserConversation(text: String, sourceReference: String): List<LearningCandidate> =
        MemoryConsolidator.extract(text).map { fact ->
            val id = stableHash("$sourceReference|${fact.key}|${fact.value}")
            LearningCandidate(id, fact.category, fact.key, fact.value, "conversation_candidate", sourceReference,
                fact.confidence, "user_review_required", "explicit_user_fact", memoryType = fact.memoryType,
                tags = "[]")
        }

    private fun safeLabel(value: String): String = value.trim().take(80).replace(Regex("[^A-Za-z0-9._:/-]"), "_").ifBlank { "unknown" }
    private fun stableHash(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** Coordinates source-specific intake while writing only through CentralMemory's existing SQLite store. */
class UnifiedLearningEngine(private val memory: CentralMemory) {
    data class IntakeResult(val candidates: Int, val permanentRecords: Int, val skipped: Int)

    fun saveTemporaryRequest(text: String, sourceRef: String): String? {
        val match = Regex("(?is)^\\s*(?:please\\s+)?(?:remember temporarily|remember this temporarily|temporarily remember|remember for (?:30 days|a month))\\s*[:, -]?\\s*(.{2,8000})\\s*$").matchEntire(text)
            ?: return null
        val content = match.groupValues[1].trim()
        val configuredDays = memory.getLearningConfig().optString("temporary_ttl_days", "30").toLongOrNull()?.coerceIn(1L, 365L) ?: 30L
        val id = memory.saveTemporaryMemory("temporary_${hash(content).take(24)}", content, sourceRef, configuredDays * MemoryLifecyclePolicy.DAY_MS)
        if (id != null) memory.recordLearningOperation("temporary:$id", "temporary_memory", sourceRef, "completed", 1, 0)
        return id
    }

    fun processConversation(userText: String, assistantText: String, requestId: String, provider: String = "unknown", model: String = "unknown"): IntakeResult {
        val operationId = "conversation:$requestId"
        if (memory.hasLearningOperation(operationId)) return IntakeResult(0, 0, 0)
        var candidates = 0
        var skipped = 0
        val queuedSignatures = mutableSetOf<String>()
        // Explicit correction wording is routed through structured feedback learning so
        // it is linked to the affected memory/key and tracks repeated corrections.
        val correctionAnalysis = CorrectionLearningPolicy.analyze(userText, userText)
        if (correctionAnalysis.shouldQueueFactReview && correctionAnalysis.extractedKey != null) {
            val feedback = memory.recordCorrectionFeedback(
                requestId = requestId, targetType = "conversation", targetId = requestId,
                targetMemoryId = memory.stableIdForMemoryKey(correctionAnalysis.extractedKey).orEmpty(),
                query = userText, signal = "conversation_correction", correctionText = userText
            )
            if (feedback.optBoolean("queuedForReview")) {
                candidates++
                queuedSignatures += "${correctionAnalysis.extractedKey?.lowercase()}|${correctionAnalysis.extractedValue?.lowercase()?.replace(Regex("\\s+"), " ")}"
            }
        }
        LearningCandidateExtractor.fromUserConversation(userText, operationId).forEach { item ->
            val signature = "${item.key.lowercase()}|${item.value.lowercase().replace(Regex("\\s+"), " ")}"
            if (signature in queuedSignatures) return@forEach
            if (memory.enqueueLearningReview(item.category, item.key, item.value, item.sourceReference,
                    item.confidence, importanceFor(item), item.sourceType, item.candidateType,
                    item.verificationStatus, datasetId = item.datasetId, stableId = item.stableId) != null) candidates++ else skipped++
        }
        LearningCandidateExtractor.fromAiResponse(assistantText, provider, model, requestId).forEach { item ->
            if (memory.enqueueLearningReview(item.category, item.key, item.value, item.sourceReference,
                    item.confidence, 3, item.sourceType, item.candidateType,
                    item.verificationStatus, stableId = item.stableId) != null) candidates++ else skipped++
        }
        memory.recordLearningOperation(operationId, "conversation", operationId, "completed", candidates, skipped)
        return IntakeResult(candidates, 0, skipped)
    }

    /**
     * Record user feedback/correction and route explicit factual corrections to the
     * review inbox. Negative reactions stay non-factual until context is provided.
     */
    fun processFeedback(
        requestId: String,
        targetType: String,
        targetId: String,
        targetMemoryId: String,
        query: String,
        signal: String,
        correctionText: String = ""
    ) = memory.recordCorrectionFeedback(requestId, targetType, targetId, targetMemoryId, query, signal, correctionText)

    fun feedbackHistory(limit: Int = 100) = memory.getCorrectionFeedback(limit)

    /** User-selected text datasets are preserved as permanent, source-linked records. */
    fun ingestUserDataset(datasetId: String, name: String, mimeType: String, bytes: ByteArray): IntakeResult {
        val operationId = "dataset:$datasetId"
        if (memory.hasLearningOperation(operationId)) return IntakeResult(0, 0, 0)
        val text = decodeTextDataset(name, mimeType, bytes) ?: run {
            memory.recordLearningOperation(operationId, "user_dataset", operationId, "unsupported_format", 0, 1)
            return IntakeResult(0, 0, 1)
        }
        // Structure-preserving chunks keep paragraph/line/sentence boundaries. Exact
        // normalized duplicates are skipped; semantically similar chunks are retained.
        val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text), ContentChunker.DEFAULT_MAX_CHARS)
            .map { TextNormalizer.normalizeForStorage(it.text) }
            .filter(String::isNotBlank)
            .take(4_000)
        var saved = 0
        var skipped = 0
        var previousRecordId: String? = null
        chunks.forEachIndexed { index, chunk ->
            if (MemoryStoragePolicy.appearsToContainSecret(chunk)) { skipped++; return@forEachIndexed }
            val dedup = TextNormalizer.dedupKey(chunk)
            val key = "dataset_chunk_${dedup.take(40)}".take(120)
            if (memory.stableIdForMemoryKey(key) != null) { skipped++; return@forEachIndexed }
            val sourceDigest = hash(chunk)
            if (memory.saveFact("imported_dataset", key, chunk, 5, sourceType = "user_injected_dataset",
                    sourceRef = "dataset:$datasetId/$name#$sourceDigest", confidence = 0.8, datasetId = datasetId,
                    verificationStatus = "user_supplied")) {
                saved++
                val currentRecordId = memory.stableIdForMemoryKey(key)
                if (previousRecordId != null && currentRecordId != null) memory.saveKnowledgeRelationship(previousRecordId, currentRecordId, "next_dataset_chunk", "dataset:$datasetId")
                previousRecordId = currentRecordId
            } else skipped++
        }
        memory.recordLearningOperation(operationId, "user_dataset", "dataset:$datasetId", "completed", saved, skipped)
        return IntakeResult(0, saved, skipped)
    }

    fun processCloudDataset(datasetId: String, sourceReference: String, text: String): IntakeResult {
        val operationId = "cloud_dataset:$datasetId:${hash(text).take(20)}"
        if (memory.hasLearningOperation(operationId)) return IntakeResult(0, 0, 0)
        var candidates = 0
        var skipped = 0
        val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text), ContentChunker.DEFAULT_MAX_CHARS)
            .map { TextNormalizer.normalizeForStorage(it.text) }
            .filter { it.length in 24..4_000 }
            .take(500)
        chunks.forEachIndexed { index, chunk ->
            if (MemoryStoragePolicy.appearsToContainSecret(chunk)) { skipped++; return@forEachIndexed }
            val dedup = TextNormalizer.dedupKey(chunk)
            val candidate = "cloud_chunk_${dedup.take(40)}".take(120)
            if (memory.hasLearningReviewCandidate(candidate, chunk)) { skipped++; return@forEachIndexed }
            val digest = hash(chunk)
            if (memory.enqueueLearningReview("cloud_knowledge", candidate, chunk, "$sourceReference#$digest", 0.4, 3,
                    "cloud_dataset_unverified", "cloud_import", "unverified", datasetId, candidate) != null) candidates++ else skipped++
        }
        memory.recordLearningOperation(operationId, "cloud_dataset", sourceReference, "completed", candidates, skipped)
        return IntakeResult(candidates, 0, skipped)
    }

    private fun importanceFor(candidate: LearningCandidate): Int = when (candidate.category) {
        "profile", "goal", "project" -> 8
        "preference" -> 7
        else -> 5
    }

    private fun decodeTextDataset(name: String, mimeType: String, bytes: ByteArray): String? {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (!(mimeType.startsWith("text/") || mimeType.contains("json") || mimeType.contains("xml") || extension in setOf("txt", "md", "csv", "json", "xml"))) return null
        return runCatching {
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString().take(8_000_000)
        }.getOrNull()?.takeIf(String::isNotBlank)
    }

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
