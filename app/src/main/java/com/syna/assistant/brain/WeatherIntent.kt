package com.syna.assistant.brain

import java.util.Locale

/**
 * A deterministic weather request. [location] is an explicit place name or
 * blank when the user did not name one. [residual] holds the conversational
 * part of a combined request ("tell me a story and check the weather").
 */
sealed class WeatherIntent {
    data class Request(val location: String, val residual: String) : WeatherIntent()

    /** A bare city name answering SYNA's "which city?" question. */
    data class LocationFollowUp(val location: String) : WeatherIntent()
}

/**
 * Recognises weather requests without a model.
 *
 * Weather is a deterministic local capability, so it must not depend on task
 * classification, provider credentials or a conversational model. This parser
 * is deliberately conservative: it only claims a request when the utterance
 * clearly names weather, and it never guesses a location from prose.
 */
object WeatherIntentParser {

    private val weatherWord = Regex(
        "(?i)(?<![\\p{L}\\p{M}\\p{N}_])(?:weather|temperature|forecast|mausam|मौसम|तापमान)(?![\\p{L}\\p{M}\\p{N}_])"
    )

    /** A cue that the utterance asks for weather rather than mentioning it. */
    private val requestCue = Regex(
        "(?i)(?:^|(?<![\\p{L}\\p{M}\\p{N}_]))(?:(?:what(?:'s| is)?|how(?:'s| is)?|check|get|want|need|batao|kaisa|kaisi)(?![\\p{L}\\p{M}\\p{N}_])|" +
            "tell\\s+me|show\\s+me|give\\s+me|bata\\s+do|kya\\s+hai|कैसा|कैसी|क्या\\s*है)"
    )

    /** "a joke about the weather" names a topic, not a lookup. */
    private val weatherAsTopic = Regex(
        "(?i)\\b(?:joke|story|poem|song|quote|fact|essay)\\b[^.!?]{0,40}\\b(?:about|on)\\b" +
            "[^.!?]{0,20}\\b(?:weather|temperature|forecast)"
    )

    /** "the weather app" names a product, not a forecast request. */
    private val weatherAsProduct = Regex(
        "(?i)\\b(?:weather|temperature|forecast)\\s+(?:app|widget|channel|news|api|settings|icon|symbol)\\b"
    )

    /** Declarative mentions such as "the weather was nice" are not requests. */
    private val declarativeWeather = Regex(
        "(?i)\\b(?:the\\s+)?(?:weather|temperature|forecast)\\s+(?:is|was|will\\s+be|has\\s+been|looks|seems|feels)\\b"
    )

    private val weatherPrepositionCue = Regex(
        "(?i)(?<![\\p{L}\\p{M}\\p{N}_])(?:weather|temperature|forecast|mausam|मौसम|तापमान)\\s+(?:in|at|of|for)(?![\\p{L}\\p{M}\\p{N}_])"
    )

    private val bareWeather = Regex(
        "(?i)^(?:please\\s+)?(?:the\\s+|current\\s+)?(?:weather|temperature|forecast|mausam|मौसम|तापमान)(?:\\s+please)?[.!?]*$"
    )

    /** Combined-request clause separators. Commas are kept because cities use them. */
    private val clauseSplit = Regex("(?i)\\s+(?:and\\s+then|and|also|plus|then|और)\\s+|;\\s*|(?<=[.!?])\\s+")

    private val locationAfterPreposition = Regex(
        "(?i)\\b(?:in|at|of|for)\\s+([\\p{L}\\p{N}\\p{M}][\\p{L}\\p{N}\\p{M} .,'\\-]{0,49})"
    )

    private val leadingFillers = Regex(
        "(?i)^(?:what(?:'s| is)?|how(?:'s| is)?|check|tell\\s+me|show\\s+me|get|give\\s+me|" +
            "please|the|current|today(?:'s)?|is|it|outside|about|like|of|for|" +
            "weather|temperature|forecast)\\b[\\s,]*"
    )

    private val trailingParticles = Regex(
        "(?i)(?:^|[\\s,]+)(?:right\\s+now|today|tomorrow|yesterday|tonight|now|currently|outside|please|" +
            "ka|ki|ke|mein|me|men|hai|kaisa|kaisi|में|का|की|के|है|कैसा|कैसी)\\s*$"
    )

    private val followUpPrefix = Regex(
        "(?i)^(?:it'?s|it is|i am in|i'?m in|i live in|my city is|the city is|city is|" +
            "use|for|in|at|from|weather in|how about|what about)\\s+"
    )

    private val cancellationWords = Regex(
        "(?i)\\b(?:yes|no|okay|ok|thanks|thank you|cancel|stop|never\\s*mind|not now|later)\\b"
    )

    private val nonLocationTokens = setOf(
        "today", "tonight", "tomorrow", "yesterday", "now", "currently", "outside", "here",
        "there", "please", "like", "right", "morning", "afternoon", "evening", "night",
        "week", "weekend", "hot", "cold", "warm", "cool", "rain", "raining", "sunny",
        "cloudy", "humid", "weather", "temperature", "forecast", "degrees", "degree",
        "nice", "bad", "great", "report", "update", "news", "channel", "app",
        "is", "it", "and", "or", "the", "a", "an", "my", "your", "this", "that",
        "good", "bad", "fine", "okay", "ok", "yes", "no",
        "i", "me", "we", "you", "love", "hate", "enjoy", "prefer", "want", "need",
        "know", "think", "feel", "talk", "talking", "said", "asked", "wondering", "curious",
        "do", "does", "did", "don't", "dont", "can", "could", "would", "should", "will",
        "are", "were", "was", "have", "has"
    )

    private val locationShape = Regex("[\\p{L}\\p{M}][\\p{L}\\p{N}\\p{M} .,'\\-]{0,39}")

    /** Resolve one utterance, optionally after SYNA asked for a city. */
    fun resolve(message: String, pendingLocation: Boolean = false): WeatherIntent? {
        val text = normalize(message)
        if (text.isEmpty()) return null
        matchRequest(text)?.let { return it }
        if (pendingLocation) matchLocationFollowUp(text)?.let { return WeatherIntent.LocationFollowUp(it) }
        return null
    }

    /** Return a weather request, with the residual conversational part if any. */
    fun matchRequest(message: String): WeatherIntent.Request? {
        val text = normalize(message)
        if (text.isEmpty()) return null
        if (!weatherWord.containsMatchIn(text)) return null
        if (!looksLikeWeatherRequest(text)) return null
        val clauses = text.split(clauseSplit).map { it.trim() }.filter { it.isNotEmpty() }
        val weatherClauses = clauses.filter { weatherWord.containsMatchIn(it) }
        if (weatherClauses.isEmpty()) return null
        val primary = weatherClauses.first()
        val location = extractLocation(primary)
        val residual = cleanResidual(
            clauses.filterNot { weatherWord.containsMatchIn(it) }.joinToString(" ")
        )
        return WeatherIntent.Request(location, residual)
    }

    /** Return a bare place name only while a weather location is pending. */
    fun matchLocationFollowUp(message: String): String? {
        var text = normalize(message)
        if (text.isEmpty() || text.length > 48) return null
        text = followUpPrefix.replace(text, "").trim()
        text = text.replace(Regex("[.!?]+$"), "").trim()
        if (text.isEmpty() || weatherWord.containsMatchIn(text)) return null
        if (cancellationWords.containsMatchIn(text)) return null
        val tokens = text.split(Regex("\\s+"))
        if (tokens.size !in 1..4) return null
        if (tokens.any { it.lowercase(Locale.ROOT) in nonLocationTokens }) return null
        if (tokens.any { token -> token.any { it.isDigit() } }) return null
        if (!locationShape.matches(text)) return null
        return text.trim().trim(',', '.', '!', '?', '-', ' ').ifBlank { null }
    }

    private fun looksLikeWeatherRequest(text: String): Boolean {
        if (declarativeWeather.containsMatchIn(text)) return false
        if (weatherAsTopic.containsMatchIn(text)) return false
        if (weatherAsProduct.containsMatchIn(text)) return false
        if (requestCue.containsMatchIn(text)) return true
        if (bareWeather.matches(text)) return true
        if (weatherPrepositionCue.containsMatchIn(text)) return true
        val match = weatherWord.find(text) ?: return false
        if (sanitizeLocation(text.substring(0, match.range.first)).isNotEmpty()) return true
        // "weather Kolkata" is accepted, but only when the remainder is a clean
        // place-like token; time words and chatter are rejected by the sanitizer.
        return sanitizeLocation(text.substring(match.range.last + 1)).isNotEmpty()
    }

    private fun extractLocation(clause: String): String {
        val match = weatherWord.find(clause) ?: return ""
        val after = clause.substring(match.range.last + 1)
        val before = clause.substring(0, match.range.first)

        // "weather in Kolkata", "temperature of New Delhi"
        locationAfterPreposition.find(after)?.groupValues?.getOrNull(1)
            ?.let(::sanitizeLocation)?.takeIf { it.isNotEmpty() }?.let { return it }

        // "weather Kolkata"
        sanitizeLocation(after).takeIf { it.isNotEmpty() }?.let { return it }

        // "Kolkata weather", "Kolkata mein mausam"
        sanitizeLocation(before).takeIf { it.isNotEmpty() }?.let { return it }

        return ""
    }

    private fun sanitizeLocation(raw: String): String {
        var value = raw.trim().trim(',', '.', '!', '?', '-', ' ')
        while (true) {
            val replaced = leadingFillers.replace(value, "")
            if (replaced == value) break
            value = replaced
        }
        while (true) {
            val replaced = trailingParticles.replace(value, "")
            if (replaced == value) break
            value = replaced
        }
        value = value.trim().trim(',', '.', '!', '?', '-', ' ')
        if (value.isEmpty() || value.length > 40) return ""
        if (weatherWord.containsMatchIn(value)) return ""
        val tokens = value.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.size > 4) return ""
        if (tokens.any { it.lowercase(Locale.ROOT) in nonLocationTokens }) return ""
        if (tokens.any { token -> token.any { it.isDigit() } }) return ""
        if (!locationShape.matches(value)) return ""
        return value
    }

    private fun cleanResidual(raw: String): String {
        var value = raw.trim()
            .replace(Regex("(?i)^[\\s,;]*(?:and|also|plus|then|please)\\b[\\s,]*"), "")
            .replace(Regex("[\\s,;]+$"), "")
            .trim()
        if (value.isEmpty()) return ""
        if (value.split(Regex("\\s+")).all { it.lowercase(Locale.ROOT) in setOf("please", "and", "also", "then", "for", "me") }) {
            return ""
        }
        return value
    }

    private fun normalize(message: String): String =
        message.trim().replace(Regex("\\s+"), " ")
}
