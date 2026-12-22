package com.syna.assistant.memory

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.syna.assistant.diagnostics.DiagnosticsManager
import java.util.concurrent.TimeUnit

/**
 * Owns only the 7-day temporary local dataset staging-copy cleanup. It never deletes
 * Permanent Learning Memory records or Google Drive originals.
 */
class DatasetStagingCleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val memory = CentralMemory(applicationContext, DiagnosticsManager(applicationContext))
        memory.purgeExpiredWorkingDatasetContent()
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            val periodic = PeriodicWorkRequestBuilder<DatasetStagingCleanupWorker>(12, TimeUnit.HOURS).build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork("syna-dataset-staging-cleanup", ExistingPeriodicWorkPolicy.KEEP, periodic)
        }
    }
}

/**
 * Owns only the 3-day temporary Google Drive retrieval-cache cleanup. It never deletes
 * Permanent Learning Memory records, local dataset staging copies, or Drive originals.
 */
class CloudRetrievalCacheCleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val memory = CentralMemory(applicationContext, DiagnosticsManager(applicationContext))
        memory.deleteExpiredCloudRetrievalCache()
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            val periodic = PeriodicWorkRequestBuilder<CloudRetrievalCacheCleanupWorker>(6, TimeUnit.HOURS).build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork("syna-drive-retrieval-cache-cleanup", ExistingPeriodicWorkPolicy.KEEP, periodic)
        }
    }
}
