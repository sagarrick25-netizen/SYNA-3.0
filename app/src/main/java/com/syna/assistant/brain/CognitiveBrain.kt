package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.memory.CentralMemory
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

/**
 * Complexity tiers used to bound the reasoning loop.
 *
 * The previous implementation used a single fixed `repeat(6)`, which made simple
 * greetings over-think while multi-step accessibility automation ran out of
 * steps. Bounds are now task-aware, and always bounded (never unlimited).
 */
private enum class TaskComplexity(val maxRounds: Int, val requestBudgetMs: Long) {
    /** Greetings, short factual questions, simple device lookups. */
    SIMPLE(2, 20_000L),

    /** Normal questions requiring context or a single tool call. */
    NORMAL(4, 45_000L),

    /** Multi-step cross-app automation or deep multi-tool reasoning. */
    COMPLEX(8, 90_000L)
}

private class TierEscalationRequired(val nextTier: TaskTier, val plannedActions: Int) :
    IllegalStateException("Task plan requires the ${nextTier.id} tier")

/**
 * Multi-step agentic cognitive engine using AIProviderRouter, TokenManager,
 * duplicate-action guards, and structured tool verification.
 */
class CognitiveBrain(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val promptBuilder: PromptBuilder,
    private val tools: ToolRegistry,
    private val router: AIProviderRouter,
    private val tokenManager: TokenManager,
    private val diagnostics: DiagnosticsManager? = null
) {
    fun processUserMessage(
        userText: String,
        onStatus: (String) -> Unit,
        requestId: String = UUID.randomUUID().toString(),
        onTextDelta: (String) -> Unit = {},
        onStreamReset: () -> Unit = {},
        onRequestPolicy: (continueWhileBackgrounded: Boolean) -> Unit = {}
    ): Result<String> {
        val stableRequestId = requestId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
            .ifBlank { UUID.randomUUID().toString() }
        if (router.isCancelled(stableRequestId)) {
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = stableRequestId
            ))
        }

        // Exact, locally supported commands go through the existing ToolRegistry
        // before task classification or provider selection.
        LocalIntentMatcher.match(userText)?.let { intent ->
            return executeLocalIntent(intent, userText, stableRequestId, onStatus, onRequestPolicy)
        }

        // Classify first: task type drives both the reasoning bound and the
        // models the router is allowed to consider.
        val classificationStartedNanos = System.nanoTime()
        val complexity = classifyComplexity(userText)
        var taskSpec = TaskClassifier.classify(userText)
        diagnostics?.recordEvent("EVENT", "INFO", "TaskClassifier", "TaskClassified",
            "Request routed by local task classification",
            metadata = JSONObject().put("role", taskSpec.primaryRole.name)
                .put("additionalRoles", taskSpec.additionalRoles.map { it.name })
                .put("taskTier", taskSpec.taskTier.id)
                .put("tierReason", taskSpec.tierReason)
                .put("requiredCapabilities", taskSpec.requiredCapabilities.sorted())
                .put("estimatedContextTokens", taskSpec.estimatedContextTokens)
                .put("confidence", taskSpec.confidence)
                .put("classificationMs", (System.nanoTime() - classificationStartedNanos) / 1_000_000L).toString(),
            sessionId = stableRequestId, correlationId = stableRequestId, outcome = "classified")
        if ("vision" in taskSpec.requiredCapabilities && !taskSpec.hasImagePayload) {
            val error = IllegalArgumentException("This request needs an image or screenshot, but no image was attached. SYNA can inspect the active app screen through its authorized accessibility tools when you ask it to read the current screen.")
            diagnostics?.recordEvent("EVENT", "WARNING", "TaskClassifier", "VisionInputMissing",
                "Vision route was not selected because this request has no image payload",
                metadata = JSONObject().put("role", taskSpec.primaryRole.name).toString(),
                sessionId = stableRequestId, correlationId = stableRequestId, outcome = "input_required")
            return Result.failure(error)
        }
        val targetHint = inferTargetApp(userText)
        val automationIntent = "tool_calling" in taskSpec.requiredCapabilities &&
            !userText.trim().lowercase().startsWith("how to ")
        var backgroundAutomationAllowed = false

        // One bounded task authorization per request. Ordinary automation actions
        // inside this request share it; it is revoked when the request ends.
        val taskId = "task_$stableRequestId"
        val taskSummary = tools.buildTaskSummary(userText, targetHint)

        // For automation requests, obtain the single task approval up front,
        // BEFORE any external application is launched. Asking later would bring
        // SYNA to the foreground and invalidate screen coordinates.
        if (automationIntent) {
            onStatus("Checking task permission...")
            val preAuthorized = tools.requestTaskAuthorization(taskId, taskSummary, targetHint)
            backgroundAutomationAllowed = automationIntent && preAuthorized
            if (!preAuthorized) {
                // User declined the task. Continue, but automation actions will be denied.
                onStatus("Task not authorized. Automation actions will be blocked.")
            }
        }
        onRequestPolicy(backgroundAutomationAllowed)
        if (router.isCancelled(stableRequestId)) {
            tools.releaseTask(taskId)
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = stableRequestId
            ))
        }

        // Approval time is user wait time, not provider latency budget.
        val metrics = RequestMetrics(complexity.requestBudgetMs)

        val systemPrompt = promptBuilder.buildSystemPrompt(userText)
        // Read prior turns before this request is persisted. The current utterance
        // is added in memory so it reaches the provider even if history storage is
        // full or the text is rejected by the secret filter.
        val rawHistory = memory.getRecentMessages(18)
        val requestHistory = rawHistory + ("user" to userText)

        var lastError: Throwable? = null
        var streamedOutputDelivered = false
        var toolExecutionStarted = false
        var escalationCount = 0

        try {
        routeTierLoop@ while (true) {
        val maxRounds = if (taskSpec.primaryRole == com.syna.assistant.config.ModelRole.TASK) {
            taskSpec.taskTier.maxRounds
        } else complexity.maxRounds
        val normalTargets = router.resolveTargets(taskSpec).filter(router::isTargetEligible)
        val emergencyTargets = if (taskSpec.primaryRole in setOf(
                com.syna.assistant.config.ModelRole.HEAVY,
                com.syna.assistant.config.ModelRole.TASK,
                com.syna.assistant.config.ModelRole.LONG
            )) router.resolveEmergencyTargets(taskSpec) else emptyList()
        val targets = normalTargets + emergencyTargets
        if (targets.isEmpty()) {
            lastError = IllegalStateException("No eligible configured model/credential remains for the ${taskSpec.taskTier.id} task tier. Check that models.json has enabled candidates with the required verified capabilities and matching provider credentials.")
            diagnostics?.recordThrowable("ProviderRouteUnavailable", lastError!!, "CognitiveBrain.resolveTargets", sessionId = stableRequestId)
            break@routeTierLoop
        }
        var nextTaskTier: TaskTier? = null
        var escalationSignal: TierEscalationRequired? = null
        for (target in targets) {
            if (router.isCancelled(stableRequestId)) {
                lastError = AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = stableRequestId
                )
                break
            }
            if (target.emergencyCredential && !mayUseEmergencyCredential(taskSpec, lastError)) break
            if (System.nanoTime() >= metrics.deadlineNanos) {
                lastError = AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CALL_TIMEOUT,
                    "SYNA's request time budget expired before another configured route could be attempted.",
                    target.provider,
                    requestId = stableRequestId
                )
                break
            }
            if (!router.isTargetEligible(target)) continue
            diagnostics?.recordEvent("EVENT", "INFO", "AIProviderRouter", "ProviderSelected",
                "Provider selected for request", metadata = JSONObject().put("provider", target.provider).put("model", target.model)
                .put("credentialClass", if (target.emergencyCredential) "emergency" else "primary")
                    .put("role", taskSpec.primaryRole.name).put("taskTier", taskSpec.taskTier.id)
                    .put("requiredCapabilities", taskSpec.requiredCapabilities.sorted()).toString(),
                taskId = taskId, correlationId = stableRequestId, outcome = "selected")
            metrics.lastProvider = target.provider
            metrics.lastModel = target.model
            val validated = router.validateModelForProvider(target.provider, target.model)
            if (validated.isFailure) {
                lastError = validated.exceptionOrNull()
                val invalid = lastError as? AIProviderRouter.ProviderException
                router.onTargetResult(target, invalid?.kind ?: AIProviderRouter.ErrorKind.INVALID_MODEL, requestId = stableRequestId)
                if (target != targets.lastOrNull()) {
                    metrics.beginFallback()
                    diagnostics?.recordEvent("EVENT", "WARNING", "AIProviderRouter", "ProviderFallback",
                        "${target.provider} model configuration was rejected; trying the next configured provider",
                        metadata = JSONObject().put("fromProvider", target.provider).put("errorType", "INVALID_MODEL").toString(),
                        taskId = taskId, correlationId = stableRequestId, outcome = "fallback")
                    onStatus("${target.provider} model is invalid. Trying a configured alternate provider...")
                }
                continue
            }

            val outputBudget = tokenManager.resolveOutputBudget(target.provider, settings.maxOutputTokens)
            val trimmedHistory = tokenManager.trimHistory(requestHistory, systemPrompt, target.provider, outputBudget)

            val res = when (target.provider) {
                "gemini" -> runGeminiLoop(
                    target = target,
                    systemPrompt = systemPrompt,
                    history = trimmedHistory,
                    maxOutputTokens = outputBudget,
                    onStatus = onStatus,
                    taskId = taskId,
                    taskSummary = taskSummary,
                    maxRounds = maxRounds,
                    metrics = metrics,
                    requestId = stableRequestId,
                    onTextDelta = { delta -> streamedOutputDelivered = true; onTextDelta(delta) },
                    onStreamReset = onStreamReset,
                    onToolExecution = { toolExecutionStarted = true },
                    taskTier = taskSpec.taskTier,
                    mayEscalateTier = { taskSpec.primaryRole == com.syna.assistant.config.ModelRole.TASK && !toolExecutionStarted },
                    sourceUserText = userText
                )
                else -> runOpenAiLoop(
                    target = target,
                    systemPrompt = systemPrompt,
                    history = trimmedHistory,
                    maxOutputTokens = outputBudget,
                    onStatus = onStatus,
                    taskId = taskId,
                    taskSummary = taskSummary,
                    maxRounds = maxRounds,
                    metrics = metrics,
                    requestId = stableRequestId,
                    onTextDelta = { delta -> streamedOutputDelivered = true; onTextDelta(delta) },
                    onStreamReset = onStreamReset,
                    onToolExecution = { toolExecutionStarted = true },
                    taskTier = taskSpec.taskTier,
                    mayEscalateTier = { taskSpec.primaryRole == com.syna.assistant.config.ModelRole.TASK && !toolExecutionStarted },
                    sourceUserText = userText
                )
            }

            if (res.isSuccess) {
                val reply = res.getOrThrow()
                if (router.isCancelled(stableRequestId)) {
                    return Result.failure(AIProviderRouter.ProviderException(
                        AIProviderRouter.ErrorKind.CANCELLED,
                        "Request cancelled.",
                        target.provider,
                        requestId = stableRequestId
                    ))
                }
                router.onTargetResult(target, null, requestId = stableRequestId)
                persistTurn(userText, reply)
                recordMetrics(metrics, complexity, "success", taskId = taskId, requestId = stableRequestId,
                    taskTier = taskSpec.taskTier)
                return Result.success(reply)
            }

            val escalation = res.exceptionOrNull() as? TierEscalationRequired
            if (escalation != null && !toolExecutionStarted && escalationCount < 2) {
                // The model returned a concrete multi-action tool plan. No action
                // has run, so changing tier cannot duplicate side effects.
                router.onTargetResult(target, null, requestId = stableRequestId)
                nextTaskTier = escalation.nextTier
                escalationSignal = escalation
                break
            }

            lastError = res.exceptionOrNull()
            val pEx = lastError as? AIProviderRouter.ProviderException
            // Report the outcome so the router rotates credentials/models next time.
            router.onTargetResult(target, pEx?.kind, pEx?.retryAfterSeconds ?: 0L, requestId = stableRequestId)
            // Fallback policy is owned by the router (single source of truth).
            // Once any answer bytes are visible, do not append a different model's answer.
            val canFallback = !streamedOutputDelivered && !toolExecutionStarted && pEx != null && AIProviderRouter.isFallbackEligible(pEx.kind)
            if (!canFallback || target == targets.lastOrNull()) break
            metrics.beginFallback()
            diagnostics?.recordEvent("EVENT", "WARNING", "AIProviderRouter", "ProviderFallback",
                "${target.provider} failed (${pEx.kind}); trying the next configured provider", metadata = JSONObject()
                    .put("fromProvider", target.provider).put("errorType", pEx.kind.name).toString(),
                taskId = taskId, correlationId = stableRequestId, outcome = "fallback")
            onStatus("${target.provider} failed. Trying a configured alternate provider...")
        }
        val escalationTier = nextTaskTier ?: break@routeTierLoop
        val escalation = escalationSignal ?: break@routeTierLoop
        val previousTier = taskSpec.taskTier
        if (streamedOutputDelivered) {
            // The WebView receives an explicit replacement event before a new
            // tier/model is asked; partial output is never concatenated.
            onStreamReset()
            streamedOutputDelivered = false
        }
        taskSpec = taskSpec.copy(taskTier = escalationTier, tierReason = "unexecuted tool plan exceeded ${previousTier.id} tier")
        escalationCount += 1
        lastError = null
        diagnostics?.recordEvent("EVENT", "INFO", "TaskClassifier", "TaskTierEscalated",
            "A model-proposed, not-yet-executed plan requires a higher task tier", metadata = JSONObject()
                .put("fromTier", previousTier.id).put("toTier", escalationTier.id)
                .put("plannedActions", escalation.plannedActions).put("escalationCount", escalationCount).toString(),
            taskId = taskId, sessionId = stableRequestId, correlationId = stableRequestId, outcome = "escalated")
        onStatus("The action plan is more involved than expected. Re-selecting a model for the ${escalationTier.id} tier...")
        }
        } finally {
            // Always revoke the task authorization when the request finishes.
            tools.releaseTask(taskId)
        }

        val finalErr = if (router.isCancelled(stableRequestId)) {
            AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED,
                "Request cancelled.",
                metrics.lastProvider,
                requestId = stableRequestId
            )
        } else lastError ?: IllegalStateException(
            "No remaining configured provider/model/credential route is currently eligible. Check models.json, .env, and recent provider cooldowns."
        )
        if ((finalErr as? AIProviderRouter.ProviderException)?.kind == AIProviderRouter.ErrorKind.CANCELLED) {
            diagnostics?.recordEvent(
                "EVENT", "INFO", "CognitiveBrain", "RequestCancelled",
                "Request stopped before a final answer was produced",
                taskId = taskId, sessionId = stableRequestId, correlationId = stableRequestId,
                outcome = "cancelled"
            )
        } else {
            diagnostics?.recordThrowable("CognitiveBrain", finalErr, "processUserMessage", taskId = taskId,
                sessionId = stableRequestId, correlationId = stableRequestId)
        }
        recordMetrics(metrics, complexity, if (router.isCancelled(stableRequestId)) "cancelled" else "failure",
            finalErr.message, taskId, stableRequestId, taskTier = taskSpec.taskTier)
        return Result.failure(finalErr)
    }

    /** Persist a completed turn only after a final answer exists. */
    private fun persistTurn(userText: String, reply: String) {
        runCatching {
            memory.appendMessage("user", userText)
            memory.appendMessage("assistant", reply)
        }.onFailure { error ->
            diagnostics?.recordError(
                "ConversationPersistFailed",
                "A completed conversation turn could not be persisted (${error.javaClass.simpleName}).",
                "CognitiveBrain", category = "WARNING", severity = "WARNING"
            )
        }
    }

    private fun executeLocalIntent(
        intent: LocalIntent,
        userText: String,
        requestId: String,
        onStatus: (String) -> Unit,
        onRequestPolicy: (Boolean) -> Unit
    ): Result<String> {
        val taskId = "task_$requestId"
        val (toolName, arguments, appScope) = when (intent) {
            is LocalIntent.ToggleTorch -> Triple("toggle_flashlight", JSONObject().put("enable", intent.enable), "")
            is LocalIntent.OpenApp -> Triple("open_app", JSONObject().put("app_name", intent.appName), intent.appName)
        }
        val taskSummary = tools.buildTaskSummary(userText, appScope)
        onStatus("Running the supported phone action...")
        if (router.isCancelled(requestId)) {
            tools.releaseTask(taskId)
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = requestId
            ))
        }
        if (tools.isTaskOrdinaryAction(toolName)) {
            onStatus("Checking task permission...")
            if (!tools.requestTaskAuthorization(taskId, taskSummary, appScope)) {
                onRequestPolicy(false)
                tools.releaseTask(taskId)
                val denied = SecurityException("The local phone action was not run because task permission was not granted.")
                diagnostics?.recordThrowable("LocalIntentDenied", denied, "CognitiveBrain.executeLocalIntent", taskId = taskId, sessionId = requestId)
                return Result.failure(denied)
            }
        }
        onRequestPolicy(true)
        return try {
            val result = tools.execute(toolName, arguments, taskId, taskSummary, userText,
                isCancelled = { router.isCancelled(requestId) })
            if (!result.optBoolean("ok", false)) {
                val message = result.optString("error", "The phone action failed or could not be verified.")
                diagnostics?.recordEvent("EVENT", "WARNING", "LocalIntent", "LocalActionFailed", "Supported local action did not succeed", metadata = JSONObject()
                    .put("tool", toolName).put("state", result.optString("state", "failed")).toString(), taskId = taskId,
                    sessionId = requestId, correlationId = requestId, outcome = "failure")
                Result.failure(IllegalStateException(message))
            } else {
                val reply = when (intent) {
                    is LocalIntent.ToggleTorch -> "Android accepted the request to turn the flashlight ${if (intent.enable) "on" else "off"}."
                    is LocalIntent.OpenApp -> {
                        val active = result.optBoolean("verified", false)
                        if (active) "Opened ${result.optString("opened", intent.appName)} and verified that it is active."
                        else "The request to open ${intent.appName} was accepted, but the active app could not be verified."
                    }
                }
                if (router.isCancelled(requestId)) {
                    return Result.failure(AIProviderRouter.ProviderException(
                        AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = requestId
                    ))
                }
                persistTurn(userText, reply)
                diagnostics?.recordEvent("EVENT", "INFO", "LocalIntent", "LocalActionCompleted", "A supported local action completed through ToolRegistry", metadata = JSONObject()
                    .put("tool", toolName).put("verified", result.optBoolean("verified", false))
                    .put("state", result.optString("state", "accepted")).toString(), taskId = taskId,
                    sessionId = requestId, correlationId = requestId, outcome = "success")
                onStatus("Action complete.")
                Result.success(reply)
            }
        } catch (error: Exception) {
            diagnostics?.recordThrowable("LocalIntent", error, "CognitiveBrain.executeLocalIntent", taskId = taskId, sessionId = requestId, correlationId = requestId)
            Result.failure(error)
        } finally {
            tools.releaseTask(taskId)
        }
    }

    // ---------------------------------------------------------------------
    // Adaptive reasoning bound + instrumentation
    // ---------------------------------------------------------------------

    /**
     * Choose a bounded reasoning limit from the request.
     *
     * Heuristics (deliberately conservative — they only change the *bound*,
     * never bypass verification):
     *  - multi-step automation keywords (open/tap/scroll/search/type across apps)
     *    -> COMPLEX
     *  - very short greetings / simple questions -> SIMPLE
     *  - everything else -> NORMAL
     */
    private fun classifyComplexity(userText: String): TaskComplexity {
        val t = userText.lowercase().trim()
        if (t.isBlank()) return TaskComplexity.NORMAL

        val automationMarkers = listOf(
            "open ", "launch", "tap", "click", "scroll", "swipe", "search",
            "type ", "send a message", "automate", "set alarm", "turn on", "turn off",
            "go to", "navigate", "read the screen", "what's on my screen", "in youtube",
            "in whatsapp", "on instagram", "in chrome", "play ",
            // Hindi / Hinglish commands
            "kholo", "khol", "chalao", "chala", "khojo", "khoj", "dhundo", "dhud",
            "tap karo", "scroll karo", "likho", "bhejo", "gaana", "gana",
            "खोलो", "खोजो", "चलाओ", "गाना", "लिखो", "भेजो", "स्क्रॉल"
        )
        val hasAutomation = automationMarkers.any { t.contains(it) }

        val simplePattern = Regex(
            "^(hi|hey|hello|yo|namaste|namaskar|thanks|thank you|ok|okay|good|" +
                "nice|cool|bye|goodbye)\\b"
        )
        val isGreeting = simplePattern.containsMatchIn(t) && t.length < 40
        val isSimpleQuestion = t.length < 24 && (
            t.startsWith("what") || t.startsWith("when") || t.startsWith("who") ||
                t.startsWith("where") || t.startsWith("time") || t.endsWith("?")
            )

        return when {
            hasAutomation -> TaskComplexity.COMPLEX
            isGreeting || isSimpleQuestion -> TaskComplexity.SIMPLE
            else -> TaskComplexity.NORMAL
        }
    }

    private fun mayUseEmergencyCredential(task: TaskSpec, failure: Throwable?): Boolean {
        if (task.primaryRole !in setOf(
                com.syna.assistant.config.ModelRole.HEAVY,
                com.syna.assistant.config.ModelRole.TASK,
                com.syna.assistant.config.ModelRole.LONG
            )) return false
        val kind = (failure as? AIProviderRouter.ProviderException)?.kind ?: return false
        return kind in setOf(
            AIProviderRouter.ErrorKind.INVALID_API_KEY,
            AIProviderRouter.ErrorKind.HTTP_401_UNAUTHORIZED,
            AIProviderRouter.ErrorKind.HTTP_403_FORBIDDEN,
            AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED,
            AIProviderRouter.ErrorKind.RATE_LIMITED,
            AIProviderRouter.ErrorKind.PROVIDER_UNAVAILABLE,
            AIProviderRouter.ErrorKind.SERVER_ERROR,
            AIProviderRouter.ErrorKind.DNS_FAILURE,
            AIProviderRouter.ErrorKind.CONNECTION_FAILURE,
            AIProviderRouter.ErrorKind.CONNECTION_TIMEOUT,
            AIProviderRouter.ErrorKind.READ_TIMEOUT,
            AIProviderRouter.ErrorKind.CALL_TIMEOUT,
            AIProviderRouter.ErrorKind.NETWORK_ERROR
        )
    }

    private fun inferTargetApp(userText: String): String {
        val text = userText.lowercase()
        return listOf("YouTube", "WhatsApp", "Instagram", "Chrome", "Settings", "Maps")
            .firstOrNull { text.contains(it.lowercase()) }
            .orEmpty()
    }

    /** Record end-to-end metrics. Reported, not used to claim improvements. */
    private fun recordMetrics(
        metrics: RequestMetrics,
        complexity: TaskComplexity,
        outcome: String,
        failureReason: String? = null,
        taskId: String = "",
        requestId: String = "",
        taskTier: TaskTier = TaskTier.NORMAL
    ) {
        val providerMs = metrics.providerNanos.get() / 1_000_000
        val toolMs = metrics.toolNanos.get() / 1_000_000
        val totalMs = (System.nanoTime() - metrics.startNanos) / 1_000_000
        val msg = buildString {
            append("complexity=${complexity.name} rounds=${metrics.rounds.get()} ")
            append("tools=${metrics.toolCalls.get()} ")
            append("providerMs=$providerMs toolMs=$toolMs totalMs=$totalMs ")
            append("timeouts=${metrics.timeoutCount.get()} retries=${metrics.retryCount.get()} ")
            append("outcome=$outcome")
            if (failureReason != null) append(" failure=${failureReason.take(120)}")
        }
        val fallbackStarted = metrics.fallbackStartedNanos.get()
        val fallbackMs = if (fallbackStarted > 0L) (System.nanoTime() - fallbackStarted) / 1_000_000L else 0L
        val metadata = JSONObject().put("complexity", complexity.name).put("taskTier", taskTier.id)
            .put("rounds", metrics.rounds.get())
            .put("toolCount", metrics.toolCalls.get()).put("providerMs", providerMs).put("toolMs", toolMs)
            .put("providerAttemptMs", metrics.providerAttemptNanos.get() / 1_000_000L)
            .put("dnsMs", if (metrics.dnsSamples.get() > 0) metrics.dnsNanos.get() / 1_000_000L else JSONObject.NULL)
            .put("connectMs", if (metrics.connectSamples.get() > 0) metrics.connectNanos.get() / 1_000_000L else JSONObject.NULL)
            .put("networkTimingAvailability", if (metrics.dnsSamples.get() + metrics.connectSamples.get() > 0) "MEASURED_WHEN_NETWORK_EVENTS_AVAILABLE" else "NOT_MEASURED")
            .put("fallbackMs", fallbackMs)
            .put("slowestProviderCallMs", metrics.providerMaxNanos.get() / 1_000_000)
            .put("providerRequestCount", metrics.providerRequestCount.get())
            .put("totalMs", totalMs).put("timeouts", metrics.timeoutCount.get()).put("retries", metrics.retryCount.get())
            .put("outcome", outcome).put("provider", metrics.lastProvider).put("model", metrics.lastModel)
        diagnostics?.recordError(type = "Perf", message = msg, source = "CognitiveBrain",
            category = "PERFORMANCE", metadata = metadata.toString(), taskId = taskId,
            sessionId = requestId, correlationId = requestId, outcome = outcome)
    }

    /** Mutable per-request instrumentation counters. */
    private class RequestMetrics(budgetMs: Long) {
        val startNanos: Long = System.nanoTime()
        val deadlineNanos: Long = startNanos + budgetMs * 1_000_000L
        val providerNanos = AtomicLong(0)
        val providerMaxNanos = AtomicLong(0)
        val providerAttemptNanos = AtomicLong(0)
        val providerRequestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val dnsNanos = AtomicLong(0)
        val connectNanos = AtomicLong(0)
        val dnsSamples = java.util.concurrent.atomic.AtomicInteger(0)
        val connectSamples = java.util.concurrent.atomic.AtomicInteger(0)
        val fallbackStartedNanos = AtomicLong(0)
        val toolNanos = AtomicLong(0)
        val rounds = java.util.concurrent.atomic.AtomicInteger(0)
        val toolCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val timeoutCount = java.util.concurrent.atomic.AtomicInteger(0)
        val retryCount = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var lastProvider: String = ""
        @Volatile var lastModel: String = ""
        fun beginFallback() { fallbackStartedNanos.compareAndSet(0L, System.nanoTime()) }
        fun recordProviderLatency(nanos: Long) {
            providerNanos.addAndGet(nanos)
            while (true) {
                val old = providerMaxNanos.get()
                if (nanos <= old || providerMaxNanos.compareAndSet(old, nanos)) break
            }
        }
    }

    private fun runGeminiLoop(
        target: AIProviderRouter.ProviderTarget,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxOutputTokens: Int,
        onStatus: (String) -> Unit,
        taskId: String? = null,
        taskSummary: String = "",
        maxRounds: Int = 6,
        metrics: RequestMetrics? = null,
        requestId: String = UUID.randomUUID().toString(),
        onTextDelta: (String) -> Unit = {},
        onStreamReset: () -> Unit = {},
        onToolExecution: () -> Unit = {},
        taskTier: TaskTier = TaskTier.NORMAL,
        mayEscalateTier: () -> Boolean = { false },
        sourceUserText: String = ""
    ): Result<String> {
        val url = router.endpointFor(target.provider, target.model, target.apiKey)
        val modelHasTools = settings.rootConfig.catalog.enabledModels(target.provider)
            .firstOrNull { it.id == target.model }?.capabilities?.tools == true
        val contents = JSONArray()
        for ((role, text) in history) {
            contents.put(JSONObject().apply {
                put("role", if (role == "assistant") "model" else "user")
                put("parts", JSONArray().put(JSONObject().put("text", text)))
            })
        }

        val toolDecls = if (modelHasTools) JSONArray().put(
            JSONObject().put("functionDeclarations", tools.getGeminiFunctionDeclarations())
        ) else JSONArray()
        val executedSignatures = HashSet<String>()

        repeat(maxRounds) { round ->
            if (router.isCancelled(requestId)) {
                return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = requestId
                ))
            }
            metrics?.rounds?.incrementAndGet()
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                put("contents", contents)
                if (modelHasTools) put("tools", toolDecls)
                put("generationConfig", JSONObject().put("maxOutputTokens", maxOutputTokens))
            }

            val t0 = System.nanoTime()
            val responseResult = router.postJsonWithRetry(target.provider, url, payload, router.headersFor(target.provider, target.apiKey),
                onAttemptFailure = { kind, retry ->
                    if (kind in setOf(AIProviderRouter.ErrorKind.TIMEOUT, AIProviderRouter.ErrorKind.CALL_TIMEOUT,
                            AIProviderRouter.ErrorKind.CONNECTION_TIMEOUT, AIProviderRouter.ErrorKind.READ_TIMEOUT)) metrics?.timeoutCount?.incrementAndGet()
                    if (retry) metrics?.retryCount?.incrementAndGet()
                }, requestId = requestId, requestDeadlineNanos = metrics?.deadlineNanos ?: Long.MAX_VALUE,
                onAttemptMetrics = { duration, dns, connect, _, _ ->
                    metrics?.providerRequestCount?.incrementAndGet()
                    metrics?.providerAttemptNanos?.addAndGet(duration * 1_000_000L)
                    dns?.let { metrics?.dnsNanos?.addAndGet(it * 1_000_000L); metrics?.dnsSamples?.incrementAndGet() }
                    connect?.let { metrics?.connectNanos?.addAndGet(it * 1_000_000L); metrics?.connectSamples?.incrementAndGet() }
                }, onTextDelta = onTextDelta, onStreamReset = onStreamReset, credentialId = target.credentialId)
            metrics?.recordProviderLatency(System.nanoTime() - t0)
            val responseJson = responseResult.getOrElse { return Result.failure(it) }

            val candidates = responseJson.optJSONArray("candidates")
                ?: return Result.failure(IllegalStateException("No response candidates from Gemini"))
            if (candidates.length() == 0) {
                return Result.failure(IllegalStateException("Empty candidates from Gemini"))
            }
            val contentObj = candidates.getJSONObject(0).optJSONObject("content")
                ?: return Result.failure(IllegalStateException("Empty content from Gemini"))

            contents.put(contentObj)
            val parts = contentObj.optJSONArray("parts") ?: JSONArray()

            val functionCalls = mutableListOf<JSONObject>()
            val textParts = StringBuilder()

            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (p.has("functionCall")) {
                    functionCalls.add(p.getJSONObject("functionCall"))
                } else if (p.has("text")) {
                    textParts.append(p.getString("text"))
                }
            }

            taskTier.nextForPlannedActions(functionCalls.size)?.let { nextTier ->
                if (mayEscalateTier()) return Result.failure(TierEscalationRequired(nextTier, functionCalls.size))
            }

            if (functionCalls.isEmpty()) {
                val finalText = textParts.toString().trim()
                // Handle explicit null/"null" from API
                if (finalText.isEmpty() || finalText.equals("null", ignoreCase = true)) {
                    return Result.failure(IllegalStateException("Empty reply from Gemini"))
                }
                return Result.success(finalText)
            }

            val responseParts = JSONArray()
            for (fc in functionCalls) {
                val fnName = fc.getString("name")
                val fnArgs = fc.optJSONObject("args") ?: JSONObject()
                val sig = "$fnName:${fnArgs}"
                val toolOut = if (!executedSignatures.add(sig)) {
                    JSONObject().put("ok", false).put("state", "skipped_duplicate").put("error", "Duplicate tool call prevented.")
                } else {
                    if (router.isCancelled(requestId)) {
                        return Result.failure(AIProviderRouter.ProviderException(
                            AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = requestId
                        ))
                    }
                    onStatus("Running $fnName...")
                    metrics?.toolCalls?.incrementAndGet()
                    val tt0 = System.nanoTime()
                    onToolExecution()
                    val out = tools.execute(fnName, fnArgs, taskId, taskSummary, sourceUserText,
                        isCancelled = { router.isCancelled(requestId) })
                    metrics?.toolNanos?.addAndGet(System.nanoTime() - tt0)
                    out
                }
                if (router.isCancelled(requestId)) {
                    return Result.failure(AIProviderRouter.ProviderException(
                        AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = requestId
                    ))
                }
                responseParts.put(JSONObject().apply {
                    put("functionResponse", JSONObject().apply {
                        put("name", fnName)
                        put("response", JSONObject().put("result", toolOut))
                    })
                })
            }

            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", responseParts)
            })
        }

        return Result.failure(
            IllegalStateException("Reasoning limit reached ($maxRounds rounds) without a final answer. Try a simpler request.")
        )
    }

    private fun runOpenAiLoop(
        target: AIProviderRouter.ProviderTarget,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxOutputTokens: Int,
        onStatus: (String) -> Unit,
        taskId: String? = null,
        taskSummary: String = "",
        maxRounds: Int = 6,
        metrics: RequestMetrics? = null,
        requestId: String = UUID.randomUUID().toString(),
        onTextDelta: (String) -> Unit = {},
        onStreamReset: () -> Unit = {},
        onToolExecution: () -> Unit = {},
        taskTier: TaskTier = TaskTier.NORMAL,
        mayEscalateTier: () -> Boolean = { false },
        sourceUserText: String = ""
    ): Result<String> {
        val url = router.endpointFor(target.provider, target.model, target.apiKey)
        val headers = router.headersFor(target.provider, target.apiKey)
        val modelHasTools = settings.rootConfig.catalog.enabledModels(target.provider)
            .firstOrNull { it.id == target.model }?.capabilities?.tools == true

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, text) in history) {
                put(JSONObject().put("role", role).put("content", text))
            }
        }
        val toolDefs = tools.getOpenAiTools()
        val executedSignatures = HashSet<String>()

        repeat(maxRounds) { round ->
            if (router.isCancelled(requestId)) {
                return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = requestId
                ))
            }
            metrics?.rounds?.incrementAndGet()
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("model", target.model)
                put("messages", messages)
                if (modelHasTools) put("tools", toolDefs)
                put("max_tokens", maxOutputTokens)
            }

            val t0 = System.nanoTime()
            val responseResult = router.postJsonWithRetry(target.provider, url, payload, headers,
                onAttemptFailure = { kind, retry ->
                    if (kind in setOf(AIProviderRouter.ErrorKind.TIMEOUT, AIProviderRouter.ErrorKind.CALL_TIMEOUT,
                            AIProviderRouter.ErrorKind.CONNECTION_TIMEOUT, AIProviderRouter.ErrorKind.READ_TIMEOUT)) metrics?.timeoutCount?.incrementAndGet()
                    if (retry) metrics?.retryCount?.incrementAndGet()
                }, requestId = requestId, requestDeadlineNanos = metrics?.deadlineNanos ?: Long.MAX_VALUE,
                onAttemptMetrics = { duration, dns, connect, _, _ ->
                    metrics?.providerRequestCount?.incrementAndGet()
                    metrics?.providerAttemptNanos?.addAndGet(duration * 1_000_000L)
                    dns?.let { metrics?.dnsNanos?.addAndGet(it * 1_000_000L); metrics?.dnsSamples?.incrementAndGet() }
                    connect?.let { metrics?.connectNanos?.addAndGet(it * 1_000_000L); metrics?.connectSamples?.incrementAndGet() }
                }, onTextDelta = onTextDelta, onStreamReset = onStreamReset, credentialId = target.credentialId)
            metrics?.recordProviderLatency(System.nanoTime() - t0)
            val responseJson = responseResult.getOrElse { return Result.failure(it) }

            val choices = responseJson.optJSONArray("choices")
                ?: return Result.failure(IllegalStateException("No choices from ${target.provider}"))
            if (choices.length() == 0) {
                return Result.failure(IllegalStateException("Empty choices from ${target.provider}"))
            }
            val message = choices.getJSONObject(0).getJSONObject("message")
            messages.put(message)

            val toolCalls = message.optJSONArray("tool_calls")
            if (toolCalls == null || toolCalls.length() == 0) {
                val reply = message.optString("content", "").trim()
                // Handle explicit null/"null" from API
                if (reply.isEmpty() || reply.equals("null", ignoreCase = true)) {
                    return Result.failure(IllegalStateException("Empty reply from ${target.provider}"))
                }
                return Result.success(reply)
            }

            taskTier.nextForPlannedActions(toolCalls.length())?.let { nextTier ->
                if (mayEscalateTier()) return Result.failure(TierEscalationRequired(nextTier, toolCalls.length()))
            }

            for (i in 0 until toolCalls.length()) {
                val tc = toolCalls.getJSONObject(i)
                val tcId = tc.getString("id")
                val fn = tc.getJSONObject("function")
                val fnName = fn.getString("name")
                val fnArgs = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                val sig = "$fnName:${fnArgs}"

                val toolOut = if (!executedSignatures.add(sig)) {
                    JSONObject().put("ok", false).put("state", "skipped_duplicate").put("error", "Duplicate tool call prevented.")
                } else {
                    if (router.isCancelled(requestId)) {
                        return Result.failure(AIProviderRouter.ProviderException(
                            AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = requestId
                        ))
                    }
                    onStatus("Running $fnName...")
                    metrics?.toolCalls?.incrementAndGet()
                    val tt0 = System.nanoTime()
                    onToolExecution()
                    val out = tools.execute(fnName, fnArgs, taskId, taskSummary, sourceUserText,
                        isCancelled = { router.isCancelled(requestId) })
                    metrics?.toolNanos?.addAndGet(System.nanoTime() - tt0)
                    out
                }
                if (router.isCancelled(requestId)) {
                    return Result.failure(AIProviderRouter.ProviderException(
                        AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = requestId
                    ))
                }
                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", tcId)
                    put("content", toolOut.toString())
                })
            }
        }

        return Result.failure(
            IllegalStateException("Reasoning limit reached ($maxRounds rounds) without a final answer. Try a simpler request.")
        )
    }
}
