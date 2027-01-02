package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.diagnostics.RequestLatencyTrace
import com.syna.assistant.intelligence.WeatherService
import com.syna.assistant.memory.CentralMemory
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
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

private data class ValidatedToolCall(val id: String, val name: String, val arguments: JSONObject)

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
    private val diagnostics: DiagnosticsManager? = null,
    private val weather: WeatherService? = null
) {
    private val completedRoutes = ConcurrentHashMap<String, Pair<String, String>>()

    /** Returns and consumes the successful provider/model attribution for one request. */
    fun consumeSuccessfulRoute(requestId: String): Pair<String, String>? = completedRoutes.remove(requestId)

    /**
     * Clears a pending "which city?" weather follow-up when a local fast-path turn
     * (such as a greeting) takes over, mirroring the normal weather abandonment rule.
     */
    fun clearPendingWeather(requestId: String = "") {
        val cleared = synchronized(weatherLock) {
            val pending = pendingWeatherLocation
            pendingWeatherLocation = false
            pending
        }
        if (cleared) diagnostics?.recordEvent(
            "EVENT", "INFO", "Weather", "WeatherLocationPromptAbandoned",
            "The pending weather location question was cleared by an unrelated message",
            sessionId = requestId, correlationId = requestId, outcome = "cleared"
        )
    }
    // Weather pending context must survive between two separate user messages.
    // It is deliberately in-memory: it is short-lived conversational state, not
    // a durable memory fact.
    private val weatherLock = Any()
    private var pendingWeatherLocation = false
    private var lastWeatherLocation = ""

    fun processUserMessage(
        userText: String,
        onStatus: (String) -> Unit,
        requestId: String = UUID.randomUUID().toString(),
        onTextDelta: (String) -> Unit = {},
        onStreamReset: () -> Unit = {},
        onRequestPolicy: (continueWhileBackgrounded: Boolean) -> Unit = {},
        retrievedContext: String = "",
        latencyTrace: RequestLatencyTrace? = null
    ): Result<String> {
        val stableRequestId = requestId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
            .ifBlank { UUID.randomUUID().toString() }
        completedRoutes.remove(stableRequestId)
        if (router.isCancelled(stableRequestId)) {
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = stableRequestId
            ))
        }

        // Weather is a deterministic local capability. It is resolved before
        // local intents, task classification and provider selection so a Groq
        // rate limit or a missing route cannot break a weather answer.
        val pendingWeather = synchronized(weatherLock) { pendingWeatherLocation }
        val weatherIntent = WeatherIntentParser.resolve(userText, pendingWeather)
        if (weatherIntent == null && pendingWeather) {
            synchronized(weatherLock) { pendingWeatherLocation = false }
            diagnostics?.recordEvent("EVENT", "INFO", "Weather", "WeatherLocationPromptAbandoned",
                "The pending weather location question was cleared by an unrelated message",
                sessionId = stableRequestId, correlationId = stableRequestId, outcome = "cleared")
        }
        if (weatherIntent is WeatherIntent.LocationFollowUp) {
            return executeWeatherTurn(weatherIntent.location, userText, stableRequestId, onStatus)
        }
        var weatherBlock: String? = null
        var weatherSucceeded = false
        var effectiveUserText = userText
        if (weatherIntent is WeatherIntent.Request) {
            val requested = weatherIntent.location.ifBlank {
                synchronized(weatherLock) { lastWeatherLocation }
            }
            if (weatherIntent.residual.isBlank()) {
                return executeWeatherTurn(requested, userText, stableRequestId, onStatus)
            }
            // Combined request: run weather locally first, then send only the
            // residual conversational part to a model. No model call is made
            // just to format weather.
            onStatus("Checking the weather...")
            val result = fetchWeather(requested)
            weatherBlock = WeatherReplyFormatter.format(result, requested)
            weatherSucceeded = result.optBoolean("ok", false)
            updateWeatherContext(result, requested)
            effectiveUserText = weatherIntent.residual
            diagnostics?.recordEvent("EVENT", "INFO", "Weather", "CombinedRequestSplit",
                "Weather was handled locally and the conversational remainder was routed separately",
                metadata = JSONObject().put("weatherOk", weatherSucceeded)
                    .put("weatherState", result.optString("state", "unknown"))
                    .put("residualChars", effectiveUserText.length)
                    .put("usedProviderForWeather", false).toString(),
                sessionId = stableRequestId, correlationId = stableRequestId,
                outcome = if (weatherSucceeded) "weather_success" else "weather_failed")
            if (router.isCancelled(stableRequestId)) {
                return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = stableRequestId
                ))
            }
        }

        // Exact, locally supported commands go through the existing ToolRegistry
        // before task classification or provider selection.
        LocalIntentMatcher.match(userText)?.let { intent ->
            return executeLocalIntent(intent, userText, stableRequestId, onStatus, onRequestPolicy)
        }

        // Classify first: task type drives both the reasoning bound and the
        // models the router is allowed to consider.
        val classificationStartedNanos = System.nanoTime()
        val complexity = classifyComplexity(effectiveUserText)
        var taskSpec = TaskClassifier.classify(effectiveUserText)
        latencyTrace?.addDuration("intentClassificationMs", System.nanoTime() - classificationStartedNanos)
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
        val targetHint = inferTargetApp(effectiveUserText)
        val automationIntent = "tool_calling" in taskSpec.requiredCapabilities &&
            !effectiveUserText.trim().lowercase().startsWith("how to ")
        var backgroundAutomationAllowed = false

        // One bounded task authorization per request. Ordinary automation actions
        // inside this request share it; it is revoked when the request ends.
        val taskId = "task_$stableRequestId"
        val taskSummary = tools.buildTaskSummary(effectiveUserText, targetHint)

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

        val promptStartedNanos = System.nanoTime()
        val systemPrompt = promptBuilder.buildSystemPrompt(effectiveUserText, retrievedContext)
        latencyTrace?.addDuration("promptConstructionMs", System.nanoTime() - promptStartedNanos)
        // Read prior turns before this request is persisted. The current utterance
        // is added in memory so it reaches the provider even if history storage is
        // full or the text is rejected by the secret filter.
        val rawHistory = memory.getRecentMessages(18)
        val requestHistory = rawHistory + ("user" to effectiveUserText)

        var lastError: Throwable? = null
        var streamedOutputDelivered = false
        var toolExecutionStarted = false
        var escalationCount = 0
        var providerSelectionRecorded = false

        try {
        routeTierLoop@ while (true) {
        val maxRounds = if (taskSpec.primaryRole == com.syna.assistant.config.ModelRole.TASK) {
            taskSpec.taskTier.maxRounds
        } else complexity.maxRounds
        val providerSelectionStartedNanos = System.nanoTime()
        val normalTargets = router.resolveTargets(taskSpec).filter(router::isTargetEligible)
        val emergencyTargets = if (taskSpec.primaryRole in setOf(
                com.syna.assistant.config.ModelRole.HEAVY,
                com.syna.assistant.config.ModelRole.TASK,
                com.syna.assistant.config.ModelRole.LONG
            )) router.resolveEmergencyTargets(taskSpec) else emptyList()
        val targets = normalTargets + emergencyTargets
        if (!providerSelectionRecorded) {
            latencyTrace?.addDuration("providerSelectionMs", System.nanoTime() - providerSelectionStartedNanos)
            providerSelectionRecorded = true
        }
        if (targets.isEmpty()) {
            val explanation = router.explainNoEligibleRoute(taskSpec)
            lastError = AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.NO_ELIGIBLE_ROUTE,
                explanation,
                "local",
                requestId = stableRequestId
            )
            // Stable message for duplicate grouping; the changing cooldown
            // detail stays in metadata as evidence.
            diagnostics?.recordError(
                type = "ProviderRouteUnavailable",
                message = "No eligible provider route remained after credential, capability and cooldown checks.",
                source = "CognitiveBrain.resolveTargets",
                metadata = JSONObject().put("role", taskSpec.primaryRole.name)
                    .put("taskTier", taskSpec.taskTier.id)
                    .put("requiredCapabilities", taskSpec.requiredCapabilities.sorted())
                    .put("detail", explanation).toString(),
                taskId = taskId, sessionId = stableRequestId, correlationId = stableRequestId,
                outcome = "route_unavailable",
                recoveryAction = "report_measured_route_state",
                recoverySucceeded = false
            )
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
                    sourceUserText = effectiveUserText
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
                    sourceUserText = effectiveUserText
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
                completedRoutes[stableRequestId] = target.provider to target.model
                val finalReply = if (!weatherBlock.isNullOrBlank()) {
                    // Partial success in the other direction: the model answered
                    // even though the weather lookup failed, and the honest
                    // weather question is still shown.
                    WeatherReplyFormatter.combine(reply, weatherBlock!!)
                } else reply
                persistTurn(userText, finalReply)
                if (!weatherBlock.isNullOrBlank()) {
                    diagnostics?.recordEvent("EVENT", "INFO", "CognitiveBrain", "CombinedResponseComposed",
                        "A combined weather/conversation answer was returned",
                        metadata = JSONObject().put("weatherOk", weatherSucceeded)
                            .put("conversationOk", true).put("provider", target.provider)
                            .put("model", target.model).toString(),
                        taskId = taskId, sessionId = stableRequestId, correlationId = stableRequestId,
                        outcome = if (weatherSucceeded) "success" else "partial_success")
                }
                recordMetrics(metrics, complexity, "success", taskId = taskId, requestId = stableRequestId,
                    taskTier = taskSpec.taskTier)
                return Result.success(finalReply)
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
        recordMetrics(metrics, complexity, if (router.isCancelled(stableRequestId)) "cancelled"
            else if (!weatherBlock.isNullOrBlank() && weatherSucceeded) "partial_success" else "failure",
            finalErr.message, taskId, stableRequestId, taskTier = taskSpec.taskTier)
        // Partial success: the deterministic weather answer survives a provider
        // failure instead of being erased by it.
        if ((finalErr as? AIProviderRouter.ProviderException)?.kind != AIProviderRouter.ErrorKind.CANCELLED &&
            weatherSucceeded && !weatherBlock.isNullOrBlank()
        ) {
            persistTurn(userText, weatherBlock!!)
            diagnostics?.recordEvent("EVENT", "WARNING", "CognitiveBrain", "PartialSuccessPreserved",
                "The weather answer was preserved after the conversational part failed",
                metadata = JSONObject().put("failedPart", "conversation")
                    .put("errorType", (finalErr as? AIProviderRouter.ProviderException)?.kind?.name ?: finalErr.javaClass.simpleName)
                    .toString(),
                taskId = taskId, sessionId = stableRequestId, correlationId = stableRequestId,
                outcome = "partial_success")
            return Result.success(weatherBlock!!)
        }
        return Result.failure(finalErr)
    }

    /**
     * Ordinary Private Mode conversation through the existing provider/model routing.
     * It uses only ephemeral private chat history/archive context, never reads or writes
     * permanent memory or normal chat history, and never exposes device tools.
     */
    fun processPrivateUserMessage(
        userText: String,
        privateHistory: List<Pair<String, String>>,
        privateArchiveContext: String = "",
        onStatus: (String) -> Unit = {},
        requestId: String = UUID.randomUUID().toString(),
        onTextDelta: (String) -> Unit = {},
        onStreamReset: () -> Unit = {},
        latencyTrace: RequestLatencyTrace? = null
    ): Result<String> {
        val stableRequestId = requestId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
            .ifBlank { UUID.randomUUID().toString() }
        if (router.isCancelled(stableRequestId)) {
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = stableRequestId
            ))
        }
        val classificationStartedNanos = System.nanoTime()
        val classified = TaskClassifier.classify(userText, hasImage = false)
        latencyTrace?.addDuration("intentClassificationMs", System.nanoTime() - classificationStartedNanos)
        // Private Mode is conversation-only: TASK/tool/vision routes are never selected.
        val taskSpec = classified.copy(
            primaryRole = if (classified.primaryRole == com.syna.assistant.config.ModelRole.TASK)
                com.syna.assistant.config.ModelRole.CHAT else classified.primaryRole,
            additionalRoles = emptySet(),
            requiredCapabilities = emptySet(),
            inputModalities = setOf("text"),
            hasImagePayload = false,
            taskTier = TaskTier.NORMAL
        )
        val providerSelectionStartedNanos = System.nanoTime()
        val targets = router.resolveTargets(taskSpec).filter(router::isTargetEligible)
        latencyTrace?.addDuration("providerSelectionMs", System.nanoTime() - providerSelectionStartedNanos)
        if (targets.isEmpty()) {
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.NO_ELIGIBLE_ROUTE,
                router.explainNoEligibleRoute(taskSpec),
                "local",
                requestId = stableRequestId
            ))
        }
        val promptStartedNanos = System.nanoTime()
        val systemPrompt = buildPrivateSystemPrompt(privateArchiveContext)
        latencyTrace?.addDuration("promptConstructionMs", System.nanoTime() - promptStartedNanos)
        val boundedHistory = privateHistory.takeLast(12)
            .filter { (role, text) -> text.isNotBlank() && !MemoryStoragePolicyAppearsSecret(text) }
        val deadlineNanos = System.nanoTime() + 45_000_000_000L
        var lastError: Throwable? = null
        var streamedOutputDelivered = false
        onStatus("Thinking privately...")
        for (target in targets) {
            if (router.isCancelled(stableRequestId)) {
                return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = stableRequestId
                ))
            }
            if (System.nanoTime() >= deadlineNanos) {
                lastError = AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.CALL_TIMEOUT,
                    "SYNA's Private Mode request time budget expired before another route could be attempted.",
                    target.provider, requestId = stableRequestId
                )
                break
            }
            if (!router.isTargetEligible(target)) continue
            val validated = router.validateModelForProvider(target.provider, target.model)
            if (validated.isFailure) {
                lastError = validated.exceptionOrNull()
                val invalid = lastError as? AIProviderRouter.ProviderException
                router.onTargetResult(target, invalid?.kind ?: AIProviderRouter.ErrorKind.INVALID_MODEL, requestId = stableRequestId)
                continue
            }
            val outputBudget = tokenManager.resolveOutputBudget(target.provider, settings.maxOutputTokens)
            val trimmedHistory = tokenManager.trimHistory(boundedHistory + ("user" to userText), systemPrompt, target.provider, outputBudget)
            val res = if (target.provider == "gemini") {
                runPrivateGemini(
                    target, systemPrompt, trimmedHistory, outputBudget, stableRequestId, deadlineNanos,
                    onTextDelta = { delta -> streamedOutputDelivered = true; onTextDelta(delta) },
                    onStreamReset = onStreamReset
                )
            } else {
                runPrivateOpenAi(
                    target, systemPrompt, trimmedHistory, outputBudget, stableRequestId, deadlineNanos,
                    onTextDelta = { delta -> streamedOutputDelivered = true; onTextDelta(delta) },
                    onStreamReset = onStreamReset
                )
            }
            if (res.isSuccess) {
                if (router.isCancelled(stableRequestId)) {
                    return Result.failure(AIProviderRouter.ProviderException(
                        AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", target.provider, requestId = stableRequestId
                    ))
                }
                router.onTargetResult(target, null, requestId = stableRequestId)
                return res
            }
            lastError = res.exceptionOrNull()
            val pEx = lastError as? AIProviderRouter.ProviderException
            router.onTargetResult(target, pEx?.kind, pEx?.retryAfterSeconds ?: 0L, requestId = stableRequestId)
            val canFallback = !streamedOutputDelivered && pEx != null && AIProviderRouter.isFallbackEligible(pEx.kind)
            if (!canFallback || target == targets.lastOrNull()) break
            onStatus("${target.provider} failed. Trying a configured alternate provider privately...")
        }
        val finalError = lastError ?: AIProviderRouter.ProviderException(
            AIProviderRouter.ErrorKind.NO_ELIGIBLE_ROUTE,
            "No configured provider route is currently eligible for Private Mode conversation.",
            "local", requestId = stableRequestId
        )
        if ((finalError as? AIProviderRouter.ProviderException)?.kind != AIProviderRouter.ErrorKind.CANCELLED) {
            diagnostics?.recordThrowable("CognitiveBrain", finalError, "processPrivateUserMessage",
                sessionId = stableRequestId, correlationId = stableRequestId)
        }
        return Result.failure(finalError)
    }

    private fun buildPrivateSystemPrompt(privateArchiveContext: String): String {
        val userName = settings.userName.ifBlank { "Friend" }
        return buildString {
            appendLine("You are SYNA in Private Mode on ${userName}'s Android phone. Answer ordinary conversation naturally and concisely in the user's language (Hindi, Hinglish, or English).")
            appendLine("- This Private Mode conversation is isolated from Normal Mode memory, chat history, Google Drive, and permanent learning memory.")
            appendLine("- Local Private Mode storage is AES-GCM encrypted with Android Keystore; its chat context expires after 12 hours or when leaving Private Mode.")
            appendLine("- Ordinary Private Mode messages are sent to the selected external AI provider through SYNA's configured routing, so that provider may process the message under its own policy. Do not claim end-to-end privacy from the provider; SYNA encrypts local storage only.")
            appendLine("- Do not call device tools, inspect screens, run automation, or claim a phone action was performed.")
            appendLine("- Never repeat passwords, API keys, tokens, or other credentials. Sensitive storage requests are handled locally before any model call.")
            appendLine("- Never invent private archive content. Use only the provided non-secret archive excerpts, and say so if the answer is not available.")
            if (privateArchiveContext.isNotBlank()) {
                appendLine()
                appendLine("Encrypted Private Mode archive excerpts (non-secret; session-only context):")
                appendLine(privateArchiveContext.take(2_800))
            }
        }
    }

    private fun runPrivateGemini(
        target: AIProviderRouter.ProviderTarget,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxOutputTokens: Int,
        requestId: String,
        deadlineNanos: Long,
        onTextDelta: (String) -> Unit,
        onStreamReset: () -> Unit
    ): Result<String> {
        val url = router.endpointFor(target.provider, target.model, target.apiKey)
        val contents = JSONArray()
        for ((role, text) in history) {
            contents.put(JSONObject().apply {
                put("role", if (role == "assistant") "model" else "user")
                put("parts", JSONArray().put(JSONObject().put("text", text)))
            })
        }
        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", contents)
            put("generationConfig", JSONObject().put("maxOutputTokens", maxOutputTokens))
        }
        val response = router.postJsonWithRetry(
            target.provider, url, payload, router.headersFor(target.provider, target.apiKey),
            requestId = requestId, requestDeadlineNanos = deadlineNanos,
            onTextDelta = onTextDelta, onStreamReset = onStreamReset, credentialId = target.credentialId
        )
        val responseJson = response.getOrElse { return Result.failure(it) }
        val candidates = responseJson.optJSONArray("candidates")
            ?: return Result.failure(IllegalStateException("No response candidates from ${target.provider}"))
        if (candidates.length() == 0) return Result.failure(IllegalStateException("Empty candidates from ${target.provider}"))
        val contentObj = candidates.getJSONObject(0).optJSONObject("content")
            ?: return Result.failure(IllegalStateException("Empty content from ${target.provider}"))
        val parts = contentObj.optJSONArray("parts") ?: JSONArray()
        val text = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.has("text")) append(part.optString("text"))
            }
        }.trim()
        if (text.isEmpty() || text.equals("null", true)) {
            return Result.failure(IllegalStateException("Empty reply from ${target.provider}"))
        }
        return Result.success(text)
    }

    private fun runPrivateOpenAi(
        target: AIProviderRouter.ProviderTarget,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxOutputTokens: Int,
        requestId: String,
        deadlineNanos: Long,
        onTextDelta: (String) -> Unit,
        onStreamReset: () -> Unit
    ): Result<String> {
        val url = router.endpointFor(target.provider, target.model, target.apiKey)
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, text) in history) put(JSONObject().put("role", role).put("content", text))
        }
        val payload = JSONObject().apply {
            put("model", target.model)
            put("messages", messages)
            put("max_tokens", maxOutputTokens)
        }
        val response = router.postJsonWithRetry(
            target.provider, url, payload, router.headersFor(target.provider, target.apiKey),
            requestId = requestId, requestDeadlineNanos = deadlineNanos,
            onTextDelta = onTextDelta, onStreamReset = onStreamReset, credentialId = target.credentialId
        )
        val responseJson = response.getOrElse { return Result.failure(it) }
        val choices = responseJson.optJSONArray("choices")
            ?: return Result.failure(IllegalStateException("No choices from ${target.provider}"))
        if (choices.length() == 0) return Result.failure(IllegalStateException("Empty choices from ${target.provider}"))
        val message = choices.getJSONObject(0).getJSONObject("message")
        val text = message.optString("content", "").trim()
        if (text.isEmpty() || text.equals("null", true)) {
            return Result.failure(IllegalStateException("Empty reply from ${target.provider}"))
        }
        return Result.success(text)
    }

    private fun MemoryStoragePolicyAppearsSecret(text: String): Boolean =
        com.syna.assistant.memory.MemoryStoragePolicy.appearsToContainSecret(text)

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

    /**
     * Answer a weather request entirely from local state and Open-Meteo.
     *
     * A missing location is a successful conversational turn: SYNA asks for a
     * city and remembers that it is waiting for one. No provider is contacted.
     */
    private fun executeWeatherTurn(
        location: String,
        userText: String,
        requestId: String,
        onStatus: (String) -> Unit
    ): Result<String> {
        onStatus("Checking the weather...")
        val result = fetchWeather(location)
        if (router.isCancelled(requestId)) {
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = requestId
            ))
        }
        updateWeatherContext(result, location)
        val reply = WeatherReplyFormatter.format(result, location)
        val ok = result.optBoolean("ok", false)
        diagnostics?.recordEvent(
            category = if (ok) "EVENT" else "WARNING",
            severity = if (ok) "INFO" else "WARNING",
            component = "Weather",
            eventType = "WeatherResolved",
            message = if (ok) "Weather was retrieved from the deterministic local route"
                else "Weather could not be retrieved; an honest follow-up was returned",
            metadata = JSONObject().put("state", result.optString("state", "unknown"))
                .put("verified", result.optBoolean("verified", false))
                .put("hasLocation", location.isNotBlank())
                .put("providerCall", false).toString(),
            sessionId = requestId, correlationId = requestId,
            outcome = if (ok) "success" else result.optString("state", "failed")
        )
        if (router.isCancelled(requestId)) {
            return Result.failure(AIProviderRouter.ProviderException(
                AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = requestId
            ))
        }
        persistTurn(userText, reply)
        onStatus(if (ok) "Weather ready." else "Waiting for a city...")
        return Result.success(reply)
    }

    private fun fetchWeather(location: String): JSONObject = try {
        weather?.currentWeather(location.trim())
            ?: JSONObject().put("ok", false).put("state", "unsupported")
                .put("error", "Weather retrieval is not configured in this build.")
    } catch (error: Exception) {
        diagnostics?.recordThrowable("Weather", error, "CognitiveBrain.fetchWeather")
        JSONObject().put("ok", false).put("state", "weather_unavailable")
            .put("error", "The weather service could not be reached.")
    }

    /**
     * Keep the pending-location question and the last explicitly named city.
     * Only a successful explicit request becomes reusable context; device
     * location answers are not stored as if the user had named a city.
     */
    private fun updateWeatherContext(result: JSONObject, requestedLocation: String) {
        val state = result.optString("state")
        val needsLocation = result.optBoolean("needsLocation", false) ||
            state in setOf("location_permission_required", "location_unavailable", "location_not_found")
        synchronized(weatherLock) {
            pendingWeatherLocation = needsLocation
            if (result.optBoolean("ok", false) && requestedLocation.isNotBlank()) {
                lastWeatherLocation = requestedLocation.trim()
            }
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
            is LocalIntent.PlayYouTube -> Triple("play_youtube", JSONObject().put("query", intent.query), "YouTube")
        }
        val taskSummary = tools.buildTaskSummary(userText, appScope)
        onStatus(if (intent is LocalIntent.PlayYouTube) "Opening YouTube search results..." else "Running the supported phone action...")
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
            if (intent is LocalIntent.PlayYouTube) {
                // A stage-specific observation ("results not observable",
                // "playback paused") is an honest answer, not a transport
                // failure. Only cancellation is treated as a failed request.
                if (router.isCancelled(requestId) || result.optString("state") == "cancelled") {
                    return Result.failure(AIProviderRouter.ProviderException(
                        AIProviderRouter.ErrorKind.CANCELLED, "Request cancelled.", "local", requestId = requestId
                    ))
                }
                val reply = youtubePlaybackReply(intent.query, result)
                persistTurn(userText, reply)
                diagnostics?.recordEvent(
                    category = if (result.optBoolean("ok", false)) "EVENT" else "WARNING",
                    severity = if (result.optBoolean("ok", false)) "INFO" else "WARNING",
                    component = "YouTube",
                    eventType = "YouTubePlaybackResolved",
                    message = "YouTube playback result was reported from accessible UI state",
                    metadata = JSONObject().put("state", result.optString("state", "unknown"))
                        .put("verified", result.optBoolean("verified", false))
                        .put("queryLength", intent.query.length)
                        .put("candidateObserved", result.optString("candidate").isNotBlank()).toString(),
                    taskId = taskId, sessionId = requestId, correlationId = requestId,
                    outcome = result.optString("state", "failed")
                )
                onStatus("Action complete.")
                return Result.success(reply)
            }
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
                    is LocalIntent.PlayYouTube -> youtubePlaybackReply(intent.query, result)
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

    /**
     * Truthful, stage-specific wording for a YouTube attempt. Playback is only
     * claimed for `playback_active`, which comes from an accessible Pause
     * control. Every other state names exactly what was observed.
     */
    private fun youtubePlaybackReply(query: String, result: JSONObject): String {
        val state = result.optString("state", "failed")
        val candidate = result.optString("candidate").trim().take(90)
        val quotedQuery = "\"${query.take(90)}\""
        if (result.optBoolean("ok", false) && result.optBoolean("verified", false) && state == "playback_active") {
            return if (candidate.isNotBlank()) {
                "YouTube is playing \"$candidate\". Playback is confirmed by the player's accessible pause control."
            } else {
                "YouTube is playing. Playback is confirmed by the player's accessible pause control."
            }
        }
        return when (state) {
            "results_not_observable" ->
                "I opened YouTube search results for $quotedQuery, but no accessible video result could be identified. Nothing was played."
            "youtube_not_foreground" ->
                "YouTube opened, but another app stayed in the foreground, so I did not play anything."
            "playback_paused" ->
                "I opened a video for $quotedQuery, but the player shows a Play control, so playback is not confirmed."
            "not_observable" ->
                "I opened YouTube for $quotedQuery, but YouTube did not expose accessible play/pause controls, so playback is not confirmed."
            "result_click_rejected" ->
                "I found a result for $quotedQuery, but YouTube rejected the click, so nothing is playing."
            "left_youtube" ->
                "YouTube left the foreground before playback could be confirmed, so I cannot claim it is playing."
            "launch_failed" ->
                "I could not open YouTube: ${result.optString("error", "the launch was rejected.")}"
            "cancelled" ->
                "The YouTube request was stopped, so nothing is playing."
            "wrong_target" ->
                "The screen was not a YouTube window, so playback was not verified."
            "window_unavailable" ->
                "The YouTube window was not available, so playback was not verified."
            else -> {
                val detail = result.optString("error").trim()
                if (detail.isNotEmpty()) "The YouTube request did not complete: $detail"
                else "The YouTube request reached state '$state', but playback could not be verified."
            }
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

    /**
     * Records a rejected model-proposed tool call with safe, structured
     * diagnostics. Raw argument values are intentionally never stored.
     */
    private fun recordToolCallRejection(
        target: AIProviderRouter.ProviderTarget,
        rejection: ToolCallValidator.Rejection,
        requestId: String,
        taskId: String?,
        recoveryScheduled: Boolean
    ) {
        diagnostics?.recordError(
            type = "ToolCallRejected",
            message = rejection.safeMessage(),
            source = "CognitiveBrain",
            category = "ERROR",
            severity = "WARNING",
            metadata = JSONObject()
                .put("component", "CognitiveBrain")
                .put("operation", "validate_tool_call")
                .put("provider", target.provider)
                .put("model", target.model)
                .put("tool", rejection.tool.ifBlank { "unspecified" })
                .put("field", rejection.field.ifBlank { "unspecified" })
                .put("failureCategory", rejection.category)
                .put("retryState", if (recoveryScheduled) "recovering_once" else "exhausted")
                .put("recoveryAction", if (recoveryScheduled) "bounded_correction_prompt" else "fail_request")
                .put("recoveryScheduled", recoveryScheduled)
                .put("timestamp", System.currentTimeMillis())
                .put("sessionId", requestId)
                .put("correlationId", requestId)
                .toString(),
            taskId = taskId.orEmpty(),
            sessionId = requestId,
            correlationId = requestId,
            outcome = if (recoveryScheduled) "recovery_scheduled" else "rejected",
            recoveryAction = if (recoveryScheduled) "bounded_correction_prompt" else "fail_request",
            recoverySucceeded = if (recoveryScheduled) null else false
        )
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
        var toolCallRecoveryUsed = false
        val toolDeclarations = tools.getGeminiFunctionDeclarations()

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
            val parts = contentObj.optJSONArray("parts") ?: JSONArray()

            val rawFunctionCalls = mutableListOf<JSONObject>()
            val textParts = StringBuilder()

            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.has("functionCall")) {
                    p.optJSONObject("functionCall")?.let { rawFunctionCalls.add(it) }
                } else if (p.has("text")) {
                    textParts.append(p.optString("text"))
                }
            }

            if (rawFunctionCalls.isEmpty()) {
                val finalText = textParts.toString().trim()
                // Handle explicit null/"null" from API
                if (finalText.isEmpty() || finalText.equals("null", ignoreCase = true)) {
                    return Result.failure(IllegalStateException("Empty reply from Gemini"))
                }
                return Result.success(finalText)
            }

            val validatedCalls = mutableListOf<ValidatedToolCall>()
            var rejection: ToolCallValidator.Rejection? = null
            for (rawCall in rawFunctionCalls) {
                val fnName = rawCall.optString("name")
                val hasArgs = rawCall.has("args") && !rawCall.isNull("args")
                val fnArgs = if (hasArgs) rawCall.optJSONObject("args") else null
                val error = if (hasArgs && fnArgs == null) {
                    ToolCallValidator.Rejection("arguments_not_object", fnName.take(40), "args", "arguments must be a JSON object")
                } else {
                    ToolCallValidator.validateGeminiCall(fnName, fnArgs ?: JSONObject(), toolDeclarations)
                }
                if (error != null) { rejection = error; break }
                validatedCalls += ValidatedToolCall("", fnName.trim(), fnArgs ?: JSONObject())
            }

            if (rejection != null) {
                val recoveryScheduled = !toolCallRecoveryUsed
                recordToolCallRejection(target, rejection, requestId, taskId, recoveryScheduled)
                if (recoveryScheduled) {
                    toolCallRecoveryUsed = true
                    contents.put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text",
                            "Your previous tool call was rejected before execution: ${rejection.safeMessage()}. " +
                                "Return one valid functionCall with a JSON object matching the declared schema, or answer directly without a tool.")))
                    })
                    return@repeat
                }
                return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.MALFORMED_RESPONSE,
                    "${target.provider}/${target.model} returned an invalid tool call (${rejection.category}, tool=${rejection.tool.ifBlank { "unspecified" }}): ${rejection.detail}",
                    target.provider, requestId = requestId
                ))
            }

            taskTier.nextForPlannedActions(validatedCalls.size)?.let { nextTier ->
                if (mayEscalateTier()) return Result.failure(TierEscalationRequired(nextTier, validatedCalls.size))
            }

            // Persist the assistant tool-call turn only after strict validation.
            contents.put(contentObj)

            val responseParts = JSONArray()
            for (call in validatedCalls) {
                val fnName = call.name
                val fnArgs = call.arguments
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
                accountSelectionReply(toolOut)?.let { return Result.success(it) }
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

    /**
     * Surfaces the deterministic Gmail account clarification directly to the user
     * instead of letting the model guess an account or pick one silently.
     */
    private fun accountSelectionReply(result: JSONObject): String? {
        if (result.optString("state") != "account_selection_required") return null
        val question = result.optString("question").ifBlank { "Which Gmail account should I use?" }
        val accounts = result.optJSONArray("accounts") ?: return question
        val emails = (0 until accounts.length()).mapNotNull { index ->
            accounts.optJSONObject(index)?.optString("email")?.takeIf { it.isNotBlank() }
        }
        return if (emails.isEmpty()) question else question + "\n" + emails.joinToString("\n") { "• $it" }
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
        val toolDeclarations = tools.getGeminiFunctionDeclarations()
        val executedSignatures = HashSet<String>()
        var toolCallRecoveryUsed = false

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
            val message = choices.optJSONObject(0)?.optJSONObject("message")
                ?: return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.MALFORMED_RESPONSE,
                    "${target.provider}/${target.model} returned a response without a message.",
                    target.provider, requestId = requestId
                ))

            val toolCalls = message.optJSONArray("tool_calls")
            if (toolCalls == null || toolCalls.length() == 0) {
                val reply = message.optString("content", "").trim()
                // Handle explicit null/"null" from API
                if (reply.isEmpty() || reply.equals("null", ignoreCase = true)) {
                    return Result.failure(IllegalStateException("Empty reply from ${target.provider}"))
                }
                return Result.success(reply)
            }

            val validatedCalls = mutableListOf<ValidatedToolCall>()
            var rejection: ToolCallValidator.Rejection? = null
            for (i in 0 until toolCalls.length()) {
                val tc = toolCalls.optJSONObject(i)
                val fn = tc?.optJSONObject("function")
                val tcId = tc?.optString("id")
                val fnName = fn?.optString("name")
                val rawArgs = when {
                    fn == null -> null
                    fn.has("arguments") && !fn.isNull("arguments") && fn.opt("arguments") is String -> fn.optString("arguments")
                    else -> null
                }
                val error = ToolCallValidator.validateOpenAiCall(tcId, fnName, rawArgs, toolDeclarations)
                if (error != null) { rejection = error; break }
                val parsedArgs = JSONObject(rawArgs!!.trim())
                validatedCalls += ValidatedToolCall(tcId!!.trim(), fnName!!.trim(), parsedArgs)
            }

            if (rejection != null) {
                val recoveryScheduled = !toolCallRecoveryUsed
                recordToolCallRejection(target, rejection, requestId, taskId, recoveryScheduled)
                if (recoveryScheduled) {
                    toolCallRecoveryUsed = true
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put("content", "Your previous tool call was rejected before execution: ${rejection.safeMessage()}. " +
                            "Return one valid tool call whose arguments are a JSON object matching the declared schema, or answer directly without a tool.")
                    })
                    return@repeat
                }
                return Result.failure(AIProviderRouter.ProviderException(
                    AIProviderRouter.ErrorKind.MALFORMED_RESPONSE,
                    "${target.provider}/${target.model} returned an invalid tool call (${rejection.category}, tool=${rejection.tool.ifBlank { "unspecified" }}): ${rejection.detail}",
                    target.provider, requestId = requestId
                ))
            }

            // Persist the assistant tool-call turn only after strict validation.
            messages.put(message)

            taskTier.nextForPlannedActions(validatedCalls.size)?.let { nextTier ->
                if (mayEscalateTier()) return Result.failure(TierEscalationRequired(nextTier, validatedCalls.size))
            }

            for (call in validatedCalls) {
                val tcId = call.id
                val fnName = call.name
                val fnArgs = call.arguments
                val sig = "$fnName:$fnArgs"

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
                accountSelectionReply(toolOut)?.let { return Result.success(it) }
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
