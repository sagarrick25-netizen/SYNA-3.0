package com.syna.assistant.brain

import com.syna.assistant.control.PhoneController
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.CloudMemorySync
import com.syna.assistant.security.ActionApprovalManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Defines all device, intelligence, memory, and automation tools with safety approval gates.
 */
class ToolRegistry(
    private val phone: PhoneController,
    private val memory: CentralMemory,
    private val cloudSync: CloudMemorySync,
    private val deviceIntelligence: DeviceIntelligence,
    private val routineEngine: RoutineEngine,
    private val approvalManager: ActionApprovalManager,
    private val diagnostics: DiagnosticsManager? = null
) {
    fun getGeminiFunctionDeclarations(): JSONArray = JSONArray().apply {
        put(decl("open_app", "Open an installed Android app by name.", mapOf("app_name" to ("string" to "Display name of the app, e.g. WhatsApp, YouTube")), listOf("app_name")))
        put(decl("list_installed_apps", "List installed launcher apps on the phone.", emptyMap(), emptyList()))
        put(decl("get_device_status", "Get current time, battery, storage, network, and accessibility status.", emptyMap(), emptyList()))
        put(decl("get_notifications_summary", "Get grouped notification counts and importance summary.", emptyMap(), emptyList()))
        put(decl("toggle_flashlight", "Turn the phone flashlight on or off.", mapOf("enable" to ("boolean" to "true to turn on, false to turn off")), listOf("enable")))
        put(decl("set_alarm", "Set an alarm on the phone.", mapOf("hour" to ("integer" to "24-hour format 0-23"), "minute" to ("integer" to "Minute 0-59"), "message" to ("string" to "Alarm label")), listOf("hour", "minute")))
        put(decl("make_call", "Call or dial a phone number (requires user approval).", mapOf("phone_number" to ("string" to "Phone number to dial")), listOf("phone_number")))
        put(decl("send_sms", "Open SMS composer with number and message (requires user approval).", mapOf("phone_number" to ("string" to "Recipient number"), "message" to ("string" to "SMS body")), listOf("phone_number", "message")))
        put(decl("open_url", "Open a website URL in the browser.", mapOf("url" to ("string" to "Web URL")), listOf("url")))
        put(decl("open_settings_panel", "Open Android system settings panel (wifi, bluetooth, accessibility, sound, display, notifications, general).", mapOf("panel" to ("string" to "Panel name")), listOf("panel")))
        put(decl("inspect_screen", "Read visible UI text and clickable elements on the current screen (requires Accessibility).", emptyMap(), emptyList()))
        put(decl("tap_ui_text", "Tap an on-screen button or text element (requires Accessibility & approval).", mapOf("text" to ("string" to "Visible text or description to tap")), listOf("text")))
        put(decl("tap_coordinates", "Tap specific X, Y screen coordinates (requires Accessibility & approval).", mapOf("x" to ("number" to "X pixel"), "y" to ("number" to "Y pixel")), listOf("x", "y")))
        put(decl("type_text", "Type text into the currently focused input box (requires Accessibility & approval).", mapOf("text" to ("string" to "Text to type")), listOf("text")))
        put(decl("swipe_screen", "Swipe the screen up, down, left, or right (requires Accessibility).", mapOf("direction" to ("string" to "up, down, left, or right")), listOf("direction")))
        put(decl("system_navigation", "Perform global Android navigation: back, home, recents, notifications, quick_settings.", mapOf("action" to ("string" to "Navigation action")), listOf("action")))
        put(decl("save_memory", "Save an important fact, preference, or note to Central Memory.", mapOf("category" to ("string" to "Category e.g. preference, contact, task"), "key" to ("string" to "Short unique key"), "value" to ("string" to "Fact details"), "importance" to ("integer" to "1 to 10")), listOf("category", "key", "value")))
        put(decl("search_memory", "Search Central Memory for stored facts.", mapOf("query" to ("string" to "Search keyword or empty for top facts")), listOf("query")))
        put(decl("sync_cloud_memory", "Sync Central Memory snapshot to configured Cloud Memory API.", emptyMap(), emptyList()))
        put(decl("add_routine", "Save a personal routine reminder.", mapOf("title" to ("string" to "Routine title"), "time" to ("string" to "Time e.g. 07:30"), "action_hint" to ("string" to "Optional action note")), listOf("title", "time")))
        put(decl("get_routines", "List saved personal routines and quiet hours.", emptyMap(), emptyList()))
    }

    fun getOpenAiTools(): JSONArray {
        val decls = getGeminiFunctionDeclarations()
        return JSONArray().apply {
            for (i in 0 until decls.length()) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("function", decls.getJSONObject(i))
                })
            }
        }
    }

    /**
     * Execute a tool.
     *
     * @param taskId identifier of the current automation task, or null for
     *   non-automation requests. Ordinary automation actions are permitted only
     *   when a task authorization is active for this id.
     * @param taskSummary human-readable description used when the user must
     *   approve the whole task.
     */
    fun execute(
        name: String,
        args: JSONObject,
        taskId: String? = null,
        taskSummary: String = ""
    ): JSONObject {
        // Consequential actions always require their own explicit confirmation.
        if (approvalManager.isSensitiveAction(name)) {
            val approved = approvalManager.requestApprovalBlocking(name, args)
            if (!approved) {
                return JSONObject()
                    .put("ok", false)
                    .put("state", "denied")
                    .put("error", "User declined or timed out approval for '$name'.")
            }
        } else if (approvalManager.isTaskOrdinaryAction(name)) {
            // Ordinary automation action: needs one task-level authorization.
            if (!approvalManager.canExecute(name, taskId)) {
                val grantedId = if (taskId != null) {
                    approvalManager.requestTaskApprovalBlocking(taskSummary, taskId)
                } else {
                    approvalManager.requestTaskApprovalBlocking(taskSummary, "adhoc_${System.currentTimeMillis()}")
                }
                if (grantedId == null) {
                    return JSONObject()
                        .put("ok", false)
                        .put("state", "denied")
                        .put("error", "Automation task was not authorized by the user.")
                }
            }
        }

        return try {
            val result = when (name) {
                "open_app" -> phone.openApp(args.optString("app_name")).also { r ->
                    // Remember the launched package so later accessibility actions
                    // can verify they are acting on the intended screen.
                    if (r.optBoolean("ok", false)) {
                        val pkg = r.optString("package", "")
                        if (pkg.isNotBlank()) SynaAccessibilityService.instance?.setExpectedPackage(pkg)
                    }
                }
                "list_installed_apps" -> JSONObject().put("ok", true).put("apps", phone.listInstalledApps())
                "get_device_status" -> deviceIntelligence.getSnapshot().put("ok", true)
                "get_notifications_summary" -> deviceIntelligence.notifications.getSummaryJson().put("ok", true)
                "toggle_flashlight" -> phone.toggleFlashlight(args.optBoolean("enable", true))
                "set_alarm" -> phone.setAlarm(args.optInt("hour", 7), args.optInt("minute", 0), args.optString("message", "SYNA 3.1"))
                "make_call" -> phone.makeCall(args.optString("phone_number"))
                "send_sms" -> phone.sendSms(args.optString("phone_number"), args.optString("message"))
                "open_url" -> phone.openUrl(args.optString("url"))
                "open_settings_panel" -> phone.openSettingsPanel(args.optString("panel", "general"))
                "inspect_screen" -> withAccessibility { it.dumpScreenElements() }
                "tap_ui_text" -> withAccessibility { it.clickByText(args.optString("text")) }
                "tap_coordinates" -> withAccessibility { it.tapCoordinates(args.optDouble("x").toFloat(), args.optDouble("y").toFloat()) }
                "type_text" -> withAccessibility { it.typeText(args.optString("text")) }
                "swipe_screen" -> withAccessibility { it.swipe(args.optString("direction", "up")) }
                "system_navigation" -> withAccessibility { it.performSystemAction(args.optString("action", "home")) }
                "save_memory" -> {
                    memory.saveFact(
                        args.optString("category", "general"),
                        args.optString("key"),
                        args.optString("value"),
                        args.optInt("importance", 5)
                    )
                    JSONObject().put("ok", true).put("saved", args.optString("key"))
                }
                "search_memory" -> JSONObject().put("ok", true).put("facts", memory.searchFacts(args.optString("query")))
                "sync_cloud_memory" -> {
                    val res = cloudSync.syncUp()
                    if (res.isSuccess) JSONObject().put("ok", true).put("status", res.getOrNull())
                    else JSONObject().put("ok", false).put("error", res.exceptionOrNull()?.message ?: "Sync failed")
                }
                "add_routine" -> {
                    val item = routineEngine.addRoutine(
                        args.optString("title"),
                        args.optString("time"),
                        args.optString("action_hint", "")
                    )
                    JSONObject().put("ok", true).put("routine", item)
                }
                "get_routines" -> routineEngine.getRoutineContextSummary().put("ok", true)
                else -> JSONObject().put("ok", false).put("error", "Unknown tool: $name")
            }
            val ok = result.optBoolean("ok", false)
            result.put("state", if (ok) "executed" else "failed")
            result
        } catch (e: Exception) {
            diagnostics?.recordThrowable("ToolExecution:$name", e, "ToolRegistry.execute")
            JSONObject()
                .put("ok", false)
                .put("state", "failed")
                .put("error", e.message ?: "Tool execution failed")
        }
    }

    private inline fun withAccessibility(block: (SynaAccessibilityService) -> JSONObject): JSONObject {
        val svc = SynaAccessibilityService.instance
            ?: return JSONObject()
                .put("ok", false)
                .put("error", "Accessibility Service is not enabled. Ask user to enable 'SYNA 3.1 Device Control' in Accessibility Settings.")
        return block(svc)
    }

    /**
     * Revoke the task authorization for [taskId]. Must be called once a request
     * finishes — whether it succeeded, failed or was cancelled — so ordinary
     * automation actions cannot run outside an authorized task.
     */
    fun releaseTask(taskId: String?) {
        approvalManager.closeTask(taskId)
        // Task ended: stop enforcing its target window.
        SynaAccessibilityService.instance?.clearExpectedPackage()
    }

    /** Human-readable task description for the task approval prompt. */
    fun buildTaskSummary(userText: String, targetHint: String = ""): String =
        approvalManager.buildTaskSummary(userText, targetHint)

    /**
     * Obtain the single task-level authorization up front, before any external
     * application is launched. Returns true when the task may proceed.
     */
    fun requestTaskAuthorization(taskId: String, taskSummary: String): Boolean {
        if (approvalManager.hasActiveTask(taskId)) return true
        return approvalManager.requestTaskApprovalBlocking(taskSummary, taskId) != null
    }

    /** Exposed for the approval UI so it can render a task-style prompt. */
    fun isTaskOrdinaryAction(name: String): Boolean = approvalManager.isTaskOrdinaryAction(name)

    private fun decl(
        name: String,
        description: String,
        props: Map<String, Pair<String, String>>,
        required: List<String>
    ): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, v) ->
            properties.put(k, JSONObject().put("type", v.first).put("description", v.second))
        }
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", properties)
                if (required.isNotEmpty()) {
                    put("required", JSONArray(required))
                }
            })
        }
    }
}
