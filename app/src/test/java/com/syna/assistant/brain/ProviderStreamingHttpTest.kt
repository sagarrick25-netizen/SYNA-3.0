package com.syna.assistant.brain

import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

class ProviderStreamingHttpTest {
    @Test fun `OpenCode catalog API family selects its exact inference endpoint`() {
        assertEquals(
            "https://opencode.ai/inference/openai/v1/chat/completions",
            ProviderStreamingTransport.endpoint("opencode_zen", "https://opencode.ai/inference/openai/v1", "big-pickle", "chat_completions")
        )
        assertEquals(
            "https://opencode.ai/inference/openai/v1/responses",
            ProviderStreamingTransport.endpoint("opencode_zen", "https://opencode.ai/inference/openai/v1", "muse-ember-1.1-free", "responses")
        )
    }

    @Test fun `OpenCode Responses API gets a Responses request and normalized streaming events`() {
        val request = ProviderStreamingTransport.buildRequest(
            "opencode_zen", "https://example.test/v1/responses",
            JSONObject().put("model", "muse-ember-1.1-free")
                .put("messages", org.json.JSONArray().put(JSONObject().put("role", "system").put("content", "Be concise"))
                    .put(JSONObject().put("role", "user").put("content", "Say OK")))
                .put("max_tokens", 20),
            mapOf("Authorization" to "Bearer mock"), "responses"
        )
        assertTrue(request.url.encodedPath.endsWith("/responses"))
        val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
        val sent = JSONObject(buffer.readUtf8())
        assertFalse(sent.has("messages"))
        assertEquals("Be concise", sent.optString("instructions"))
        assertEquals(20, sent.optInt("max_output_tokens"))
        assertTrue(sent.optBoolean("stream"))
        val adapter = ProviderStreamAdapters.forProvider("opencode_zen", "responses")
        val events = mutableListOf<StreamEvent>()
        adapter.start("responses-1") { events += it }
        adapter.accept("{\"type\":\"response.output_text.delta\",\"delta\":\"OK\"}", "responses-1") { events += it }
        adapter.accept("{\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":2,\"output_tokens\":1}}}", "responses-1") { events += it }
        assertEquals(listOf("OK"), events.filterIsInstance<StreamEvent.TextDelta>().map { it.text })
        assertEquals(1, events.filterIsInstance<StreamEvent.Completed>().size)
        assertEquals("OK", adapter.assembledResponse().optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content"))
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).callTimeout(3, TimeUnit.SECONDS).build()

    @Test fun `each provider sends its verified request shape and parses a real local SSE response`() {
        val providers = listOf("gemini", "nvidia", "groq", "sambanova", "openrouter", "huggingface", "opencode_zen")
        providers.forEach { provider ->
            val stream = if (provider == "gemini") {
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":2,\"candidatesTokenCount\":1}}\r\n\r\n"
            } else {
                "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":null}]}\n\n" +
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1}}\n\n" +
                    "data: [DONE]\n\n"
            }
            MockSseServer(stream).use { server ->
                val prefix = when (provider) {
                    "gemini" -> "/v1beta"
                    "groq" -> "/openai/v1"
                    "openrouter" -> "/api/v1"
                    else -> "/v1"
                }
                val base = "http://127.0.0.1:${server.port}$prefix"
                val url = ProviderStreamingTransport.endpoint(provider, base, "test-model")
                val keyHeader = if (provider == "gemini") "x-goog-api-key" else "Authorization"
                val request = ProviderStreamingTransport.buildRequest(
                    provider, url,
                    if (provider == "gemini") JSONObject().put("contents", org.json.JSONArray())
                    else JSONObject().put("model", "test/manual").put("messages", org.json.JSONArray()),
                    mapOf(keyHeader to if (provider == "gemini") "fake-gemini-key" else "Bearer fake-provider-key")
                )
                val text = StringBuilder()
                var usage: StreamEvent.UsageMetadata? = null
                var completions = 0
                val assembled = client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    ProviderStreamingTransport.read(response.body!!.byteStream(), provider, "r-$provider") { event ->
                        when (event) {
                            is StreamEvent.TextDelta -> text.append(event.text)
                            is StreamEvent.UsageMetadata -> usage = event
                            is StreamEvent.Completed -> completions++
                            else -> Unit
                        }
                    }
                }
                val captured = server.request
                assertTrue(captured.startsWith("post "))
                assertTrue(captured.contains("accept: text/event-stream"))
                assertTrue(captured.contains("${keyHeader.lowercase()}: "))
                if (provider == "gemini") {
                    assertTrue(captured.contains("/v1beta/models/test-model:streamgeneratecontent?alt=sse"))
                    assertFalse(server.requestBody.contains("\"stream\""))
                } else {
                    assertTrue(captured.contains("$prefix/chat/completions"))
                    assertTrue(server.requestBody.contains("\"stream\":true"))
                }
                assertEquals("hi", text.toString())
                assertEquals(1, completions)
                assertEquals(if (provider == "gemini") 2L else 2L, usage?.inputTokens)
                assertTrue(assembled.has("candidates") || assembled.has("choices"))
            }
        }
    }

    @Test fun `stream transport rejects malformed events and missing terminal marker`() {
        listOf(
            "data: {not-json}\n\n",
            "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
        ).forEach { bytes ->
            val thrown = runCatching {
                ProviderStreamingTransport.read(bytes.byteInputStream(), "groq", "broken") { }
            }.exceptionOrNull()
            assertTrue(thrown is IllegalArgumentException || thrown is java.io.EOFException)
        }
    }

    @Test fun `provider error event is propagated without pretending completion`() {
        listOf("gemini", "nvidia", "groq", "sambanova", "openrouter", "huggingface").forEach { provider ->
            val errorJson = if (provider == "gemini") "{\"error\":{\"code\":503,\"message\":\"temporary unavailable\"}}"
                else "{\"error\":{\"message\":\"temporary unavailable\",\"type\":\"server_error\"}}"
            val error = runCatching {
                ProviderStreamingTransport.read("data: $errorJson\n\n".byteInputStream(), provider, "error-$provider") { }
            }.exceptionOrNull()
            assertTrue("$provider error frame must fail", error is ProviderStreamFailure)
            assertTrue("$provider error message must survive", error?.message?.contains("temporary unavailable") == true)
        }
    }

    @Test fun `malformed streamed tool call fails before tool completion callback`() {
        val stream = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"set_alarm\",\"arguments\":\"{bad\"}}]}}]}\n\n" +
            "data: [DONE]\n\n"
        var completed = 0
        val error = runCatching {
            ProviderStreamingTransport.read(stream.byteInputStream(), "groq", "bad-tool") {
                if (it is StreamEvent.ToolCallCompleted || it is StreamEvent.Completed) completed++
            }
        }.exceptionOrNull()
        assertTrue("Malformed streamed tool calls must fail transport", error is ProviderStreamFailure)
        assertTrue(error?.message?.contains("arguments") == true)
    }

    @Test fun `malformed Gemini streamed tool call fails before tool completion callback`() {
        val stream = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"set_alarm\",\"args\":[]}}]},\"finishReason\":\"STOP\"}]}\n\n"
        val error = runCatching {
            ProviderStreamingTransport.read(stream.byteInputStream(), "gemini", "bad-gemini-tool") {}
        }.exceptionOrNull()
        assertTrue("Malformed Gemini tool args must fail transport", error is ProviderStreamFailure)
        assertTrue(error?.message?.contains("arguments") == true)
    }

    @Test fun `partial stream error preserves only the delivered prefix and does not complete`() {
        val emitted = StringBuilder()
        var completed = 0
        val error = runCatching {
            ProviderStreamingTransport.read(
                ("data: {\"choices\":[{\"delta\":{\"content\":\"prefix\"}}]}\n\n" +
                    "data: {\"error\":{\"message\":\"connection lost\"}}\n\n").byteInputStream(),
                "groq", "partial"
            ) { event ->
                if (event is StreamEvent.TextDelta) emitted.append(event.text)
                if (event is StreamEvent.Completed) completed++
            }
        }.exceptionOrNull()
        assertEquals("prefix", emitted.toString())
        assertEquals(0, completed)
        assertTrue(error is ProviderStreamFailure)
    }

    @Test fun `cancelled stream stops reading before later deltas`() {
        var emitted = 0
        var cancelled = true
        val error = runCatching {
            ProviderStreamingTransport.read(
                "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n".byteInputStream(), "groq", "cancel",
                isCancelled = { cancelled }
            ) { if (it is StreamEvent.TextDelta) emitted++ }
        }.exceptionOrNull()
        assertTrue(error is java.io.InterruptedIOException)
        assertEquals(0, emitted)
        cancelled = false
    }

    @Test fun `local provider call timeout and connection failure terminate`() {
        MockSseServer("data: [DONE]\n\n", delayBeforeResponseMs = 300).use { server ->
            val request = ProviderStreamingTransport.buildRequest("groq", "http://127.0.0.1:${server.port}/v1/chat/completions",
                JSONObject().put("model", "manual/model"), mapOf("Authorization" to "Bearer fake"))
            val shortClient = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(50, TimeUnit.MILLISECONDS).callTimeout(400, TimeUnit.MILLISECONDS).build()
            val result = runCatching { shortClient.newCall(request).execute().use { it.body!!.string() } }
            assertTrue(result.exceptionOrNull() is java.io.IOException)
        }
        val closedPort = ServerSocket(0).use { it.localPort }
        val request = ProviderStreamingTransport.buildRequest("nvidia", "http://127.0.0.1:$closedPort/v1/chat/completions",
            JSONObject().put("model", "manual/model"), mapOf("Authorization" to "Bearer fake"))
        assertTrue(runCatching { client.newCall(request).execute() }.exceptionOrNull() is java.io.IOException)
    }

    /** Minimal local HTTP/1.1 SSE server; no live credentials or provider calls are used. */
    private class MockSseServer(private val responseBody: String, private val delayBeforeResponseMs: Long = 0) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        @Volatile var request = ""
            private set
        @Volatile var requestBody = ""
            private set
        val requestRead = java.util.concurrent.CountDownLatch(1)
        private val worker = Thread {
            runCatching { server.accept().use { socket -> serve(socket) } }
        }.apply { isDaemon = true; start() }

        private fun serve(socket: Socket) {
            socket.soTimeout = 3_000
            val input = BufferedInputStream(socket.getInputStream())
            val headers = mutableListOf<String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                headers += line
            }
            request = headers.joinToString("\n").lowercase()
            val contentLength = headers.firstOrNull { it.startsWith("content-length:", true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < body.size) {
                val read = input.read(body, offset, body.size - offset)
                if (read < 0) break
                offset += read
            }
            requestBody = body.toString(Charsets.UTF_8)
            requestRead.countDown()
            if (delayBeforeResponseMs > 0) Thread.sleep(delayBeforeResponseMs)
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            val output = socket.getOutputStream()
            output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            // Split output to exercise incremental network reads, including UTF-8 boundaries.
            bytes.forEachIndexed { index, byte -> output.write(byte.toInt()); if (index % 7 == 0) output.flush() }
            output.flush()
        }

        private fun readLine(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val c = input.read()
                if (c < 0) return if (bytes.size() > 0) bytes.toString(Charsets.US_ASCII.name()) else null
                if (c == '\n'.code) return bytes.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
                bytes.write(c)
            }
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { worker.join(3_000) }
        }
    }
}
