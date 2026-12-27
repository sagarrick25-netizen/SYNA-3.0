package com.syna.assistant.brain

/**
 * Local-only fast path for whole-message greetings, thanks, acknowledgments and farewells.
 *
 * The match is deliberately tight: the entire normalized message (optionally addressed
 * to SYNA) must match a known phrase. Anything with extra content or a different intent
 * continues through the normal retrieval + provider pipeline.
 */
object GreetingFastPath {
    enum class Kind {
        GREETING,
        HOW_ARE_YOU,
        THANKS,
        ACKNOWLEDGMENT,
        FAREWELL
    }

    private val greetings = setOf(
        "hi", "hii", "hello", "helo", "hey", "heyy", "yo", "namaste", "namaskar",
        "namaskaram", "namastey", "greetings", "hi there", "hello there", "hey there",
        "good morning", "good afternoon", "good evening", "good day", "salaam",
        "assalamualaikum", "नमस्ते", "नमस्कार", "हैलो", "हेलो", "हाय"
    )
    private val repeatedGreeting = Regex("^(?:h+i+|he+y+|hello+|yo+)$")
    private val howAreYou = setOf(
        "how are you", "how are you doing", "how is it going", "how s it going",
        "kaise ho", "kaisi ho", "kaise hain", "kaise ho aap", "kya haal hai",
        "kya haal hain", "how do you do"
    )
    private val thanks = setOf(
        "thanks", "thank you", "thankyou", "thank u", "thnx", "thanx", "thanks a lot",
        "thanks so much", "thanks a ton", "thank you so much", "thank you very much",
        "many thanks", "dhanyavad", "dhanyawad", "shukriya", "bahut dhanyavad", "thank you ji",
        "धन्यवाद", "शुक्रिया"
    )
    private val acknowledgments = setOf(
        "ok", "okay", "ok ok", "okay okay", "k", "kk", "alright", "all right", "fine",
        "cool", "nice", "great", "good", "got it", "got that", "noted", "understood",
        "sure", "sounds good", "hmm", "hm", "achha", "accha", "theek hai", "thik hai",
        "chal", "chal theek", "perfect", "awesome", "ठीक है", "अच्छा"
    )
    private val farewells = setOf(
        "bye", "byebye", "bye bye", "goodbye", "good bye", "see you", "see ya",
        "see you soon", "catch you later", "later", "good night", "goodnight",
        "alvida", "phir milenge", "talk to you later", "take care", "अलविदा", "शुभ रात्रि"
    )

    /** Returns the greeting kind only when the whole message is a simple social phrase. */
    fun match(text: String): Kind? {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return null
        val phrase = stripAddress(normalized)
        if (phrase.isEmpty() || phrase.length > 40 || phrase.count { it == ' ' } > 4) return null
        return when {
            phrase in howAreYou -> Kind.HOW_ARE_YOU
            phrase in farewells -> Kind.FAREWELL
            phrase in thanks -> Kind.THANKS
            phrase in acknowledgments -> Kind.ACKNOWLEDGMENT
            phrase in greetings || repeatedGreeting.matches(phrase) -> Kind.GREETING
            else -> null
        }
    }

    /** Natural local reply used without retrieval, provider calls, learning or indexing. */
    fun reply(kind: Kind, userName: String = ""): String {
        val name = userName.trim().take(40).takeIf { candidate ->
            candidate.isNotEmpty() && candidate.none { it in "\r\n{}[]<>\"'" }
        }
        return when (kind) {
            Kind.GREETING -> if (name != null) {
                "Hello $name! How can I help you today?"
            } else {
                "Hello! How can I help you today?"
            }
            Kind.HOW_ARE_YOU -> "I'm doing well, thanks! How can I help you?"
            Kind.THANKS -> "You're welcome! Let me know if you need anything."
            Kind.ACKNOWLEDGMENT -> "Got it. What would you like to do next?"
            Kind.FAREWELL -> if (name != null) {
                "Goodbye $name! I'm here whenever you need me."
            } else {
                "Goodbye! I'm here whenever you need me."
            }
        }
    }

    private fun normalize(raw: String): String {
        val lowered = raw.trim().lowercase()
        if (lowered.isEmpty() || lowered.length > 80) return ""
        val cleaned = lowered.replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s']"), " ")
        return cleaned.replace(Regex("\\s+"), " ").trim()
    }

    private fun stripAddress(phrase: String): String {
        var value = phrase
        for (address in listOf("syna", "assistant")) {
            if (value == address) continue
            if (value.startsWith("$address ")) value = value.removePrefix("$address ").trim()
            if (value.endsWith(" $address")) value = value.removeSuffix(" $address").trim()
        }
        for (honorific in listOf(" ji", " sir", " madam", " ma'am")) {
            if (value.endsWith(honorific)) value = value.removeSuffix(honorific).trim()
        }
        return value
    }
}
