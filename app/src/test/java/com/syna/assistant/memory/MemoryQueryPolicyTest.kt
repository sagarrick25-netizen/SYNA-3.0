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

    @Test fun `relative specific date historical and recollection questions trigger in English Hindi and Hinglish`() {
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("what did we discuss yesterday"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("what happened last week"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("what did I decide on 12 March"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("what happened on 2024-05-01"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("do you remember my project deadline"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("pichhle hafte kya kiya"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("kal kya hua tha"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("mera project deadline kya hai"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("project atlas ki history batao"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("project atlas ka pehle kya decide hua tha"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("कल क्या हुआ था"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("पिछले हफ्ते मेरा प्रोजेक्ट क्या था"))
        assertTrue(MemoryQueryPolicy.shouldQueryDriveArchive("मेरी फाइल याद है"))
    }

    @Test fun `greetings weather device actions and general knowledge do not trigger`() {
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("hello SYNA"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("good morning"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("how are you today"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("good night"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("what happened in World War 2"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("what happened in 2026"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("history of France"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("what is a project management task"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("how is the weather in Delhi today"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("aaj mausam kaisa hai"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("आज मौसम कैसा है"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("set alarm for 7 am"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("open my notes"))
        assertFalse(MemoryQueryPolicy.shouldQueryDriveArchive("what is the history of my phone battery"))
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
