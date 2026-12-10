package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryConsolidationTest {
    @Test fun extractsOnlyExplicitDurableFacts() {
        val facts = MemoryConsolidator.extract("I prefer concise Hindi answers. I'm working on Project SYNA 3.0.")
        assertTrue(facts.any { it.key == "communication_preference" && it.value.contains("concise Hindi") })
        assertTrue(facts.any { it.category == "project" && it.value.contains("Project SYNA") })
        assertTrue(MemoryConsolidator.extract("What is the weather today?").isEmpty())
    }

    @Test fun correctionGetsHigherProvenanceAndConfidence() {
        val candidate = MemoryConsolidator.extract("Correction: I prefer concise English responses.").single()
        assertEquals("explicit_correction", candidate.sourceType)
        assertTrue(candidate.confidence >= 0.9)
    }

    @Test fun secretsAndSensitiveLookingContentAreRejected() {
        assertTrue(MemoryConsolidator.extract("My API key is sk-abcdefghijklmnop123456").isEmpty())
        assertTrue(MemoryConsolidator.extract("My password is hunter2securepassword").isEmpty())
    }

    @Test fun duplicateCandidatesAreCollapsedDeterministically() {
        val facts = MemoryConsolidator.extract("I prefer concise answers. I prefer concise answers.")
        assertEquals(1, facts.size)
    }

    @Test fun extractionFailureIsContainedAndDoesNotBreakTheTurn() {
        var reported = false
        val result = MemoryConsolidationPipeline(
            extract = { throw IllegalStateException("offline summarizer") },
            save = { _, _ -> error("must not save after failed extraction") },
            onFailure = { reported = true }
        ).run("I prefer Hindi", "turn-1")
        assertEquals(0, result.extracted)
        assertEquals(1, result.failures)
        assertTrue(reported)
    }

    @Test fun pipelinePreservesFactProvenanceConfidenceAndRequestReference() {
        var saved: ConsolidatedMemoryFact? = null
        var sourceRef = ""
        val result = MemoryConsolidationPipeline(
            save = { fact, ref -> saved = fact; sourceRef = ref; true }
        ).run("Correction: I prefer concise Hindi answers.", "request-42")
        assertEquals(1, result.saved)
        assertEquals("explicit_correction", saved?.sourceType)
        assertTrue((saved?.confidence ?: 0.0) >= 0.9)
        assertEquals("request-42", sourceRef)
    }

    @Test fun cleanupProtectsExplicitAndImportantFacts() {
        val now = 2_000_000_000_000L
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval(
            sourceType = "explicit_user", importance = 1, pinned = false, confidence = 0.2,
            updatedAt = 1L, lastAccessedAt = 1L, now = now
        ))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval(
            sourceType = "assistant_extracted", importance = 8, pinned = false, confidence = 0.9,
            updatedAt = 1L, lastAccessedAt = 1L, now = now
        ))
        assertTrue(MemoryRetentionPolicy.isEligibleForRemoval(
            sourceType = "legacy_unknown", importance = 1, pinned = false, confidence = 0.2,
            updatedAt = 1L, lastAccessedAt = 1L, now = now
        ))
    }

    @Test fun cleanupCoalescesOnlyLowValueDuplicatesWithTheSameProvenance() {
        val now = 2_000_000_000_000L
        fun candidate(id: Long, key: String, importance: Int, ref: String, accessed: Long = 1L) = MemoryRetentionPolicy.Candidate(
            id, "project", key, "same summary", importance, "legacy_unknown", ref,
            1L, accessed, false, 0.2, "stable-$id"
        )
        val remove = MemoryRetentionPolicy.planRemoval(
            listOf(candidate(1, "old", 1, "same-source"), candidate(2, "duplicate", 2, "same-source"),
                candidate(3, "independent", 1, "different-source", now)), now, 1
        )
        assertEquals(listOf(1L), remove.map { it.id })
    }

    private fun assertFalse(value: Boolean) = assertEquals(false, value)
}
