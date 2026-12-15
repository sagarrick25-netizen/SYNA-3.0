package com.syna.assistant.brain

import com.syna.assistant.control.PhoneController
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.intelligence.WeatherService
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
    private val weather: WeatherService? = null,
    private val diagnostics: DiagnosticsManager? = null
) {
    fun getGeminiFunctionDeclarations(): JSONArray = JSONArray().apply {
        put(decl("open_app", "Open an installed Android app by name.", mapOf("app_name" to ("string" to "Display name of the app, e.g. WhatsApp, YouTube")), listOf("app_name")))
        put(decl("list_installed_apps", "List installed launcher apps on the phone.", emptyMap(), emptyList()))
        put(decl("get_device_status", "Get current time, battery, storage, network, and accessibility status.", emptyMap(), emptyList()))
        put(decl("get_weather", "Get current observed weather for a city or, when location permission is available, the device's last known location. Never invent weather data.", mapOf("location" to ("string" to "Optional city or place name; omit to use device location")), emptyList()))
        put(decl("get_notifications_summary", "Get grouped notification counts and importance summary.", emptyMap(), emptyList()))
        put(decl("toggle_flashlight", "Turn the phone flashlight on or off.", mapOf("enable" to ("boolean" to "true to turn on, false to turn off")), listOf("enable")))
        put(decl("set_alarm", "Set an alarm on the phone.", mapOf("hour" to ("integer" to "24-hour format 0-23"), "minute" to ("integer" to "Minute 0-59"), "message" to ("string" to "Alarm label")), listOf("hour", "minute")))
        put(decl("make_call", "Call or dial a phone number (requires user approval).", mapOf("phone_number" to ("string" to "Phone number to dial")), listOf("phone_number")))
        put(decl("send_sms", "Open SMS composer with number and message (requires user approval).", mapOf("phone_number" to ("string" to "Recipient number"), "message" to ("string" to "SMS body")), listOf("phone_number", "message")))
        put(decl("open_url", "Open a website URL in the browser.", mapOf("url" to ("string" to "Web URL")), listOf("url")))
        put(decl("open_settings_panel", "Open Android system settings panel (wifi, bluetooth, accessibility, sound, display, notifications, general).", mapOf("panel" to ("string" to "Panel name")), listOf("panel")))
        put(decl("inspect_screen", "Read visible UI text and clickable elements on the current screen (requires Accessibility).", emptyMap(), emptyList()))
        put(decl("tap_ui_text", "Tap an on-screen button or text element (requires Accessibility & approval).", mapOf("text" to ("string" to "Visible text or description to tap")), listOf("text")))
        put(decl("tap_coordinates", "Tap X,Y coordinates from the most recent inspect_screen result; include its snapshotId (requires Accessibility & task approval).", mapOf("x" to ("number" to "X pixel"), "y" to ("number" to "Y pixel"), "snapshot_id" to ("string" to "snapshotId returned by inspect_screen")), listOf("x", "y", "snapshot_id")))
        put(decl("type_text", "Type text into the currently focused input box (requires Accessibility & approval).", mapOf("text" to ("string" to "Text to type")), listOf("text")))
        put(decl("submit_search", "Submit the focused search field with its accessibility IME action or an actual accessible Search button; verify that the target app shows results.", mapOf("query" to ("string" to "Search query currently typed")), listOf("query")))
        put(decl("verify_media_playback", "On YouTube, inspect the current player and report playback only when accessible player controls show it.", emptyMap(), emptyList()))
        put(decl("play_youtube", "Open YouTube search results for a query (or a YouTube URL/video id), select the first accessible video result, and report only the playback state observed from accessible player controls.", mapOf("query" to ("string" to "Search terms, YouTube URL, or 11-character video id")), listOf("query")))
        put(decl("read_gmail_screen", "Read the current Gmail screen and report the inbox, message list, or open email state. Returns only text actually exposed in the accessibility tree; never invents email content.", emptyMap(), emptyList()))
        put(decl("instagram_search", "Search Instagram for a query. Opens the search interface, enters the query, submits it, and verifies results are shown.", mapOf("query" to ("string" to "Search terms")), listOf("query")))
        put(decl("instagram_like", "Like the currently visible Instagram post. Verifies the like state before and after clicking; returns already_liked without clicking if the post is already liked.", emptyMap(), emptyList()))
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
        taskSummary: String = "",
        sourceUserText: String = "",
        isCancelled: () -> Boolean = { false }
    ): JSONObject {
        // Consequential actions always require their own explicit confirmation.
        if (approvalManager.isSensitiveAction(name)) {
            val approved = approvalManager.requestApprovalBlocking(name, args, taskId = taskId.orEmpty())
            if (!approved) {
                return JSONObject()
                    .put("ok", false)
                    .put("state", "denied")
                    .put("error", "User declined or timed out approval for '$name'.")
            }
        } else if (approvalManager.isTaskOrdinaryAction(name)) {
            // Ordinary automation action: needs one task-level authorization.
            if (!approvalManager.canExecute(name, taskId)) {
                val targetApp = if (name == "open_app") args.optString("app_name") else ""
                val grantedId = if (taskId != null) {
                    approvalManager.requestTaskApprovalBlocking(taskSummary, taskId, targetApp = targetApp)
                } else {
                    approvalManager.requestTaskApprovalBlocking(taskSummary, "adhoc_${System.currentTimeMillis()}", targetApp = targetApp)
                }
                if (grantedId == null) {
                    return JSONObject()
                        .put("ok", false)
                        .put("state", "denied")
                        .put("error", "Automation task was not authorized by the user.")
                }
            }
        }

        if (name == "open_app" && !approvalManager.isTargetAppWithinTaskScope(taskId, args.optString("app_name"))) {
            return JSONObject().put("ok", false).put("state", "target_out_of_scope")
                .put("error", "The requested app is outside the approved task scope. Request approval for the intended app before launching it.")
        }

        return try {
            val result = when (name) {
                "open_app" -> phone.openApp(args.optString("app_name")).also { r ->
                    // Remember the launched package so later accessibility actions
                    // can verify they are acting on the intended screen.
                    if (r.optBoolean("ok", false)) {
                        val pkg = r.optString("package", "")
                        if (pkg.isNotBlank()) {
                            val service = SynaAccessibilityService.instance
                            service?.setExpectedPackage(pkg)
                            val verification = service?.verifyExpectedTarget()
                            if (verification != null) {
                                r.put("accepted", true).put("verified", verification.optBoolean("verified", false))
                                    .put("state", verification.optString("state", "unverified"))
                                    .put("activePackage", verification.optString("activePackage", ""))
                                r.put("ok", verification.optBoolean("ok", false))
                                if (!r.optBoolean("ok", false)) r.put("error", verification.optString("error", "App launch was accepted but the target window was not verified."))
                            } else {
                                r.put("accepted", true).put("verified", false).put("state", "unverified").put("ok", false)
                                    .put("error", "App launch was requested, but accessibility is disconnected so the target window cannot be verified.")
                            }
                        }
                    }
                }
                "list_installed_apps" -> JSONObject().put("ok", true).put("apps", phone.listInstalledApps())
                "get_device_status" -> deviceIntelligence.getSnapshot().put("ok", true)
                "get_weather" -> weather?.currentWeather(args.optString("location"))
                    ?: JSONObject().put("ok", false).put("state", "unsupported")
                        .put("error", "Weather retrieval is not configured in this build.")
                "get_notifications_summary" -> deviceIntelligence.notifications.getSummaryJson().put("ok", true)
                "toggle_flashlight" -> phone.toggleFlashlight(args.optBoolean("enable", true))
                "set_alarm" -> phone.setAlarm(args.optInt("hour", 7), args.optInt("minute", 0), args.optString("message", "SYNA 3.1"))
                "make_call" -> phone.makeCall(args.optString("phone_number"))
                "send_sms" -> phone.sendSms(args.optString("phone_number"), args.optString("message"))
                "open_url" -> phone.openUrl(args.optString("url"))
                "open_settings_panel" -> phone.openSettingsPanel(args.optString("panel", "general"))
                "inspect_screen" -> withAccessibility(name, taskId, isCancelled) { it.dumpScreenElements() }
                "tap_ui_text" -> withAccessibility(name, taskId, isCancelled) { it.clickByText(args.optString("text")) }
                "tap_coordinates" -> withAccessibility(name, taskId, isCancelled) { it.tapCoordinates(args.optDouble("x").toFloat(), args.optDouble("y").toFloat(), args.optString("snapshot_id")) }
                "type_text" -> withAccessibility(name, taskId, isCancelled) { it.typeText(args.optString("text")) }
                "submit_search" -> withAccessibility(name, taskId, isCancelled) { it.submitSearch(args.optString("query")) }
                "verify_media_playback" -> withAccessibility(name, taskId, isCancelled) { it.verifyMediaPlayback() }
                "play_youtube" -> withAccessibility(name, taskId, isCancelled) { svc ->
                    val opened = phone.openYouTubeSearch(args.optString("query"))
                    if (!opened.optBoolean("ok", false)) {
                        opened
                    } else {
                        svc.setExpectedPackage("com.google.android.youtube")
                        val url = opened.optString("url", "")
                        // A URL or video id opens the video page directly. Searching
                        // that page for a "first result" would click a related video.
                        val directVideo = url.contains("/watch?") || url.contains("youtu.be/") ||
                            url.contains("/shorts/")
                        val verification = if (directVideo) {
                            svc.waitForYouTubePlayback()
                        } else {
                            svc.playFirstYouTubeResult(args.optString("query"))
                        }
                        verification.put("openedUrl", url)
                    }
                }
                "read_gmail_screen" -> withAccessibility(name, taskId, isCancelled) { svc ->
                    svc.readGmailScreen()
                }
                "instagram_search" -> withAccessibility(name, taskId, isCancelled) { svc ->
                    svc.instagramSearch(args.optString("query"))
                }
                "instagram_like" -> withAccessibility(name, taskId, isCancelled) { svc ->
                    svc.instagramLike()
                }
                "swipe_screen" -> withAccessibility(name, taskId, isCancelled) { it.swipe(args.optString("direction", "up")) }
                "system_navigation" -> withAccessibility(name, taskId, isCancelled) { it.performSystemAction(args.optString("action", "home")) }
                "save_memory" -> {
                    val explicitCorrection = com.syna.assistant.memory.MemoryConsolidationPolicy
                        .isExplicitCorrection(sourceUserText, args.optString("value"))
                    val saved = memory.saveFact(
                        args.optString("category", "general"),
                        args.optString("key"),
                        args.optString("value"),
                        args.optInt("importance", 5),
                        sourceType = if (explicitCorrection) "explicit_correction" else "assistant_extracted",
                        sourceRef = taskId.orEmpty(),
                        confidence = if (explicitCorrection) 0.95 else 0.65
                    )
                    JSONObject().put("ok", saved).put("saved", if (saved) args.optString("key") else "")
                        .put("error", if (saved) "" else "Memory not saved; check storage budget and ensure the item is a user-provided fact.")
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
            if (ok && !result.has("state")) result.put("state", "executed")
            else if (!result.has("state")) result.put("state", "failed")
            result
        } catch (e: Exception) {
            diagnostics?.recordThrowable("ToolExecution:$name", e, "ToolRegistry.execute")
            JSONObject()
                .put("ok", false)
                .put("state", "failed")
                .put("error", e.message ?: "Tool execution failed")
        }
    }

    private inline fun withAccessibility(
        action: String,
        taskId: String?,
        isCancelled: () -> Boolean = { false },
        block: (SynaAccessibilityService) -> JSONObject
    ): JSONObject {
        val svc = SynaAccessibilityService.instance
            ?: return JSONObject()
                .put("ok", false)
                .put("error", "Accessibility Service is not enabled. Ask user to enable 'SYNA 3.1 Device Control' in Accessibility Settings.")
        svc.beginAction()
        if (isCancelled()) {
            svc.interruptActiveAction()
            return JSONObject().put("ok", false).put("state", "cancelled")
                .put("error", "The request was stopped by the user.")
        }
        val started = System.nanoTime()
        val result = block(svc)
        val cancelled = isCancelled() || result.optString("state") == "cancelled"
        if (cancelled) {
            svc.interruptActiveAction()
            result.put("ok", false).put("accepted", false).put("verified", false).put("state", "cancelled")
                .put("error", result.optString("error", "The request was stopped by the user."))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val verified = result.optBoolean("verified", result.optBoolean("ok", false))
        val ok = result.optBoolean("ok", false) && verified
        diagnostics?.recordEvent(
            category = if (ok) "EVENT" else "ERROR",
            severity = if (ok) "INFO" else "ERROR",
            component = "Accessibility",
            eventType = action,
            message = result.optString("detail", result.optString("error", "Accessibility action completed")),
            metadata = JSONObject().put("latencyMs", elapsedMs).put("accepted", result.optBoolean("accepted", result.optBoolean("ok", false)))
                .put("verified", verified).put("package", result.optString("package", ""))
                .put("state", result.optString("state", "")).toString(),
            taskId = taskId.orEmpty(),
            outcome = if (ok) "success" else result.optString("state", "failed")
        )
        result.put("taskId", taskId ?: JSONObject.NULL).put("latencyMs", elapsedMs).put("verified", verified)
        return result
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
    fun requestTaskAuthorization(taskId: String, taskSummary: String, targetApp: String = ""): Boolean {
        if (approvalManager.hasActiveTask(taskId)) return true
        return approvalManager.requestTaskApprovalBlocking(taskSummary, taskId, targetApp = targetApp) != null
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
