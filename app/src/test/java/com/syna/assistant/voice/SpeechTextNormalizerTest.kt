package com.syna.assistant.voice

import org.junit.Assert.assertEquals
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
}
