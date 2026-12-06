package com.syna.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRequestGateTest {
    @Test
    fun `only matching active request can finish and unblock the next request`() {
        val gate = VoiceRequestGate()
        assertTrue(gate.begin("voice-1"))
        assertFalse(gate.begin("voice-2"))
        assertFalse(gate.finish("voice-2"))
        assertEquals("voice-1", gate.activeId())
        assertTrue(gate.finish("voice-1"))
        assertTrue(gate.begin("voice-2"))
    }

    @Test
    fun `clear releases a request after cancellation or lifecycle interruption`() {
        val gate = VoiceRequestGate()
        assertTrue(gate.begin("voice-1"))
        assertEquals("voice-1", gate.clear())
        assertFalse(gate.isCurrent("voice-1"))
        assertTrue(gate.begin("voice-2"))
    }
}
