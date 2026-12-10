package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryConsolidationPolicyTest {
    @Test fun `explicit correction replaces conflicting extracted memory`() {
        assertEquals(MemoryConsolidationPolicy.Decision.REPLACE,
            MemoryConsolidationPolicy.decide("assistant_extracted", .95, "old", "explicit_correction", .7, "corrected"))
    }

    @Test fun `lower confidence extraction cannot overwrite explicit user fact`() {
        assertEquals(MemoryConsolidationPolicy.Decision.KEEP_EXISTING,
            MemoryConsolidationPolicy.decide("explicit_user", 1.0, "old", "assistant_extracted", .99, "conflict"))
    }

    @Test fun `identical facts are treated as duplicates`() {
        assertEquals(MemoryConsolidationPolicy.Decision.DUPLICATE,
            MemoryConsolidationPolicy.decide("explicit_user", .9, "same", "assistant_extracted", .6, "same"))
    }

    @Test fun `explicit correction requires clear marker and value evidence`() {
        assertEquals(true, MemoryConsolidationPolicy.isExplicitCorrection("Correction: I prefer Hindi, not English", "Hindi"))
        assertEquals(false, MemoryConsolidationPolicy.isExplicitCorrection("Actually, I visited Delhi last year", "Delhi is my home"))
    }
}
