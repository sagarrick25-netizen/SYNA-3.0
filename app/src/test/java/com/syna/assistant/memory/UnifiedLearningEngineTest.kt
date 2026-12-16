package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedLearningEngineTest {
    @Test fun aiResponseClaimsStayUnverifiedAndKeepProviderProvenance() {
        val candidates = LearningCandidateExtractor.fromAiResponse(
            "SQLite stores structured data. It supports transactions. What should I do next?",
            provider = "gemini", model = "configured-model", conversationRef = "req-17"
        )
        assertEquals(2, candidates.size)
        assertTrue(candidates.all { it.sourceType == "ai_response_unverified" })
        assertTrue(candidates.all { it.verificationStatus == "unverified" })
        assertTrue(candidates.all { it.confidence < 0.5 })
        assertTrue(candidates.all { "provider:gemini" in it.sourceReference && "model:configured-model" in it.sourceReference })
    }

    @Test fun secretShapedAndNonKnowledgeResponseTextIsNotLearned() {
        val shapedCredential = "sk-" + "abcdefghijklmnopqrstuvwxyz123456"
        val candidates = LearningCandidateExtractor.fromAiResponse(
            "Your API key is $shapedCredential. Would you like help?",
            provider = "groq", model = "model-x", conversationRef = "req-18"
        )
        assertTrue(candidates.isEmpty())
    }

    @Test fun repeatedAiClaimHasStableCandidateIdentity() {
        val first = LearningCandidateExtractor.fromAiResponse("Kotlin is statically typed.", "openrouter", "m", "req-19")
        val again = LearningCandidateExtractor.fromAiResponse("Kotlin is statically typed.", "openrouter", "m", "req-19")
        assertEquals(first.map { it.stableId }, again.map { it.stableId })
    }

    @Test fun aiResponseCandidateKindsPreserveEpistemicQualifiers() {
        val candidates = LearningCandidateExtractor.fromAiResponse(
            "Kotlin is a programming language. This means it runs on the JVM. You should use Kotlin for Android. Assuming the service is active, requests succeed. The service may be unavailable.",
            "gemini", "model", "req-20"
        )
        assertEquals(
            setOf("generated_fact", "generated_explanation", "generated_recommendation", "generated_assumption", "generated_uncertain"),
            candidates.map { it.candidateType }.toSet()
        )
        assertTrue(candidates.all { it.verificationStatus == "unverified" })
    }
}
