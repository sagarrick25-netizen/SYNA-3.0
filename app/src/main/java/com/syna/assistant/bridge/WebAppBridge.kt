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
import com.syna.assistant.control.PhoneController
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.diagnostics.UpdateHistoryManager
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RecommendationEngine
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.memory.MemoryManager
import com.syna.assistant.memory.MemoryBackupManager
import com.syna.assistant.memory.PrivateModeManager
import com.syna.assistant.memory.CloudAccountManager
import com.syna.assistant.memory.CloudArchiveService
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.security.ActionApprovalManager
import com.syna.assistant.security.PrivacyController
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
    private val emitEvent: (String, String) -> Unit,
    private val onImportProviderConfig: () -> Unit = {},
    private val onRefreshProviderCatalog: () -> Unit = {},
    private val privateMode: PrivateModeManager? = null,
    private val onRequestPrivateMode: () -> Unit = {},
    private val onRequestWorkingDatasetImport: () -> Unit = {},
    private val onRequestBackupExport: (CharArray?) -> Unit = {},
    private val onRequestBackupImport: (CharArray?) -> Unit = {},
    private val onRequestCloudAuthorization: (String, Int) -> Unit = { _, _ -> }
) {
    private val activeRequests = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val voiceRequestIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val backgroundAutomationRequests = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val requestStates = RequestCancellationRegistry()
    private val backupManager = MemoryBackupManager(context, memoryManager.central)
    private val cloudAccounts = CloudAccountManager(context, settings.secureStorage)
    @Volatile private var pendingRestorePreview: MemoryBackupManager.Preview? = null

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
    fun sendMessage(text: String): String = submitMessage(text, java.util.UUID.randomUUID().toString(), false)

    @JavascriptInterface
    fun sendVoiceMessage(text: String, requestId: String): String =
        submitMessage(text, requestId.take(80).ifBlank { java.util.UUID.randomUUID().toString() }, true)

    private fun submitMessage(text: String, requestId: String, isVoice: Boolean): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        // Request identity, not message text, is the deduplication key. Two
        // legitimate identical utterances ("yes", "yes") must both run.
        if (!requestStates.register(requestId)) return ""
        if (isVoice) voiceRequestIds.add(requestId)
        val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val streamPending = StringBuilder()
            var lastStreamEmit = System.nanoTime()
            fun flushStream() {
                if (streamPending.isEmpty()) return
                val delta = streamPending.toString()
                streamPending.setLength(0)
                lastStreamEmit = System.nanoTime()
                emitEvent("onBrainStream", JSONObject().put("requestId", requestId).put("type", "delta").put("text", delta).toString())
            }
            try {
                if (privateMode?.isActive() == true) {
                    privateMode.appendPrivateChat("user", clean)
                    val reply = processPrivateMessage(clean)
                    privateMode.appendPrivateChat("assistant", reply)
                    currentCoroutineContext().ensureActive()
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply).put("privateMode", true).toString())
                    // Keep private answers on screen only; do not read personal vault content aloud.
                    return@launch
                }
                val temporaryId = memoryManager.saveTemporaryRequest(clean, requestId)
                if (temporaryId != null) {
                    val reply = "I’ll keep that temporarily for ${memoryManager.temporaryMemoryTtlDays()} days. You can ask me about it before it expires."
                    memoryManager.central.appendMessage("user", clean)
                    memoryManager.central.appendMessage("assistant", reply)
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", reply).toString())
                    if (isVoice) voice.speak(reply, requestId) else voice.speak(reply)
                    return@launch
                }
                val result = brain.processUserMessage(clean, onStatus = { status ->
                    emitEvent("onBrainStatus", JSONObject().put("requestId", requestId).put("status", status).toString())
                }, requestId = requestId, onRequestPolicy = { continueWhileBackgrounded ->
                    if (continueWhileBackgrounded) backgroundAutomationRequests.add(requestId)
                }, onTextDelta = { delta ->
                    streamPending.append(delta)
                    if (System.nanoTime() - lastStreamEmit >= 40_000_000L) flushStream()
                }, onStreamReset = {
                    flushStream()
                    emitEvent("onBrainStream", JSONObject().put("requestId", requestId).put("type", "reset").toString())
                })
                currentCoroutineContext().ensureActive()
                if (requestStates.isCancelled(requestId)) throw CancellationException("Request cancelled")
                result.onSuccess { reply ->
                    flushStream()
                    val safeReply = if (reply.isBlank() || reply.equals("null", true))
                        "SYNA could not generate a response. Please try again." else reply
                    emitEvent("onBrainReply", JSONObject().put("requestId", requestId).put("reply", safeReply).toString())
                    if (isVoice) voice.speak(safeReply, requestId) else voice.speak(safeReply)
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
                    if (requestStates.isCancelled(requestId) || isCancellation(error)) {
                        diagnostics.recordEvent(
                            "EVENT", "INFO", "WebAppBridge", "RequestCancelled",
                            "Cancelled request produced no reply or error bubble",
                            sessionId = requestId, correlationId = requestId, outcome = "cancelled"
                        )
                    } else {
                        val friendly = userFacingProviderError(error)
                        emitEvent("onBrainError", JSONObject().put("requestId", requestId).put("message", friendly).toString())
                        if (isVoice) voice.onCommandPipelineFailure(friendly, requestId)
                        recordRequestFailure(error, requestId)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                flushStream()
                if (!requestStates.isCancelled(requestId) && !isCancellation(error)) {
                    val friendly = userFacingProviderError(error)
                    emitEvent("onBrainError", JSONObject().put("requestId", requestId).put("message", friendly).toString())
                    if (isVoice) voice.onCommandPipelineFailure(friendly, requestId)
                    recordRequestFailure(error, requestId)
                }
            } finally {
                router.clearCancellation(requestId)
                requestStates.finish(requestId)
                activeRequests.remove(requestId)
                voiceRequestIds.remove(requestId)
                backgroundAutomationRequests.remove(requestId)
                if (isVoice) voice.onRequestPipelineFinished(requestId)
            }
        }
        activeRequests[requestId] = job
        job.start()
        return requestId
    }

    private fun isCancellation(error: Throwable): Boolean =
        error is CancellationException ||
            (error as? AIProviderRouter.ProviderException)?.kind == AIProviderRouter.ErrorKind.CANCELLED

    /** Private Mode never calls the AI router or permanent memory. Only locally decrypted matches are returned. */
    private suspend fun processPrivateMessage(text: String): String {
        val match = Regex("(?i)^(?:please\\s+)?remember(?:\\s+this)?[: ,]*", RegexOption.IGNORE_CASE).find(text)
        if (match != null) {
            val note = text.substring(match.range.last + 1).trim()
            if (note.isBlank()) return "Private Mode is active. Tell me the private information you want stored."
            val id = privateMode?.rememberPrivate(note) ?: return "Private encrypted storage is unavailable right now. No private data was sent to an AI provider."
            val record = privateMode.pendingEncryptedArchives(20).firstOrNull { it.id == id }
            if (record != null) {
                val remote = try {
                    if (cloudAccounts.pcloudToken() == null) null
                    else runCatching { withContext(Dispatchers.IO) { CloudArchiveService(cloudAccounts).archivePrivate(record, cloudAccounts) } }.getOrNull()
                } finally { record.ciphertext.fill(0) }
                if (!remote.isNullOrBlank() && privateMode.markPrivateArchiveUploaded(id, remote, record.ciphertextSha256)) {
                    return "Your private note was encrypted on this device, uploaded to pCloud, and verified. It was not added to Normal Mode memory or sent to an AI provider."
                }
            }
            return "Your private note is encrypted in a separate app-private retry store. pCloud is not connected or the encrypted upload could not be verified, so the local encrypted copy was retained."
        }
        val manager = privateMode
        val matches = manager?.retrievePrivate(text)?.takeIf { it.length() > 0 } ?: run {
            val remoteMatches = org.json.JSONArray()
            if (manager?.isActive() == true && cloudAccounts.pcloudToken() != null) {
                val terms = Regex("[\\p{L}\\p{N}]{2,}").findAll(text.lowercase()).map { it.value }.toSet()
                for (ref in manager.privateArchiveReferences(100)) {
                    if (!manager.isActive()) break
                    val encrypted = runCatching { CloudArchiveService(cloudAccounts).downloadPrivate(ref.remoteId, cloudAccounts) }.getOrNull() ?: continue
                    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(encrypted).joinToString("") { "%02x".format(it) }
                    if (!hash.equals(ref.ciphertextSha256, true)) { encrypted.fill(0); continue }
                    val plain = manager.decryptArchived(encrypted)
                    encrypted.fill(0)
                    val score = plain?.let { value -> terms.count { it in value.lowercase() } } ?: 0
                    if (plain != null && (text.isBlank() || score > 0)) remoteMatches.put(JSONObject().put("text", plain).put("createdAt", ref.createdAt))
                    if (remoteMatches.length() >= 8) break
                }
            }
            remoteMatches.takeIf { it.length() > 0 }
        }
        if (matches == null || matches.length() == 0) return "I could not find a matching private note in the encrypted local archive. Nothing was sent to an AI provider."
        return buildString {
            append("From your encrypted private archive:")
            for (i in 0 until matches.length()) {
                val row = matches.optJSONObject(i) ?: continue
                append("\n• ").append(row.optString("text"))
            }
        }
    }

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
        diagnostics.recordError(
            type = "RequestFailed:${provider.kind.name}",
            message = "The request ended with ${provider.kind.name}.",
            source = "WebAppBridge.sendMessage",
            metadata = JSONObject().put("errorKind", provider.kind.name)
                .put("provider", provider.provider)
                .put("httpCode", provider.httpCode ?: JSONObject.NULL)
                .put("retryAfterSeconds", provider.retryAfterSeconds)
                .put("detail", provider.message.orEmpty().take(200)).toString(),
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
        return when (provider?.kind) {
            AIProviderRouter.ErrorKind.OFFLINE_DEVICE -> "This device is offline. Reconnect to the internet and try again."
            AIProviderRouter.ErrorKind.DNS_FAILURE -> "SYNA could not resolve the AI provider's network address. Check internet or DNS and retry."
            AIProviderRouter.ErrorKind.INVALID_API_KEY, AIProviderRouter.ErrorKind.HTTP_401_UNAUTHORIZED,
            AIProviderRouter.ErrorKind.HTTP_403_FORBIDDEN -> "The configured provider rejected its credential. Check or replace that provider's API key."
            AIProviderRouter.ErrorKind.INVALID_MODEL, AIProviderRouter.ErrorKind.MODEL_NOT_AVAILABLE -> "The provider does not recognize this model. Check its exact ID and enabled status in models.json."
            AIProviderRouter.ErrorKind.RATE_LIMITED -> "The provider is temporarily rate-limiting requests. Wait for its short cooldown, or enable another free model."
            AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED -> "The provider's free quota for today is exhausted. Enable another free model or retry after the quota resets."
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

    @JavascriptInterface fun getLearningReviewQueue(): String = memoryManager.reviewQueue().toString()
    @JavascriptInterface fun getWorkingDatasets(): String = memoryManager.central.listWorkingDatasets().toString()
    @JavascriptInterface fun getMemoryArchiveHistory(): String = memoryManager.central.getArchiveHistory().toString()
    @JavascriptInterface fun getLearningHistory(): String = memoryManager.central.getLearningHistory().toString()
    @JavascriptInterface fun getLearningConfiguration(): String = memoryManager.central.getLearningConfig().toString()
    @JavascriptInterface fun getTemporaryMemories(): String = memoryManager.central.findTemporaryMemories().toString()
    @JavascriptInterface fun getLearningEngineStatus(): String = memoryManager.central.getLearningSystemStatus().toString()
    @JavascriptInterface fun deleteTemporaryMemory(id: String): Boolean = memoryManager.central.deleteTemporaryMemory(id)
    @JavascriptInterface fun getRetrievalCacheStatus(): String = JSONObject().put("entries", memoryManager.central.getRetrievalCacheCount()).toString()
    @JavascriptInterface fun getRetrievalCacheEntries(): String = memoryManager.central.listRetrievalCacheStatus().toString()
    @JavascriptInterface fun reviewMemoryCandidate(json: String): String = runCatching {
        val item = JSONObject(json); memoryManager.reviewCandidate(item.optString("stableId"), item.optString("action"), item.optString("category").takeIf(String::isNotBlank), item.optString("key").takeIf(String::isNotBlank), item.optString("value").takeIf(String::isNotBlank)).toString()
    }.getOrElse { JSONObject().put("ok", false).put("error", "Invalid review action").toString() }
    @JavascriptInterface fun requestWorkingDatasetImport(): String = runCatching { onRequestWorkingDatasetImport(); JSONObject().put("ok", true).toString() }.getOrElse { JSONObject().put("ok", false).put("error", "Dataset picker could not open").toString() }
    @JavascriptInterface fun requestMemoryBackupExport(passphrase: String): String = runCatching { onRequestBackupExport(passphrase.takeIf(String::isNotEmpty)?.toCharArray()); JSONObject().put("ok", true).toString() }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup export could not start").toString() }
    @JavascriptInterface fun requestMemoryBackupImport(passphrase: String): String = runCatching { onRequestBackupImport(passphrase.takeIf(String::isNotEmpty)?.toCharArray()); JSONObject().put("ok", true).toString() }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup restore could not start").toString() }
    @JavascriptInterface fun getCloudConnectionStatus(): String = cloudAccounts.status().toString()
    @JavascriptInterface fun connectCloudAccount(provider: String, account: Int): String = runCatching { onRequestCloudAuthorization(provider, account); JSONObject().put("ok", true).toString() }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Cloud authorization could not start").toString() }

    fun importWorkingDataset(name: String, mimeType: String, bytes: ByteArray): JSONObject {
        val id = memoryManager.central.persistWorkingDataset(name, mimeType, bytes)
        if (id == null) return JSONObject().put("ok", false).put("error", "Dataset was not saved; check its size and local memory budget.")
        val intake = memoryManager.ingestUserDataset(id, name, mimeType, bytes)
        com.syna.assistant.memory.MemoryReconciliationWorker.enqueueNow(context)
        return JSONObject().put("ok", true).put("id", id).put("createdAt", System.currentTimeMillis()).put("expiresAt", System.currentTimeMillis() + 7L * 24 * 60 * 60 * 1000)
            .put("learning", JSONObject().put("permanentRecords", intake.permanentRecords).put("skipped", intake.skipped))
    }

    fun ingestRetrievedCloudDataset(datasetId: String, sourceReference: String, text: String): JSONObject {
        val result = memoryManager.ingestRetrievedCloudDataset(datasetId, sourceReference, text)
        return JSONObject().put("ok", true).put("queuedCandidates", result.candidates).put("skipped", result.skipped)
    }

    @JavascriptInterface fun learnVerifiedDriveArchive(remoteReference: String): String {
        if (!remoteReference.startsWith("drive:")) return JSONObject().put("ok", false).put("error", "Only verified Normal Mode Drive archives can enter learning.").toString()
        scope.launch(Dispatchers.IO) {
            val status = runCatching {
                val retrieved = CloudArchiveService(cloudAccounts).retrieveDriveArchive(remoteReference)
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

    fun prepareMemoryBackup(bytes: ByteArray, passphrase: CharArray?): JSONObject {
        val preview = backupManager.preview(bytes.inputStream(), passphrase)
        pendingRestorePreview = preview.takeIf { it.valid }
        return if (preview.valid) JSONObject().put("ok", true).put("manifest", preview.manifest)
            else JSONObject().put("ok", false).put("error", preview.error)
    }

    fun restoreMemoryBackup(replace: Boolean): JSONObject {
        val preview = pendingRestorePreview ?: return JSONObject().put("ok", false).put("error", "No validated backup is ready to restore.")
        val result = backupManager.restore(preview, replace)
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

    fun exportMemoryBackup(output: java.io.OutputStream, passphrase: CharArray?): JSONObject = runCatching {
        val snapshot = completeBackupSnapshot()
        backupManager.exportSnapshotTo(output, snapshot, passphrase)
        JSONObject().put("ok", true).put("createdAt", System.currentTimeMillis()).put("facts", snapshot.optJSONArray("facts")?.length() ?: 0)
            .put("messages", snapshot.optJSONArray("messages")?.length() ?: 0).put("datasets", snapshot.optJSONArray("workingDatasets")?.length() ?: 0)
            .put("learningReview", snapshot.optJSONArray("learningReview")?.length() ?: 0)
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup export failed") }

    private fun completeBackupSnapshot(): JSONObject {
        val snapshot = memoryManager.central.exportCompleteSnapshot(includeWorkingDatasetContent = true)
        val current = settings.toJson()
        val safeKeys = listOf("userName", "preferredLanguage", "voiceLanguage", "autoSpeak", "reducedMotion", "soundEffects", "vibrationFeedback", "behaviorMode", "quietHoursStart", "quietHoursEnd")
        val preferences = JSONObject()
        safeKeys.forEach { key -> if (current.has(key)) preferences.put(key, current.opt(key)) }
        preferences.put("memoryBudgetBytes", memoryManager.central.storageBudgetBytes)
        preferences.put("privacy", privacy.toJson())
        snapshot.put("nonSecretPreferences", preferences)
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
