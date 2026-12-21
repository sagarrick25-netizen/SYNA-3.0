package com.syna.assistant.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestCancellationRegistryTest {

    @Test
    fun `repeated stop is idempotent`() {
        val registry = RequestCancellationRegistry()
        assertTrue(registry.register("req-1"))
        assertTrue(registry.cancel("req-1"))
        assertFalse(registry.cancel("req-1"))
        assertFalse(registry.cancel("req-1"))
        assertTrue(registry.isCancelled("req-1"))
    }

    @Test
    fun `cancelled request cannot be revived by a late callback or registration`() {
        val registry = RequestCancellationRegistry()
        registry.register("req-2")
        registry.cancel("req-2")
        assertFalse(registry.register("req-2"))
        assertTrue(registry.isCancelled("req-2"))
    }

    @Test
    fun `finishing a cancelled request keeps it cancelled for late replies`() {
        val registry = RequestCancellationRegistry()
        registry.register("req-3")
        registry.cancel("req-3")
        registry.finish("req-3")
        assertTrue(registry.isCancelled("req-3"))
    }

    @Test
    fun `an active request id cannot be registered twice`() {
        val registry = RequestCancellationRegistry()
        assertTrue(registry.register("req-active"))
        assertFalse(registry.register("req-active"))
        assertEquals(listOf("req-active"), registry.activeIds())
    }

    @Test
    fun `finishing a normal request only blocks reuse after completion`() {
        val registry = RequestCancellationRegistry()
        assertTrue(registry.register("req-4"))
        registry.finish("req-4")
        assertFalse(registry.register("req-4"))
        assertFalse(registry.isCancelled("req-4"))
    }

    @Test
    fun `blank identifiers are ignored`() {
        val registry = RequestCancellationRegistry()
        assertFalse(registry.register(""))
        assertFalse(registry.cancel(" "))
        assertFalse(registry.isCancelled(""))
        assertTrue(registry.activeIds().isEmpty())
    }

    @Test
    fun `bounded history never evicts an in-flight request`() {
        val registry = RequestCancellationRegistry(maxRemembered = 4)
        registry.register("active")
        repeat(20) { index ->
            val id = "done-$index"
            registry.register(id)
            registry.finish(id)
        }
        assertTrue(registry.activeIds().contains("active"))
        assertFalse(registry.isCancelled("active"))
    }
}
