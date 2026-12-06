package com.syna.assistant.diagnostics

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ErrorRecord(
    val id: String = UUID.randomUUID().toString().take(10),
    val type: String,
    val message: String,
    val source: String = "",
    val stackTrace: String = "",
    val details: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val fingerprint: String = "",
    val occurrenceCount: Int = 1,
    val firstOccurrence: Long = System.currentTimeMillis(),
    val lastOccurrence: Long = System.currentTimeMillis(),
    val category: String = "ERROR",
    val severity: String = "ERROR",
    val component: String = "",
    val eventType: String = "",
    val metadata: String = "{}",
    val taskId: String = "",
    val sessionId: String = "",
    val correlationId: String = "",
    val outcome: String = "",
    val recoveryAction: String = "",
    val recoverySucceeded: Boolean? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("message", message)
        put("source", source)
        put("lineNumber", Regex(":(\\d+)$").find(source)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: JSONObject.NULL)
        put("stackTrace", stackTrace)
        put("details", details)
        put("timestamp", timestamp)
        put("fingerprint", fingerprint)
        put("occurrenceCount", occurrenceCount)
        put("firstOccurrence", firstOccurrence)
        put("lastOccurrence", lastOccurrence)
        put("category", category)
        put("severity", severity)
        put("component", component)
        put("eventType", eventType)
        put("metadata", metadata)
        put("taskId", taskId)
        put("sessionId", sessionId)
        put("correlationId", correlationId)
        put("outcome", outcome)
        put("recoveryAction", recoveryAction)
        put("recoverySucceeded", recoverySucceeded ?: JSONObject.NULL)
        put(
            "formattedTime",
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
        )
    }

    companion object {
        fun fromJson(obj: JSONObject): ErrorRecord = ErrorRecord(
            id = obj.optString("id", UUID.randomUUID().toString().take(10)),
            type = obj.optString("type", "RuntimeError"),
            message = obj.optString("message", "Unknown error"),
            source = obj.optString("source", ""),
            stackTrace = obj.optString("stackTrace", ""),
            details = obj.optString("details", ""),
            timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
            fingerprint = obj.optString("fingerprint", ""),
            occurrenceCount = obj.optInt("occurrenceCount", 1),
            firstOccurrence = obj.optLong("firstOccurrence", System.currentTimeMillis()),
            lastOccurrence = obj.optLong("lastOccurrence", System.currentTimeMillis()),
            category = obj.optString("category", when (obj.optString("type")) { "Perf" -> "PERFORMANCE"; "VoiceState" -> "EVENT"; else -> "ERROR" }),
            severity = obj.optString("severity", when (obj.optString("type")) { "Perf" -> "UNKNOWN"; "VoiceState" -> "INFO"; else -> "ERROR" }),
            component = obj.optString("component", obj.optString("source", "")),
            eventType = obj.optString("eventType", obj.optString("type", "")),
            metadata = obj.optString("metadata", "{}"),
            taskId = obj.optString("taskId", ""),
            sessionId = obj.optString("sessionId", ""),
            correlationId = obj.optString("correlationId", ""),
            outcome = obj.optString("outcome", ""),
            recoveryAction = obj.optString("recoveryAction", ""),
            recoverySucceeded = if (obj.has("recoverySucceeded") && !obj.isNull("recoverySucceeded")) obj.optBoolean("recoverySucceeded") else null
        )
    }
}
