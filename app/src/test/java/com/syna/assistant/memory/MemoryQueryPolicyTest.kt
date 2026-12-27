package com.syna.assistant.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryQueryPolicyTest {
    @Test fun `ordinary chat and device commands do not schedule remote Drive scans`() {
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("what is the capital of France"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("tell me a joke"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("what is my battery level"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("open YouTube and play lo fi"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("how is the weather in Delhi"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive(""))
    }

    @Test fun `stored memory and archive questions retain Drive fallback eligibility`() {
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("who owns project atlas"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("what are the atlas milestones"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("atlas milestones"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("what did I save about the launch"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("find my project notes"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("mera project deadline kya hai"))
    }

    @Test fun `automatic retriever keeps Drive fallback for memory but skips ordinary chat`() = runBlocking {
        var cloudCalls = 0
        val retriever = AutomaticMemoryRetriever(
            localFactsSearch = { emptyList() },
            localChunksSearch = { emptyList() },
            cloudSearch = { cloudCalls++; emptyList() },
            diagnostics = null
        )
        retriever.retrieve("what is the capital of France")
        assertEquals(0, cloudCalls)
        retriever.retrieve("what are the atlas milestones")
        assertEquals(1, cloudCalls)
    }
}
