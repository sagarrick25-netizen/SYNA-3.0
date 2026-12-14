package com.syna.assistant.brain

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages token budgets, context window trimming, and usage tracking per AI provider.
 */
class TokenManager {

    data class ProviderLimits(
        val maxContextTokens: Int,
        val maxOutputTokens: Int,
        val defaultOutputTokens: Int
    )

    private val promptTokensUsed = AtomicLong(0)
    private val completionTokensUsed = AtomicLong(0)
    private val totalRequests = AtomicInteger(0)

    fun getLimits(provider: String): ProviderLimits = when (provider.lowercase()) {
        "gemini" -> ProviderLimits(maxContextTokens = 128_000, maxOutputTokens = 8192, defaultOutputTokens = 2048)
        "openai" -> ProviderLimits(maxContextTokens = 64_000, maxOutputTokens = 4096, defaultOutputTokens = 1536)
        "groq" -> ProviderLimits(maxContextTokens = 32_000, maxOutputTokens = 4096, defaultOutputTokens = 1536)
        "openrouter" -> ProviderLimits(maxContextTokens = 32_000, maxOutputTokens = 4096, defaultOutputTokens = 1024)
        else -> ProviderLimits(maxContextTokens = 32_000, maxOutputTokens = 2048, defaultOutputTokens = 1024)
    }

    fun resolveOutputBudget(provider: String, requestedMaxTokens: Int): Int {
        val limits = getLimits(provider)
        val safeRequested = if (requestedMaxTokens > 0) requestedMaxTokens else limits.defaultOutputTokens
        return safeRequested.coerceIn(256, limits.maxOutputTokens)
    }

    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        return (text.length / 4) + 1
    }

    fun trimHistory(
        history: List<Pair<String, String>>,
        systemPrompt: String,
        provider: String,
        outputReservation: Int
    ): List<Pair<String, String>> {
        val limits = getLimits(provider)
        val availableInput = (limits.maxContextTokens - outputReservation - estimateTokens(systemPrompt) - 512)
            .coerceAtLeast(1024)

        val sanitized = sanitizeHistory(history)
        val kept = mutableListOf<Pair<String, String>>()
        var used = 0
        for (i in sanitized.indices.reversed()) {
            val item = sanitized[i]
            val cost = estimateTokens(item.second) + 8
            if (used + cost > availableInput && kept.isNotEmpty()) {
                break
            }
            kept.add(0, item)
            used += cost
        }
        // Trimming can cut a turn in half; never send a leading assistant message.
        return sanitizeHistory(kept)
    }

    /**
     * Normalize a stored conversation before it is sent to a provider.
     *
     * - unknown roles are treated as user, so legacy rows are never dropped
     * - a leading assistant message is removed (some providers reject it)
     * - empty text is dropped, preserving the original role order otherwise
     */
    fun sanitizeHistory(history: List<Pair<String, String>>): List<Pair<String, String>> {
        val cleaned = history.mapNotNull { (role, text) ->
            val content = text.trim()
            if (content.isEmpty()) return@mapNotNull null
            (if (role.equals("assistant", true)) "assistant" else "user") to content
        }
        val firstUser = cleaned.indexOfFirst { it.first == "user" }
        if (firstUser < 0) return emptyList()
        return cleaned.drop(firstUser)
    }

    fun recordUsage(promptTokens: Int, completionTokens: Int) {
        totalRequests.incrementAndGet()
        if (promptTokens > 0) promptTokensUsed.addAndGet(promptTokens.toLong())
        if (completionTokens > 0) completionTokensUsed.addAndGet(completionTokens.toLong())
    }

    fun getUsageJson(): JSONObject = JSONObject().apply {
        put("requests", totalRequests.get())
        put("promptTokens", promptTokensUsed.get())
        put("completionTokens", completionTokensUsed.get())
        put("totalTokens", promptTokensUsed.get() + completionTokensUsed.get())
    }
}
