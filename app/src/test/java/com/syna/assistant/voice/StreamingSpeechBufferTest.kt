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

    @Test fun `reset drops unspoken state so a replacement stream starts clean`() {
        val buffer = StreamingSpeechBuffer()
        assertTrue(buffer.append("Partial answer. More").contains("Partial answer."))
        buffer.reset()
        assertFalse(buffer.hasEmittedChunks)
        assertTrue(buffer.append("Fresh short").isEmpty())
        assertEquals("Fresh short", buffer.finish("Fresh short"))
    }
}
