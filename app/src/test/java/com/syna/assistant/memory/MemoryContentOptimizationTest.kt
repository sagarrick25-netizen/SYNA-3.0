package com.syna.assistant.memory

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryContentOptimizationTest {
    @Test fun `normalization canonicalizes unicode whitespace and zero width without changing originals`() {
        val raw = "Cafe\u0301  \u200B line\r\n\r\nsecond\t line  "
        val normalized = TextNormalizer.normalizeForStorage(raw)
        assertEquals("Café line\n\nsecond line", normalized)
        assertEquals(TextNormalizer.dedupKey("Hello   WORLD\r\n"), TextNormalizer.dedupKey("hello world"))
        assertFalse(TextNormalizer.dedupKey("A") == TextNormalizer.dedupKey("B"))
    }

    @Test fun `lossless compression round trips text and binary data with metadata`() {
        val text = "SYNA memory payload\n".repeat(400).toByteArray(Charsets.UTF_8)
        val encoded = LosslessCompressionCodec.encode(text)
        assertTrue(LosslessCompressionCodec.isEncoded(encoded.bytes))
        assertEquals(LosslessCompressionCodec.CODEC_GZIP, encoded.codec)
        assertEquals(LosslessCompressionCodec.FORMAT_VERSION, encoded.version)
        assertEquals(text.size, encoded.originalSize)
        assertTrue(encoded.bytes.size < text.size)
        assertArrayEquals(text, LosslessCompressionCodec.decode(encoded.bytes))
        assertEquals(encoded.sha256, sha256HexBytes(text))

        val binary = ByteArray(4096) { it.toByte() }
        val encodedBinary = LosslessCompressionCodec.encode(binary)
        assertArrayEquals(binary, LosslessCompressionCodec.decode(encodedBinary.bytes))
        assertArrayEquals(binary, LosslessCompressionCodec.decodeStored(encodedBinary.bytes, encodedBinary.codec, encodedBinary.version, sha256HexBytes(binary)))
    }

    @Test fun `legacy raw dataset rows remain readable and tampered containers fail closed`() {
        val legacy = "plain legacy dataset bytes".toByteArray(Charsets.UTF_8)
        assertFalse(LosslessCompressionCodec.isEncoded(legacy))
        assertArrayEquals(legacy, LosslessCompressionCodec.decode(legacy))

        val encoded = LosslessCompressionCodec.encode("repeated content ".repeat(200).toByteArray())
        val tampered = encoded.bytes.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x5A).toByte()
        assertNull(LosslessCompressionCodec.decode(tampered))
        assertNull(LosslessCompressionCodec.decodeVerified(encoded.bytes, "0".repeat(64)))
    }

    @Test fun `chunking preserves boundaries and reassembles losslessly`() {
        val text = buildString {
            repeat(30) { index ->
                append("Paragraph $index sentence one. Sentence two with detail.\n")
                if (index % 5 == 0) append("\n")
            }
        }
        val chunks = ContentChunker.chunk(text, 180)
        assertTrue(chunks.size > 2)
        assertTrue(ContentChunker.verify(chunks))
        assertEquals(text, ContentChunker.reassemble(chunks))
        assertTrue(chunks.all { it.text.length <= 180 })
        chunks.dropLast(1).forEach { chunk ->
            assertTrue(chunk.text.endsWith("\n") || chunk.text.endsWith(". ") || chunk.text.endsWith(" ") || chunk.text.endsWith("\n\n"))
        }
        assertEquals(chunks.map { it.index }, chunks.indices.toList())
    }

    @Test fun `relevant chunk selection prefers keyword and semantic matches without merging records`() {
        val chunks = ContentChunker.chunk(
            "Chunk alpha discusses android keystore encryption and private vaults.\n\n" +
                "Chunk beta describes baking bread with yeast and flour.\n\n" +
                "Chunk gamma covers railway timetables for Delhi.",
            120
        )
        val selected = RelevantChunkSelector.select(chunks, "keystore encryption", 2)
        assertTrue(selected.isNotEmpty())
        assertTrue(selected.first().first.text.contains("keystore", ignoreCase = true) ||
            selected.first().first.text.contains("encryption", ignoreCase = true))
        val unique = selected.map { it.first.sha256 }
        assertEquals(unique.size, unique.toSet().size)
    }

    @Test fun `chunk integrity plans byte ranges and verifies each digest`() {
        val bytes = ByteArray(10_000) { (it % 251).toByte() }
        val plan = ChunkIntegrity.plan(bytes, 4_096)
        assertEquals(3, plan.size)
        assertEquals(bytes.size.toLong(), plan.last().offset + plan.last().length)
        plan.forEach { chunk ->
            val part = bytes.copyOfRange(chunk.offset.toInt(), (chunk.offset + chunk.length).toInt())
            assertTrue(ChunkIntegrity.verifyByteChunk(part, chunk))
        }
        assertNotNull(LosslessCompressionCodec.encode(bytes))
    }
}
