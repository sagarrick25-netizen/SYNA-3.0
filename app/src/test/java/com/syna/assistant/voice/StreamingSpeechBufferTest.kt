package com.syna.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingSpeechBufferTest {
    @Test fun `emits complete sentences in order without overlap`() {
        val buffer = StreamingSpeechBuffer()
        val first = buffer.append("This is the first sentence. Second one")
        assertEquals(listOf("This is the first sentence."), first)
        val second = buffer.append(" is complete! And the")
        assertEquals(listOf("Second one is complete!"), second)
        val tail = buffer.finish("This is the first sentence. Second one is complete! And the end.")
        assertEquals("And the end.", tail)
        assertFalse(buffer.hasEmittedChunks)
    }

    @Test fun `short response stays a single chunk until finish`() {
        val buffer = StreamingSpeechBuffer()
        assertTrue(buffer.append("Hi").isEmpty())
        assertFalse(buffer.hasEmittedChunks)
        assertEquals("Hi", buffer.finish("Hi"))
    }

    @Test fun `long unpunctuated text is split at a word boundary before finish`() {
        val buffer = StreamingSpeechBuffer()
        val prefix = "word ".repeat(60)
        val chunks = buffer.append(prefix)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.sumOf { it.length } < prefix.trim().length)
        val tail = buffer.finish(prefix.trim())
        val combined = (chunks + listOf(tail)).filter { it.isNotBlank() }.joinToString(" ")
        assertEquals(prefix.trim().replace(Regex("\\s+"), " "), combined)
    }

    @Test fun `open code fence is held until the fence closes`() {
        val buffer = StreamingSpeechBuffer()
        val first = buffer.append("Here is an example. ```kotlin\nfun main() { println(\"hello\") }\n")
        assertEquals(listOf("Here is an example."), first)
        assertFalse(first.any { it.contains("```") })
        val second = buffer.append("``` Done.")
        val tail = buffer.finish("Here is an example. ```kotlin\nfun main() { println(\"hello\") }\n``` Done.")
        val combined = (first + second + listOf(tail)).filter { it.isNotBlank() }
        assertEquals("Here is an example.", combined.first())
        assertTrue(combined.joinToString(" ").contains("Done."))
    }

    @Test fun `markdown emphasis split across deltas is not spoken as markers`() {
        val buffer = StreamingSpeechBuffer()
        assertTrue(buffer.append("Hello **imp").isEmpty())
        val chunks = buffer.append("ortant** fact. Next")
        assertEquals(listOf("Hello important fact."), chunks)
        assertEquals("Next", buffer.finish("Hello **important** fact. Next"))
    }

    @Test fun `incomplete tool json is withheld and complete tool json is never spoken`() {
        val buffer = StreamingSpeechBuffer()
        assertTrue(buffer.append("Result: ").isEmpty())
        assertTrue(buffer.append("{\"tool_calls\":[{\"function\":").isEmpty())
        val chunks = buffer.append("{\"name\":\"send_sms\"}}]}\nDone.")
        assertTrue(chunks.none { it.contains("tool_calls") || it.contains("send_sms") || it.contains("{") })
        assertTrue(chunks.joinToString(" ").contains("Result"))
        assertTrue(chunks.joinToString(" ").contains("Done"))
        assertFalse(buffer.finish("").contains("tool_calls"))
    }

    @Test fun `tool call tag block is held until closed and its payload is not spoken`() {
        val buffer = StreamingSpeechBuffer()
        val first = buffer.append("Before. <tool_call>secret payload")
        assertEquals(listOf("Before."), first)
        val second = buffer.append("</tool_call> After.")
        assertTrue(second.none { it.contains("secret payload") || it.contains("tool_call") })
        assertTrue(second.joinToString(" ").contains("After"))
    }

    @Test fun `credential-like tokens are redacted from streamed speech chunks`() {
        val buffer = StreamingSpeechBuffer()
        val chunks = buffer.append("Key sk-proj-abcdefghijklmnop done.")
        assertTrue(chunks.isNotEmpty())
        assertFalse(chunks.joinToString(" ").contains("sk-proj-abcdefghijklmnop"))
        assertTrue(chunks.joinToString(" ").contains("redacted credential"))
    }

    @Test fun `finish does not duplicate already spoken chunks`() {
        val buffer = StreamingSpeechBuffer()
        assertEquals(listOf("First sentence."), buffer.append("First sentence. Second"))
        val tail = buffer.finish("First sentence. Second sentence.")
        assertEquals("Second sentence.", tail)
        val combined = ("First sentence. $tail").trim()
        assertEquals("First sentence. Second sentence.", combined)
        assertEquals(1, combined.split("First sentence.").size - 1)
    }

    @Test fun `short first sentence starts speaking as soon as it is complete`() {
        val buffer = StreamingSpeechBuffer()
        assertEquals(listOf("Hi."), buffer.append("Hi. More"))
    }

    @Test fun `reset drops unspoken state so a replacement stream starts clean`() {
        val buffer = StreamingSpeechBuffer()
        assertTrue(buffer.append("Partial answer. More").contains("Partial answer."))
        buffer.reset()
        assertFalse(buffer.hasEmittedChunks)
        assertTrue(buffer.append("Fresh short").isEmpty())
        assertEquals("Fresh short", buffer.finish("Fresh short"))
    }
}
