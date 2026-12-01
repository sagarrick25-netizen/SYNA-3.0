package com.syna.assistant.security

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Coordinates explicit user confirmation before executing sensitive phone actions.
 */
class ActionApprovalManager(
    private val privacy: PrivacyController,
    private val onRequestApproval: (JSONObject) -> Unit
) {
    data class PendingRequest(
        val id: String,
        val action: String,
        val summary: String,
        val args: JSONObject,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var approved: Boolean = false
    )

    private val pending = ConcurrentHashMap<String, PendingRequest>()

    fun isSensitiveAction(toolName: String): Boolean {
        return toolName in setOf("make_call", "send_sms", "tap_ui_text", "tap_coordinates", "type_text")
    }

    fun requestApprovalBlocking(
        toolName: String,
        args: JSONObject,
        timeoutSeconds: Long = 30L
    ): Boolean {
        if (!privacy.requireSensitiveActionApproval || !isSensitiveAction(toolName)) {
            return true
        }
        val id = UUID.randomUUID().toString().take(8)
        val summary = buildSummary(toolName, args)
        val req = PendingRequest(id = id, action = toolName, summary = summary, args = args)
        pending[id] = req

        val payload = JSONObject().apply {
            put("id", id)
            put("action", toolName)
            put("summary", summary)
            put("args", args)
        }
        onRequestApproval(payload)

        return try {
            val completed = req.latch.await(timeoutSeconds, TimeUnit.SECONDS)
            completed && req.approved
        } finally {
            pending.remove(id)
        }
    }

    fun resolveApproval(id: String, approved: Boolean): Boolean {
        val req = pending[id] ?: return false
        req.approved = approved
        req.latch.countDown()
        return true
    }

    private fun buildSummary(toolName: String, args: JSONObject): String {
        return when (toolName) {
            "make_call" -> "Call ${args.optString("phone_number")}"
            "send_sms" -> "Open SMS to ${args.optString("phone_number")}: \"${args.optString("message").take(60)}\""
            "tap_ui_text" -> "Tap on-screen element \"${args.optString("text")}\""
            "tap_coordinates" -> "Tap screen at (${args.optDouble("x").toInt()}, ${args.optDouble("y").toInt()})"
            "type_text" -> "Type text into active input field"
            else -> "Execute $toolName"
        }
    }
}
