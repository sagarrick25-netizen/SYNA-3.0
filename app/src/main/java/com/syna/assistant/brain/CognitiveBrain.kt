package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.memory.CentralMemory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Multi-step agentic cognitive engine supporting Gemini and OpenAI-compatible LLM APIs.
 */
class CognitiveBrain(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val promptBuilder: PromptBuilder,
    private val tools: ToolRegistry
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun processUserMessage(
        userText: String,
        onStatus: (String) -> Unit
    ): Result<String> {
        val apiKey = settings.llmApiKey
        if (apiKey.isBlank()) {
            return Result.failure(IllegalStateException("LLM API Key missing. Please add it in Settings."))
        }

        memory.appendMessage("user", userText)
        val systemPrompt = promptBuilder.buildSystemPrompt(userText)
        val history = memory.getRecentMessages(16)

        val result = when (settings.llmProvider) {
            "openai", "groq", "openrouter" -> runOpenAiLoop(systemPrompt, history, apiKey, onStatus)
            else -> runGeminiLoop(systemPrompt, history, apiKey, onStatus)
        }

        result.onSuccess { reply ->
            memory.appendMessage("assistant", reply)
        }
        return result
    }

    private fun runGeminiLoop(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        apiKey: String,
        onStatus: (String) -> Unit
    ): Result<String> {
        val model = settings.effectiveModel()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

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

        repeat(6) {
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                put("contents", contents)
                put("tools", toolDecls)
            }

            val responseJson = postJson(url, payload, emptyMap()).getOrElse { return Result.failure(it) }
            val candidates = responseJson.optJSONArray("candidates")
                ?: return Result.failure(IllegalStateException("No response candidates from Gemini"))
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
                return if (finalText.isNotEmpty()) Result.success(finalText)
                else Result.failure(IllegalStateException("Empty reply from Gemini"))
            }

            val responseParts = JSONArray()
            for (fc in functionCalls) {
                val fnName = fc.getString("name")
                val fnArgs = fc.optJSONObject("args") ?: JSONObject()
                onStatus("Running $fnName...")
                val toolOut = tools.execute(fnName, fnArgs)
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
        systemPrompt: String,
        history: List<Pair<String, String>>,
        apiKey: String,
        onStatus: (String) -> Unit
    ): Result<String> {
        val url = when (settings.llmProvider) {
            "groq" -> "https://api.groq.com/openai/v1/chat/completions"
            "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
            else -> "https://api.openai.com/v1/chat/completions"
        }

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, text) in history) {
                put(JSONObject().put("role", role).put("content", text))
            }
        }
        val toolDefs = tools.getOpenAiTools()
        val headers = mapOf("Authorization" to "Bearer $apiKey")

        repeat(6) {
            onStatus("Thinking...")
            val payload = JSONObject().apply {
                put("model", settings.effectiveModel())
                put("messages", messages)
                put("tools", toolDefs)
            }

            val responseJson = postJson(url, payload, headers).getOrElse { return Result.failure(it) }
            val choices = responseJson.optJSONArray("choices")
                ?: return Result.failure(IllegalStateException("No choices from LLM"))
            val message = choices.getJSONObject(0).getJSONObject("message")
            messages.put(message)

            val toolCalls = message.optJSONArray("tool_calls")
            if (toolCalls == null || toolCalls.length() == 0) {
                val reply = message.optString("content", "").trim()
                return if (reply.isNotEmpty()) Result.success(reply)
                else Result.failure(IllegalStateException("Empty reply from LLM"))
            }

            for (i in 0 until toolCalls.length()) {
                val tc = toolCalls.getJSONObject(i)
                val tcId = tc.getString("id")
                val fn = tc.getJSONObject("function")
                val fnName = fn.getString("name")
                val fnArgs = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())

                onStatus("Running $fnName...")
                val toolOut = tools.execute(fnName, fnArgs)
                messages.put(JSONObject().apply {
                    put("role", "tool")
                    put("tool_call_id", tcId)
                    put("content", toolOut.toString())
                })
            }
        }

        return Result.failure(IllegalStateException("Exceeded maximum reasoning steps"))
    }

    private fun postJson(
        url: String,
        payload: JSONObject,
        headers: Map<String, String>
    ): Result<JSONObject> {
        return try {
            val builder = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            headers.forEach { (k, v) -> builder.addHeader(k, v) }

            client.newCall(builder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = runCatching {
                        JSONObject(bodyStr).optJSONObject("error")?.optString("message")
                    }.getOrNull() ?: "HTTP ${resp.code}"
                    return Result.failure(IllegalStateException(errMsg))
                }
                Result.success(JSONObject(bodyStr))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
