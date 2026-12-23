package com.syna.assistant.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeResetPolicyTest {
    @Test fun `safe reset requires ordered warning continue and final steps`() {
        assertEquals(listOf(1, 2, 3), SafeResetPolicy.orderedSteps)
        assertEquals(
            listOf(2, 3, null),
            SafeResetPolicy.orderedSteps.map { SafeResetPolicy.nextStep(it) }
        )
        assertNull(SafeResetPolicy.nextStep(0))
    }

    @Test fun `only exact uppercase RESET confirmation is accepted`() {
        assertTrue(SafeResetPolicy.isExactConfirmation("RESET"))
        assertFalse(SafeResetPolicy.isExactConfirmation(null))
        assertFalse(SafeResetPolicy.isExactConfirmation(""))
        assertFalse(SafeResetPolicy.isExactConfirmation("reset"))
        assertFalse(SafeResetPolicy.isExactConfirmation("Reset"))
        assertFalse(SafeResetPolicy.isExactConfirmation(" RESET"))
        assertFalse(SafeResetPolicy.isExactConfirmation("RESET "))
        assertFalse(SafeResetPolicy.isExactConfirmation("RESET\n"))
        assertFalse(SafeResetPolicy.isExactConfirmation("RESET NOW"))
    }

    @Test fun `reset gate prevents invalid accidental and repeated execution`() {
        val gate = SafeResetGate()
        assertEquals(SafeResetGate.BeginResult.INVALID_CONFIRMATION, gate.begin(null))
        assertEquals(SafeResetGate.BeginResult.INVALID_CONFIRMATION, gate.begin("reset"))
        assertEquals(SafeResetGate.BeginResult.INVALID_CONFIRMATION, gate.begin("RESET "))
        assertFalse(gate.isInProgress())
        assertFalse(gate.isCompleted())

        assertEquals(SafeResetGate.BeginResult.STARTED, gate.begin("RESET"))
        assertTrue(gate.isInProgress())
        assertEquals(SafeResetGate.BeginResult.IN_PROGRESS, gate.begin("RESET"))

        gate.finish(false)
        assertFalse(gate.isInProgress())
        assertFalse(gate.isCompleted())
        assertEquals(SafeResetGate.BeginResult.STARTED, gate.begin("RESET"))
        gate.finish(true)
        assertTrue(gate.isCompleted())
        assertEquals(SafeResetGate.BeginResult.ALREADY_COMPLETED, gate.begin("RESET"))
    }

    @Test fun `confirmation policy includes in-progress and completed guards`() {
        assertTrue(SafeResetPolicy.canExecute("RESET", inProgress = false, completed = false))
        assertFalse(SafeResetPolicy.canExecute("RESET", inProgress = true, completed = false))
        assertFalse(SafeResetPolicy.canExecute("RESET", inProgress = false, completed = true))
        assertFalse(SafeResetPolicy.canExecute("reset", inProgress = false, completed = false))
    }
}
