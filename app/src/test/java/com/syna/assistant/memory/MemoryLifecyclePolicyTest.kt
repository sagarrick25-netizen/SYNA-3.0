package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryLifecyclePolicyTest {
    @Test fun workingDatasetExpiresSevenDaysAfterPersistence() {
        val created = 1_700_000_000_000L
        assertEquals(created + 7L * 24 * 60 * 60 * 1000, MemoryLifecyclePolicy.datasetExpiry(created))
        assertFalse(MemoryLifecyclePolicy.isExpired(created + 7L * 24 * 60 * 60 * 1000, created + 1))
        assertTrue(MemoryLifecyclePolicy.isExpired(created + 7L * 24 * 60 * 60 * 1000, created + 7L * 24 * 60 * 60 * 1000))
    }

    @Test fun retrievalCacheUsesThreeDayExpiryAndDoesNotOwnCloudArchive() {
        val created = 1_700_000_000_000L
        assertEquals(created + 3L * 24 * 60 * 60 * 1000, MemoryLifecyclePolicy.cacheExpiry(created))
        assertTrue(MemoryLifecyclePolicy.cacheExpired(created, created + 3L * 24 * 60 * 60 * 1000))
        assertFalse(MemoryLifecyclePolicy.cacheDeletionMayDeleteSourceArchive)
    }

    @Test fun privateContextExpiresAfterTwelveHours() {
        val created = 1_700_000_000_000L
        assertEquals(created + 12L * 60 * 60 * 1000, MemoryLifecyclePolicy.privateExpiry(created))
        assertTrue(MemoryLifecyclePolicy.privateExpired(created, created + 12L * 60 * 60 * 1000))
    }

    @Test fun temporaryRememberedItemsUseThirtyDayDefault() {
        val created = 1_700_000_000_000L
        assertEquals(created + 30L * 24 * 60 * 60 * 1000, MemoryLifecyclePolicy.temporaryMemoryExpiry(created))
    }

    @Test fun vectorIndexIsDeterministicAndSupportsSemanticSimilarity() {
        val first = LocalVectorIndex.encode("I prefer concise technical answers")
        val same = LocalVectorIndex.encode("I prefer concise technical answers")
        val related = LocalVectorIndex.encode("technical answers should be concise")
        val unrelated = LocalVectorIndex.encode("weather forecast in Delhi")
        assertEquals(first.toList(), same.toList())
        assertTrue(LocalVectorIndex.cosine(first, related) > LocalVectorIndex.cosine(first, unrelated))
    }
}
