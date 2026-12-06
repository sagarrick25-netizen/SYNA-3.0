package com.syna.assistant.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

class LatencySeverityTest {
    @Test fun classifiesConfiguredBoundaries() {
        assertEquals("NORMAL", LatencySeverity.classify(2_000))
        assertEquals("SLOW", LatencySeverity.classify(2_001))
        assertEquals("SLOW", LatencySeverity.classify(10_000))
        assertEquals("VERY_SLOW", LatencySeverity.classify(10_001))
        assertEquals("VERY_SLOW", LatencySeverity.classify(30_000))
        assertEquals("CRITICAL", LatencySeverity.classify(30_001))
        assertEquals("UNKNOWN", LatencySeverity.classify(null))
    }

    @Test fun identifiesLongSuccessfulOperationAsCritical() {
        assertEquals("CRITICAL", LatencySeverity.fromMessage("complexity=COMPLEX totalMs=132504 outcome=success"))
    }
}
