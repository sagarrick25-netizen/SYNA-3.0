package com.syna.assistant.memory

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

/** Idempotent startup/resume reconciliation; every destructive local cleanup follows expiry or verified upload. */
class MemoryReconciliationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val diagnostics = DiagnosticsManager(applicationContext)
        val memory = CentralMemory(applicationContext, diagnostics)
        val privateVault = PrivateModeManager(applicationContext)
        val expiredCache = memory.deleteExpiredRetrievalCache()
        val expiredPrivateChat = privateVault.expireChatIfNeeded()
        val expiredDatasetCopies = memory.purgeExpiredWorkingDatasetContent()
        var archived = 0
        val settings = SettingsStore(applicationContext)
        val accounts = CloudAccountManager(applicationContext, settings.secureStorage)
        val driveConfigured = (1..2).any { slot ->
            // Only a fresh Android Identity token enables the worker; expired slots are refreshed by the Activity on resume.
            accounts.driveAccessToken(slot) != null
        }
        val pcloudConfigured = accounts.pcloudToken() != null
        val archive = CloudArchiveService(accounts)
        if (driveConfigured) {
            for (dataset in memory.dueDatasets(limit = 5)) {
                val verified = runCatching { archive.archiveDataset(dataset) }.getOrNull()
                if (verified == null) {
                    memory.recordDatasetArchiveFailure(dataset.id, "Remote upload or readback verification failed.")
                    diagnostics.recordEvent("EVENT", "WARNING", "MemoryArchive", "ArchiveRetryQueued", "Working dataset archive could not be verified; local original was retained", metadata = "{\"datasetId\":\"${dataset.id}\"}")
                    if (runAttemptCount < MAX_RETRIES) return Result.retry()
                } else if (memory.markDatasetArchiveVerified(dataset.id, verified.remoteId, verified.sha256)) {
                    archived++
                    diagnostics.recordEvent("EVENT", "INFO", "MemoryArchive", "DatasetArchivedVerified", "Dataset was uploaded, read back, and verified before local content cleanup", metadata = "{\"datasetId\":\"${dataset.id}\",\"destination\":\"google_drive\",\"account\":${verified.account}}")
                }
            }
        }
        if (pcloudConfigured) {
            for (item in privateVault.pendingEncryptedArchives(limit = 5)) {
                val remote = try { runCatching { archive.archivePrivate(item, accounts) }.getOrNull() }
                    finally { item.ciphertext.fill(0) }
                if (!remote.isNullOrBlank()) privateVault.markPrivateArchiveUploaded(item.id, remote, item.ciphertextSha256)
                else diagnostics.recordEvent("EVENT", "WARNING", "PrivateArchive", "EncryptedUploadPending", "Private archive upload was not verified; encrypted local retry data was retained", metadata = "{\"recordId\":\"${item.id}\"}")
            }
        }
        val storage = memory.getStorageSnapshot()
        if (storage.optDouble("utilizationPercent", 0.0) >= 90.0) memory.cleanupLowValueRecords(20)
        if (expiredCache + expiredPrivateChat + archived + expiredDatasetCopies > 0) postSummaryNotification(expiredCache, expiredPrivateChat, archived, expiredDatasetCopies)
        return Result.success()
    }

    private fun postSummaryNotification(cache: Int, privateChat: Int, archived: Int, expiredDatasetCopies: Int = 0) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "Memory maintenance", NotificationManager.IMPORTANCE_DEFAULT))
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val parts = mutableListOf<String>()
        if (archived > 0) parts += "$archived dataset(s) archived after remote verification"
        if (expiredDatasetCopies > 0) parts += "$expiredDatasetCopies retained dataset copy(ies) expired after 7 days"
        if (cache > 0) parts += "$cache retrieval cache item(s) expired and were deleted"
        if (privateChat > 0) parts += "$privateChat private chat item(s) cleared because the 12-hour retention period expired"
        parts += "Checked ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date())}"
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(com.syna.assistant.R.drawable.ic_syna).setContentTitle("SYNA memory maintenance")
            .setContentText(parts.joinToString(" · ")).setStyle(NotificationCompat.BigTextStyle().bigText(parts.joinToString("\n")))
            .setAutoCancel(true).build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL = "syna_memory_maintenance"
        private const val NOTIFICATION_ID = 31042
        private const val MAX_RETRIES = 5
        fun schedule(context: Context) {
            val work = WorkManager.getInstance(context.applicationContext)
            val periodic = PeriodicWorkRequestBuilder<MemoryReconciliationWorker>(12, TimeUnit.HOURS).setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build()
            work.enqueueUniquePeriodicWork("syna-memory-reconciliation", ExistingPeriodicWorkPolicy.KEEP, periodic)
            enqueueNow(context)
        }
        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<MemoryReconciliationWorker>().setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork("syna-memory-reconciliation-now", ExistingWorkPolicy.KEEP, request)
        }
    }
}
