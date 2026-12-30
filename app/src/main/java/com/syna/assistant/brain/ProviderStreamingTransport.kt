package com.syna.assistant.brain

import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.io.IOException

/** Wire-level differences shared by the configured streaming endpoints. */
internal object ProviderStreamingTransport {
    fun endpoint(provider: String, baseUrl: String, model: String, apiFamily: String = ""): String =
        when {
            provider.equals("gemini", true) -> "${baseUrl.trimEnd('/')}/models/$model:generateContent"
            provider.equals("opencode_zen", true) && apiFamily.equals("responses", true) -> "${baseUrl.trimEnd('/')}/responses"
            else -> "${baseUrl.trimEnd('/')}/chat/completions"
        }

    fun streamUrl(provider: String, url: String): String = if (provider.equals("gemini", true)) {
        url.replace(":generateContent", ":streamGenerateContent")
            .toHttpUrl().newBuilder().setQueryParameter("alt", "sse").build().toString()
    } else url

    fun buildRequest(provider: String, url: String, payload: JSONObject, headers: Map<String, String>, apiFamily: String = ""): Request {
        val isResponses = provider.equals("opencode_zen", true) && apiFamily.equals("responses", true)
        val streamPayload = if (isResponses) OpenCodeResponsesProtocol.toRequest(payload) else JSONObject(payload.toString())
        streamPayload.apply {
            // Gemini selects streaming through its streamGenerateContent endpoint and alt=sse;
            // its GenerateContent JSON body has no Chat Completions `stream` field.
            if (!provider.equals("gemini", true)) put("stream", true)
        }
        val builder = Request.Builder().url(streamUrl(provider, url))
            .header("Accept", "text/event-stream")
            .post(streamPayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (name, value) -> builder.addHeader(name, value) }
        return builder.build()
    }

    fun read(input: InputStream, provider: String, requestId: String, isCancelled: () -> Boolean = { false }, onToolCallsCompleted: () -> Unit = {}, apiFamily: String = "", onEvent: (StreamEvent) -> Unit): JSONObject {
        val adapter = ProviderStreamAdapters.forProvider(provider, apiFamily)
        adapter.start(requestId, onEvent)
        var providerFailure: StreamEvent.Failed? = null
        SseEventReader.read(input) { data ->
            if (isCancelled()) throw java.io.InterruptedIOException("Canceled")
            if (data.isBlank()) return@read
            adapter.accept(data, requestId) { event ->
                if (event is StreamEvent.Failed) providerFailure = event
                onEvent(event)
            }
        }
        providerFailure?.let { throw ProviderStreamFailure(it.message, it.code, it.type, it.status) }
        if (!adapter.isTerminal()) throw EOFException("$provider stream ended before its terminal marker")
        val assembled = adapter.assembledResponse()
        if (adapter.sawToolCall()) {
            val rejection = if (provider.equals("gemini", true)) {
                ToolCallValidator.validateSyntacticGeminiCalls(assembled)
            } else {
                ToolCallValidator.validateSyntacticOpenAiCalls(assembled)
            }
            if (rejection != null) {
                throw ProviderStreamFailure(rejection.safeMessage(), code = rejection.category)
            }
        }
        if (adapter.sawToolCall()) onToolCallsCompleted()
        return assembled
    }
}

/** Converts SYNA's chat-completions-shaped brain request into OpenAI Responses API wire format. */
internal object OpenCodeResponsesProtocol {
    fun toRequest(source: JSONObject): JSONObject {
        val request = JSONObject().put("model", source.optString("model"))
        val messages = source.optJSONArray("messages") ?: JSONArray()
        val input = JSONArray()
        val instructions = mutableListOf<String>()
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val role = message.optString("role")
            val content = message.opt("content")
            when (role) {
                "system", "developer" -> if (content is String && content.isNotBlank()) instructions += content
                "tool" -> input.put(JSONObject().put("type", "function_call_output")
                    .put("call_id", message.optString("tool_call_id")).put("output", content?.toString().orEmpty()))
                else -> {
                    if (content != null && content != JSONObject.NULL) input.put(JSONObject().put("role", role).put("content", content))
                    val calls = message.optJSONArray("tool_calls") ?: continue
                    for (j in 0 until calls.length()) {
                        val call = calls.optJSONObject(j) ?: continue
                        val fn = call.optJSONObject("function") ?: JSONObject()
                        input.put(JSONObject().put("type", "function_call").put("call_id", call.optString("id"))
                            .put("name", fn.optString("name")).put("arguments", fn.optString("arguments", "{}")))
                    }
                }
            }
        }
        request.put("input", input)
        if (instructions.isNotEmpty()) request.put("instructions", instructions.joinToString("\n\n"))
        source.optInt("max_completion_tokens", source.optInt("max_tokens", 0)).takeIf { it > 0 }?.let { request.put("max_output_tokens", it) }
        if (source.has("temperature")) request.put("temperature", source.opt("temperature"))
        val tools = source.optJSONArray("tools")
        if (tools != null) {
            val converted = JSONArray()
            for (i in 0 until tools.length()) {
                val item = tools.optJSONObject(i) ?: continue
                val fn = item.optJSONObject("function") ?: continue
                converted.put(JSONObject().put("type", "function").put("name", fn.optString("name"))
                    .put("description", fn.optString("description")).put("parameters", fn.optJSONObject("parameters") ?: JSONObject()))
            }
            request.put("tools", converted)
        }
        source.optString("tool_choice").takeIf { it.isNotBlank() }?.let { request.put("tool_choice", it) }
        source.optJSONObject("response_format")?.let { format ->
            if (format.optString("type") == "json_object") request.put("text", JSONObject().put("format", JSONObject().put("type", "json_object")))
        }
        return request
    }

    fun normalizeResponse(response: JSONObject): JSONObject {
        val output = response.optJSONArray("output") ?: JSONArray()
        val text = StringBuilder()
        val calls = JSONArray()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            when (item.optString("type")) {
                "message" -> {
                    val content = item.optJSONArray("content") ?: JSONArray()
                    for (j in 0 until content.length()) content.optJSONObject(j)?.let { part ->
                        if (part.optString("type") == "output_text") text.append(part.optString("text"))
                    }
                }
                "function_call" -> calls.put(JSONObject().put("id", item.optString("call_id"))
                    .put("type", "function").put("function", JSONObject().put("name", item.optString("name"))
                        .put("arguments", item.optString("arguments", "{}"))))
            }
        }
        val message = JSONObject().put("role", "assistant").put("content", text.toString())
        if (calls.length() > 0) message.put("tool_calls", calls)
        val result = JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("message", message)
            .put("finish_reason", if (calls.length() > 0) "tool_calls" else "stop")))
        response.optJSONObject("usage")?.let { usage ->
            result.put("usage", JSONObject().put("prompt_tokens", usage.optInt("input_tokens"))
                .put("completion_tokens", usage.optInt("output_tokens")))
        }
        return result
    }
}

internal class ProviderStreamFailure(message: String, val code: String? = null, val type: String? = null, val status: Int? = null, val retryAfterSeconds: Long = 0L) : IOException(message)

