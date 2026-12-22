package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryLifecyclePolicyTest {
    private val day = 24L * 60 * 60 * 1000
    private val verifiedAt = 1_700_000_000_000L

    @Test fun stagingRetentionTimerStartsOnlyAtVerifiedUploadAndLastsSevenDays() {
        assertEquals(0L, MemoryLifecyclePolicy.initialDatasetExpiresAt())
        assertEquals(verifiedAt + 7L * day, MemoryLifecyclePolicy.datasetExpiry(verifiedAt))
        assertFalse(MemoryLifecyclePolicy.isExpired(verifiedAt + 7L * day, verifiedAt + 6L * day))
        assertTrue(MemoryLifecyclePolicy.isExpired(verifiedAt + 7L * day, verifiedAt + 7L * day))
    }

    @Test fun unverifiedUploadStartsImmediatelyAndFailedUploadRetainsStagingCopy() {
        assertTrue(MemoryLifecyclePolicy.isDatasetUploadDue("uploading"))
        assertTrue(MemoryLifecyclePolicy.isDatasetUploadDue("failed"))
        assertTrue(MemoryLifecyclePolicy.isDatasetUploadDue("pending_archive"))
        assertTrue(MemoryLifecyclePolicy.isDatasetUploadDue("retry"))
        assertFalse(MemoryLifecyclePolicy.isDatasetUploadDue("archived"))
        // A failed or still-uploading dataset has no expiry and must never be purged.
        assertFalse(MemoryLifecyclePolicy.shouldPurgeDatasetStagingCopy("uploading", 0L, 1024L, verifiedAt + 30L * day))
        assertFalse(MemoryLifecyclePolicy.shouldPurgeDatasetStagingCopy("failed", 0L, 1024L, verifiedAt + 30L * day))
        assertFalse(MemoryLifecyclePolicy.shouldPurgeDatasetStagingCopy("archived", verifiedAt + 7L * day, 1024L, verifiedAt + 6L * day))
        assertTrue(MemoryLifecyclePolicy.shouldPurgeDatasetStagingCopy("archived", verifiedAt + 7L * day, 1024L, verifiedAt + 7L * day))
    }

    @Test fun duplicateVerifiedCallbackNeverExtendsStagingRetentionWindow() {
        val original = verifiedAt + 7L * day
        val duplicateAt = verifiedAt + 2L * day
        assertEquals(original, MemoryLifecyclePolicy.datasetRetentionAfterVerification("archived", original, duplicateAt))
        assertEquals(duplicateAt + 7L * day, MemoryLifecyclePolicy.datasetRetentionAfterVerification("uploading", 0L, duplicateAt))
        assertTrue(MemoryLifecyclePolicy.canDeleteDatasetLocalCopy("archived", 10L))
        assertFalse(MemoryLifecyclePolicy.canDeleteDatasetLocalCopy("failed", 10L))
        assertFalse(MemoryLifecyclePolicy.canDeleteDatasetLocalCopy("archived", 0L))
    }

    @Test fun driveRetrievalCacheUsesSeparateThreeDayExpiryAndNeverRemovesSourceArchive() {
        assertEquals(verifiedAt + 3L * day, MemoryLifecyclePolicy.cacheExpiry(verifiedAt))
        assertFalse(MemoryLifecyclePolicy.cacheExpired(verifiedAt + 3L * day, verifiedAt + 3L * day - 1))
        assertTrue(MemoryLifecyclePolicy.cacheExpired(verifiedAt + 3L * day, verifiedAt + 3L * day))
        assertFalse(MemoryLifecyclePolicy.shouldPurgeCloudRetrievalCache(0L, 512L, verifiedAt + 30L * day))
        assertFalse(MemoryLifecyclePolicy.shouldPurgeCloudRetrievalCache(verifiedAt + 3L * day, 512L, verifiedAt + 2L * day))
        assertTrue(MemoryLifecyclePolicy.shouldPurgeCloudRetrievalCache(verifiedAt + 3L * day, 512L, verifiedAt + 3L * day))
        assertFalse(MemoryLifecyclePolicy.cacheDeletionMayDeleteSourceArchive)
        assertFalse(MemoryLifecyclePolicy.stagingCleanupMayDeleteDriveOriginals)
        assertFalse(MemoryLifecyclePolicy.cacheCleanupMayDeleteDriveOriginals)
        // Three-day retrieval cache expiry and seven-day staging-copy expiry are distinct domains.
        assertTrue(MemoryLifecyclePolicy.cacheExpiry(verifiedAt) < MemoryLifecyclePolicy.datasetExpiry(verifiedAt))
    }

    @Test fun restoreNormalizesLegacyDatasetStatusesAndPreservesVerifiedRetention() {
        assertEquals("uploading", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("pending_archive", false))
        assertEquals("failed", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("retry", false))
        assertEquals("failed", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("restore_content_missing", false))
        assertEquals("uploading", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("", false))
        assertEquals("failed", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("uploading", true))
        assertEquals("failed", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("failed", true))
        assertEquals("archived", MemoryLifecyclePolicy.normalizeRestoredDatasetStatus("archived", true))
        // Unverified rows never inherit a deletion timer from a legacy backup; verified rows keep their original expiry.
        assertEquals(0L, MemoryLifecyclePolicy.restoredDatasetExpiresAt("uploading", verifiedAt + 7L * day))
        assertEquals(0L, MemoryLifecyclePolicy.restoredDatasetExpiresAt("failed", verifiedAt + 7L * day))
        assertEquals(verifiedAt + 7L * day, MemoryLifecyclePolicy.restoredDatasetExpiresAt("archived", verifiedAt + 7L * day))
        assertEquals(0L, MemoryLifecyclePolicy.restoredDatasetExpiresAt("archived", 0L))
        assertEquals(0L, MemoryLifecyclePolicy.restoredDatasetArchiveAt("uploading", verifiedAt, 123L))
        assertEquals(verifiedAt, MemoryLifecyclePolicy.restoredDatasetArchiveAt("archived", verifiedAt, 123L))
        assertEquals(123L, MemoryLifecyclePolicy.restoredDatasetArchiveAt("archived", 0L, 123L))
    }

    @Test fun cleanupWorkersNeverDeletePermanentMemories() {
        assertFalse(MemoryLifecyclePolicy.stagingCleanupMayDeletePermanentMemories)
        assertFalse(MemoryLifecyclePolicy.cacheCleanupMayDeletePermanentMemories)
        val now = 2_000_000_000_000L
        assertTrue(MemoryRetentionPolicy.isEligibleForRemoval("legacy_unknown", 1, false, 0.2, 1L, 1L, now))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval("explicit_user", 1, false, 0.2, 1L, 1L, now))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval("explicit_correction", 1, false, 0.2, 1L, 1L, now))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval("legacy_unknown", 1, true, 0.2, 1L, 1L, now))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval("legacy_unknown", 3, false, 0.2, 1L, 1L, now))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval("legacy_unknown", 1, false, 0.9, 1L, 1L, now))
        assertFalse(MemoryRetentionPolicy.isEligibleForRemoval("legacy_unknown", 1, false, 0.2, now - day, now - day, now))
        assertEquals(1, MemoryLifecyclePolicy.remainingDays(verifiedAt + day, verifiedAt + 1L))
        assertEquals(3, MemoryLifecyclePolicy.remainingDays(verifiedAt + 3L * day, verifiedAt + 1L))
        assertEquals(0, MemoryLifecyclePolicy.remainingDays(0L, verifiedAt))
        assertEquals(0, MemoryLifecyclePolicy.remainingDays(verifiedAt, verifiedAt))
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
