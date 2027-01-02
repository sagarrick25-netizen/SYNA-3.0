package com.syna.assistant.security

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Coordinates explicit user confirmation before executing sensitive phone actions.
 *
 * Phase 1 introduces **task-level authorization** for cross-app accessibility
 * automation. Previously every tap/type required its own approval modal, which
 * forced the user back into SYNA and backgrounded the target app.
 *
 * A single, explicitly described authorization now covers the ordinary actions
 * of one bounded task. Consequential actions still require their own explicit
 * confirmation. See [ALWAYS_SENSITIVE] and [TASK_ORDINARY].
 */
class ActionApprovalManager(
    private val privacy: PrivacyController,
    private val onRequestApproval: (JSONObject) -> Unit
) {

    // ---------------------------------------------------------------------
    // Action classification
    // ---------------------------------------------------------------------

    companion object {
        /**
         * Actions that must always receive their own explicit confirmation,
         * even inside an approved automation task. These are consequential or
         * irreversible (money, messages, calls, destructive changes).
         */
        val ALWAYS_SENSITIVE = setOf(
            "make_call",
            "send_sms",
            "delete_data",
            "purchase",
            "payment",
            "change_security",
            "gmail_send_draft",
            "gmail_trash_message",
            "youtube_reporting_create"
        )

        /**
         * Ordinary automation actions. They are permitted when a task
         * authorization is active, and require a task approval otherwise.
         * They are NOT permitted without any authorization.
         */
        val TASK_ORDINARY = setOf(
            "open_app",
            "play_youtube",
            "toggle_flashlight",
            "tap_ui_text",
            "tap_coordinates",
            "type_text",
            "submit_search",
            "verify_media_playback",
            "swipe_screen",
            "inspect_screen",
            "system_navigation"
        )

        /** Default timeout for an individual action confirmation. */
        const val ACTION_TIMEOUT_SECONDS = 30L

        /**
         * Default timeout for a whole-task authorization. Longer than a single
         * action because the user needs to read the task description.
         */
        const val TASK_TIMEOUT_SECONDS = 90L

        /** Default lifetime of a granted task authorization. */
        const val TASK_TTL_MS = 10 * 60 * 1000L
    }

    data class PendingRequest(
        val id: String,
        val action: String,
        val summary: String,
        val args: JSONObject,
        val taskId: String = "",
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var approved: Boolean = false
    )

    /** A granted, bounded task authorization. */
    data class TaskAuthorization(
        val taskId: String,
        val summary: String,
        val targetApp: String,
        val grantedAt: Long,
        val expiresAt: Long
    )

    private val pending = ConcurrentHashMap<String, PendingRequest>()
    private val activeTasks = ConcurrentHashMap<String, TaskAuthorization>()

    // ---------------------------------------------------------------------
    // Classification
    // ---------------------------------------------------------------------

    /** True for consequential actions that always require explicit confirmation. */
    fun isSensitiveAction(toolName: String): Boolean = toolName in ALWAYS_SENSITIVE

    /** True for ordinary automation actions permitted inside an approved task. */
    fun isTaskOrdinaryAction(toolName: String): Boolean = toolName in TASK_ORDINARY

    // ---------------------------------------------------------------------
    // Task authorization lifecycle
    // ---------------------------------------------------------------------

    /**
     * Returns true when [toolName] may run right now:
     *  - consequential actions are never auto-permitted here (they go through
     *    [requestApprovalBlocking] for their own confirmation)
     *  - ordinary actions require an active, unexpired task authorization
     *  - anything else (local queries, memory, settings) is unrestricted
     */
    fun canExecute(toolName: String, taskId: String?): Boolean {
        if (isSensitiveAction(toolName)) return false // needs its own approval
        if (!isTaskOrdinaryAction(toolName)) return true // non-automation tool
        return taskId != null && hasActiveTask(taskId)
    }

    /** True when a granted task authorization exists and has not expired. */
    fun hasActiveTask(taskId: String?): Boolean {
        if (taskId == null) return false
        val task = activeTasks[taskId] ?: return false
        if (System.currentTimeMillis() >= task.expiresAt) {
            activeTasks.remove(taskId)
            return false
        }
        return true
    }

    fun isTargetAppWithinTaskScope(taskId: String?, appName: String): Boolean {
        if (!hasActiveTask(taskId)) return false
        val task = activeTasks[taskId] ?: return false
        return TaskScopePolicy.allowsApp(task.targetApp, task.summary, appName)
    }

    /**
     * Ask the user to authorize one bounded automation task.
     *
     * Emits an approval request the existing approval modal can render. The
     * summary must describe the task plainly, because the user is approving the
     * whole task up front — before SYNA leaves the foreground.
     *
     * @return the granted taskId, or null when denied / timed out.
     */
    fun requestTaskApprovalBlocking(
        summary: String,
        taskId: String,
        timeoutSeconds: Long = TASK_TIMEOUT_SECONDS,
        targetApp: String = ""
    ): String? {
        if (!privacy.requireSensitiveActionApproval) {
            // Approval disabled by the user — grant the task without prompting.
            return grantTask(taskId, summary, targetApp, TASK_TTL_MS).taskId
        }

        val id = UUID.randomUUID().toString().take(8)
        val req = PendingRequest(id = id, action = "automation_task", summary = summary, args = JSONObject(), taskId = taskId)
        pending[id] = req

        val payload = JSONObject().apply {
            put("id", id)
            put("action", "automation_task")
            put("summary", summary)
            put("taskId", taskId)
            put("targetApp", targetApp)
            put("ttlSeconds", TASK_TTL_MS / 1000L)
            put("args", JSONObject())
        }
        onRequestApproval(payload)

        val approved = try {
            val completed = req.latch.await(timeoutSeconds, TimeUnit.SECONDS)
            completed && req.approved
        } finally {
            pending.remove(id)
        }

        return if (approved) {
            grantTask(taskId, summary, targetApp, TASK_TTL_MS).taskId
        } else {
            null
        }
    }

    /** Grant a task authorization without prompting (internal / approval-off). */
    private fun grantTask(taskId: String, summary: String, targetApp: String, ttlMs: Long): TaskAuthorization {
        val now = System.currentTimeMillis()
        val auth = TaskAuthorization(
            taskId = taskId,
            summary = summary,
            targetApp = targetApp,
            grantedAt = now,
            expiresAt = now + ttlMs
        )
        activeTasks[taskId] = auth
        return auth
    }

    /**
     * Revoke a task authorization. Must be called when the task ends, whether it
     * completed, failed or was cancelled, so ordinary actions cannot run later.
     */
    fun closeTask(taskId: String?) {
        if (taskId == null) return
        activeTasks.remove(taskId)
    }

    /** Revoke every task authorization (e.g. service shutdown). */
    fun closeAllTasks() = activeTasks.clear()

    /** Diagnostic-safe task scope snapshot; deliberately omits user command text. */
    fun activeTaskScopesJson(): org.json.JSONArray = org.json.JSONArray().apply {
        activeTasks.values.forEach { task ->
            if (hasActiveTask(task.taskId)) put(JSONObject().put("taskId", task.taskId)
                .put("targetApp", task.targetApp).put("grantedAt", task.grantedAt).put("expiresAt", task.expiresAt))
        }
    }

    /** Human-readable description used for the task approval prompt. */
    fun buildTaskSummary(userCommand: String, targetHint: String = ""): String {
        val command = userCommand.trim().ifBlank { "the requested action" }
        val truncated = if (command.length > 140) command.take(137) + "..." else command
        val target = if (targetHint.isNotBlank()) " in $targetHint" else ""
        return "Allow SYNA to run this task$target?\n\n\"$truncated\"\n\nSYNA will read the screen and tap, scroll or type as needed. It will ask again for calls, messages, payments or deletions."
    }

    // ---------------------------------------------------------------------
    // Individual action confirmation
    // ---------------------------------------------------------------------

    fun requestApprovalBlocking(
        toolName: String,
        args: JSONObject,
        timeoutSeconds: Long = ACTION_TIMEOUT_SECONDS,
        taskId: String = ""
    ): Boolean {
        val mandatoryConfirmation = toolName == "gmail_send_draft" || toolName == "gmail_trash_message"
        if (!isSensitiveAction(toolName)) return true
        if (!privacy.requireSensitiveActionApproval && !mandatoryConfirmation) {
            return true
        }
        val id = UUID.randomUUID().toString().take(8)
        val summary = buildSummary(toolName, args)
        val req = PendingRequest(id = id, action = toolName, summary = summary, args = args, taskId = taskId)
        pending[id] = req

        val payload = JSONObject().apply {
            put("id", id)
            put("action", toolName)
            put("summary", summary)
            put("args", args)
            if (taskId.isNotBlank()) put("taskId", taskId)
        }
        onRequestApproval(payload)

        return try {
            val completed = req.latch.await(timeoutSeconds, TimeUnit.SECONDS)
            completed && req.approved
        } finally {
            pending.remove(id)
        }
    }

    /**
     * Release every confirmation waiting on [taskId] as denied. Called when the
     * user stops a request so a blocked tool call cannot keep the worker alive
     * until the action timeout or act after the request was cancelled.
     *
     * @return the number of pending confirmations that were released.
     */
    fun cancelTaskRequests(taskId: String): Int {
        if (taskId.isBlank()) return 0
        var released = 0
        pending.entries.filter { it.value.taskId == taskId }.forEach { (id, req) ->
            req.approved = false
            req.latch.countDown()
            pending.remove(id)
            released++
        }
        return released
    }

    /** Release all pending confirmations (used when the Activity is destroyed). */
    fun cancelAllPending(): Int {
        var released = 0
        pending.entries.toList().forEach { (id, req) ->
            req.approved = false
            req.latch.countDown()
            pending.remove(id)
            released++
        }
        return released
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
            "delete_data" -> "Delete data: ${args.optString("target").take(60)}"
            "purchase", "payment" -> "Confirm purchase/payment: ${args.optString("amount").take(40)}"
            "change_security" -> "Change security settings: ${args.optString("setting").take(60)}"
            "tap_ui_text" -> "Tap on-screen element \"${args.optString("text")}\""
            "tap_coordinates" -> "Tap screen at (${args.optDouble("x").toInt()}, ${args.optDouble("y").toInt()})"
            "type_text" -> "Type text into active input field"
            "gmail_send_draft" -> {
                val summary = args.optString("_approval_summary").trim()
                if (summary.isNotBlank()) summary else "Send Gmail draft (${args.optString("draft_id").take(80)})"
            }
            "gmail_trash_message" -> "Move Gmail message to Trash (${args.optString("id").take(80)})"
            "youtube_reporting_create" -> "Create YouTube Reporting job for ${args.optString("report_type_id").take(80)}"
            else -> "Execute $toolName"
        }
    }
}
