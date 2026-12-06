package com.syna.assistant.bridge

import android.webkit.JavascriptInterface
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Debug
import android.webkit.WebView
import com.syna.assistant.brain.AIProviderRouter
import com.syna.assistant.brain.CognitiveBrain
import com.syna.assistant.control.PhoneController
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.diagnostics.UpdateHistoryManager
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RecommendationEngine
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.MemoryManager
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.security.ActionApprovalManager
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.voice.VoiceEngine
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Modular, secure native-to-JavaScript bridge for SYNA 3.1.
 * Never exposes plaintext API keys to JavaScript.
 */
class WebAppBridge(
    private val context: android.content.Context,
    private val settings: SettingsStore,
    private val privacy: PrivacyController,
    private val memoryManager: MemoryManager,
    private val brain: CognitiveBrain,
    private val router: AIProviderRouter,
    private val phone: PhoneController,
    private val voice: VoiceEngine,
    private val deviceIntelligence: DeviceIntelligence,
    private val routineEngine: RoutineEngine,
    private val recommendationEngine: RecommendationEngine,
    private val approvalManager: ActionApprovalManager,
    private val diagnostics: DiagnosticsManager,
    private val updateHistory: UpdateHistoryManager,
    private val scope: CoroutineScope,
    private val emitEvent: (String, String) -> Unit
) {
    // Track pending messages to prevent duplicates on retry
    private val pendingMessages = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun getSettings(): String = settings.toJson().toString()

    @JavascriptInterface
    fun saveSettings(jsonStr: String): String {
        return try {
            val obj = JSONObject(jsonStr)
            settings.updateFromJson(obj)
            JSONObject().put("ok", true).put("settings", settings.toJson()).toString()
        } catch (e: Exception) {
            diagnostics.recordThrowable("SettingsSave", e, "WebAppBridge.saveSettings")
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid JSON").toString()
        }
    }

    @JavascriptInterface
    fun getPrivacySettings(): String = privacy.toJson().toString()

    @JavascriptInterface
    fun savePrivacySettings(jsonStr: String): String {
        return try {
            val obj = JSONObject(jsonStr)
            privacy.updateFromJson(obj)
            JSONObject().put("ok", true).put("privacy", privacy.toJson()).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid privacy JSON").toString()
        }
    }

    @JavascriptInterface
    fun resetApplication(): String {
        return try {
            settings.resetAll()
            memoryManager.central.clearMessages()
            memoryManager.central.clearAllFacts()
            diagnostics.clearErrors()
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Reset failed").toString()
        }
    }

    @JavascriptInterface
    fun completeOnboarding(name: String): String {
        val clean = name.trim()
        if (clean.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "Please enter your name").toString()
        }
        settings.userName = clean
        settings.isOnboarded = true
        memoryManager.central.saveFact("profile", "user_name", clean, 10, pinned = true)
        return JSONObject().put("ok", true).put("userName", clean).toString()
    }

    @JavascriptInterface
    fun sendMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        // Use content hash as message ID (no timestamp) to prevent
        // rapid duplicate messages from being processed multiple times
        val msgId = clean.hashCode().toString()

        // Prevent duplicate processing of identical messages
        if (pendingMessages.putIfAbsent(msgId, true) != null) {
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val res = brain.processUserMessage(clean) { status ->
                    emitEvent("onBrainStatus", JSONObject.quote(status))
                }
                res.onSuccess { reply ->
                    // Validate reply before sending to UI
                    val safeReply = if (reply.isEmpty() || reply.equals("null", ignoreCase = true)) {
                        "SYNA could not generate a response. Please try again."
                    } else {
                        reply
                    }
                    emitEvent("onBrainReply", JSONObject.quote(safeReply))
                    voice.speak(safeReply)
                }.onFailure { err ->
                    val msg = err.message ?: "Brain error"
                    // User-friendly error mapping
                    val friendlyMsg = when {
                        msg.contains("API Key", ignoreCase = true) -> "Invalid or missing API key. Please check Settings."
                        msg.contains("quota", ignoreCase = true) || msg.contains("rate limit", ignoreCase = true) -> "Rate limit reached. Try again later or switch providers."
                        msg.contains("model", ignoreCase = true) -> "Model not available. Please select a valid model in Settings."
                        msg.contains("network", ignoreCase = true) || msg.contains("timeout", ignoreCase = true) -> "Network error. Please check your connection."
                        else -> "SYNA could not generate a response. Please try again."
                    }
                    emitEvent("onBrainError", JSONObject.quote(friendlyMsg))
                    voice.onCommandPipelineFailure(friendlyMsg)
                    diagnostics?.recordThrowable("WebAppBridge.sendMessage", err, "sendMessage")
                }
            } finally {
                // Clean up after a delay to allow retries of different messages
                mainHandler.postDelayed({ pendingMessages.remove(msgId) }, 3000)
            }
        }
    }

    @JavascriptInterface
    fun resolveActionApproval(approvalId: String, approved: Boolean): String {
        val ok = approvalManager.resolveApproval(approvalId, approved)
        return JSONObject().put("ok", ok).toString()
    }

    @JavascriptInterface
    fun getChatHistory(): String {
        val arr = JSONArray()
        for ((role, content) in memoryManager.central.getRecentMessages(50)) {
            arr.put(JSONObject().put("role", role).put("content", content))
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun getChatHistoryWithTimestamps(): String {
        val arr = JSONArray()
        for ((role, content, timestamp) in memoryManager.central.getRecentMessagesWithTimestamps(50)) {
            arr.put(JSONObject().put("role", role).put("content", content).put("timestamp", timestamp))
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun getModelSuggestions(provider: String): String {
        val arr = JSONArray()
        settings.getModelSuggestions(provider).forEach { arr.put(it) }
        return arr.toString()
    }

    @JavascriptInterface
    fun clearChat() {
        memoryManager.central.clearMessages()
    }

    @JavascriptInterface
    fun getMemories(query: String = ""): String = memoryManager.listFacts(query, 80).toString()

    @JavascriptInterface
    fun saveMemory(jsonStr: String): String {
        return try {
            val obj = JSONObject(jsonStr)
            memoryManager.saveOrUpdateFact(
                category = obj.optString("category", "general"),
                key = obj.optString("key"),
                value = obj.optString("value"),
                importance = obj.optInt("importance", 5),
                pinned = obj.optBoolean("pinned", false)
            ).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid memory payload").toString()
        }
    }

    @JavascriptInterface
    fun deleteMemory(key: String): String = memoryManager.deleteFact(key).toString()

    @JavascriptInterface
    fun exportMemories(): String = memoryManager.exportJson()

    @JavascriptInterface
    fun importMemories(rawJson: String): String = memoryManager.importJson(rawJson).toString()

    @JavascriptInterface
    fun syncCloudMemory() {
        scope.launch(Dispatchers.IO) {
            val res = memoryManager.syncCloud()
            val payload = if (res.isSuccess) {
                JSONObject().put("ok", true).put("message", res.getOrNull())
            } else {
                JSONObject().put("ok", false).put("error", res.exceptionOrNull()?.message ?: "Sync failed")
            }
            emitEvent("onMemorySync", payload.toString())
        }
    }

    @JavascriptInterface
    fun startVoice() = voice.startListening()

    @JavascriptInterface
    fun stopVoice() = voice.stopListening()

    @JavascriptInterface
    fun stopSpeaking() = voice.stopSpeaking()

    @JavascriptInterface
    fun startWakeWord() = voice.startWakeWordDetection()

    @JavascriptInterface
    fun stopWakeWord() = voice.stopWakeWordDetection()

    @JavascriptInterface
    fun isWakeWordActive(): Boolean = voice.isWakeWordActive()

    fun isWakeWordEnabled(): Boolean = settings.wakeWordEnabled

    @JavascriptInterface
    fun getSystemStatus(): String {
        return deviceIntelligence.getSnapshot()
            .put("accessibilityEnabled", SynaAccessibilityService.isEnabled())
            .put("notificationAccessGranted", SynaNotificationListener.isPermissionGranted(context))
            .put("aiStatus", router.getStatusJson())
            .toString()
    }

    @JavascriptInterface
    fun getDeviceIntelligence(): String = deviceIntelligence.getSnapshot().toString()

    @JavascriptInterface
    fun getNotificationsSummary(): String = deviceIntelligence.notifications.getSummaryJson().toString()

    @JavascriptInterface
    fun clearNotificationsHistory(): String {
        deviceIntelligence.notifications.clearHistory()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun getRecommendations(): String = recommendationEngine.generateRecommendations().toString()

    @JavascriptInterface
    fun getRoutines(): String = routineEngine.getRoutineContextSummary().toString()

    @JavascriptInterface
    fun addRoutine(title: String, time: String, actionHint: String): String {
        if (title.isBlank() || time.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Title and time are required").toString()
        }
        val item = routineEngine.addRoutine(title, time, actionHint)
        return JSONObject().put("ok", true).put("routine", item).toString()
    }

    @JavascriptInterface
    fun removeRoutine(id: String): String {
        val ok = routineEngine.removeRoutine(id)
        return JSONObject().put("ok", ok).toString()
    }

    @JavascriptInterface
    fun getDiagnostics(): String = diagnostics.getErrorsJson().toString()

    @JavascriptInterface
    fun getAllDiagnostics(): String = diagnostics.getAllJson().toString()

    @JavascriptInterface
    fun getPerformanceDiagnostics(): String = diagnostics.getPerformanceJson().toString()

    @JavascriptInterface
    fun getDiagnosticEvents(): String = diagnostics.getEventsJson().toString()

    @JavascriptInterface
    fun getUpdateHistory(): String = updateHistory.snapshot().toString()

    @JavascriptInterface
    fun getDiagnosticsOverview(): String = runCatching {
        val app = context.applicationContext as com.syna.assistant.SynaApplication
        val runtime = Runtime.getRuntime()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        val networkStatus = when {
            network == null -> "OFFLINE"
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true -> "ONLINE"
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true -> "UNVERIFIED"
            else -> "OFFLINE"
        }
        val update = updateHistory.snapshot()
        val webViewVersion = runCatching { WebView.getCurrentWebViewPackage()?.versionName }.getOrNull()
        JSONObject().apply {
            put("application", JSONObject().put("name", "SYNA").put("package", context.packageName)
                .put("version", update.optString("version")).put("versionCode", update.optLong("versionCode"))
                .put("buildType", if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) "debug" else "release")
                .put("buildTimestamp", "UNKNOWN").put("installationTime", update.optLong("installationTime"))
                .put("lastSuccessfulUpdateDetection", update.optLong("lastDetectedUpdate"))
                .put("previousVersion", update.optString("previousVersion", "not recorded")))
            put("device", JSONObject().put("androidVersion", Build.VERSION.RELEASE ?: "unknown")
                .put("apiLevel", Build.VERSION.SDK_INT).put("model", Build.MODEL ?: "unknown"))
            put("runtime", JSONObject().put("processAlive", true)
                .put("uptimeMs", (System.currentTimeMillis() - app.processStartedAtMs).coerceAtLeast(0L))
                .put("heapUsedBytes", runtime.totalMemory() - runtime.freeMemory())
                .put("heapAllocatedBytes", runtime.totalMemory()).put("heapMaxBytes", runtime.maxMemory())
                .put("nativeHeapBytes", Debug.getNativeHeapAllocatedSize()).put("cpuMetrics", "UNKNOWN"))
            put("foreground", voice.isHostForeground())
            put("voice", voice.getDiagnosticsSnapshot())
            val accessibilityRecords = diagnostics.getAllJson()
            var accessibilityActions = 0
            var accessibilitySuccess = 0
            var accessibilityFailure = 0
            var staleWindowDetections = 0
            var missingNodeErrors = 0
            var lastSuccessfulAction = ""
            var lastAccessibilityFailure = ""
            for (i in 0 until accessibilityRecords.length()) {
                val record = accessibilityRecords.optJSONObject(i) ?: continue
                if (record.optString("component") != "Accessibility") continue
                accessibilityActions++
                if (record.optString("outcome") == "success") {
                    accessibilitySuccess++
                    if (lastSuccessfulAction.isBlank()) lastSuccessfulAction = record.optString("eventType")
                } else {
                    accessibilityFailure++
                    if (lastAccessibilityFailure.isBlank()) lastAccessibilityFailure = record.optString("message")
                }
                val metadata = runCatching { JSONObject(record.optString("metadata", "{}")) }.getOrDefault(JSONObject())
                if (metadata.optString("state") in setOf("wrong_target", "window_unavailable", "stale_snapshot")) staleWindowDetections++
                if (record.optString("message").contains("element not found", ignoreCase = true)) missingNodeErrors++
            }
            put("accessibility", JSONObject().put("enabled", SynaAccessibilityService.isEnabled())
                .put("connected", SynaAccessibilityService.instance != null)
                .put("activePackage", SynaAccessibilityService.instance?.getActivePackage() ?: JSONObject.NULL)
                .put("expectedTargetPackage", SynaAccessibilityService.instance?.getExpectedPackage() ?: JSONObject.NULL)
                .put("activeTaskScopes", approvalManager.activeTaskScopesJson())
                .put("retainedActionCount", accessibilityActions).put("retainedSuccessCount", accessibilitySuccess)
                .put("retainedFailureCount", accessibilityFailure).put("staleWindowDetections", staleWindowDetections)
                .put("missingNodeErrors", missingNodeErrors).put("lastSuccessfulAction", lastSuccessfulAction)
                .put("lastFailureReason", lastAccessibilityFailure))
            put("network", networkStatus)
            val providerStatus = router.getStatusJson().put("metrics", diagnostics.getPerformanceSummaryJson())
            put("providers", providerStatus)
            put("updateHistory", update)
            put("memory", memoryManager.central.getDiagnosticsSnapshot())
            put("webView", JSONObject().put("available", webViewVersion != null)
                .put("version", webViewVersion ?: "UNKNOWN").put("bridge", "PASS"))
            put("mainThreadResponsiveness", "NOT_MEASURED")
            put("backgroundTasks", "NOT_APPLICABLE")
        }
    }.getOrElse { error -> JSONObject().put("status", "FAIL").put("errorType", error.javaClass.simpleName) }.toString()

    /**
     * Record a JavaScript error / unhandled rejection in native diagnostics.
     * Values are truncated and sanitized by DiagnosticsManager before storage.
     */
    @JavascriptInterface
    fun logJsError(type: String, message: String, stack: String) {
        runCatching {
            diagnostics.recordError(
                type = "JS:${type.take(40).ifBlank { "Error" }}",
                message = message.take(500).ifBlank { "Unknown JavaScript error" },
                source = "WebView",
                stackTrace = stack.take(2500)
            )
        }
    }

    @JavascriptInterface
    fun clearDiagnostics(): String {
        diagnostics.clearErrors()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun clearDiagnosticRecords(idsJson: String): String {
        return try {
            val ids = JSONArray(idsJson)
            val selected = (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotBlank) }.toSet()
            diagnostics.clearRecords(selected)
            JSONObject().put("ok", true).put("cleared", selected.size).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid record selection").toString()
        }
    }

    @JavascriptInterface
    fun openAccessibilitySettings() {
        phone.openSettingsPanel("accessibility")
    }

    @JavascriptInterface
    fun openNotificationAccessSettings() {
        SynaNotificationListener.openNotificationAccessSettings(context)
    }
}
