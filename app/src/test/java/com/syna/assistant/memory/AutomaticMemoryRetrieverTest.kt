package com.syna.assistant.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticMemoryRetrieverTest {
    private fun localChunk(name: String = "notes.txt", fromCloudCache: Boolean = false) =
        CentralMemory.LocalRetrievedChunk(
            datasetId = "d1", name = name, mimeType = "text/plain",
            sourceReference = "drive:1:file-1", chunkIndex = 2,
            text = "Project Atlas launch checklist", chunkSha256 = "a".repeat(64),
            contentSha256 = "b".repeat(64), fromCloudCache = fromCloudCache
        )

    private fun driveChunk(fromCache: Boolean = false) =
        CloudArchiveService.RetrievedChunk(
            datasetId = "cloud-ds", name = "atlas.md", mimeType = "text/markdown",
            sourceReference = "drive:1:cloud-file", chunkIndex = 1,
            text = "Cloud Atlas milestone details", chunkSha256 = "c".repeat(64),
            contentSha256 = "d".repeat(64), fromCache = fromCache, verified = true
        )

    @Test fun `local permanent facts short-circuit Drive fallback`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { listOf(AutomaticMemoryRetriever.RetrievedFact(
                category = "project", key = "atlas_owner", value = "Asha",
                sourceType = "explicit_user", confidence = 1.0, verificationStatus = "user_verified"
            )) },
            localChunksSearch = { emptyList() },
            cloudSearch = { cloudCalls++; listOf(driveChunk()) },
            diagnostics = null
        )
        val context = retriever.retrieve("who owns project atlas")
        assertEquals(0, cloudCalls)
        assertTrue(context.hasVerifiedContext)
        assertTrue(context.promptContext.contains("Permanent Learning Memory (local)"))
        assertTrue(context.promptContext.contains("atlas_owner: Asha"))
        assertFalse(context.promptContext.contains("Cloud Atlas milestone details"))
    }

    @Test fun `local cached chunk short-circuits Drive fallback`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { emptyList() },
            localChunksSearch = { listOf(localChunk(fromCloudCache = true)) },
            cloudSearch = { cloudCalls++; listOf(driveChunk()) },
            diagnostics = null
        )
        val context = retriever.retrieve("project atlas launch checklist")
        assertEquals(0, cloudCalls)
        assertTrue(context.promptContext.contains("local 3-day Drive cache, SHA-256 verified"))
        assertTrue(context.promptContext.contains("notes.txt#2"))
    }

    @Test fun `empty local results use verified Drive fallback`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { emptyList() },
            localChunksSearch = { emptyList() },
            cloudSearch = { cloudCalls++; listOf(driveChunk(fromCache = false)) },
            diagnostics = null
        )
        val context = retriever.retrieve("what are the atlas milestones")
        assertEquals(1, cloudCalls)
        assertEquals(1, context.driveChunks.size)
        assertTrue(context.promptContext.contains("Drive manifest + chunk SHA-256 verified"))
        assertTrue(context.promptContext.contains("atlas.md#1"))
    }

    @Test fun `Drive failure degrades without claiming a clean miss`() = runBlocking {
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { emptyList() },
            localChunksSearch = { emptyList() },
            cloudSearch = { throw IllegalStateException("offline") },
            diagnostics = null
        )
        val context = retriever.retrieve("atlas milestones")
        assertFalse(context.hasVerifiedContext)
        assertTrue(context.driveFallbackAttempted)
        assertTrue(context.driveStatus.isNotBlank())
        assertTrue(context.driveUnavailableReason.isNotBlank())
        assertTrue(context.promptContext.contains("Drive fallback notice"))
        assertTrue(context.promptContext.contains("Do not claim the user never discussed"))
    }

    @Test fun `detailed Drive auth failure surfaces unavailable notice and safe metadata`() = runBlocking {
        var detailedCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { emptyList() },
            localChunksSearch = { emptyList() },
            cloudSearch = null,
            diagnostics = null,
            driveSearchDetailed = { _, _ ->
                detailedCalls++
                CloudArchiveService.DriveSearchResult(
                    status = "auth_unavailable",
                    unavailableReason = "Google Drive authentication is unavailable",
                    authenticatedAccounts = 0,
                    authUnavailable = true
                )
            }
        )
        val context = retriever.retrieve("what did we discuss about atlas milestones", requestId = "req-1")
        assertEquals(1, detailedCalls)
        assertEquals("auth_unavailable", context.driveStatus)
        assertTrue(context.driveUnavailableReason.contains("authentication"))
        assertTrue(context.promptContext.contains("could not complete"))
        assertTrue(context.promptContext.contains("never discussed"))
        assertFalse(context.hasVerifiedContext)
    }

    @Test fun `local hit short circuits detailed Drive callback`() = runBlocking {
        var detailedCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { listOf(AutomaticMemoryRetriever.RetrievedFact(
                category = "project", key = "atlas_owner", value = "Asha",
                sourceType = "explicit_user", confidence = 1.0, verificationStatus = "user_verified"
            )) },
            localChunksSearch = { emptyList() },
            cloudSearch = null,
            diagnostics = null,
            driveSearchDetailed = { _, _ -> detailedCalls++; CloudArchiveService.DriveSearchResult() }
        )
        val context = retriever.retrieve("who owns project atlas")
        assertEquals(0, detailedCalls)
        assertTrue(context.hasVerifiedContext)
    }

    @Test fun `generic query does not trigger Drive fallback`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { emptyList() },
            localChunksSearch = { emptyList() },
            cloudSearch = { cloudCalls++; listOf(driveChunk()) },
            diagnostics = null
        )
        retriever.retrieve("what is the")
        assertEquals(0, cloudCalls)
    }

    @Test fun `prompt context marks unverified provenance and respects maxChars`() {
        val fact = AutomaticMemoryRetriever.RetrievedFact(
            category = "general", key = "claim", value = "claim",
            sourceType = "legacy_unknown", confidence = 0.3, verificationStatus = "unknown"
        )
        val context = AutomaticMemoryRetriever.formatPromptContext(listOf(fact), emptyList(), emptyList(), maxChars = 400)
        assertTrue(context.contains("unverified provenance=legacy_unknown"))
        assertTrue(context.length <= 400)
        val huge = fact.copy(value = "x".repeat(500))
        val bounded = AutomaticMemoryRetriever.formatPromptContext(listOf(huge), emptyList(), emptyList(), maxChars = 280)
        assertTrue(bounded.length <= 280)
        assertFalse(bounded.contains("x".repeat(500)))
        assertEquals("", AutomaticMemoryRetriever.formatPromptContext(emptyList(), emptyList(), emptyList()))
    }
}
