package com.syna.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class UniversalSseParserTest {
    @Test fun `decodes UTF8 split across byte chunks and multiple events`() {
        val bytes = "data: {\"x\":\"नमस्ते🙂\"}\r\n\r\ndata: [DONE]\n\n".toByteArray(Charsets.UTF_8)
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(2, len))
        }
        val events = mutableListOf<String>()
        SseEventReader.read(input) { events += it }
        assertEquals(listOf("{\"x\":\"नमस्ते🙂\"}", "[DONE]"), events)
    }

    @Test fun `joins multiline data and ignores keepalive comments`() {
        val input = ": ping\ndata: first\ndata: second\n\ndata: [DONE]\n\n".byteInputStream()
        val events = mutableListOf<String>()
        SseEventReader.read(input) { events += it }
        assertEquals(listOf("first\nsecond", "[DONE]"), events)
    }

    @Test fun `provider adapters extract only documented text delta locations`() {
        val openAi = OpenAiCompatibleStreamAdapter("groq")
        val gemini = GeminiStreamAdapter()
        val openAiEvents = mutableListOf<StreamEvent>()
        val geminiEvents = mutableListOf<StreamEvent>()
        openAi.accept("""{"choices":[{"delta":{"content":"hello"}}]}""", "openai-req", openAiEvents::add)
        gemini.accept("""{"candidates":[{"content":{"parts":[{"text":"नमस्ते"}]}}]}""", "gemini-req", geminiEvents::add)
        assertEquals("hello", openAiEvents.filterIsInstance<StreamEvent.TextDelta>().single().text)
        assertEquals("नमस्ते", geminiEvents.filterIsInstance<StreamEvent.TextDelta>().single().text)
        assertTrue(geminiEvents.none { it is StreamEvent.ToolCallCompleted })
    }

    @Test fun `each catalog chat-completions provider uses its adapter and own normalized request identity`() {
        listOf("nvidia", "groq", "sambanova", "openrouter", "huggingface").forEach { provider ->
            val adapter = ProviderStreamAdapters.forProvider(provider)
            val requestId = "request-$provider"
            val events = mutableListOf<StreamEvent>()
            adapter.accept("""{"choices":[{"delta":{"content":"ok"}}]}""", requestId, events::add)
            adapter.accept("[DONE]", requestId, events::add)
            assertEquals(requestId, (events.filterIsInstance<StreamEvent.TextDelta>().single()).requestId)
            assertEquals(true, adapter.isTerminal())
            assertEquals("ok", adapter.assembledResponse().getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content"))
        }
    }

    @Test fun `chat-completions tool-call fragments are assembled once before completion`() {
        val adapter = OpenRouterStreamingAdapter()
        val events = mutableListOf<StreamEvent>()
        adapter.accept("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"save_memory","arguments":"{\"key\":"}}]}}]}""", "tool-req", events::add)
        adapter.accept("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"language\"}"}}]}}]}""", "tool-req", events::add)
        adapter.accept("[DONE]", "tool-req", events::add)
        val tools = adapter.assembledResponse().getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls")
        assertEquals(1, tools.length())
        assertEquals("save_memory", tools.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals("language", org.json.JSONObject(tools.getJSONObject(0).getJSONObject("function").getString("arguments")).getString("key"))
    }

    @Test fun `gemini completes on candidate finish reason without a done sentinel`() {
        val adapter = GeminiStreamAdapter()
        val events = mutableListOf<StreamEvent>()
        adapter.accept("""{"candidates":[{"content":{"parts":[{"text":"done"}]},"finishReason":"STOP"}]}""", "gemini-req", events::add)
        assertTrue(adapter.isTerminal())
        assertEquals("done", adapter.assembledResponse().getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals(1, events.filterIsInstance<StreamEvent.Completed>().size)
    }
}
