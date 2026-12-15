package com.syna.assistant.brain

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeatherReplyFormatterTest {

    private fun observed() = JSONObject()
        .put("ok", true).put("verified", true).put("state", "observed")
        .put("location", "Kolkata, West Bengal, India")
        .put("condition", "Partly cloudy")
        .put("temperatureC", 31.4)
        .put("apparentTemperatureC", 34.6)
        .put("humidityPercent", 62.0)
        .put("precipitationMm", 0.0)
        .put("windKph", 12.4)
        .put("source", "Open-Meteo")

    @Test fun `observed values are reported without invented data`() {
        val reply = WeatherReplyFormatter.format(observed(), "Kolkata")
        assertTrue(reply.contains("Kolkata, West Bengal, India"))
        assertTrue(reply.contains("31°C"))
        assertTrue(reply.contains("partly cloudy"))
        assertTrue(reply.contains("feels like 35°C"))
        assertTrue(reply.contains("humidity 62%"))
        assertTrue(reply.contains("wind 12 km/h"))
        assertTrue(reply.contains("Source: Open-Meteo"))
        assertFalse(reply.contains("NaN"))
    }

    @Test fun `missing optional values are omitted instead of printed as NaN`() {
        val reply = WeatherReplyFormatter.format(
            JSONObject().put("ok", true).put("location", "Delhi")
                .put("condition", "Clear sky").put("temperatureC", 20.0),
            "Delhi"
        )
        assertTrue(reply.contains("20°C"))
        assertFalse(reply.contains("NaN"))
        assertFalse(reply.contains("feels like"))
    }

    @Test fun `permission and unknown place produce a city question`() {
        val permission = WeatherReplyFormatter.format(
            JSONObject().put("ok", false).put("state", "location_permission_required").put("needsLocation", true)
        )
        assertTrue(permission.contains("Which city"))

        val notFound = WeatherReplyFormatter.format(
            JSONObject().put("ok", false).put("state", "location_not_found"), "Atlantis"
        )
        assertTrue(notFound.contains("Atlantis"))
        assertTrue(notFound.contains("Which city"))
    }

    @Test fun `combining keeps both parts and never drops the weather answer`() {
        assertEqualsParts(
            "Once upon a time.",
            "Delhi: 20°C, clear sky. Source: Open-Meteo.",
            WeatherReplyFormatter.combine("Once upon a time.", "Delhi: 20°C, clear sky. Source: Open-Meteo.")
        )
    }

    private fun assertEqualsParts(first: String, second: String, combined: String) {
        assertTrue(combined.contains(first))
        assertTrue(combined.contains(second))
        assertTrue(combined.indexOf(first) < combined.indexOf(second))
    }
}
