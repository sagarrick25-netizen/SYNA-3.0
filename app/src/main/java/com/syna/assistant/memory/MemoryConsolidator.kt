package com.syna.assistant.memory

/** A bounded fact extracted only from explicit user wording; assistant output is never a source. */
data class ConsolidatedMemoryFact(
    val category: String,
    val key: String,
    val value: String,
    val importance: Int,
    val confidence: Double,
    val sourceType: String,
    val memoryType: String = MemoryTypePolicy.infer(category, key, value)
)

/**
 * Small deterministic fallback for durable facts. It intentionally favors precision over recall:
 * uncertain chat is left in ordinary history and never promoted to a long-term fact.
 */
internal object MemoryConsolidator {
    private const val MAX_SOURCE_CHARS = 4_000
    private const val MAX_FACT_CHARS = 240

    private val sentences = Regex("(?<=[.!?])\\s+|\\n+")
    private val namePattern = Regex("(?i)^(?:my name is|please call me)\\s+([^.!?]{1,80})[.!?]?$", RegexOption.IGNORE_CASE)
    private val preferencePattern = Regex("(?i)^(?:i prefer|my preference is|my preferred (?:language|style|name) is|please remember that i prefer)\\s+([^.!?]{2,220})[.!?]?$", RegexOption.IGNORE_CASE)
    private val likePattern = Regex("(?i)^i (like|love|dislike|don't like|do not like)\\s+([^.!?]{2,220})[.!?]?$", RegexOption.IGNORE_CASE)
    private val projectPattern = Regex("(?i)^(?:i am working on|i'm working on|i am building|i'm building|my project is|the project is)\\s+(.{2,220})$", RegexOption.IGNORE_CASE)
    private val goalPattern = Regex("(?i)^(?:my (?:long[- ]term )?goal is|i want to)\\s+([^.!?]{2,220})[.!?]?$", RegexOption.IGNORE_CASE)
    private val interestPattern = Regex("(?i)^(?:i am interested in|i'm interested in)\\s+([^.!?]{2,220})[.!?]?$", RegexOption.IGNORE_CASE)
    private val decisionPattern = Regex("(?i)^(?:we|i) (?:have )?decided(?: to| that)?\\s+(.{2,240})$", RegexOption.IGNORE_CASE)
    private val projectPurposePattern = Regex("(?i)^(?:project|app|product)\\s+([\\p{L}\\p{M}\\p{N}_. -]{2,80}?)\\s+(?:is|means|exists to|serves to|is for|is about)\\s+(.{2,240})$", RegexOption.IGNORE_CASE)
    private val developmentStatusPattern = Regex("(?i)^(?:the )?(?:current )?(?:development|project|build|release)?\\s*status(?: of ([\\p{L}\\p{M}\\p{N}_. -]{2,80}))?\\s*(?:is|:)\\s*(.{2,240})$", RegexOption.IGNORE_CASE)
    private val procedurePattern = Regex("(?i)^(?:when i say|when i ask for|if i ask for|for my workflow|my procedure for)\\s+(.{2,120}?)\\s*[,:-]?\\s*(?:always\\s+)?(?:do|use|run|follow|remember to)\\s+(.{2,240})$", RegexOption.IGNORE_CASE)
    private val negativePattern = Regex("(?i)^(?:i\\s+(?:do not|don't|never)\\s+(?:use|want|need|recommend|suggest)|i\\s+(?:avoid|exclude)|(?:do not|don't|never)\\s+(?:recommend|suggest|use|remember)|remember\\s+(?:to\\s+)?(?:avoid|exclude))\\s+(.{2,220})$", RegexOption.IGNORE_CASE)
    private val negativeHinglishPattern = Regex("(?i)^mujhe\\s+(.{2,100}?)\\s+pasand nahi(?: hai)?$", RegexOption.IGNORE_CASE)
    private val negativeHindiPattern = Regex("^मुझे\\s+(.{2,100}?)\\s+पसंद नहीं(?: है)?$")
    private val negativeLikePattern = Regex("(?i)^i\\s+(?:really\\s+)?(?:don't|do not|never)\\s+like\\s+(.{2,220})$", RegexOption.IGNORE_CASE)
    private val episodePattern = Regex("(?i)^(?:today|yesterday|last week|this week|aaj|kal)\\s+(.{4,260})$", RegexOption.IGNORE_CASE)
    private val assistantIdentityPattern = Regex("(?i)^(?:your name is|i(?:'ll| will)? call you|call yourself)\\s+([\\p{L}\\p{M}\\p{N}_. -]{1,60})[.!?]?$", RegexOption.IGNORE_CASE)
    private val recurringInstructionPattern = Regex("(?i)^(?:always|from now on|recurring instruction[:,-]?)\\s+(.{3,240})$", RegexOption.IGNORE_CASE)

    fun extract(userText: String): List<ConsolidatedMemoryFact> {
        val source = userText.trim().take(MAX_SOURCE_CHARS)
        if (source.isBlank() || MemoryStoragePolicy.appearsToContainSecret(source)) return emptyList()
        val corrected = source.startsWith("correction:", true) || source.startsWith("please correct", true) ||
            source.startsWith("i meant", true) || source.startsWith("that's incorrect", true) ||
            source.startsWith("that is incorrect", true) || source.startsWith("please remember instead", true)
        val normalizedSource = if (corrected) source.replaceFirst(
            Regex("(?i)^(?:correction|please correct|i meant|that's incorrect|that is incorrect|please remember instead)\\s*[:,]?\\s*"), ""
        ).trim() else source
        val candidates = mutableListOf<ConsolidatedMemoryFact>()
        sentences.split(normalizedSource).take(12).forEach { raw ->
            val sentence = raw.trim().take(MAX_FACT_CHARS)
            if (sentence.isBlank() || MemoryStoragePolicy.appearsToContainSecret(sentence)) return@forEach
            namePattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.let { name ->
                candidates += fact("profile", "user_name", name, 10, corrected)
            }
            preferencePattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.let { preference ->
                candidates += fact("preference", "communication_preference", preference, 8, corrected)
            }
            likePattern.matchEntire(sentence)?.let { match ->
                val verb = match.groupValues[1].lowercase()
                val value = match.groupValues[2].trim()
                if (verb in setOf("dislike", "don't like", "do not like")) {
                    candidates += negativeFact(value.trimEnd('.', '!', '?'), corrected)
                } else {
                    val action = verb.replace(Regex("[^a-z]+"), "_").trim('_')
                    candidates += fact("preference", "preference_$action", value, 6, corrected)
                }
            }
            goalPattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.let { goal ->
                candidates += fact("goal", "long_term_goal", goal, 8, corrected)
            }
            interestPattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.let { interest ->
                candidates += fact("interest", "long_term_interest_${slug(interest)}", interest, 6, corrected)
            }
            projectPattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '!', '?')?.let { detail ->
                val projectSlug = slug(detail)
                if (projectSlug.isNotBlank()) candidates += fact("project", "project_${projectSlug}_context", detail, 7, corrected)
            }
            projectPurposePattern.matchEntire(sentence)?.let { match ->
                val project = slug(match.groupValues[1])
                val purpose = match.groupValues[2].trim().trimEnd('.', '!', '?')
                if (project.isNotBlank() && purpose.isNotBlank()) {
                    candidates += fact("project", "project_${project}_purpose", purpose, 9, corrected, MemoryTypePolicy.SEMANTIC)
                }
            }
            developmentStatusPattern.matchEntire(sentence)?.let { match ->
                val scope = slug(match.groupValues[1]).ifBlank { "project" }
                val status = match.groupValues[2].trim().trimEnd('.', '!', '?')
                if (status.isNotBlank()) candidates += fact("development", "development_${scope}_status", status, 8, corrected, MemoryTypePolicy.SEMANTIC)
            }
            decisionPattern.matchEntire(sentence)?.let { match ->
                val value = match.groupValues[1].trim().trimEnd('.', '!', '?')
                if (value.isNotBlank()) candidates += fact("decision", "decision_${slug(value)}", value, 8, corrected, MemoryTypePolicy.EPISODIC)
            }
            procedurePattern.matchEntire(sentence)?.let { match ->
                val trigger = match.groupValues[1].trim().trimEnd(',', ':', '-')
                val action = match.groupValues[2].trim().trimEnd('.', '!', '?')
                if (trigger.isNotBlank() && action.isNotBlank()) {
                    candidates += fact("procedure", "procedure_${slug(trigger)}", "When I ask for $trigger, $action", 8, corrected, MemoryTypePolicy.PROCEDURAL)
                }
            }
            recurringInstructionPattern.matchEntire(sentence)?.let { match ->
                val instruction = match.groupValues[1].trim().trimEnd('.', '!', '?')
                if (instruction.isNotBlank()) {
                    candidates += fact("instruction", "recurring_instruction_${slug(instruction)}", instruction, 8, corrected, MemoryTypePolicy.PROCEDURAL)
                }
            }
            assistantIdentityPattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '!', '?')?.let { name ->
                if (name.isNotBlank()) candidates += fact("assistant_identity", "assistant_name", name, 10, corrected, MemoryTypePolicy.SEMANTIC)
            }
            negativePattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '!', '?')?.let { excluded ->
                if (excluded.isNotBlank()) candidates += negativeFact(excluded, corrected)
            }
            negativeLikePattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '!', '?')?.let { excluded ->
                if (excluded.isNotBlank()) candidates += negativeFact(excluded, corrected)
            }
            negativeHinglishPattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '!', '?')?.let { excluded ->
                if (excluded.isNotBlank()) candidates += negativeFact(excluded, corrected)
            }
            negativeHindiPattern.matchEntire(sentence)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '!', '?')?.let { excluded ->
                if (excluded.isNotBlank()) candidates += negativeFact(excluded, corrected)
            }
            episodePattern.matchEntire(sentence)?.let { match ->
                val event = match.groupValues[1].trim().trimEnd('.', '!', '?')
                if (event.length >= 4 && Regex("(?i)\\b(?:decided|met|launched|finished|completed|shipped|visited|started|fixed|learned)\\b").containsMatchIn(event)) {
                    val dayToken = sentence.substringBefore(' ', "").lowercase()
                    candidates += fact("episode", "episode_${slug(dayToken + "_" + event)}", "$dayToken: $event", 5, corrected, MemoryTypePolicy.EPISODIC)
                }
            }
        }
        return candidates.distinctBy { "${it.key.lowercase()}|${it.value.lowercase().replace(Regex("\\s+"), " ")}" }
    }

    private fun negativeFact(excluded: String, correction: Boolean): ConsolidatedMemoryFact {
        val value = excluded.trim().take(MAX_FACT_CHARS)
        return fact("negative", "negative_${slug(value)}", "Exclude: $value", 8, correction, MemoryTypePolicy.NEGATIVE)
    }

    private fun fact(
        category: String,
        key: String,
        value: String,
        importance: Int,
        correction: Boolean,
        memoryType: String = MemoryTypePolicy.infer(category, key, value)
    ) = ConsolidatedMemoryFact(category, key, value.take(MAX_FACT_CHARS), importance,
        if (correction) 0.97 else 0.82,
        if (correction) "explicit_correction" else "explicit_user",
        memoryType)

    private fun slug(value: String): String = value.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
        .filter(String::isNotBlank).take(4).joinToString("_").take(48)
}

internal data class MemoryConsolidationResult(val extracted: Int, val saved: Int, val failures: Int)

/** Isolated pipeline permits extraction failures to degrade safely without affecting the response. */
internal class MemoryConsolidationPipeline(
    private val extract: (String) -> List<ConsolidatedMemoryFact> = MemoryConsolidator::extract,
    private val save: (ConsolidatedMemoryFact, String) -> Boolean,
    private val onFailure: (Throwable) -> Unit = {}
) {
    fun run(userText: String, sourceRef: String): MemoryConsolidationResult {
        val facts = try { extract(userText) } catch (error: Throwable) {
            runCatching { onFailure(error) }
            return MemoryConsolidationResult(0, 0, 1)
        }
        var saved = 0
        var failures = 0
        facts.forEach { fact ->
            try {
                if (save(fact, sourceRef)) saved++ else failures++
            } catch (error: Throwable) {
                failures++
                runCatching { onFailure(error) }
            }
        }
        return MemoryConsolidationResult(facts.size, saved, failures)
    }
}

/** Conservative retention rules; age alone can never make an explicit or important fact removable. */
internal object MemoryRetentionPolicy {
    private const val MIN_AGE_MS = 180L * 24L * 60L * 60L * 1_000L

    fun isEligibleForRemoval(
        sourceType: String,
        importance: Int,
        pinned: Boolean,
        confidence: Double,
        updatedAt: Long,
        lastAccessedAt: Long,
        now: Long
    ): Boolean {
        if (pinned || importance > 2 || sourceType in setOf("explicit_user", "explicit_correction", "user_supplied", "user_verified")) return false
        val oldEnough = now - maxOf(updatedAt, lastAccessedAt) >= MIN_AGE_MS
        return oldEnough && sourceType in setOf("legacy_unknown", "unverified", "imported_unverified", "assistant_extracted") && confidence <= 0.5
    }

    data class Candidate(
        val id: Long, val category: String, val key: String, val value: String, val importance: Int,
        val sourceType: String, val sourceRef: String, val updatedAt: Long, val lastAccessedAt: Long,
        val pinned: Boolean, val confidence: Double, val stableId: String
    )

    /** Duplicates are coalesced only when provenance matches; independent evidence is retained. */
    fun planRemoval(candidates: List<Candidate>, now: Long, maxRecords: Int): List<Candidate> {
        val eligible = candidates.filter {
            isEligibleForRemoval(it.sourceType, it.importance, it.pinned, it.confidence, it.updatedAt, it.lastAccessedAt, now)
        }
        val duplicateGroups = eligible.groupBy {
            "${it.category.trim().lowercase()}|${it.value.trim().lowercase().replace(Regex("\\s+"), " ")}|${it.sourceType}|${it.sourceRef}"
        }
        val duplicateLosers = duplicateGroups.values.flatMap { group ->
            group.sortedWith(compareByDescending<Candidate> { it.importance }.thenByDescending { it.updatedAt }).drop(1)
        }
        val duplicateIds = duplicateLosers.mapTo(mutableSetOf()) { it.id }
        val retainedDuplicateIds = duplicateGroups.values.filter { it.size > 1 }.mapNotNull { group ->
            group.sortedWith(compareByDescending<Candidate> { it.importance }.thenByDescending { it.updatedAt }).firstOrNull()?.id
        }.toSet()
        val otherLowValue = eligible.filterNot { it.id in duplicateIds }
            .filterNot { it.id in retainedDuplicateIds }
            .sortedWith(compareBy<Candidate> { maxOf(it.lastAccessedAt, it.updatedAt) }.thenBy { it.importance })
        return (duplicateLosers + otherLowValue).take(maxRecords.coerceIn(1, 100))
    }
}
