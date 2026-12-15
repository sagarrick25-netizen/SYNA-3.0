package com.syna.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalIntentMatcherTest {
    @Test fun `torch commands preserve explicit on and off direction`() {
        assertEquals(LocalIntent.ToggleTorch(true), LocalIntentMatcher.match("Turn on torch"))
        assertEquals(LocalIntent.ToggleTorch(false), LocalIntentMatcher.match("Turn off flashlight"))
        assertEquals(LocalIntent.ToggleTorch(true), LocalIntentMatcher.match("टॉर्च चालू करो"))
    }

    @Test fun `exact app launch commands match but plans do not`() {
        assertEquals(LocalIntent.OpenApp("YouTube"), LocalIntentMatcher.match("Open YouTube"))
        assertNull(LocalIntentMatcher.match("Open YouTube and search for cats"))
        assertNull(LocalIntentMatcher.match("Maybe open camera?"))
    }

    @Test fun `ambiguous and instructional commands are not executed locally`() {
        assertNull(LocalIntentMatcher.match("Turn on or off torch"))
        assertNull(LocalIntentMatcher.match("torch"))
        assertNull(LocalIntentMatcher.match("How do I turn on torch?"))
    }

    @Test fun `explicit youtube play requests are deterministic and single launch`() {
        assertEquals(LocalIntent.PlayYouTube("Shape of You"),
            LocalIntentMatcher.match("Play Shape of You on YouTube"))
        assertEquals(LocalIntent.PlayYouTube("Shape of You"),
            LocalIntentMatcher.match("play \"Shape of You\" on youtube"))
        assertEquals(LocalIntent.PlayYouTube("despacito"),
            LocalIntentMatcher.match("YouTube pe despacito chalao"))
        // A compound plan must still go through normal task planning.
        assertNull(LocalIntentMatcher.match("Play a song on YouTube and then open WhatsApp"))
        assertNull(LocalIntentMatcher.match("Play music"))
    }
}
