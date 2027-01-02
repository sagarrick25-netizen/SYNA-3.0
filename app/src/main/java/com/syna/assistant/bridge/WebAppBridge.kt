package com.syna.assistant.bridge

import android.webkit.JavascriptInterface
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Debug
import android.webkit.WebView
import com.syna.assistant.brain.AIProviderRouter
import com.syna.assistant.brain.CognitiveBrain
import com.syna.assistant.brain.GreetingFastPath
import com.syna.assistant.control.PhoneController
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.diagnostics.RequestLatencyTrace
import com.syna.assistant.diagnostics.UpdateHistoryManager
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RecommendationEngine
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.MemoryManager
import com.syna.assistant.memory.MemoryLifecyclePolicy
import com.syna.assistant.memory.MemoryBackupManager
import com.syna.assistant.memory.MemoryStoragePolicy
import com.syna.assistant.memory.AutomaticMemoryRetriever
import com.syna.assistant.memory.SensitiveStorageDetector
import com.syna.assistant.memory.PrivateStorageRequest
import com.syna.assistant.memory.PrivateSecretRedactor
import com.syna.assistant.memory.UnifiedLearningEngine
import com.syna.assistant.memory.PrivateModeManager
import com.syna.assistant.memory.CloudAccountManager
import com.syna.assistant.memory.CloudArchiveService
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.security.ActionApprovalManager
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.voice.StreamingSpeechBuffer
import com.syna.assistant.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Modular, secure native-to-JavaScript bridge for SYNA 3.2.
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
    private val emitEvent: (String, String) -> Unit,
    private val onImportProviderConfig: () -> Unit = {},
    private val onRefreshProviderCatalog: () -> Unit = {},
    private val privateMode: PrivateModeManager? = null,
    private val onRequestPrivateMode: () -> Unit = {},
    private val onRequestWorkingDatasetImport: () -> Unit = {},
    private val onRequestBackupExport: (CharArray?, String) -> Unit = { _, _ -> },
    private val onRequestBackupImport: (CharArray?, String) -> Unit = { _, _ -> },
    private val onRequestCloudAuthorization: (String, Int) -> Unit = { _, _ -> },
    private val onRequestGoogleAuthorization: (String, Int, String) -> Unit = { _, _, _ -> },
    private val googleServices: com.syna.assistant.google.GoogleServices? = null
) {
    private val google: com.syna.assistant.google.GoogleServices by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        googleServices ?: com.syna.assistant.google.GoogleServices(context, settings, diagnostics)
    }
    private val activeRequests = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val voiceRequestIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val backgroundAutomationRequests = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val requestStates = RequestCancellationRegistry()
    private val recentRequestQueries = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val activeLatencyTraces = java.util.concurrent.ConcurrentHashMap<String, RequestLatencyTrace>()
    private val firstVisibleMsByRequest = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val backupManager = MemoryBackupManager(context, memoryManager.central)
    private val cloudAccounts = CloudAccountManager(context, settings.secureStorage)
    private val cloudArchiveService by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CloudArchiveService(cloudAccounts, cacheStore = memoryManager.central)
    }
    private val automaticRetriever by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AutomaticMemoryRetriever(
            memory = memoryManager.central,
            diagnostics = diagnostics,
            driveSearchDetailed = { query, requestId ->
                cloudArchiveService.searchDriveArchivesDetailed(
                    query = query,
                    requestId = requestId,
                    isCancelled = { requestId.isNotBlank() && requestStates.isCancelled(requestId) }
                )
            }
        )
    }
    @Volatile private var pendingRestorePreview: MemoryBackupManager.Preview? = null
    @Volatile private var pendingRestoreTargetScope: String = com.syna.assistant.memory.DataExportPolicy.PERSONAL
    @Volatile private var pendingDatasetOptions: JSONObject = JSONObject()

    @JavascriptInterface
    fun getSettings(): String = settings.toJson().toString()

    @JavascriptInterface
    fun requestProviderConfigImport(): String = runCatching {
        onImportProviderConfig()
        JSONObject().put("ok", true).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Could not open the configuration picker.").toString() }

    @JavascriptInterface
    fun refreshProviderCatalog(): String = runCatching {
        onRefreshProviderCatalog()
        JSONObject().put("ok", true).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Catalog refresh could not start.").toString() }

    /** Non-secret import/lock/provider status for the Settings panel. */
    @JavascriptInterface
    fun getProviderConfigStatus(): String =
        settings.providerConfigurationStatus().toString()

    /** Unlock the picker (credentials are kept until a replacement succeeds). */
    @JavascriptInterface
    fun unlockProviderConfig(): String = runCatching {
        settings.unlockProviderConfiguration()
        JSONObject().put("ok", true).put("status", settings.providerConfigurationStatus()).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Unlock failed").toString() }

    /** Remove imported provider credentials (UI must confirm first). */
    @JavascriptInterface
    fun removeProviderConfig(): String = runCatching {
        settings.removeProviderConfiguration()
        JSONObject().put("ok", true).put("status", settings.providerConfigurationStatus()).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Remove failed").toString() }

    @JavascriptInterface
    fun copyDiagnosticText(text: String): String = runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SYNA diagnostics", text))
        JSONObject().put("ok", true).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Clipboard unavailable").toString() }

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

    private val resetGate = SafeResetGate()

    @JavascriptInterface
    fun resetApplication(confirmation: String?): String {
        return when (resetGate.begin(confirmation)) {
            SafeResetGate.BeginResult.INVALID_CONFIRMATION ->
                JSONObject().put("ok", false).put("error", "Reset cancelled: type RESET exactly to confirm.").toString()
            SafeResetGate.BeginResult.ALREADY_COMPLETED ->
                JSONObject().put("ok", false).put("error", "Reset has already been completed on this device.").toString()
            SafeResetGate.BeginResult.IN_PROGRESS ->
                JSONObject().put("ok", false).put("error", "Reset is already in progress.").toString()
            SafeResetGate.BeginResult.STARTED -> {
                try {
                    // Local-only destructive reset. Remote Google Drive/pCloud archives
                    // and all original cloud files are intentionally left untouched.
                    settings.resetAll()
                    memoryManager.central.clearAllLocalData()
                    memoryManager.central.clearMessages()
                    memoryManager.central.clearAllFacts()
                    privateMode?.clearAll()
                    runCatching { cloudAccounts.cancelAuthorization() }
                    runCatching { google.clearAll() }
                    SynaNotificationListener.intelligence?.clearHistory()
                    diagnostics.clearErrors()
                    resetGate.finish(true)
                    JSONObject().put("ok", true).toString()
                } catch (e: Exception) {
                    resetGate.finish(false)
                    JSONObject().put("ok", false).put("error", e.message ?: "Reset failed").toString()
                }
            }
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
    fun sendMessage(text: String): String = submitMessage(text, java.util.UUID.randomUUID().toString(), false)

    @JavascriptInterface
    fun sendVoiceMessage(text: String, requestId: String): String =
        submitMessage(text, requestId.take(80).ifBlank { java.util.UUID.randomUUID().toString() }, true)

    /**
     * Accepts only a sanitized request id and bounded monotonic DOM update duration.
     * No user text, response text or DOM content can enter diagnostics through this API.
     */
    @JavascriptInterface
    fun reportUiRenderTiming(requestId: String, durationMs: Double): String {
        val safeId = requestId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
        val safeMs = durationMs.takeIf { it.isFinite() && it >= 0.0 }
            ?.coerceAtMost(60_000.0)?.toLong()
            ?: return JSONObject().put("ok", false).toString()
        diagnostics.recordEvent(
            category = "PERFORMANCE",
            severity = "INFO",
            component = "RequestLatency",
            eventType = "UiRenderTiming",
            message = "DOM response update measured with monotonic client timer",
            metadata = JSONObject().put("uiRenderMs", safeMs).toString(),
            sessionId = safeId,
            correlationId = safeId,
            outcome = "rendered"
        )
        return JSONObject().put("ok", true).toString()
    }

    private fun submitMessage(text: String, requestId: String, isVoice: Boolean): String {
        val clean = text.trim()
        if (clean.isEmpty()) {
            if (isVoice) voice.releaseVoiceRequest(requestId)
            return ""
        }
        // Request identity, not message text, is the deduplication key. Two
        // legitimate identical utterances ("yes", "yes") must both run.
        // A rejected id (cancelled/completed tombstone) must not release another
        // request's voice gate that may still be active or speaking.
        if (!requestStates.register(requestId)) {
            return ""
        }
        val requestEnteredNanos = System.nanoTime()
        if (isVoice) voiceRequestIds.add(requestId)
        val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val latencyTrace = RequestLatencyTrace(requestId, diagnostics)
            activeLatencyTraces[requestId] = latencyTrace
            latencyTrace.recordFlag("voiceRequest", isVoice)
            if (isVoice) latencyTrace.addDuration("voiceRequestMs", System.nanoTime() - requestEnteredNanos)
            var latencyOutcome = "completed"
            val streamPending = StringBuilder()
            var lastStreamEmit = System.nanoTime()
            var voiceSpeechRequested = false
            var speechBuffer: StreamingSpeechBuffer? = null
            var speechStreamToken = 0L
            var speechStreamStarted = false
            var speechStreamUnavailable = false
            var speechStreamingUsed = false
            var voiceTokenAllocatedNanos = 0L
            var voiceTtsTimingRecorded = false
            var firstVisibleRecorded = false
            fun recordVoiceTtsTiming(anchorNanos: Long) {
                if (!isVoice || voiceTtsTimingRecorded) return
                voiceTtsTimingRecorded = true
                latencyTrace.addDuration("voiceTtsMs", (System.nanoTime() - anchorNanos).coerceAtLeast(0L))
            }
            fun recordVoiceTtsDispatch() {
                recordVoiceTtsTiming(if (voiceTokenAllocatedNanos > 0L) voiceTokenAllocatedNanos else requestEnteredNanos)
            }
            fun flushStream() {
                if (streamPending.isEmpty()) return
                val delta = streamPending.toString()
                streamPending.setLength(0)
                val emittedNanos = System.nanoTime()
                lastStreamEmit = emittedNanos
                emitEvent("onBrainStream", JSONObject().put("requestId", requestId).put("type", "delta").put("text", delta).toString())
                if (!firstVisibleRecorded && delta.isNotBlank()) {
                    firstVisibleRecorded = true
                    val visibleElapsedNanos = emittedNanos - requestEnteredNanos
                    latencyTrace.addDuration("firstVisibleTextMs", visibleElapsedNanos)
                    if (isVoice) firstVisibleMsByRequest[requestId] = visibleElapsedNanos / 1_000_000L
                }
            }
            fun emitSpeechChunk(chunk: String) {
                if (chunk.isBlank() || speechStreamUnavailable) return
                if (!speechStreamStarted) {
                    if (speechStreamToken == 0L) {
                        val tokenStartedNanos = System.nanoTime()
                        speechStreamToken = voice.newSpeechStreamToken(requestId)
                        voiceTokenAllocatedNanos = tokenStartedNanos
                        if (isVoice) latencyTrace.addDuration("voiceTokenMs", tokenStartedNanos - requestEnteredNanos)
                    }
                    if (voice.beginSpeechStream(speechStreamToken, requestId, chunk)) {
                        speechStreamStarted = true
                        speechStreamingUsed = true
                        voiceSpeechRequested = true
                        recordVoiceTtsDispatch()
                    } else {
                        speechStreamUnavailable = true
                        speechStreamToken = 0L
                    }
                } else {
                    voice.appendSpeechStreamChunk(speechStreamToken, chunk)
                }
            }
            fun resetSpeechStreaming() {
                speechBuffer?.reset()
                if (speechStreamStarted && speechStreamToken > 0L) voice.resetSpeechStream(speechStreamToken)
                speechStreamStarted = false
                speechStreamToken = 0L
                speechStreamUnavailable = false
            }
            fun abortSpeechStreaming() {
                if (speechStreamStarted && speechStreamToken > 0L) voice.abortSpeechStream(speechStreamToken)
                speechStreamStarted = false
                speechStreamToken = 0L
                speechStreamUnavailable = true
                speechBuffer?.reset()
            }
            try {
                // /private ... commands are always handled locally. They are never sent
                // to an AI provider or written to Normal Mode chat/memory, even when locked.
                val command = com.syna.assistant.memory.PrivateCommandParser.parse(clean)
                if (command != null) {
                    val manager = privateMode
                    if (manager == null) {
                        emitEvent("onBrainReply", JSONObject().put("requestId", requestId)
                            .put("reply", "Private Mode is unavailable in this build. Nothing was sent to an AI provider.").toString())
                        return@launch
                    }
                    if (!manager.isActive()) {
                        val expired = manager.consumeExpiredSession()
                        if (command is com.syna.assistant.memory.PrivateCommand.Status) onRequestPrivateMode()
                        val reply = if (expired) {
                            "Private Mode expired after 12 hours and its chat context was cleared. Nothing was sent to an AI provider. Unlock Private Mode again before retrying."
                        } else if (command is com.syna.assistant.memory.PrivateCommand.Status) {
                            "Private Mode is locked. Complete device authentication to unlock the encrypted vault."
                        } else {
                            "Private Mode is locked. Nothing was stored, searched or sent to an AI provider. Unlock Private Mode and retry."
                        }
                        if (expired) emitEvent("onPrivateModeChanged", manager.privateStatus().put("error", "Private Mode session expired after 12 hours and its chat context was cleared.").toString())
                        emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply).toString())
                        return@launch
                    }
                    manager.appendPrivateChat("user", clean)
                    val reply = handlePrivateCommand(command)
                    manager.appendPrivateChat("assistant", reply)
                    currentCoroutineContext().ensureActive()
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply).put("privateMode", true).toString())
                    return@launch
                }
                val privateActive = privateMode?.isActive() == true
                if (!privateActive && privateMode?.consumeExpiredSession() == true) {
                    // Never fall through to Normal Mode after a private session expires.
                    emitEvent("onPrivateModeChanged", (privateMode?.privateStatus() ?: JSONObject().put("active", false))
                        .put("error", "Private Mode session expired after 12 hours and its chat context was cleared.").toString())
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId)
                        .put("reply", "Private Mode expired after 12 hours. Your message was not stored or sent to an AI provider. Unlock Private Mode and send it again.").toString())
                    return@launch
                }
                // Sensitive storage requests are handled entirely on-device before any LLM route.
                val sensitiveRequest = SensitiveStorageDetector.detect(clean)
                if (sensitiveRequest != null) {
                    val appendToPrivateSession = privateActive && privateMode?.isActive() == true
                    if (appendToPrivateSession) {
                        privateMode?.appendPrivateChat("user", SensitiveStorageDetector.safePlaceholder(sensitiveRequest))
                    }
                    val reply = if (sensitiveRequest.storeRequested) {
                        storeSensitivePrivate(sensitiveRequest)
                    } else {
                        "I detected secret-like content in that message, so I did not send it to any AI provider or save it to Normal Mode. If you want it stored encrypted in Private Mode, explicitly ask me to store it privately."
                    }
                    if (appendToPrivateSession) privateMode?.appendPrivateChat("assistant", reply)
                    currentCoroutineContext().ensureActive()
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply)
                        .put("privateMode", appendToPrivateSession).toString())
                    return@launch
                }
                if (privateActive) {
                    val manager = privateMode!!
                    val privateHistory = manager.privateChatHistory(12)
                    val archiveContext = buildPrivateArchiveContext(clean, manager)
                    manager.appendPrivateChat("user", clean)
                    val privateStartedNanos = System.nanoTime()
                    var privateFirstDeltaRecorded = false
                    val privateResult = brain.processPrivateUserMessage(
                        userText = clean,
                        privateHistory = privateHistory,
                        privateArchiveContext = archiveContext,
                        onStatus = { status ->
                            emitEvent("onBrainStatus", JSONObject().put("requestId", requestId).put("status", status).toString())
                        },
                        requestId = requestId,
                        onTextDelta = { delta ->
                            if (!privateFirstDeltaRecorded) {
                                privateFirstDeltaRecorded = true
                                latencyTrace.addDuration("firstTokenMs", System.nanoTime() - privateStartedNanos)
                            }
                            streamPending.append(delta)
                            if (System.nanoTime() - lastStreamEmit >= 40_000_000L) flushStream()
                        },
                        onStreamReset = {
                            flushStream()
                            emitEvent("onBrainStream", JSONObject().put("requestId", requestId).put("type", "reset").toString())
                        },
                        latencyTrace = latencyTrace
                    )
                    latencyTrace.addDuration("fullGenerationMs", System.nanoTime() - privateStartedNanos)
                    currentCoroutineContext().ensureActive()
                    if (requestStates.isCancelled(requestId)) throw CancellationException("Request cancelled")
                    privateResult.onSuccess { reply ->
                        flushStream()
                        val safeReply = if (reply.isBlank() || reply.equals("null", true))
                            "SYNA could not generate a private reply. Please try again." else reply
                        if (privateMode?.isActive() == true) manager.appendPrivateChat("assistant", safeReply)
                        emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", safeReply).put("privateMode", true).toString())
                    }.onFailure { error ->
                        flushStream()
                        if (requestStates.isCancelled(requestId) || isCancellation(error)) {
                            latencyOutcome = "cancelled"
                            diagnostics.recordEvent(
                                "EVENT", "INFO", "WebAppBridge", "RequestCancelled",
                                "Cancelled private request produced no reply or error bubble",
                                sessionId = requestId, correlationId = requestId, outcome = "cancelled"
                            )
                        } else {
                            latencyOutcome = "failed"
                            val friendly = userFacingProviderError(error)
                            if (archiveContext.isNotBlank() && privateMode?.isActive() == true) {
                                val localReply = "The AI provider is unavailable right now ($friendly). Private Mode stayed local; matching non-secret private archive excerpts:\n$archiveContext"
                                manager.appendPrivateChat("assistant", localReply)
                                emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", localReply).put("privateMode", true).toString())
                            } else {
                                val message = "Private Mode could not complete the AI conversation. $friendly Nothing was added to Normal Mode."
                                emitEvent("onBrainError", JSONObject().put("requestId", requestId).put("message", message).toString())
                            }
                            recordRequestFailure(error, requestId)
                        }
                    }
                    // Keep private answers on screen only; do not read personal vault content aloud.
                    return@launch
                }
                // Instant local greeting fast path: placed after /private, expiry,
                // sensitive storage and Private Mode branches so those behaviors stay
                // untouched. Simple social phrases never run memory retrieval, Drive
                // lookup, indexing, learning or a provider call.
                val greetingStartedNanos = System.nanoTime()
                val greetingKind = GreetingFastPath.match(clean)
                latencyTrace.addDuration("intentClassificationMs", System.nanoTime() - greetingStartedNanos)
                if (greetingKind != null) {
                    latencyTrace.recordFlag("greetingFastPath", true)
                    val reply = GreetingFastPath.reply(greetingKind, settings.userName)
                    brain.clearPendingWeather(requestId)
                    memoryManager.central.appendMessage("user", clean)
                    memoryManager.central.appendMessage("assistant", reply)
                    currentCoroutineContext().ensureActive()
                    if (requestStates.isCancelled(requestId)) throw CancellationException("Request cancelled")
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply).toString())
                    if (isVoice) {
                        recordVoiceTtsDispatch()
                        voice.speak(reply, requestId)
                        voiceSpeechRequested = true
                    } else voice.speak(reply)
                    return@launch
                }
                // Feedback query linkage is normal-chat-only; Private Mode, sensitive
                // storage and /private commands never place query text in normal memory.
                if (recentRequestQueries.size > 80) recentRequestQueries.clear()
                recentRequestQueries[requestId] = clean.take(2_000)
                val temporaryId = memoryManager.saveTemporaryRequest(clean, requestId)
                if (temporaryId != null) {
                    val reply = "I’ll keep that temporarily for ${memoryManager.temporaryMemoryTtlDays()} days. You can ask me about it before it expires."
                    memoryManager.central.appendMessage("user", clean)
                    memoryManager.central.appendMessage("assistant", reply)
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply).toString())
                    if (isVoice) {
                        recordVoiceTtsDispatch()
                        voice.speak(reply, requestId)
                        voiceSpeechRequested = true
                    } else voice.speak(reply)
                    return@launch
                }
                // Automatic retrieval cascade: local permanent memory -> local index/cache -> verified Drive fallback.
                val retrieved = try {
                    automaticRetriever.retrieve(clean, requestId, latencyTrace)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    diagnostics.recordEvent(
                        "EVENT", "WARNING", "WebAppBridge", "AutomaticRetrievalSkipped",
                        "Automatic memory retrieval failed; the answer continued without retrieved context",
                        metadata = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
                        sessionId = requestId, correlationId = requestId, outcome = "degraded"
                    )
                    AutomaticMemoryRetriever.Context(emptyList(), emptyList(), emptyList(), "")
                }
                currentCoroutineContext().ensureActive()
                if (requestStates.isCancelled(requestId)) throw CancellationException("Request cancelled")
                speechBuffer = StreamingSpeechBuffer()
                val normalStartedNanos = System.nanoTime()
                var normalFirstDeltaRecorded = false
                val result = brain.processUserMessage(clean, onStatus = { status ->
                    emitEvent("onBrainStatus", JSONObject().put("requestId", requestId).put("status", status).toString())
                }, requestId = requestId, onRequestPolicy = { continueWhileBackgrounded ->
                    if (continueWhileBackgrounded) backgroundAutomationRequests.add(requestId)
                }, onTextDelta = { delta ->
                    if (!normalFirstDeltaRecorded) {
                        normalFirstDeltaRecorded = true
                        latencyTrace.addDuration("firstTokenMs", System.nanoTime() - normalStartedNanos)
                    }
                    streamPending.append(delta)
                    if (System.nanoTime() - lastStreamEmit >= 40_000_000L) flushStream()
                    val chunks = speechBuffer?.append(delta).orEmpty()
                    // Ensure the first safe speech chunk is already visible on
                    // screen before TTS dispatch begins.
                    if (chunks.isNotEmpty()) flushStream()
                    for (chunk in chunks) emitSpeechChunk(chunk)
                }, onStreamReset = {
                    flushStream()
                    emitEvent("onBrainStream", JSONObject().put("requestId", requestId).put("type", "reset").toString())
                    resetSpeechStreaming()
                }, retrievedContext = retrieved.promptContext, latencyTrace = latencyTrace)
                latencyTrace.addDuration("fullGenerationMs", System.nanoTime() - normalStartedNanos)
                currentCoroutineContext().ensureActive()
                if (requestStates.isCancelled(requestId)) throw CancellationException("Request cancelled")
                result.onSuccess { reply ->
                    flushStream()
                    val safeReply = if (reply.isBlank() || reply.equals("null", true))
                        "SYNA could not generate a response. Please try again." else reply
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", safeReply).toString())
                    if (speechStreamStarted && speechStreamToken > 0L) {
                        val tail = speechBuffer?.finish(safeReply).orEmpty()
                        voice.finishSpeechStream(speechStreamToken, tail)
                        voiceSpeechRequested = true
                    } else {
                        speechBuffer?.reset()
                        if (!speechStreamUnavailable) {
                            if (isVoice) {
                                recordVoiceTtsDispatch()
                                voice.speak(safeReply, requestId)
                                voiceSpeechRequested = true
                            } else voice.speak(safeReply)
                        }
                    }
                    val route = brain.consumeSuccessfulRoute(requestId)
                    // User facts and provider responses enter one attributed, review-only
                    // pipeline after the visible answer; no generated claim is auto-approved.
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            val intake = memoryManager.learnConversation(clean, safeReply, requestId,
                                route?.first ?: "local_or_unknown", route?.second ?: "not_available")
                            if (intake.candidates > 0) diagnostics.recordEvent(
                                "EVENT", "INFO", "UnifiedLearningEngine", "LearningCandidatesQueued",
                                "Attributed learning candidates were added for review",
                                metadata = JSONObject().put("candidateCount", intake.candidates).put("permanentRecords", intake.permanentRecords).put("skipped", intake.skipped).toString(),
                                sessionId = requestId, correlationId = requestId
                            )
                            val storage = memoryManager.central.getStorageSnapshot()
                            if (storage.optDouble("utilizationPercent", 0.0) >= 90.0) {
                                memoryManager.central.cleanupLowValueRecords(20)
                            }
                        }.onFailure { error ->
                            diagnostics.recordError(
                                "MemoryConsolidationFailed",
                                "Background memory consolidation failed (${error.javaClass.simpleName}).",
                                "WebAppBridge", category = "WARNING", severity = "WARNING",
                                sessionId = requestId, correlationId = requestId
                            )
                        }
                    }
                }.onFailure { error ->
                    flushStream()
                    abortSpeechStreaming()
                    if (requestStates.isCancelled(requestId) || isCancellation(error)) {
                        latencyOutcome = "cancelled"
                        if (isVoice) voice.cancelRequest(requestId)
                        diagnostics.recordEvent(
                            "EVENT", "INFO", "WebAppBridge", "RequestCancelled",
                            "Cancelled request produced no reply or error bubble",
                            sessionId = requestId, correlationId = requestId, outcome = "cancelled"
                        )
                    } else {
                        latencyOutcome = "failed"
                        val friendly = userFacingProviderError(error)
                        emitEvent("onBrainError", JSONObject().put("requestId", requestId).put("message", friendly).toString())
                        if (isVoice) voice.onCommandPipelineFailure(friendly, requestId)
                        recordRequestFailure(error, requestId)
                    }
                }
            } catch (cancelled: CancellationException) {
                latencyOutcome = "cancelled"
                abortSpeechStreaming()
                if (isVoice) voice.cancelRequest(requestId)
                throw cancelled
            } catch (error: Throwable) {
                flushStream()
                abortSpeechStreaming()
                latencyOutcome = "failed"
                if (!requestStates.isCancelled(requestId) && !isCancellation(error)) {
                    val friendly = userFacingProviderError(error)
                    emitEvent("onBrainError", JSONObject().put("requestId", requestId).put("message", friendly).toString())
                    if (isVoice) voice.onCommandPipelineFailure(friendly, requestId)
                    recordRequestFailure(error, requestId)
                }
            } finally {
                latencyTrace.recordFlag("streamingSpeech", speechStreamingUsed)
                router.clearCancellation(requestId)
                requestStates.finish(requestId)
                activeRequests.remove(requestId)
                voiceRequestIds.remove(requestId)
                backgroundAutomationRequests.remove(requestId)
                if (isVoice) {
                    // Private Mode (and other silent exits) never start TTS. Release the
                    // request gate explicitly so the next voice turn is not rejected with
                    // "Another voice request is already processing".
                    if (voiceSpeechRequested) voice.onRequestPipelineFinished(requestId)
                    else voice.releaseVoiceRequest(requestId)
                    latencyTrace.addDuration("voiceReleaseMs", (System.nanoTime() - requestEnteredNanos).coerceAtLeast(0L))
                }
                latencyTrace.finish(latencyOutcome)
                activeLatencyTraces.remove(requestId)
                if (!voiceSpeechRequested) firstVisibleMsByRequest.remove(requestId)
            }
        }
        activeRequests[requestId] = job
        job.start()
        return requestId
    }

    init {
        voice.onFirstAudio = { requestId, elapsedNanos ->
            if (requestId.isNotBlank() && elapsedNanos > 0L) {
                val ms = elapsedNanos / 1_000_000L
                val trace = activeLatencyTraces[requestId]
                trace?.addDuration("firstAudioMs", elapsedNanos)
                val visibleFromMap = firstVisibleMsByRequest.remove(requestId)
                val visibleFromTrace = trace?.snapshot()?.optLong("firstVisibleTextMs", -1L)?.takeIf { it >= 0 }
                // The trace usually finishes before asynchronous TTS starts, so
                // retain the visible latency independently until first audio.
                val visibleMs = visibleFromTrace ?: visibleFromMap
                if (firstVisibleMsByRequest.size > 64) firstVisibleMsByRequest.clear()
                diagnostics.recordEvent(
                    category = "PERFORMANCE", severity = "INFO", component = "WebAppBridge",
                    eventType = "FirstAudioLatency",
                    message = "First audible audio latency recorded separately from first visible text",
                    metadata = JSONObject()
                        .put("firstAudioMs", ms)
                        .put("firstVisibleTextMs", visibleMs ?: JSONObject.NULL)
                        .put("streamingSpeech", voice.hasActiveSpeechStream())
                        .toString(),
                    sessionId = requestId, correlationId = requestId, outcome = "measured"
                )
            }
        }
    }

    private fun isCancellation(error: Throwable): Boolean =
        error is CancellationException ||
            (error as? AIProviderRouter.ProviderException)?.kind == AIProviderRouter.ErrorKind.CANCELLED

    /** Builds bounded, non-secret private archive excerpts for session AI context. */
    private fun buildPrivateArchiveContext(text: String, manager: PrivateModeManager): String {
        if (!manager.isActive()) return ""
        val matches = runCatching { manager.retrievePrivate(text, 4) }.getOrNull() ?: return ""
        val lines = mutableListOf<String>()
        for (i in 0 until matches.length()) {
            val row = matches.optJSONObject(i) ?: continue
            val content = row.optString("text")
            if (content.isBlank() || MemoryStoragePolicy.appearsToContainSecret(content)) continue
            val redacted = PrivateSecretRedactor.redact(content)
            // Never forward a record that contained secret-shaped material, even as a placeholder.
            if (redacted != content) continue
            val safe = redacted.replace(Regex("\\s+"), " ").trim().take(600)
            if (safe.isNotBlank()) {
                val wrapped = com.syna.assistant.memory.ExternalContentBoundary.wrapUntrusted(
                    "private_archive", row.optLong("createdAt", System.currentTimeMillis()), safe, 650
                ).first
                lines += "• $wrapped"
            }
            if (lines.size >= 3) break
        }
        return lines.joinToString("\n")
    }

    /** Local-only sensitive request storage into the Keystore-encrypted Private archive. */
    private suspend fun storeSensitivePrivate(request: PrivateStorageRequest): String {
        val manager = privateMode
            ?: return "Private Mode archive is unavailable, so nothing was stored or sent to an AI provider."
        if (request.content.isBlank() || request.content.length > 32_000) {
            return "That private item could not be stored because its extracted content is empty or too long. Nothing was sent to an AI provider."
        }
        val id = manager.rememberSensitivePrivate(request.content)
            ?: return "Encrypted private storage is unavailable right now. Nothing was sent to an AI provider."
        if (!manager.verifyPrivateRecord(id, request.content)) {
            return "Encrypted private storage verification failed, so the item was not confirmed or sent to an AI provider."
        }
        val record = manager.pendingEncryptedArchive(id)
        if (record != null) {
            val remote = try {
                if (cloudAccounts.pcloudToken() == null) null
                else runCatching {
                    withContext(Dispatchers.IO) { CloudArchiveService(cloudAccounts).archivePrivate(record, cloudAccounts) }
                }.getOrNull()
            } finally { record.ciphertext.fill(0) }
            if (!remote.isNullOrBlank() && manager.markPrivateArchiveUploaded(id, remote, record.ciphertextSha256)) {
                return "Stored privately: encrypted with Android Keystore, local encrypted readback verified, and the encrypted archive was uploaded to pCloud with SHA-256 verification. Record ID: $id. I will not repeat the secret here, and it was not added to Normal Mode memory or sent to an AI provider."
            }
        }
        return "Stored privately: encrypted with Android Keystore and local encrypted readback verified. Record ID: $id. pCloud is not connected or the encrypted upload could not be verified, so the encrypted local copy was retained. I will not repeat the secret here, and it was not added to Normal Mode memory or sent to an AI provider."
    }

    private suspend fun handlePrivateCommand(command: com.syna.assistant.memory.PrivateCommand): String {
        return when (command) {
            is com.syna.assistant.memory.PrivateCommand.Status -> {
                val status = privateMode?.privateStatus() ?: JSONObject().put("active", false)
                "Private Mode is active and encrypted on this device. Session expires at ${status.optString("expiresAtUtc", "unknown")} UTC. " +
                    "${status.optLong("pendingEncryptedArchives")} encrypted local item(s) awaiting verified pCloud upload · " +
                    "${status.optLong("verifiedRemoteArchives")} verified remote item(s)."
            }
            is com.syna.assistant.memory.PrivateCommand.Store -> {
                if (command.content.isBlank()) "Usage: /private store <content>"
                else storePrivateNote(command.content).second
            }
            is com.syna.assistant.memory.PrivateCommand.Find -> {
                if (command.query.isBlank()) "Usage: /private find <query>"
                else {
                    val matches = findPrivateRecords(command.query)
                    if (matches.length() == 0) "I could not find a matching private note in the encrypted archive. Nothing was sent to an AI provider."
                    else buildString {
                        append("Found ${matches.length()} private record(s):")
                        for (i in 0 until matches.length()) {
                            val row = matches.optJSONObject(i) ?: continue
                            val preview = row.optString("text").replace(Regex("\\s+"), " ").let { if (it.length > 240) it.take(240) + "…" else it }
                            append("\n• ").append(row.optString("id")).append(" · ").append(row.optString("createdAtUtc")).append("\n  ").append(preview)
                        }
                    }
                }
            }
            is com.syna.assistant.memory.PrivateCommand.Get -> {
                val id = command.recordId.trim()
                if (id.isBlank()) "Usage: /private get <record_id>"
                else {
                    val record = getPrivateRecord(id)
                    if (record == null) "No private record was found for ID $id. Nothing was sent to an AI provider."
                    else "Private record ${record.optString("id")} · ${record.optString("createdAtUtc")}\n${record.optString("text")}"
                }
            }
            is com.syna.assistant.memory.PrivateCommand.Legacy -> {
                val stored = com.syna.assistant.memory.PrivateCommandParser.legacyRememberContent(command.text)
                if (stored != null) {
                    if (stored.isBlank()) "Usage: /private store <content>"
                    else storePrivateNote(stored).second
                } else if (command.text.isBlank()) "Usage: /private store <content> | /private find <query> | /private get <record_id>"
                else {
                    val matches = findPrivateRecords(command.text)
                    if (matches.length() == 0) "I could not find a matching private note in the encrypted archive. Nothing was sent to an AI provider."
                    else "From your encrypted private archive:" + buildString {
                        for (i in 0 until matches.length()) {
                            val row = matches.optJSONObject(i) ?: continue
                            append("\n• ").append(row.optString("text"))
                        }
                    }
                }
            }
        }
    }

    private suspend fun storePrivateNote(note: String): Pair<String?, String> {
        val manager = privateMode
        if (manager == null || !manager.isActive()) {
            return null to "Private Mode is locked or unavailable right now. Nothing was stored and no private data was sent to an AI provider."
        }
        if (note.isBlank()) return null to "Private note cannot be empty. Usage: /private store <content>"
        if (note.length > 32_000) {
            return null to "Private note is too long (maximum 32,000 characters). Nothing was stored or sent to an AI provider."
        }
        val id = manager.rememberPrivate(note)
            ?: return null to "Private encrypted storage is unavailable right now. No private data was sent to an AI provider."
        if (!manager.verifyPrivateRecord(id, note)) {
            return null to "Private encrypted storage verification failed. No private data was sent to an AI provider."
        }
        val record = manager.pendingEncryptedArchive(id)
        if (record != null) {
            val remote = try {
                if (cloudAccounts.pcloudToken() == null) null
                else runCatching { withContext(Dispatchers.IO) { CloudArchiveService(cloudAccounts).archivePrivate(record, cloudAccounts) } }.getOrNull()
            } finally { record.ciphertext.fill(0) }
            if (!remote.isNullOrBlank() && manager.markPrivateArchiveUploaded(id, remote, record.ciphertextSha256)) {
                return id to "Your private note was encrypted on this device, uploaded to pCloud, and verified. Record ID: $id. It was not added to Normal Mode memory or sent to an AI provider."
            }
        }
        return id to "Your private note is encrypted in a separate app-private retry store. Record ID: $id. pCloud is not connected or the encrypted upload could not be verified, so the local encrypted copy was retained."
    }

    private suspend fun findPrivateRecords(query: String): JSONArray {
        val manager = privateMode ?: return JSONArray()
        if (!manager.isActive()) return JSONArray()
        val combined = JSONArray()
        val seen = mutableSetOf<String>()
        val local = manager.retrievePrivate(query)
        for (i in 0 until local.length()) {
            val row = local.optJSONObject(i) ?: continue
            seen += row.optString("id")
            combined.put(row)
        }
        if (cloudAccounts.pcloudToken() != null && combined.length() < 8) {
            val terms = Regex("[\\p{L}\\p{N}]{2,}").findAll(query.lowercase()).map { it.value }.toSet()
            for (ref in manager.privateArchiveReferences(100)) {
                if (combined.length() >= 8) break
                if (ref.id in seen || !manager.isActive()) continue
                val encrypted = withContext(Dispatchers.IO) {
                    runCatching { CloudArchiveService(cloudAccounts).downloadPrivate(ref.remoteId, cloudAccounts) }.getOrNull()
                } ?: continue
                val hash = sha256Hex(encrypted)
                if (!hash.equals(ref.ciphertextSha256, true)) { encrypted.fill(0); continue }
                val plain = manager.decryptArchived(encrypted)
                encrypted.fill(0)
                if (plain == null) continue
                val score = terms.count { it in plain.lowercase() }
                if (query.isBlank() || score > 0) combined.put(JSONObject()
                    .put("id", ref.id).put("stableId", ref.id).put("text", plain)
                    .put("createdAt", ref.createdAt)
                    .put("createdAtUtc", java.time.Instant.ofEpochMilli(ref.createdAt).toString()))
            }
        }
        return combined
    }

    private suspend fun getPrivateRecord(id: String): JSONObject? {
        val manager = privateMode ?: return null
        if (!manager.isActive()) return null
        manager.retrievePrivateById(id)?.let { return it }
        if (!manager.isLocalPrivateRecord(id)) {
            val ref = manager.privateArchiveReferences(250).firstOrNull { it.id == id } ?: return null
            val encrypted = withContext(Dispatchers.IO) {
                runCatching { CloudArchiveService(cloudAccounts).downloadPrivate(ref.remoteId, cloudAccounts) }.getOrNull()
            } ?: return null
            val hash = sha256Hex(encrypted)
            if (!hash.equals(ref.ciphertextSha256, true)) { encrypted.fill(0); return null }
            val plain = manager.decryptArchived(encrypted)
            encrypted.fill(0)
            if (plain == null) return null
            return JSONObject().put("id", ref.id).put("stableId", ref.id).put("text", plain)
                .put("createdAt", ref.createdAt)
                .put("createdAtUtc", java.time.Instant.ofEpochMilli(ref.createdAt).toString())
        }
        return manager.retrievePrivateById(id)
    }

    private fun sha256Hex(data: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /**
     * Record one stable request-failure summary.
     *
     * Provider attempts (kind, HTTP status, timing, retry/cooldown) are already
     * recorded by AIProviderRouter, and route exhaustion is recorded by
     * CognitiveBrain. This summary groups repeated user-visible failures while
     * keeping the correlation id, so the timeline still points at one request.
     */
    private fun recordRequestFailure(error: Throwable, requestId: String) {
        val provider = error as? AIProviderRouter.ProviderException
        if (provider == null) {
            diagnostics.recordThrowable("WebAppBridge.sendMessage", error, "sendMessage",
                sessionId = requestId, correlationId = requestId)
            return
        }
        if (provider.kind == AIProviderRouter.ErrorKind.NO_ELIGIBLE_ROUTE) return
        val failureCategory = when (provider.kind) {
            AIProviderRouter.ErrorKind.RATE_LIMITED,
            AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED,
            AIProviderRouter.ErrorKind.TOKEN_LIMIT_EXCEEDED -> "rate_limit"
            AIProviderRouter.ErrorKind.INVALID_API_KEY,
            AIProviderRouter.ErrorKind.HTTP_401_UNAUTHORIZED,
            AIProviderRouter.ErrorKind.HTTP_403_FORBIDDEN -> "authentication"
            AIProviderRouter.ErrorKind.INVALID_MODEL,
            AIProviderRouter.ErrorKind.MODEL_NOT_AVAILABLE,
            AIProviderRouter.ErrorKind.PAYMENT_REQUIRED,
            AIProviderRouter.ErrorKind.INSUFFICIENT_CREDITS,
            AIProviderRouter.ErrorKind.INVALID_REQUEST,
            AIProviderRouter.ErrorKind.HTTP_400_BAD_REQUEST -> "configuration"
            AIProviderRouter.ErrorKind.OFFLINE_DEVICE,
            AIProviderRouter.ErrorKind.DNS_FAILURE,
            AIProviderRouter.ErrorKind.CONNECTION_FAILURE,
            AIProviderRouter.ErrorKind.CONNECTION_ERROR,
            AIProviderRouter.ErrorKind.NETWORK_ERROR -> "network"
            AIProviderRouter.ErrorKind.CONNECTION_TIMEOUT,
            AIProviderRouter.ErrorKind.READ_TIMEOUT,
            AIProviderRouter.ErrorKind.CALL_TIMEOUT,
            AIProviderRouter.ErrorKind.REQUEST_TIMEOUT,
            AIProviderRouter.ErrorKind.TIMEOUT -> "timeout"
            else -> "provider_error"
        }
        val retryState = when {
            provider.retryAfterSeconds > 0L -> "cooldown_until_reported_reset"
            provider.kind == AIProviderRouter.ErrorKind.RATE_LIMITED ||
                provider.kind == AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED -> "cooldown_applied"
            else -> "no_retry"
        }
        diagnostics.recordError(
            type = "RequestFailed:${provider.kind.name}",
            message = "The request ended with ${provider.kind.name}.",
            source = "WebAppBridge.sendMessage",
            details = "Provider=${provider.provider.ifBlank { "unknown" }}; model=${provider.model.ifBlank { "unknown" }}; kind=${provider.kind.name}; http=${provider.httpCode ?: "none"}; retryAfterSeconds=${provider.retryAfterSeconds}; safeDetail=${provider.message.orEmpty().take(220)}",
            stackTrace = provider.stackTraceToString().take(2500),
            metadata = JSONObject()
                .put("component", "WebAppBridge")
                .put("operation", "sendMessage")
                .put("provider", provider.provider)
                .put("model", provider.model.ifBlank { "unknown" })
                .put("errorKind", provider.kind.name)
                .put("errorCategory", failureCategory)
                .put("httpStatus", provider.httpCode ?: JSONObject.NULL)
                .put("retryAfterSeconds", provider.retryAfterSeconds)
                .put("retryState", retryState)
                .put("recoveryAction", "user_notified_with_kind_specific_message")
                .put("result", "failure")
                .put("timestamp", System.currentTimeMillis())
                .put("detail", provider.message.orEmpty().take(220)).toString(),
            sessionId = requestId, correlationId = requestId, outcome = "failure",
            recoveryAction = "user_notified_with_kind_specific_message",
            recoverySucceeded = null
        )
    }

    private fun taskIdFor(requestId: String): String {
        val stable = requestId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
            .ifBlank { requestId }
        return "task_$stable"
    }

    /**
     * Single cancellation path for text, voice and pending approvals.
     *
     * All underlying operations are idempotent; only the first cancellation
     * emits an event and a UI callback. Repeated Stop presses therefore cannot
     * produce duplicate bubbles, diagnostics or state changes.
     */
    private fun cancelRequestInternal(requestId: String, notify: Boolean, reason: String): Boolean {
        if (requestId.isBlank()) return false
        val newly = requestStates.cancel(requestId)
        approvalManager.cancelTaskRequests(taskIdFor(requestId))
        SynaAccessibilityService.instance?.interruptActiveAction()
        router.cancelRequest(requestId)
        activeRequests.remove(requestId)?.cancel()
        voice.cancelRequest(requestId)
        if (newly) {
            diagnostics.recordEvent(
                "EVENT", "INFO", "WebAppBridge", "RequestCancelled", reason,
                sessionId = requestId, correlationId = requestId, outcome = "cancelled"
            )
            if (notify) emitEvent("onBrainCancelled", JSONObject().put("requestId", requestId).toString())
        }
        return newly
    }

    private fun userFacingProviderError(error: Throwable): String {
        val provider = error as? AIProviderRouter.ProviderException
        val providerName = provider?.provider?.takeIf { it.isNotBlank() } ?: "The provider"
        fun waitSuffix(): String {
            val seconds = provider?.retryAfterSeconds ?: 0L
            return if (seconds > 0L) " Its reported wait is ${seconds}s." else ""
        }
        return when (provider?.kind) {
            AIProviderRouter.ErrorKind.OFFLINE_DEVICE -> "This device is offline. Reconnect to the internet and try again."
            AIProviderRouter.ErrorKind.DNS_FAILURE -> "SYNA could not resolve the AI provider's network address. Check internet or DNS and retry."
            AIProviderRouter.ErrorKind.INVALID_API_KEY, AIProviderRouter.ErrorKind.HTTP_401_UNAUTHORIZED,
            AIProviderRouter.ErrorKind.HTTP_403_FORBIDDEN -> "The configured provider rejected its credential. Check or replace that provider's API key."
            AIProviderRouter.ErrorKind.INVALID_MODEL, AIProviderRouter.ErrorKind.MODEL_NOT_AVAILABLE -> "The provider does not recognize this model. Check its exact ID and enabled status in models.json."
            AIProviderRouter.ErrorKind.RATE_LIMITED ->
                "$providerName is rate-limiting requests.${waitSuffix()} SYNA will not retry this route until its cooldown ends; another configured free model or provider may still work, otherwise wait for the cooldown."
            AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED ->
                "$providerName has exhausted its free daily quota.${waitSuffix()} Another configured free model or provider may still work, otherwise retry after the quota resets."
            AIProviderRouter.ErrorKind.PAYMENT_REQUIRED, AIProviderRouter.ErrorKind.INSUFFICIENT_CREDITS -> "The provider account has no remaining credit. SYNA will not switch to a paid model automatically; enable a free model instead."
            AIProviderRouter.ErrorKind.PROVIDER_UNAVAILABLE, AIProviderRouter.ErrorKind.SERVER_ERROR -> "The provider is temporarily unavailable. Try again shortly or enable another configured model."
            AIProviderRouter.ErrorKind.CONNECTION_FAILURE, AIProviderRouter.ErrorKind.CONNECTION_ERROR,
            AIProviderRouter.ErrorKind.NETWORK_ERROR -> "The connection to the provider failed. Check the network and retry."
            AIProviderRouter.ErrorKind.CONNECTION_TIMEOUT, AIProviderRouter.ErrorKind.READ_TIMEOUT,
            AIProviderRouter.ErrorKind.CALL_TIMEOUT, AIProviderRouter.ErrorKind.REQUEST_TIMEOUT,
            AIProviderRouter.ErrorKind.TIMEOUT -> "The provider did not respond before SYNA's request time limit. Try again."
            AIProviderRouter.ErrorKind.TOKEN_LIMIT_EXCEEDED -> "This request is larger than the selected model's context limit. Shorten it or use a long-context model."
            AIProviderRouter.ErrorKind.INVALID_REQUEST, AIProviderRouter.ErrorKind.HTTP_400_BAD_REQUEST -> "Provider configuration is invalid. Check the endpoint and model settings in models.json."
            AIProviderRouter.ErrorKind.NO_ELIGIBLE_ROUTE ->
                provider?.message?.takeIf { it.isNotBlank() }
                    ?: "No configured model route is currently eligible. Check models.json, provider credentials and recent cooldowns."
            AIProviderRouter.ErrorKind.CANCELLED -> "The request was cancelled."
            else -> "SYNA could not generate a response. ${provider?.message ?: "Please try again."}"
        }
    }

    @JavascriptInterface
    fun cancelVoiceRequest(requestId: String) {
        cancelRequestInternal(requestId, notify = true, reason = "Voice request cancelled by the user")
    }

    @JavascriptInterface
    fun cancelRequest(requestId: String) {
        cancelRequestInternal(requestId, notify = true, reason = "Request cancelled by the user")
    }

    fun cancelInFlightRequests() {
        (activeRequests.keys + requestStates.activeIds()).toSet().forEach { id ->
            cancelRequestInternal(id, notify = false, reason = "Request cancelled because SYNA closed")
        }
        approvalManager.cancelAllPending()
        SynaAccessibilityService.instance?.interruptActiveAction()
        activeRequests.clear()
        voiceRequestIds.clear()
        backgroundAutomationRequests.clear()
    }

    /** Cancel foreground chat streams on app backgrounding while allowing an approved task to operate another app. */
    fun cancelForegroundOnlyRequests() {
        activeRequests.keys.toList().filterNot { it in backgroundAutomationRequests }.forEach { id ->
            cancelRequestInternal(id, notify = true, reason = "Foreground-only response was cancelled when SYNA left the foreground")
        }
    }

    fun cancelVoiceRequests() {
        voiceRequestIds.toList().forEach { id ->
            cancelRequestInternal(id, notify = false, reason = "Voice request cancelled when SYNA left the foreground")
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
    fun clearChat() {
        memoryManager.central.clearMessages()
    }

    @JavascriptInterface
    fun getMemories(query: String = ""): String = memoryManager.listFacts(query, 80).toString()

    @JavascriptInterface
    fun getMemoryStorageStatus(): String = memoryManager.central.getStorageSnapshot().toString()

    @JavascriptInterface
    fun submitMessageFeedback(json: String): String = runCatching {
        val obj = JSONObject(json)
        val requestId = obj.optString("requestId").take(120)
        val targetId = obj.optString("messageId", requestId).take(160)
        val signal = obj.optString("signal", "").take(240)
        val correctionText = obj.optString("correctionText", obj.optString("correction", "")).take(2_000)
        val targetMemoryId = obj.optString("memoryId", obj.optString("stableId", "")).take(160)
        val query = recentRequestQueries.remove(requestId).orEmpty()
        val result = memoryManager.recordFeedback(
            requestId = requestId, targetType = obj.optString("targetType", "answer").take(40),
            targetId = targetId, targetMemoryId = targetMemoryId, query = query,
            signal = signal, correctionText = correctionText
        )
        result.toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Feedback payload was invalid").toString() }

    @JavascriptInterface fun getCorrectionFeedback(): String = memoryManager.feedbackHistory(100).toString()
    @JavascriptInterface fun getMemoryHistory(key: String): String = memoryManager.memoryHistory(key, 40).toString()
    @JavascriptInterface fun getOpenMemoryConflicts(query: String = ""): String = memoryManager.openConflicts(query, 20).toString()
    @JavascriptInterface fun exportMemoriesWithScope(scope: String): String = runCatching {
        memoryManager.exportScoped(scope).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Export failed").toString() }
    @JavascriptInterface fun importMemoriesWithScope(json: String, scope: String): String =
        memoryManager.importJson(json, scope).toString()

    @JavascriptInterface fun getLearningReviewQueue(): String = memoryManager.reviewQueue().toString()
    @JavascriptInterface fun getWorkingDatasets(): String = memoryManager.central.listWorkingDatasets().toString()
    @JavascriptInterface fun getMemoryArchiveHistory(): String = memoryManager.central.getArchiveHistory().toString()
    @JavascriptInterface fun getLearningHistory(): String = memoryManager.central.getLearningHistory().toString()
    @JavascriptInterface fun getLearningConfiguration(): String = memoryManager.central.getLearningConfig().toString()
    @JavascriptInterface fun getTemporaryMemories(): String = memoryManager.central.findTemporaryMemories().toString()
    @JavascriptInterface fun getLearningEngineStatus(): String = memoryManager.central.getLearningSystemStatus().toString()
    @JavascriptInterface fun deleteTemporaryMemory(id: String): Boolean = memoryManager.central.deleteTemporaryMemory(id)
    @JavascriptInterface fun getRetrievalCacheStatus(): String = JSONObject()
        .put("entries", memoryManager.central.getCloudRetrievalCacheCount())
        .put("kind", "drive_retrieval_cache")
        .put("ttlDays", 3)
        .toString()
    @JavascriptInterface fun getRetrievalCacheEntries(): String = memoryManager.central.listCloudRetrievalCacheStatus().toString()
    @JavascriptInterface fun reviewMemoryCandidate(json: String): String = runCatching {
        val item = JSONObject(json); memoryManager.reviewCandidate(item.optString("stableId"), item.optString("action"), item.optString("category").takeIf(String::isNotBlank), item.optString("key").takeIf(String::isNotBlank), item.optString("value").takeIf(String::isNotBlank)).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Invalid review action").toString() }
    @JavascriptInterface fun setDatasetImportOptions(json: String): String = runCatching {
        val obj = JSONObject(json)
        pendingDatasetOptions = JSONObject()
            .put("allowInjection", obj.optBoolean("allowInjection", true))
            .put("retainLocal", true)
        JSONObject().put("ok", true).put("options", pendingDatasetOptions).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Invalid dataset options").toString() }
    @JavascriptInterface fun requestWorkingDatasetImport(): String = runCatching { onRequestWorkingDatasetImport(); JSONObject().put("ok", true).toString() }.getOrElse { JSONObject().put("ok", false).put("error", "Dataset picker could not open").toString() }
    @JavascriptInterface fun createTextDataset(name: String, content: String, optionsJson: String): String = runCatching {
        val clean = content.trim()
        require(clean.isNotEmpty()) { "Dataset content is required." }
        val bytes = clean.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 8 * 1024 * 1024) { "Text dataset is larger than 8 MiB." }
        val options = runCatching { JSONObject(optionsJson) }.getOrDefault(JSONObject())
        try { persistNormalDataset(name, "text/plain", bytes, options) } finally { bytes.fill(0) }.toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Dataset could not be saved").toString() }
    @JavascriptInterface fun updateDatasetPolicy(id: String, optionsJson: String): String = runCatching {
        val obj = JSONObject(optionsJson)
        val allowInjection = obj.optBoolean("allowInjection", false)
        val patch = JSONObject().put("allowInjection", allowInjection)
        if (obj.has("retainLocal")) patch.put("retainLocal", obj.optBoolean("retainLocal"))
        val updated = memoryManager.central.updateDatasetMetadata(id, patch)
        var injection = JSONObject.NULL
        if (updated && allowInjection) {
            val payload = memoryManager.central.getWorkingDataset(id)
            if (payload != null && payload.content.isNotEmpty()) {
                // Ingestion is idempotent per dataset UUID, so enabling injection after
                // import is safe and never duplicates permanent records.
                val intake = try { memoryManager.ingestUserDataset(id, payload.name, payload.mimeType, payload.content) }
                finally { payload.content.fill(0) }
                injection = JSONObject().put("permanentRecords", intake.permanentRecords).put("skipped", intake.skipped)
            } else {
                injection = JSONObject().put("unavailable", "Local dataset bytes are no longer available for injection.")
            }
        }
        JSONObject().put("ok", updated).put("injection", injection).put("error", if (updated) "" else "Dataset was not found").toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Invalid dataset policy").toString() }
    @JavascriptInterface fun deleteWorkingDatasetLocalCopy(id: String): String = runCatching {
        val deleted = memoryManager.central.deleteWorkingDatasetLocalCopy(id)
        JSONObject().put("ok", deleted).put("id", id)
            .put("error", if (deleted) "" else "Local copy could not be deleted; only a verified archive with a local copy can be deleted.")
            .toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Local copy could not be deleted").toString() }

    @JavascriptInterface fun requestMemoryBackupExport(passphrase: String): String =
        requestMemoryBackupExportWithScope(passphrase, com.syna.assistant.memory.DataExportPolicy.PERSONAL)
    @JavascriptInterface fun requestMemoryBackupExportWithScope(passphrase: String, scope: String): String = runCatching {
        val normalized = com.syna.assistant.memory.DataExportPolicy.normalizeScope(scope)
        onRequestBackupExport(passphrase.takeIf(String::isNotEmpty)?.toCharArray(), normalized)
        JSONObject().put("ok", true).put("exportScope", normalized).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup export could not start").toString() }
    @JavascriptInterface fun requestMemoryBackupImport(passphrase: String): String =
        requestMemoryBackupImportWithScope(passphrase, com.syna.assistant.memory.DataExportPolicy.PERSONAL)
    @JavascriptInterface fun requestMemoryBackupImportWithScope(passphrase: String, targetScope: String): String = runCatching {
        val normalized = com.syna.assistant.memory.DataExportPolicy.normalizeScope(targetScope)
        onRequestBackupImport(passphrase.takeIf(String::isNotEmpty)?.toCharArray(), normalized)
        JSONObject().put("ok", true).put("targetScope", normalized).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup restore could not start").toString() }
    @JavascriptInterface fun getCloudConnectionStatus(): String = runCatching {
        val drive = cloudAccounts.status()
        drive.put("google", google.statusJson(drive))
    }.getOrElse { cloudAccounts.status() }.toString()

    @JavascriptInterface fun getGoogleServiceStatus(): String = runCatching {
        google.statusJson(cloudAccounts.status()).toString()
    }.getOrElse { JSONObject().put("error", "Google service status unavailable").toString() }

    @JavascriptInterface fun connectCloudAccount(provider: String, account: Int): String = runCatching {
        val normalized = provider.trim().lowercase()
        if (normalized == "gmail" || normalized == "youtube") {
            onRequestGoogleAuthorization(normalized, account.coerceIn(1, 2), "read")
        } else {
            onRequestCloudAuthorization(provider, account)
        }
        JSONObject().put("ok", true).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Cloud authorization could not start").toString() }

    @JavascriptInterface fun connectGoogleAccount(service: String, account: Int, capability: String): String = runCatching {
        val cleanService = service.trim().lowercase()
        if (cleanService != "gmail" && cleanService != "youtube") {
            return@runCatching JSONObject().put("ok", false).put("error", "Unsupported Google service.").toString()
        }
        onRequestGoogleAuthorization(cleanService, account.coerceIn(1, 2), capability.trim().lowercase())
        JSONObject().put("ok", true).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Google authorization could not start").toString() }

    /** Disconnects only the selected service+slot; other accounts and services keep their tokens. */
    @JavascriptInterface fun disconnectGoogleAccount(service: String, account: Int): String = runCatching {
        val result = google.disconnect(service, account)
        if (result.optBoolean("ok", false)) {
            diagnostics.recordEvent("EVENT", "INFO", "GoogleAuth", "AccountDisconnected",
                "Google service account disconnected locally",
                metadata = JSONObject().put("service", service.trim().lowercase())
                    .put("slot", account).toString(), outcome = "disconnected")
        }
        result.toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Disconnect failed").toString() }

    fun importWorkingDataset(name: String, mimeType: String, bytes: ByteArray): JSONObject {
        val options = pendingDatasetOptions
        pendingDatasetOptions = JSONObject()
        return persistNormalDataset(name, mimeType, bytes, options)
    }

    /**
     * Persists a Normal Mode working dataset with an explicit local retention and
     * injection choice. Injection into Permanent Learning Memory is opt-in for new
     * callers and remains the default only when no options were supplied.
     */
    private fun persistNormalDataset(name: String, mimeType: String, bytes: ByteArray, options: JSONObject): JSONObject {
        val allowInjection = options.optBoolean("allowInjection", true)
        val metadata = JSONObject().put("allowInjection", allowInjection)
        val id = memoryManager.central.persistWorkingDataset(name.trim().ifEmpty { "Dataset" }, mimeType, bytes, metadata)
        if (id == null) return JSONObject().put("ok", false).put("error", "Dataset was not saved; check its size and local memory budget.")
        val intake = if (allowInjection) memoryManager.ingestUserDataset(id, name, mimeType, bytes)
        else UnifiedLearningEngine.IntakeResult(0, 0, 0)
        // Immediate upload attempt; the 7-day staging-retention timer starts only after verified readback.
        com.syna.assistant.memory.MemoryReconciliationWorker.enqueueNow(context)
        val now = System.currentTimeMillis()
        return JSONObject().put("ok", true).put("id", id).put("createdAt", now)
            .put("status", "uploading").put("uploadQueued", true)
            .put("expiresAt", MemoryLifecyclePolicy.initialDatasetExpiresAt())
            .put("allowInjection", allowInjection).put("retainLocal", true)
            .put("learning", JSONObject().put("permanentRecords", intake.permanentRecords).put("skipped", intake.skipped).put("injectionEnabled", allowInjection))
    }

    fun ingestRetrievedCloudDataset(datasetId: String, sourceReference: String, text: String): JSONObject {
        val result = memoryManager.ingestRetrievedCloudDataset(datasetId, sourceReference, text)
        return JSONObject().put("ok", true).put("queuedCandidates", result.candidates).put("skipped", result.skipped)
    }

    @JavascriptInterface fun learnVerifiedDriveArchive(remoteReference: String): String {
        if (!remoteReference.startsWith("drive:")) return JSONObject().put("ok", false).put("error", "Only verified Normal Mode Drive archives can enter learning.").toString()
        scope.launch(Dispatchers.IO) {
            val status = runCatching {
                val retrieved = CloudArchiveService(cloudAccounts, cacheStore = memoryManager.central).retrieveDriveArchive(remoteReference)
                    ?: error("Drive archive could not be retrieved or its integrity check failed.")
                try {
                    val mime = retrieved.mimeType.lowercase()
                    if (!(mime.startsWith("text/") || mime.contains("json") || mime.contains("xml"))) {
                        JSONObject().put("ok", false).put("error", "This archive is not a supported text dataset.")
                    } else {
                        val text = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(retrieved.content)).toString()
                        val result = memoryManager.ingestRetrievedCloudDataset(retrieved.datasetId, retrieved.sourceReference, text)
                        JSONObject().put("ok", true).put("queuedCandidates", result.candidates).put("skipped", result.skipped)
                    }
                } finally { retrieved.content.fill(0) }
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Cloud knowledge could not be processed") }
            emitEvent("onCloudLearningResult", status.toString())
        }
        return JSONObject().put("ok", true).put("state", "verification_started").toString()
    }

    fun prepareMemoryBackup(bytes: ByteArray, passphrase: CharArray?, targetScope: String = "personal"): JSONObject {
        val normalizedTarget = com.syna.assistant.memory.DataExportPolicy.normalizeScope(targetScope)
        val preview = backupManager.preview(bytes.inputStream(), passphrase, normalizedTarget)
        pendingRestorePreview = preview.takeIf { it.valid }
        if (preview.valid) pendingRestoreTargetScope = normalizedTarget
        return if (preview.valid) JSONObject().put("ok", true).put("manifest", preview.manifest)
            else JSONObject().put("ok", false).put("error", preview.error)
    }

    fun restoreMemoryBackup(replace: Boolean, targetScope: String = pendingRestoreTargetScope): JSONObject {
        val preview = pendingRestorePreview ?: return JSONObject().put("ok", false).put("error", "No validated backup is ready to restore.")
        val result = backupManager.restore(preview, replace, targetScope)
        if (result.optBoolean("ok")) {
            val preferences = preview.snapshot?.optJSONObject("nonSecretPreferences")
            if (preferences != null) runCatching {
                settings.updateFromJson(preferences)
                if (preferences.has("memoryBudgetBytes")) memoryManager.central.storageBudgetBytes = preferences.optLong("memoryBudgetBytes")
                preferences.optJSONObject("privacy")?.let(privacy::updateFromJson)
            }
        }
        if (result.optBoolean("ok")) pendingRestorePreview = null
        return result
    }

    fun exportMemoryBackup(output: java.io.OutputStream, passphrase: CharArray?, scope: String = "personal"): JSONObject = runCatching {
        val snapshot = completeBackupSnapshot(scope)
        backupManager.exportSnapshotTo(output, snapshot, passphrase)
        JSONObject().put("ok", true).put("createdAt", System.currentTimeMillis()).put("facts", snapshot.optJSONArray("facts")?.length() ?: 0)
            .put("messages", snapshot.optJSONArray("messages")?.length() ?: 0).put("datasets", snapshot.optJSONArray("workingDatasets")?.length() ?: 0)
            .put("learningReview", snapshot.optJSONArray("learningReview")?.length() ?: 0)
            .put("exportScope", snapshot.optString("exportScope", "personal"))
            .put("sanitizationAudit", snapshot.optJSONObject("sanitizationAudit") ?: JSONObject())
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup export failed") }

    private fun completeBackupSnapshot(scope: String = "personal"): JSONObject {
        val normalizedScope = com.syna.assistant.memory.DataExportPolicy.normalizeScope(scope)
        val snapshot = memoryManager.central.exportCompleteSnapshot(includeWorkingDatasetContent = true, scope = normalizedScope)
        // Public/portable exports must not carry user-specific preferences or privacy metadata.
        if (normalizedScope != com.syna.assistant.memory.DataExportPolicy.PUBLIC) {
            val current = settings.toJson()
            val safeKeys = listOf("userName", "preferredLanguage", "voiceLanguage", "autoSpeak", "reducedMotion", "soundEffects", "vibrationFeedback", "behaviorMode", "quietHoursStart", "quietHoursEnd")
            val preferences = JSONObject()
            safeKeys.forEach { key -> if (current.has(key)) preferences.put(key, current.opt(key)) }
            preferences.put("memoryBudgetBytes", memoryManager.central.storageBudgetBytes)
            preferences.put("privacy", privacy.toJson())
            snapshot.put("nonSecretPreferences", preferences)
        }
        return snapshot
    }

    private fun beginPrivateModeAuth(): String { onRequestPrivateMode(); return JSONObject().put("ok", true).put("state", "authentication_requested").toString() }
    fun setPrivateMode(enabled: Boolean, authenticated: Boolean = false): String {
        val manager = privateMode ?: return JSONObject().put("ok", false).put("error", "Private Mode is unavailable").toString()
        if (enabled) {
            val ok = manager.enable(authenticated)
            if (ok) emitEvent("onPrivateModeChanged", manager.privateStatus().toString())
            return JSONObject().put("ok", ok).put("status", manager.privateStatus()).toString()
        }
        manager.disableAndClearChat()
        emitEvent("onPrivateModeChanged", manager.privateStatus().toString())
        return JSONObject().put("ok", true).put("status", manager.privateStatus()).toString()
    }
    @JavascriptInterface fun getPrivateModeStatus(): String = privateMode?.privateStatus()?.toString() ?: JSONObject().put("active", false).toString()
    @JavascriptInterface fun requestPrivateMode(): String = beginPrivateModeAuth()
    @JavascriptInterface fun leavePrivateMode(): String = setPrivateMode(false)
    @JavascriptInterface fun confirmRestoreMemoryBackup(replace: Boolean): String = restoreMemoryBackup(replace).toString()
    @JavascriptInterface fun confirmRestoreMemoryBackupWithScope(replace: Boolean, targetScope: String): String =
        restoreMemoryBackup(replace, com.syna.assistant.memory.DataExportPolicy.normalizeScope(targetScope)).toString()

    @JavascriptInterface
    fun setMemoryStorageBudgetMb(megabytes: Int): String {
        memoryManager.central.storageBudgetBytes = megabytes.toLong() * 1024L * 1024L
        return memoryManager.central.getStorageSnapshot().toString()
    }

    @JavascriptInterface
    fun saveMemory(jsonStr: String): String {
        return try {
            val obj = JSONObject(jsonStr)
            memoryManager.saveOrUpdateFact(
                category = obj.optString("category", "general"),
                key = obj.optString("key"),
                value = obj.optString("value"),
                importance = obj.optInt("importance", 5),
                pinned = obj.optBoolean("pinned", false),
                sourceType = obj.optString("sourceType", "explicit_user"),
                sourceRef = obj.optString("sourceRef", ""),
                confidence = obj.optDouble("confidence", 1.0)
            ).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid memory payload").toString()
        }
    }

    @JavascriptInterface
    fun deleteMemory(key: String): String = memoryManager.deleteFact(key).toString()

    @JavascriptInterface
    fun exportMemories(): String = memoryManager.exportJson(com.syna.assistant.memory.DataExportPolicy.PERSONAL)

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
                .put("previousVersion", if (update.isNull("previousVersion")) "Not recorded" else update.optString("previousVersion", "Not recorded")))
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
