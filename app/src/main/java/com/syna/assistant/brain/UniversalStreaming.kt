package com.syna.assistant.brain

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/** Normalized facts produced by provider protocol adapters. */
sealed class StreamEvent {
    data class StreamStarted(val requestId: String) : StreamEvent()
    data class TextDelta(val requestId: String, val text: String) : StreamEvent()
    data class ReasoningDelta(val requestId: String, val text: String) : StreamEvent()
    data class ToolCallStarted(val requestId: String, val index: Int, val id: String) : StreamEvent()
    data class ToolCallDelta(val requestId: String, val index: Int, val idDelta: String, val nameDelta: String, val argumentsDelta: String) : StreamEvent()
    data class ToolCallCompleted(val requestId: String, val index: Int, val id: String, val name: String, val arguments: String) : StreamEvent()
    data class UsageMetadata(val requestId: String, val inputTokens: Long?, val outputTokens: Long?) : StreamEvent()
    data class Completed(val requestId: String) : StreamEvent()
    data class Failed(val requestId: String, val message: String, val code: String? = null, val type: String? = null, val status: Int? = null) : StreamEvent()
    data class Cancelled(val requestId: String) : StreamEvent()
}

/** Strictly bounded SSE framing; InputStreamReader preserves UTF-8 code points split across reads. */
internal object SseEventReader {
    private const val MAX_LINE_CHARS = 1_048_576
    private const val MAX_EVENT_CHARS = 2_097_152

    fun read(input: InputStream, onData: (String) -> Unit) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), 8 * 1024)
        val data = StringBuilder()
        while (true) {
            val line = readBoundedLine(reader) ?: break
            if (line.isEmpty()) {
                if (data.isNotEmpty()) onData(data.removeSuffixNewline())
                continue
            }
            if (line.startsWith(':')) continue
            if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).removePrefix(" "))
                require(data.length <= MAX_EVENT_CHARS) { "SSE event exceeded limit" }
            }
        }
        if (data.isNotEmpty()) onData(data.toString())
    }

    private fun readBoundedLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        var readAny = false
        while (true) {
            val code = reader.read()
            if (code < 0) return if (readAny) line.toString() else null
            readAny = true
            when (code.toChar()) {
                '\n' -> return line.toString()
                '\r' -> {
                    reader.mark(1)
                    if (reader.read() != '\n'.code) reader.reset()
                    return line.toString()
                }
                else -> {
                    line.append(code.toChar())
                    require(line.length <= MAX_LINE_CHARS) { "SSE line exceeded limit" }
                }
            }
        }
    }

    private fun StringBuilder.removeSuffixNewline(): String {
        val value = toString()
        setLength(0)
        return value
    }
}

/** Provider adapters turn wire events into normalized deltas and a response compatible with existing tool loops. */
internal interface ProviderStreamAdapter {
    fun start(requestId: String, onEvent: (StreamEvent) -> Unit) = onEvent(StreamEvent.StreamStarted(requestId))
    fun accept(data: String, requestId: String, onEvent: (StreamEvent) -> Unit)
    fun assembledResponse(): JSONObject
    fun isTerminal(): Boolean
    fun sawToolCall(): Boolean
}

/** Chat Completions SSE dialect used by NIM, Groq, SambaNova, OpenRouter, and HF chat completions. */
internal open class OpenAiCompatibleStreamAdapter(private val provider: String) : ProviderStreamAdapter {
    private val text = StringBuilder()
    private val toolCalls = sortedMapOf<Int, ToolAccumulator>()
    private val startedTools = mutableSetOf<Int>()
    private var terminal = false
    private var usage: JSONObject? = null

    private data class ToolAccumulator(val id: StringBuilder = StringBuilder(), val name: StringBuilder = StringBuilder(), val args: StringBuilder = StringBuilder())

    override fun accept(data: String, requestId: String, onEvent: (StreamEvent) -> Unit) {
        if (terminal) return
        if (data == "[DONE]") {
            terminal = true
            toolCalls.forEach { (index, acc) ->
                if (acc.name.isNotEmpty()) onEvent(StreamEvent.ToolCallCompleted(requestId, index, acc.id.toString(), acc.name.toString(), acc.args.toString()))
            }
            onEvent(StreamEvent.Completed(requestId)); return
        }
        val json = runCatching { JSONObject(data) }.getOrElse {
            throw IllegalArgumentException("Malformed $provider streaming event")
        }
        if (json.has("error")) {
            val detail = json.optJSONObject("error") ?: JSONObject()
            val error = detail.optString("message").ifBlank { "$provider stream failed" }
            onEvent(StreamEvent.Failed(requestId, error, detail.optString("code").takeIf { it.isNotBlank() },
                detail.optString("type").takeIf { it.isNotBlank() }, detail.optInt("status").takeIf { detail.has("status") })); terminal = true; return
        }
        json.optJSONObject("usage")?.let { u ->
            usage = u
            onEvent(StreamEvent.UsageMetadata(requestId, u.optLong("prompt_tokens").takeIf { u.has("prompt_tokens") }, u.optLong("completion_tokens").takeIf { u.has("completion_tokens") }))
        }
        val choices = json.optJSONArray("choices") ?: JSONArray()
        for (i in 0 until choices.length()) {
            val choice = choices.optJSONObject(i) ?: continue
            val delta = choice.optJSONObject("delta") ?: continue // OpenRouter's final usage chunk may omit choices content.
            val content = delta.optString("content", "")
            if (content.isNotEmpty()) {
                text.append(content)
                onEvent(StreamEvent.TextDelta(requestId, content))
            }
            val calls = delta.optJSONArray("tool_calls") ?: JSONArray()
            for (j in 0 until calls.length()) {
                val call = calls.optJSONObject(j) ?: continue
                val index = call.optInt("index", j)
                val acc = toolCalls.getOrPut(index) { ToolAccumulator() }
                val id = call.optString("id").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
                if (startedTools.add(index)) onEvent(StreamEvent.ToolCallStarted(requestId, index, id))
                if (id.isNotEmpty()) acc.id.append(id)
                var nameDelta = ""
                var argsDelta = ""
                call.optJSONObject("function")?.let { fn ->
                    nameDelta = fn.optString("name").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
                    argsDelta = fn.optString("arguments").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
                    acc.name.append(nameDelta)
                    acc.args.append(argsDelta)
                }
                onEvent(StreamEvent.ToolCallDelta(requestId, index, id, nameDelta, argsDelta))
            }
        }
    }

    override fun assembledResponse(): JSONObject {
        val msg = JSONObject().put("role", "assistant").put("content", text.toString())
        if (toolCalls.isNotEmpty()) {
            val calls = JSONArray()
            toolCalls.forEach { (index, acc) ->
                val name = acc.name.toString()
                val args = acc.args.toString()
                // Preserve even malformed calls (for example a missing name) so
                // strict syntactic validation can reject them before the tool loop.
                calls.put(JSONObject().put("index", index).put("id", acc.id.toString().ifBlank { "stream-tool-$index" })
                    .put("type", "function").put("function", JSONObject().put("name", name).put("arguments", args.ifBlank { "{}" })))
            }
            msg.put("tool_calls", calls)
        }
        val choice = JSONObject().put("index", 0).put("message", msg).put("finish_reason", if (toolCalls.isEmpty()) "stop" else "tool_calls")
        return JSONObject().put("choices", JSONArray().put(choice)).apply { usage?.let { put("usage", it) } }
    }
    override fun isTerminal() = terminal
    override fun sawToolCall() = toolCalls.isNotEmpty()
}

/** Provider identities are separate; only their documented Chat Completions SSE shape is shared. */
internal class NvidiaStreamingAdapter : OpenAiCompatibleStreamAdapter("nvidia")
internal class GroqStreamingAdapter : OpenAiCompatibleStreamAdapter("groq")
internal class SambaNovaStreamingAdapter : OpenAiCompatibleStreamAdapter("sambanova")
internal class OpenRouterStreamingAdapter : OpenAiCompatibleStreamAdapter("openrouter")
internal class HuggingFaceStreamingAdapter : OpenAiCompatibleStreamAdapter("huggingface")

/** OpenAI Responses SSE uses typed events and response.completed, not [DONE]. */
internal class OpenCodeResponsesStreamAdapter : ProviderStreamAdapter {
    private val text = StringBuilder()
    private val calls = sortedMapOf<Int, CallAccumulator>()
    private var terminal = false
    private var usage: JSONObject? = null
    private data class CallAccumulator(val id: StringBuilder = StringBuilder(), val name: StringBuilder = StringBuilder(), val args: StringBuilder = StringBuilder())

    override fun accept(data: String, requestId: String, onEvent: (StreamEvent) -> Unit) {
        if (terminal) return
        val event = runCatching { JSONObject(data) }.getOrElse { throw IllegalArgumentException("Malformed OpenCode Responses event") }
        when (event.optString("type")) {
            "response.output_text.delta" -> event.optString("delta").takeIf(String::isNotEmpty)?.let { text.append(it); onEvent(StreamEvent.TextDelta(requestId, it)) }
            "response.output_item.added" -> {
                val item = event.optJSONObject("item") ?: return
                if (item.optString("type") == "function_call") {
                    val index = event.optInt("output_index", calls.size)
                    val call = calls.getOrPut(index) { CallAccumulator() }
                    val callId = item.optString("call_id")
                    val name = item.optString("name")
                    if (call.id.isEmpty()) call.id.append(callId)
                    if (call.name.isEmpty()) call.name.append(name)
                    onEvent(StreamEvent.ToolCallStarted(requestId, index, callId))
                }
            }
            "response.function_call_arguments.delta" -> {
                val index = event.optInt("output_index", 0)
                val call = calls.getOrPut(index) { CallAccumulator() }
                val delta = event.optString("delta")
                call.args.append(delta)
                onEvent(StreamEvent.ToolCallDelta(requestId, index, "", "", delta))
            }
            "response.completed" -> {
                val response = event.optJSONObject("response") ?: JSONObject()
                response.optJSONObject("usage")?.let { u ->
                    usage = JSONObject().put("prompt_tokens", u.optInt("input_tokens")).put("completion_tokens", u.optInt("output_tokens"))
                    onEvent(StreamEvent.UsageMetadata(requestId, u.optLong("input_tokens").takeIf { u.has("input_tokens") }, u.optLong("output_tokens").takeIf { u.has("output_tokens") }))
                }
                emitCalls(requestId, onEvent)
                terminal = true
                onEvent(StreamEvent.Completed(requestId))
            }
            "response.failed", "error" -> {
                val response = event.optJSONObject("response")
                val error = event.optJSONObject("error") ?: response?.optJSONObject("error") ?: JSONObject()
                terminal = true
                onEvent(StreamEvent.Failed(requestId, error.optString("message").ifBlank { "OpenCode Responses request failed" },
                    error.optString("code").takeIf(String::isNotBlank), error.optString("type").takeIf(String::isNotBlank), error.optInt("status").takeIf { it > 0 }))
            }
            "response.incomplete" -> {
                terminal = true
                onEvent(StreamEvent.Failed(requestId, "OpenCode Responses request was incomplete", type = "incomplete"))
            }
        }
    }

    private fun emitCalls(requestId: String, onEvent: (StreamEvent) -> Unit) {
        calls.forEach { (index, call) -> onEvent(StreamEvent.ToolCallCompleted(requestId, index, call.id.toString(), call.name.toString(), call.args.toString().ifBlank { "{}" })) }
    }

    override fun assembledResponse(): JSONObject {
        val message = JSONObject().put("role", "assistant").put("content", text.toString())
        if (calls.isNotEmpty()) {
            val tools = JSONArray()
            calls.forEach { (index, call) -> tools.put(JSONObject().put("index", index).put("id", call.id.toString())
                .put("type", "function").put("function", JSONObject().put("name", call.name.toString()).put("arguments", call.args.toString().ifBlank { "{}" }))) }
            message.put("tool_calls", tools)
        }
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("message", message)
            .put("finish_reason", if (calls.isNotEmpty()) "tool_calls" else "stop"))).apply { usage?.let { put("usage", it) } }
    }
    override fun isTerminal() = terminal
    override fun sawToolCall() = calls.isNotEmpty()
}

/** Gemini GenerateContent has candidates/content/parts rather than Chat Completions choices/delta. */
internal class GeminiStreamAdapter : ProviderStreamAdapter {
    private val parts = JSONArray()
    private val text = StringBuilder()
    private val functions = linkedMapOf<Int, JSONObject>()
    private var terminal = false
    private var usage: JSONObject? = null

    override fun accept(data: String, requestId: String, onEvent: (StreamEvent) -> Unit) {
        val json = runCatching { JSONObject(data) }.getOrElse { throw IllegalArgumentException("Malformed Gemini streaming event") }
        if (terminal) {
            json.optJSONObject("usageMetadata")?.let { u ->
                usage = u
                onEvent(StreamEvent.UsageMetadata(requestId, u.optLong("promptTokenCount").takeIf { u.has("promptTokenCount") }, u.optLong("candidatesTokenCount").takeIf { u.has("candidatesTokenCount") }))
            }
            return
        }
        json.optJSONObject("error")?.let { err ->
            onEvent(StreamEvent.Failed(requestId, err.optString("message").ifBlank { "Gemini stream failed" },
                err.optString("status").takeIf { it.isNotBlank() }, "gemini_error", err.optInt("code").takeIf { err.has("code") })); terminal = true; return
        }
        json.optJSONObject("usageMetadata")?.let { u ->
            usage = u
            onEvent(StreamEvent.UsageMetadata(requestId, u.optLong("promptTokenCount").takeIf { u.has("promptTokenCount") }, u.optLong("candidatesTokenCount").takeIf { u.has("candidatesTokenCount") }))
        }
        val candidates = json.optJSONArray("candidates") ?: JSONArray()
        for (i in 0 until candidates.length()) {
            val candidate = candidates.optJSONObject(i) ?: continue
            val content = candidate.optJSONObject("content")
            val incoming = content?.optJSONArray("parts") ?: JSONArray()
            for (j in 0 until incoming.length()) {
                val part = incoming.optJSONObject(j) ?: continue
                if (part.has("text")) {
                    val delta = part.optString("text")
                    if (delta.isNotEmpty()) { text.append(delta); parts.put(JSONObject().put("text", delta)); onEvent(StreamEvent.TextDelta(requestId, delta)) }
                }
                part.optJSONObject("functionCall")?.let { fc ->
                    val key = i * 10_000 + j
                    if (key !in functions) onEvent(StreamEvent.ToolCallStarted(requestId, key, "gemini-tool-$key"))
                    val prior = functions[key]?.optJSONObject("functionCall")
                    val merged = JSONObject(prior?.toString() ?: "{}")
                    fc.optString("name").takeIf { it.isNotBlank() && it != "null" }?.let { merged.put("name", it) }
                    if (fc.has("args") && !fc.isNull("args")) {
                        val incomingArgs = fc.optJSONObject("args")
                        if (incomingArgs != null) {
                            val oldArgs = merged.optJSONObject("args") ?: JSONObject()
                            val keys = incomingArgs.keys()
                            while (keys.hasNext()) { val argKey = keys.next(); oldArgs.put(argKey, incomingArgs.get(argKey)) }
                            merged.put("args", oldArgs)
                        } else {
                            // Keep malformed non-object args visible to validation.
                            merged.put("args", fc.opt("args"))
                        }
                    }
                    functions[key] = JSONObject().put("functionCall", merged)
                }
            }
            if (candidate.optString("finishReason").isNotBlank() && candidate.optString("finishReason") != "null") {
                terminal = true
                functions.entries.forEachIndexed { index, (_, fn) ->
                    val call = fn.optJSONObject("functionCall") ?: return@forEachIndexed
                    val stableIndex = functions.keys.elementAt(index)
                    onEvent(StreamEvent.ToolCallCompleted(requestId, stableIndex, "gemini-tool-$stableIndex", call.optString("name"), call.optJSONObject("args")?.toString().orEmpty()))
                }
                onEvent(StreamEvent.Completed(requestId))
            }
        }
    }

    override fun assembledResponse(): JSONObject {
        val all = JSONArray()
        for (i in 0 until parts.length()) all.put(parts.getJSONObject(i))
        functions.values.forEach(all::put)
        val candidate = JSONObject().put("content", JSONObject().put("role", "model").put("parts", all))
            .put("finishReason", if (functions.isEmpty()) "STOP" else "TOOL_CALL")
        return JSONObject().put("candidates", JSONArray().put(candidate)).apply { usage?.let { put("usageMetadata", it) } }
    }
    override fun isTerminal() = terminal
    override fun sawToolCall() = functions.isNotEmpty()
}

internal object ProviderStreamAdapters {
    fun forProvider(provider: String, apiFamily: String = ""): ProviderStreamAdapter = when {
        provider.equals("opencode_zen", true) && apiFamily.equals("responses", true) -> OpenCodeResponsesStreamAdapter()
        provider.equals("gemini", true) -> GeminiStreamAdapter()
        provider.equals("nvidia", true) -> NvidiaStreamingAdapter()
        provider.equals("groq", true) -> GroqStreamingAdapter()
        provider.equals("sambanova", true) -> SambaNovaStreamingAdapter()
        provider.equals("openrouter", true) -> OpenRouterStreamingAdapter()
        provider.equals("opencode_zen", true) -> OpenAiCompatibleStreamAdapter("opencode_zen")
        provider.equals("huggingface", true) -> HuggingFaceStreamingAdapter()
        else -> throw IllegalArgumentException("Streaming is not implemented for provider '$provider'")
    }

}
