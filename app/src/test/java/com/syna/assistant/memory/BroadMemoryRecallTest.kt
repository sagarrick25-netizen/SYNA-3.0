package com.syna.assistant.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadMemoryRecallTest {
    private fun fact(
        category: String = "project",
        key: String = "atlas_owner",
        value: String = "Asha",
        sourceType: String = "explicit_user"
    ) = AutomaticMemoryRetriever.RetrievedFact(
        category = category, key = key, value = value,
        sourceType = sourceType, confidence = 1.0, verificationStatus = "user_verified",
        memoryType = "semantic", importance = 8
    )

    private fun driveChunk() = CloudArchiveService.RetrievedChunk(
        datasetId = "cloud-ds", name = "atlas.md", mimeType = "text/markdown",
        sourceReference = "drive:1:cloud-file", chunkIndex = 1,
        text = "Cloud Atlas milestone details", chunkSha256 = "c".repeat(64),
        contentSha256 = "d".repeat(64), fromCache = false, verified = true
    )

    @Test fun `broad natural language query keeps informative terms and ignores conversational fillers`() {
        val profile = QueryUnderstanding.analyze("Tell me everything about my huge project")
        assertTrue("project" in profile.terms)
        assertFalse("everything" in profile.terms)
        assertFalse("huge" in profile.terms)
        assertFalse("tell" in profile.terms)
    }

    @Test fun `broad query recalls relevant permanent facts and skips remote fallback`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { listOf(fact()) },
            localChunksSearch = { emptyList() },
            cloudSearch = { cloudCalls++; listOf(driveChunk()) },
            diagnostics = null
        )
        val context = retriever.retrieve("Tell me everything about my huge project")
        assertEquals(1, context.localFacts.size)
        assertEquals("atlas_owner", context.localFacts.single().key)
        assertTrue(context.localSufficient)
        assertEquals(0, cloudCalls)
        assertTrue(context.promptContext.contains("atlas_owner: Asha"))
    }

    @Test fun `aliases connect work and project wording for recall`() = runBlocking {
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { listOf(fact()) },
            localChunksSearch = { emptyList() },
            cloudSearch = { emptyList() },
            diagnostics = null
        )
        val context = retriever.retrieve("what do you remember about my work")
        assertEquals(1, context.localFacts.size)
        assertTrue(context.promptContext.contains("Asha"))
    }

    @Test fun `irrelevant local fact is filtered and insufficient local memory uses Drive fallback`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = {
                listOf(fact(category = "preference", key = "favorite_color", value = "blue"))
            },
            localChunksSearch = { emptyList() },
            cloudSearch = { cloudCalls++; listOf(driveChunk()) },
            diagnostics = null
        )
        val context = retriever.retrieve("who owns project atlas")
        assertTrue("Unrelated facts must not be injected", context.localFacts.isEmpty())
        assertFalse(context.localSufficient)
        assertEquals(1, cloudCalls)
        assertEquals(1, context.driveChunks.size)
        assertFalse(context.promptContext.contains("favorite_color"))
    }

    @Test fun `named entity recall matches only facts for that entity`() = runBlocking {
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = {
                listOf(
                    fact(category = "project", key = "atlas_deadline", value = "March"),
                    fact(category = "project", key = "beacon_owner", value = "Ravi")
                )
            },
            localChunksSearch = { emptyList() },
            cloudSearch = { emptyList() },
            diagnostics = null
        )
        val context = retriever.retrieve("What is the Atlassian deadline?")
        // "Atlassian" is not the stored entity "Atlas"; a shared topic word
        // must not pull in another entity's fact.
        assertTrue(context.localFacts.isEmpty())
        val direct = retriever.retrieve("What is the Atlas deadline?")
        assertTrue(direct.localFacts.isNotEmpty())
        assertTrue(direct.localFacts.any { it.key == "atlas_deadline" })
        assertFalse(direct.localFacts.any { it.key == "beacon_owner" })
    }
}
