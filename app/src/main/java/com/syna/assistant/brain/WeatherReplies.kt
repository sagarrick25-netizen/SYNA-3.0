package com.syna.assistant.brain

import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Deterministic weather wording.
 *
 * The reply is composed from the observed Open-Meteo response only. No model is
 * asked to rephrase it, so a provider rate limit cannot change or invent a
 * forecast.
 */
object WeatherReplyFormatter {

    fun format(result: JSONObject, requestedLocation: String = ""): String {
        if (result.optBoolean("ok", false)) return success(result, requestedLocation)
        val requested = requestedLocation.trim()
        val quoted = if (requested.isNotEmpty()) "\"$requested\"" else "that place"
        return when (result.optString("state")) {
            "location_permission_required", "location_unavailable" ->
                "I need a city to check the weather because device location is not available. Which city should I use?"
            "location_not_found" ->
                "I could not find $quoted. Which city should I use?"
            "geocode_unavailable" ->
                "I could not look up $quoted because the location service is unreachable. Check the connection and try again."
            "weather_unavailable" ->
                "I could not retrieve weather data right now. Please try again in a moment."
            "unsupported" ->
                "Weather retrieval is not configured in this build."
            else ->
                "I could not check the weather right now. Please try again."
        }
    }

    /** Combine a conversational answer and the deterministic weather block. */
    fun combine(conversation: String, weatherReply: String): String =
        listOf(conversation.trim(), weatherReply.trim()).filter { it.isNotEmpty() }.joinToString("\n\n")

    private fun success(result: JSONObject, requestedLocation: String): String {
        val place = result.optString("location").trim()
            .ifBlank { requestedLocation.trim() }
            .ifBlank { "Current location" }
        val condition = result.optString("condition").trim().lowercase()
        val temperature = number(result, "temperatureC")
        val apparent = number(result, "apparentTemperatureC")
        val humidity = number(result, "humidityPercent")
        val wind = number(result, "windKph")

        val headline = buildString {
            append(place).append(": ")
            append(if (temperature != null) "$temperature°C" else "current temperature unavailable")
            if (condition.isNotBlank()) append(", ").append(condition)
        }
        val details = buildList {
            if (apparent != null) add("feels like $apparent°C")
            if (humidity != null) add("humidity $humidity%")
            if (wind != null) add("wind $wind km/h")
        }
        return buildString {
            append(headline)
            if (details.isNotEmpty()) append(". ").append(details.joinToString(", "))
            append(". Source: Open-Meteo.")
        }
    }

    private fun number(result: JSONObject, key: String): Int? {
        val value = result.optDouble(key, Double.NaN)
        return if (value.isFinite()) value.roundToInt() else null
    }
}
