package com.syna.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GreetingFastPathTest {
    @Test fun `matches simple social phrases only as whole messages`() {
        assertEquals(GreetingFastPath.Kind.GREETING, GreetingFastPath.match("Hello"))
        assertEquals(GreetingFastPath.Kind.GREETING, GreetingFastPath.match("Hi SYNA!"))
        assertEquals(GreetingFastPath.Kind.GREETING, GreetingFastPath.match("Good morning"))
        assertEquals(GreetingFastPath.Kind.THANKS, GreetingFastPath.match("thank you"))
        assertEquals(GreetingFastPath.Kind.ACKNOWLEDGMENT, GreetingFastPath.match("okay"))
        assertEquals(GreetingFastPath.Kind.FAREWELL, GreetingFastPath.match("bye bye"))
        assertEquals(GreetingFastPath.Kind.HOW_ARE_YOU, GreetingFastPath.match("how are you"))
        assertEquals(GreetingFastPath.Kind.GREETING, GreetingFastPath.match("नमस्ते"))
        assertNotNull(GreetingFastPath.match("namaste ji"))
    }

    @Test fun `false positives with extra content stay in normal pipeline`() {
        assertNull(GreetingFastPath.match("hi can you open YouTube"))
        assertNull(GreetingFastPath.match("hello what is the project deadline"))
        assertNull(GreetingFastPath.match("thanks, now summarize my notes"))
        assertNull(GreetingFastPath.match("ok send the email to Asha"))
        assertNull(GreetingFastPath.match("what are the atlas milestones"))
        assertNull(GreetingFastPath.match(""))
        assertNull(GreetingFastPath.match("   "))
    }

    @Test fun `reply is natural and does not echo unsafe names`() {
        val reply = GreetingFastPath.reply(GreetingFastPath.Kind.GREETING, "Asha")
        assertEquals("Hello Asha! How can I help you today?", reply)
        assertTrue(GreetingFastPath.reply(GreetingFastPath.Kind.THANKS).contains("welcome"))
        val unsafe = GreetingFastPath.reply(GreetingFastPath.Kind.GREETING, "<script>")
        assertFalse(unsafe.contains("<script>"))
    }
}
