package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.memory.CentralMemory
import org.json.JSONArray
import org.json.JSONObject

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

        memory.appendMessage("user", userText)
        val systemPrompt = promptBuilder.buildSystemPrompt(userText)
        val rawHistory = memory.getRecentMessages(18)

        var lastError: Throwable? = null

        for (target in targets) {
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
                    onStatus = onStatus
                )
                else -> runGeminiLoop(
                    target = target,
                    systemPrompt = systemPrompt,
                    history = trimmedHistory,
                    maxOutputTokens = outputBudget,
                    onStatus = onStatus
                )
            }

            if (res.isSuccess) {
                val reply = res.getOrThrow()
                memory.appendMessage("assistant", reply)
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
            onStatus("Switching fallback provider...")
        }

        val finalErr = lastError ?: IllegalStateException("AI request failed")
        diagnostics?.recordThrowable("CognitiveBrain", finalErr, "processUserMessage")
        return Result.failure(finalErr)
    }

    private fun runGeminiLoop(
        target: AIProviderRouter.ProviderTarget,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxOutputTokens: Int,
        onStatus: (String) -> Unit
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

        repeat(6) {
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                put("contents", contents)
                put("tools", toolDecls)
                put("generationConfig", JSONObject().put("maxOutputTokens", maxOutputTokens))
            }

            val responseJson = router.postJsonWithRetry(target.provider, url, payload, emptyMap())
                .getOrElse { return Result.failure(it) }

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
                    tools.execute(fnName, fnArgs)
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

        return Result.failure(IllegalStateException("Exceeded maximum reasoning steps"))
    }

    private fun runOpenAiLoop(
        target: AIProviderRouter.ProviderTarget,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxOutputTokens: Int,
        onStatus: (String) -> Unit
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

        repeat(6) {
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("model", target.model)
                put("messages", messages)
                put("tools", toolDefs)
                put("max_tokens", maxOutputTokens)
            }

            val responseJson = router.postJsonWithRetry(target.provider, url, payload, headers)
                .getOrElse { return Result.failure(it) }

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
                    tools.execute(fnName, fnArgs)
                }
                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", tcId)
                    put("content", toolOut.toString())
                })
            }
        }

        return Result.failure(IllegalStateException("Exceeded maximum reasoning steps"))
    }
}
