package com.syna.assistant.diagnostics

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.security.PrivacyController
import org.json.JSONArray
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Centralized diagnostics and structured error capture for SYNA 3.1.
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
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    init {
        loadFromPrefs()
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
        val record = ErrorRecord(
            type = type,
            message = safeMsg,
            source = source,
            stackTrace = safeTrace,
            details = safeDetails
        )
        synchronized(lock) {
            records.add(0, record)
            while (records.size > MAX_RECORDS) {
                records.removeAt(records.lastIndex)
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
