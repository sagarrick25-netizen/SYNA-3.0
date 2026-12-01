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
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("message", message)
        put("source", source)
        put("stackTrace", stackTrace)
        put("details", details)
        put("timestamp", timestamp)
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
            timestamp = obj.optLong("timestamp", System.currentTimeMillis())
        )
    }
}
