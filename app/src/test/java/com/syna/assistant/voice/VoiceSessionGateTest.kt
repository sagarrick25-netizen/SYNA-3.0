package com.syna.assistant.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionGateTest {
    @Test fun sessionCannotStartInBackground() {
        assertTrue(VoiceSessionGate().begin() == null)
    }

    @Test fun foregroundSessionIsInvalidatedWhenBackgrounded() {
        val gate = VoiceSessionGate()
        gate.setForeground(true)
        val session = gate.begin()
        assertNotNull(session)
        assertTrue(gate.isCurrent(session!!))
        gate.setForeground(false)
        assertFalse(gate.isCurrent(session))
    }

    @Test fun newerSessionInvalidatesOlderCallbacks() {
        val gate = VoiceSessionGate()
        gate.setForeground(true)
        val old = gate.begin()!!
        assertTrue(gate.begin() == null)
        gate.cancel()
        val current = gate.begin()!!
        assertFalse(gate.isCurrent(old))
        assertTrue(gate.isCurrent(current))
    }

    @Test fun duplicateSessionStartIsRejectedUntilCurrentSessionEnds() {
        val gate = VoiceSessionGate()
        gate.setForeground(true)
        val first = gate.begin()
        assertNotNull(first)
        assertTrue(gate.begin() == null)
        gate.cancel()
        assertNotNull(gate.begin())
    }

    @Test fun explicitCancelInvalidatesCurrentCallback() {
        val gate = VoiceSessionGate()
        gate.setForeground(true)
        val session = gate.begin()!!
        gate.cancel()
        assertFalse(gate.isCurrent(session))
    }
}
