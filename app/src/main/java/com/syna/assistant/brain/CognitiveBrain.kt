package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.memory.CentralMemory
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Complexity tiers used to bound the reasoning loop.
 *
 * The previous implementation used a single fixed `repeat(6)`, which made simple
 * greetings over-think while multi-step accessibility automation ran out of
 * steps. Bounds are now task-aware, and always bounded (never unlimited).
 */
private enum class TaskComplexity(val maxRounds: Int) {
    /** Greetings, short factual questions, simple device lookups. */
    SIMPLE(2),

    /** Normal questions requiring context or a single tool call. */
    NORMAL(4),

    /** Multi-step cross-app automation or deep multi-tool reasoning. */
    COMPLEX(8)
}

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
        onStatus: (String) -> Unit
    ): Result<String> {
        val targets = router.resolveTargets()
        if (targets.isEmpty()) {
            return Result.failure(IllegalStateException("LLM API Key missing. Please add it in Settings."))
        }

        // One bounded task authorization per request. Ordinary automation actions
        // inside this request share it; it is revoked when the request ends.
        val taskId = "task_${System.currentTimeMillis()}_${Thread.currentThread().id}"
        val targetHint = inferTargetApp(userText)
        val taskSummary = tools.buildTaskSummary(userText, targetHint)

        // Adapt the reasoning bound to the request instead of a fixed limit.
        val complexity = classifyComplexity(userText)
        val maxRounds = complexity.maxRounds
        val metrics = RequestMetrics()

        // For automation requests, obtain the single task approval up front,
        // BEFORE any external application is launched. Asking later would bring
        // SYNA to the foreground and invalidate screen coordinates.
        if (complexity == TaskComplexity.COMPLEX) {
            onStatus("Checking task permission...")
            val preAuthorized = tools.requestTaskAuthorization(taskId, taskSummary, targetHint)
            if (!preAuthorized) {
                // User declined the task. Continue, but automation actions will be denied.
                onStatus("Task not authorized. Automation actions will be blocked.")
            }
        }

        memory.appendMessage("user", userText)
        val systemPrompt = promptBuilder.buildSystemPrompt(userText)
        val rawHistory = memory.getRecentMessages(18)

        var lastError: Throwable? = null

        try {
        for (target in targets) {
            diagnostics?.recordEvent("EVENT", "INFO", "AIProviderRouter", "ProviderSelected",
                "Provider selected for request", metadata = JSONObject().put("provider", target.provider).put("model", target.model).toString(),
                taskId = taskId, outcome = "selected")
            metrics.lastProvider = target.provider
            metrics.lastModel = target.model
            val validated = router.validateModelForProvider(target.provider, target.model)
            if (validated.isFailure) {
                lastError = validated.exceptionOrNull()
                continue
            }

            val outputBudget = tokenManager.resolveOutputBudget(target.provider, settings.maxOutputTokens)
            val trimmedHistory = tokenManager.trimHistory(rawHistory, systemPrompt, target.provider, outputBudget)

            val res = when (target.provider) {
                "openai", "groq", "openrouter" -> runOpenAiLoop(
                    target = target,
                    systemPrompt = systemPrompt,
                    history = trimmedHistory,
                    maxOutputTokens = outputBudget,
                    onStatus = onStatus,
                    taskId = taskId,
                    taskSummary = taskSummary,
                    maxRounds = maxRounds,
                    metrics = metrics
                )
                else -> runGeminiLoop(
                    target = target,
                    systemPrompt = systemPrompt,
                    history = trimmedHistory,
                    maxOutputTokens = outputBudget,
                    onStatus = onStatus,
                    taskId = taskId,
                    taskSummary = taskSummary,
                    maxRounds = maxRounds,
                    metrics = metrics
                )
            }

            if (res.isSuccess) {
                val reply = res.getOrThrow()
                memory.appendMessage("assistant", reply)
                recordMetrics(metrics, complexity, "success", taskId = taskId)
                return Result.success(reply)
            }

            lastError = res.exceptionOrNull()
            val pEx = lastError as? AIProviderRouter.ProviderException
            val canFallback = pEx != null && pEx.kind in setOf(
                AIProviderRouter.ErrorKind.DAILY_QUOTA_EXHAUSTED,
                AIProviderRouter.ErrorKind.RATE_LIMITED,
                AIProviderRouter.ErrorKind.PROVIDER_UNAVAILABLE,
                AIProviderRouter.ErrorKind.INSUFFICIENT_CREDITS
            )
            if (!canFallback) break
            diagnostics?.recordEvent("EVENT", "WARNING", "AIProviderRouter", "ProviderFallback",
                "Provider request failed; moving to configured fallback", metadata = JSONObject().put("provider", target.provider).put("errorType", pEx?.kind?.name ?: "unknown").toString(),
                taskId = taskId, outcome = "fallback")
            onStatus("Switching fallback provider...")
        }
        } finally {
            // Always revoke the task authorization when the request finishes.
            tools.releaseTask(taskId)
        }

        val finalErr = lastError ?: IllegalStateException("AI request failed")
        diagnostics?.recordThrowable("CognitiveBrain", finalErr, "processUserMessage")
        recordMetrics(metrics, complexity, "failure", finalErr.message, taskId)
        return Result.failure(finalErr)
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
        taskId: String = ""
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
        val metadata = JSONObject().put("complexity", complexity.name).put("rounds", metrics.rounds.get())
            .put("toolCount", metrics.toolCalls.get()).put("providerMs", providerMs).put("toolMs", toolMs)
            .put("slowestProviderCallMs", metrics.providerMaxNanos.get() / 1_000_000)
            .put("providerRequestCount", metrics.rounds.get() + metrics.retryCount.get())
            .put("totalMs", totalMs).put("timeouts", metrics.timeoutCount.get()).put("retries", metrics.retryCount.get())
            .put("outcome", outcome).put("provider", metrics.lastProvider).put("model", metrics.lastModel)
        diagnostics?.recordError(type = "Perf", message = msg, source = "CognitiveBrain",
            category = "PERFORMANCE", metadata = metadata.toString(), taskId = taskId, outcome = outcome)
    }

    /** Mutable per-request instrumentation counters. */
    private class RequestMetrics {
        val startNanos: Long = System.nanoTime()
        val providerNanos = AtomicLong(0)
        val providerMaxNanos = AtomicLong(0)
        val toolNanos = AtomicLong(0)
        val rounds = java.util.concurrent.atomic.AtomicInteger(0)
        val toolCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val timeoutCount = java.util.concurrent.atomic.AtomicInteger(0)
        val retryCount = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var lastProvider: String = ""
        @Volatile var lastModel: String = ""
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
        metrics: RequestMetrics? = null
    ): Result<String> {
        val url = router.endpointFor(target.provider, target.model, target.apiKey)
        val contents = JSONArray()
        for ((role, text) in history) {
            contents.put(JSONObject().apply {
                put("role", if (role == "assistant") "model" else "user")
                put("parts", JSONArray().put(JSONObject().put("text", text)))
            })
        }

        val toolDecls = JSONArray().put(
            JSONObject().put("functionDeclarations", tools.getGeminiFunctionDeclarations())
        )
        val executedSignatures = HashSet<String>()

        repeat(maxRounds) { round ->
            metrics?.rounds?.incrementAndGet()
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                put("contents", contents)
                put("tools", toolDecls)
                put("generationConfig", JSONObject().put("maxOutputTokens", maxOutputTokens))
            }

            val t0 = System.nanoTime()
            val responseResult = router.postJsonWithRetry(target.provider, url, payload, emptyMap(), onAttemptFailure = { kind, retry ->
                if (kind == AIProviderRouter.ErrorKind.TIMEOUT) metrics?.timeoutCount?.incrementAndGet()
                if (retry) metrics?.retryCount?.incrementAndGet()
            })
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
                    onStatus("Running $fnName...")
                    metrics?.toolCalls?.incrementAndGet()
                    val tt0 = System.nanoTime()
                    val out = tools.execute(fnName, fnArgs, taskId, taskSummary)
                    metrics?.toolNanos?.addAndGet(System.nanoTime() - tt0)
                    out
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
        metrics: RequestMetrics? = null
    ): Result<String> {
        val url = router.endpointFor(target.provider, target.model, target.apiKey)
        val headers = router.headersFor(target.provider, target.apiKey)

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, text) in history) {
                put(JSONObject().put("role", role).put("content", text))
            }
        }
        val toolDefs = tools.getOpenAiTools()
        val executedSignatures = HashSet<String>()

        repeat(maxRounds) { round ->
            metrics?.rounds?.incrementAndGet()
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("model", target.model)
                put("messages", messages)
                put("tools", toolDefs)
                put("max_tokens", maxOutputTokens)
            }

            val t0 = System.nanoTime()
            val responseResult = router.postJsonWithRetry(target.provider, url, payload, headers, onAttemptFailure = { kind, retry ->
                if (kind == AIProviderRouter.ErrorKind.TIMEOUT) metrics?.timeoutCount?.incrementAndGet()
                if (retry) metrics?.retryCount?.incrementAndGet()
            })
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
                    onStatus("Running $fnName...")
                    metrics?.toolCalls?.incrementAndGet()
                    val tt0 = System.nanoTime()
                    val out = tools.execute(fnName, fnArgs, taskId, taskSummary)
                    metrics?.toolNanos?.addAndGet(System.nanoTime() - tt0)
                    out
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
