package com.syna.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeatherIntentTest {

    @Test fun `explicit city is extracted from common phrasings`() {
        assertEquals(WeatherIntent.Request("Kolkata", ""),
            WeatherIntentParser.resolve("What's the weather in Kolkata?"))
        assertEquals(WeatherIntent.Request("New Delhi", ""),
            WeatherIntentParser.resolve("how is the weather in New Delhi right now"))
        assertEquals(WeatherIntent.Request("Mumbai", ""),
            WeatherIntentParser.resolve("weather in Mumbai tomorrow"))
        assertEquals(WeatherIntent.Request("Kolkata", ""),
            WeatherIntentParser.resolve("Kolkata weather"))
        assertEquals(WeatherIntent.Request("Mumbai", ""),
            WeatherIntentParser.resolve("what is the temperature of Mumbai"))
    }

    @Test fun `weather without a city stays a request with no location`() {
        assertEquals(WeatherIntent.Request("", ""), WeatherIntentParser.resolve("check the weather"))
        assertEquals(WeatherIntent.Request("", ""), WeatherIntentParser.resolve("weather"))
        assertEquals(WeatherIntent.Request("", ""), WeatherIntentParser.resolve("what's the forecast?"))
    }

    @Test fun `weather phrase is split out of a combined request`() {
        val combined = WeatherIntentParser.resolve("Tell me a story and check the weather in Kolkata")
        assertEquals(WeatherIntent.Request("Kolkata", "Tell me a story"), combined)
        val reverse = WeatherIntentParser.resolve("What's the weather in Delhi, and tell me a joke")
        assertEquals(WeatherIntent.Request("Delhi", "tell me a joke"), reverse)
    }

    @Test fun `declarative mentions of weather are not hijacked`() {
        assertNull(WeatherIntentParser.resolve("The weather was nice yesterday, what should I wear?"))
        assertNull(WeatherIntentParser.resolve("I love this weather"))
        assertNull(WeatherIntentParser.resolve("I like the weather"))
        assertNull(WeatherIntentParser.resolve("Do you like the weather?"))
        assertNull(WeatherIntentParser.resolve("Tell me a joke about the weather"))
        assertNull(WeatherIntentParser.resolve("How is the weather app doing?"))
        assertNull(WeatherIntentParser.resolve("Tell me about your day"))
    }

    @Test fun `pending location binds a bare city`() {
        assertEquals(WeatherIntent.LocationFollowUp("Kolkata"),
            WeatherIntentParser.resolve("Kolkata", pendingLocation = true))
        assertEquals(WeatherIntent.LocationFollowUp("Kolkata"),
            WeatherIntentParser.resolve("It's Kolkata", pendingLocation = true))
        assertEquals(WeatherIntent.LocationFollowUp("New Delhi"),
            WeatherIntentParser.resolve("in New Delhi", pendingLocation = true))
        assertEquals(WeatherIntent.LocationFollowUp("Kolkata, India"),
            WeatherIntentParser.resolve("Kolkata, India", pendingLocation = true))
    }

    @Test fun `pending location does not swallow unrelated or cancelling replies`() {
        assertNull(WeatherIntentParser.resolve("Kolkata", pendingLocation = false))
        assertNull(WeatherIntentParser.resolve("no thanks", pendingLocation = true))
        assertNull(WeatherIntentParser.resolve("stop", pendingLocation = true))
        assertNull(WeatherIntentParser.resolve("tell me a story", pendingLocation = true))
        assertNull(WeatherIntentParser.resolve("3 pm", pendingLocation = true))
        assertNull(WeatherIntentParser.resolve("what time is it", pendingLocation = true))
    }

    @Test fun `hindi weather request keeps the city`() {
        val intent = WeatherIntentParser.resolve("दिल्ली में मौसम कैसा है")
        assertTrue(intent is WeatherIntent.Request)
        assertEquals("दिल्ली", (intent as WeatherIntent.Request).location)
    }

    @Test fun `hindi combined request keeps the conversational remainder`() {
        val combined = WeatherIntentParser.resolve("एक कहानी सुनाओ और दिल्ली में मौसम कैसा है")
        assertEquals(WeatherIntent.Request("दिल्ली", "एक कहानी सुनाओ"), combined)
    }
}
