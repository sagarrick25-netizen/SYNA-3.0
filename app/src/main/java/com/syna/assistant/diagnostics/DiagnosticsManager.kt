package com.syna.assistant.diagnostics

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.security.PrivacyController
import org.json.JSONArray
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest

/**
 * Centralized diagnostics and structured error capture for SYNA 3.1.
 * Groups duplicate errors using a stable fingerprint (type + message + source).
 */
class DiagnosticsManager(context: Context) {

    companion object {
        private const val PREFS_NAME = "syna_diagnostics_prefs"
        private const val KEY_RECORDS = "error_records"
        private const val MAX_RECORDS = 80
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

    private fun computeFingerprint(type: String, message: String, source: String): String {
        val input = "${type.toLowerCase()}|${message.toLowerCase()}|${source.toLowerCase()}"
        return MessageDigest.getInstance("MD5").digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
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
        stackTrace: String = ""
    ) {
        val safeMsg = PrivacyController.sanitizeForLogs(message)
        val safeDetails = PrivacyController.sanitizeForLogs(details)
        val safeTrace = PrivacyController.sanitizeForLogs(stackTrace)
        val fingerprint = computeFingerprint(type, safeMsg, source)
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
                    timestamp = now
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
                    lastOccurrence = now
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
    }

    fun recordThrowable(
        type: String,
        throwable: Throwable,
        source: String = "",
        details: String = ""
    ) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val topFrame = throwable.stackTrace.firstOrNull()?.let {
            "${it.fileName ?: "Unknown"}:${it.lineNumber}"
        } ?: source
        recordError(
            type = type,
            message = throwable.message ?: throwable.javaClass.simpleName,
            source = topFrame,
            details = details,
            stackTrace = sw.toString().take(2500)
        )
    }

    fun getErrorsJson(): JSONArray {
        synchronized(lock) {
            val arr = JSONArray()
            records.forEach { arr.put(it.toJson()) }
            return arr
        }
    }

    fun clearErrors() {
        synchronized(lock) {
            records.clear()
            prefs.edit().remove(KEY_RECORDS).apply()
        }
    }

    private fun loadFromPrefs() {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return
        try {
            val arr = JSONArray(raw)
            synchronized(lock) {
                records.clear()
                for (i in 0 until arr.length()) {
                    records.add(ErrorRecord.fromJson(arr.getJSONObject(i)))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun saveToPrefs() {
        val arr = JSONArray()
        records.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_RECORDS, arr.toString()).apply()
    }
}
