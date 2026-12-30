package com.syna.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextNormalizerTest {
    @Test
    fun `removes decorative emoji without changing meaningful words`() {
        assertEquals("Namaste SYNA. AI is ready!", SpeechTextNormalizer.normalize("Namaste 😊 SYNA. AI is ready! 🎵"))
    }

    @Test
    fun `keeps link labels and omits raw urls and code blocks`() {
        assertEquals("See OpenAI. Code example omitted.", SpeechTextNormalizer.normalize("See [OpenAI](https://openai.com).\n```kotlin\nprintln(1)\n```"))
        assertEquals("Open link now", SpeechTextNormalizer.normalize("Open https://example.com now"))
    }

    @Test
    fun `preserves Hindi and English text and removes markdown decoration`() {
        assertEquals("नमस्ते, SYNA. API तैयार है।", SpeechTextNormalizer.normalize("**नमस्ते**, `SYNA`. API तैयार है।"))
    }

    @Test
    fun `tool envelopes and credential-like tokens are never sent to speech`() {
        val tool = SpeechTextNormalizer.normalize("Before <tool_call>{\"name\":\"open_app\"}</tool_call> after.")
        assertFalse(tool.contains("open_app"))
        assertFalse(tool.contains("<tool_call>"))
        assertTrue(tool.contains("Before"))
        assertTrue(tool.contains("after"))

        val json = SpeechTextNormalizer.normalize("Answer: {\"tool_calls\":[{\"function\":{\"name\":\"send_sms\",\"arguments\":\"{}\"}}]} done.")
        assertFalse(json.contains("send_sms"))
        assertFalse(json.contains("tool_calls"))
        assertTrue(json.contains("Answer"))
        assertTrue(json.contains("done"))

        val secret = SpeechTextNormalizer.normalize("Use key sk-proj-abcdefghijklmnop and go.")
        assertFalse(secret.contains("sk-proj-abcdefghijklmnop"))
        assertTrue(secret.contains("redacted credential"))
    }
}
