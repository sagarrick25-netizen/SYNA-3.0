package com.syna.assistant.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestLatencyTraceTest {
    @Test fun `trace keeps only whitelisted stage durations and sanitized flags`() {
        val trace = RequestLatencyTrace("request-123", diagnostics = null)
        trace.addDuration("localRetrievalMs", 5_500_000L)
        trace.addDuration("notAStage", 9_000_000L)
        trace.recordFlag("greetingFastPath", true)
        trace.recordFlag("secretText", true)
        val snapshot = trace.snapshot()
        assertEquals(5L, snapshot.getLong("localRetrievalMs"))
        assertTrue(snapshot.getBoolean("greetingFastPath"))
        assertFalse(snapshot.has("notAStage"))
        assertFalse(snapshot.has("secretText"))
        // Snapshot contains only fixed timing/flag keys and no free-form user content.
        val keys = snapshot.keys().asSequence().toSet()
        assertTrue(keys.all { it in RequestLatencyTrace.STAGES || it in RequestLatencyTrace.FLAGS || it == "totalMs" })
    }
}
