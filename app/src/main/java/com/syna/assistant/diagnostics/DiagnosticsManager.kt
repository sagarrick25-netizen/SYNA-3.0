package com.syna.assistant.diagnostics

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.security.PrivacyController
import org.json.JSONArray
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Locale

/**
 * Centralized diagnostics and structured error capture for SYNA 3.2.
 * Groups duplicate errors using a stable fingerprint (type + message + source).
 */
class DiagnosticsManager(context: Context) {

    companion object {
        private const val PREFS_NAME = "syna_diagnostics_prefs"
        private const val KEY_RECORDS = "error_records"
        private const val MAX_RECORDS = 250

        /** Records older than this are pruned so storage cannot grow forever. */
        private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000

        /** Hard cap on the serialized JSON payload kept in SharedPreferences. */
        private const val MAX_STORED_CHARS = 512 * 1024
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()
    private val records = mutableListOf<ErrorRecord>()
    private val fingerprintIndex = mutableMapOf<String, Int>() // fingerprint -> index in records
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    init {
        loadFromPrefs()
        rebuildFingerprintIndex()
    }

    private fun rebuildFingerprintIndex() {
        fingerprintIndex.clear()
        for ((index, record) in records.withIndex()) {
            if (record.fingerprint.isNotBlank()) {
                fingerprintIndex[record.fingerprint] = index
            }
        }
    }

    fun installUncaughtExceptionHandler() {
        if (previousHandler != null) return
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            recordThrowable(
                type = "UncaughtException",
                throwable = throwable,
                source = "Thread:${thread.name}",
                details = "Fatal uncaught exception"
            )
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun recordError(
        type: String,
        message: String,
        source: String = "",
        details: String = "",
        stackTrace: String = "",
        category: String = if (type == "Perf") "PERFORMANCE" else "ERROR",
        severity: String? = null,
        metadata: String = "{}",
        taskId: String = "",
        sessionId: String = "",
        correlationId: String = "",
        outcome: String = "",
        recoveryAction: String = "",
        recoverySucceeded: Boolean? = null
    ) {
        try {
        val safeMsg = PrivacyController.sanitizeForLogs(message).take(1000)
        val safeDetails = PrivacyController.sanitizeForLogs(details).take(2000)
        val safeTrace = PrivacyController.sanitizeForLogs(stackTrace).take(2500)
        val safeMetadata = PrivacyController.sanitizeForLogs(metadata).take(2000)
        val resolvedSeverity = severity ?: if (category == "PERFORMANCE") latencySeverity(safeMsg) else "ERROR"
        val fingerprint = DiagnosticFingerprint.compute(category, type, safeMsg, source, correlationId, safeMetadata)
        val now = System.currentTimeMillis()

        synchronized(lock) {
            val existingIndex = fingerprintIndex[fingerprint]
            if (existingIndex != null) {
                // Update existing record: increment count, update last occurrence, keep latest stack trace
                val existing = records[existingIndex]
                val updated = existing.copy(
                    occurrenceCount = existing.occurrenceCount + 1,
                    lastOccurrence = now,
                    stackTrace = if (safeTrace.isNotBlank()) safeTrace else existing.stackTrace,
                    timestamp = now,
                    severity = maxSeverity(existing.severity, resolvedSeverity),
                    metadata = if (safeMetadata == "{}") existing.metadata else safeMetadata,
                    taskId = taskId.ifBlank { existing.taskId },
                    sessionId = sessionId.ifBlank { existing.sessionId },
                    correlationId = correlationId.ifBlank { existing.correlationId },
                    outcome = outcome.ifBlank { existing.outcome },
                    recoveryAction = recoveryAction.ifBlank { existing.recoveryAction },
                    recoverySucceeded = recoverySucceeded ?: existing.recoverySucceeded
                )
                records[existingIndex] = updated
                // Move to front (most recent first)
                records.removeAt(existingIndex)
                records.add(0, updated)
                // Rebuild index since positions changed
                rebuildFingerprintIndex()
            } else {
                val record = ErrorRecord(
                    type = type,
                    message = safeMsg,
                    source = source,
                    stackTrace = safeTrace,
                    details = safeDetails,
                    fingerprint = fingerprint,
                    occurrenceCount = 1,
                    firstOccurrence = now,
                    lastOccurrence = now,
                    category = category,
                    severity = resolvedSeverity,
                    component = source,
                    eventType = type,
                    metadata = safeMetadata,
                    taskId = taskId,
                    sessionId = sessionId,
                    correlationId = correlationId,
                    outcome = outcome,
                    recoveryAction = recoveryAction,
                    recoverySucceeded = recoverySucceeded
                )
                records.add(0, record)
                fingerprintIndex[fingerprint] = 0
                // Shift index values for all other records
                for (i in 1 until records.size) {
                    val fp = records[i].fingerprint
                    if (fp.isNotBlank()) {
                        fingerprintIndex[fp] = i
                    }
                }
                while (records.size > MAX_RECORDS) {
                    val removed = records.removeAt(records.lastIndex)
                    if (removed.fingerprint.isNotBlank()) {
                        fingerprintIndex.remove(removed.fingerprint)
                    }
                }
            }
            saveToPrefs()
        }
        } catch (_: Throwable) {
            // Diagnostics must never take down a caller.
        }
    }

    fun recordEvent(
        category: String,
        severity: String,
        component: String,
        eventType: String,
        message: String,
        metadata: String = "{}",
        taskId: String = "",
        sessionId: String = "",
        correlationId: String = "",
        outcome: String = "",
        recoveryAction: String = "",
        recoverySucceeded: Boolean? = null,
        details: String = "",
        stackTrace: String = ""
    ) = recordError(
        type = eventType,
        message = message,
        source = component,
        details = details,
        stackTrace = stackTrace,
        category = category,
        severity = severity,
        metadata = metadata,
        taskId = taskId,
        sessionId = sessionId,
        correlationId = correlationId,
        outcome = outcome,
        recoveryAction = recoveryAction,
        recoverySucceeded = recoverySucceeded
    )

    fun recordThrowable(
        type: String,
        throwable: Throwable,
        source: String = "",
        details: String = "",
        taskId: String = "",
        sessionId: String = "",
        correlationId: String = ""
    ) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val topFrame = throwable.stackTrace.firstOrNull()?.let {
            "${it.fileName ?: "Unknown"}:${it.lineNumber}"
        } ?: source
        // Preserve the caller-supplied component for attribution; the top frame
        // is evidence, not the component name.
        val component = source.ifBlank { topFrame }
        val evidence = if (source.isNotBlank() && topFrame != source) "topFrame=$topFrame" else ""
        recordError(
            type = type,
            message = throwable.message ?: throwable.javaClass.simpleName,
            source = component,
            details = listOf(details, evidence).filter { it.isNotBlank() }.joinToString("\n"),
            stackTrace = sw.toString().take(2500),
            taskId = taskId,
            sessionId = sessionId,
            correlationId = correlationId
        )
    }

    private fun maxSeverity(first: String, second: String): String {
        val rank = mapOf("UNKNOWN" to 0, "INFO" to 1, "NORMAL" to 1, "WARNING" to 2, "SLOW" to 2,
            "ERROR" to 3, "VERY_SLOW" to 3, "CRITICAL" to 4)
        return if ((rank[second] ?: 0) >= (rank[first] ?: 0)) second else first
    }

    fun getErrorsJson(): JSONArray {
        synchronized(lock) {
            val arr = JSONArray()
            records.filter { it.category == "ERROR" || it.category == "WARNING" }.forEach { arr.put(it.toJson()) }
            return arr
        }
    }

    fun getAllJson(): JSONArray = getCategoryJson(null)
    fun getPerformanceJson(): JSONArray = getCategoryJson("PERFORMANCE")
    fun getEventsJson(): JSONArray = getCategoryJson("EVENT")

    fun getPerformanceSummaryJson(): org.json.JSONObject = synchronized(lock) {
        val performance = records.filter { it.category == "PERFORMANCE" }
        var providerMsTotal = 0L
        var providerCallCount = 0L
        var slowestProviderMs = 0L
        var retryCount = 0L
        var timeoutCount = 0L
        var successCount = 0
        var failureCount = 0
        performance.forEach { record ->
            val meta = runCatching { org.json.JSONObject(record.metadata) }.getOrDefault(org.json.JSONObject())
            providerMsTotal += meta.optLong("providerMs", 0L)
            providerCallCount += meta.optLong("providerRequestCount", meta.optLong("rounds", 0L))
            slowestProviderMs = maxOf(slowestProviderMs, meta.optLong("slowestProviderCallMs", 0L))
            retryCount += meta.optLong("retries", 0L)
            timeoutCount += meta.optLong("timeouts", 0L)
            if (record.outcome == "success") successCount++ else if (record.outcome == "failure") failureCount++
        }
        org.json.JSONObject().put("requestCount", providerCallCount).put("taskCount", performance.size)
            .put("successCount", successCount).put("failureCount", failureCount)
            .put("averageProviderMs", if (providerCallCount > 0) providerMsTotal / providerCallCount else 0L)
            .put("slowestProviderOperationMs", slowestProviderMs).put("retryCount", retryCount)
            .put("timeoutCount", timeoutCount).put("tokenUsage", "UNKNOWN_UNLESS_PROVIDER_REPORTS")
    }

    private fun getCategoryJson(category: String?): JSONArray = synchronized(lock) {
        JSONArray().apply { records.filter { category == null || it.category == category }.forEach { put(it.toJson()) } }
    }

    private fun latencySeverity(message: String): String = LatencySeverity.fromMessage(message)

    fun clearErrors() {
        synchronized(lock) {
            records.clear()
            prefs.edit().remove(KEY_RECORDS).apply()
        }
    }

    fun clearRecords(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            records.removeAll { it.id in ids }
            rebuildFingerprintIndex()
            saveToPrefs()
        }
    }

    private fun loadFromPrefs() {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return
        try {
            val arr = JSONArray(raw)
            val cutoff = System.currentTimeMillis() - MAX_AGE_MS
            synchronized(lock) {
                records.clear()
                for (i in 0 until arr.length()) {
                    val record = ErrorRecord.fromJson(arr.getJSONObject(i))
                    // Drop stale records on load so retention is enforced even
                    // when the app is not actively producing diagnostics.
                    if (record.lastOccurrence < cutoff) continue
                    records.add(if (record.category == "PERFORMANCE") record.copy(severity = latencySeverity(record.message)) else record)
                }
                while (records.size > MAX_RECORDS) records.removeAt(records.lastIndex)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveToPrefs() {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        records.removeAll { it.lastOccurrence < cutoff }
        while (records.size > MAX_RECORDS) records.removeAt(records.lastIndex)
        var arr = JSONArray()
        records.forEach { arr.put(it.toJson()) }
        var serialized = arr.toString()
        // Trim the oldest records until the stored payload fits the budget.
        while (serialized.length > MAX_STORED_CHARS && records.size > 1) {
            records.removeAt(records.lastIndex)
            arr = JSONArray()
            records.forEach { arr.put(it.toJson()) }
            serialized = arr.toString()
        }
        prefs.edit().putString(KEY_RECORDS, serialized).apply()
    }
}
