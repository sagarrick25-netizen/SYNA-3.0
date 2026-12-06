package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.security.PrivacyController
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Routes AI requests across Gemini, OpenAI, Groq, and OpenRouter with model validation,
 * rate-limit classification, backoff, quota tracking, and safe fallback.
 */
class AIProviderRouter(
    private val settings: SettingsStore,
    private val tokenManager: TokenManager,
    private val diagnostics: DiagnosticsManager? = null
) {
    enum class ErrorKind {
        INVALID_MODEL,
        INVALID_API_KEY,
        INSUFFICIENT_CREDITS,
        DAILY_QUOTA_EXHAUSTED,
        RATE_LIMITED,
        PROVIDER_UNAVAILABLE,
        NETWORK_ERROR,
        TIMEOUT,
        MALFORMED_RESPONSE
    }

    class ProviderException(
        val kind: ErrorKind,
        message: String,
        val provider: String,
        val retryAfterSeconds: Long = 0L
    ) : Exception(message)

    data class ProviderTarget(
        val provider: String,
        val model: String,
        val apiKey: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val quotaExhaustedUntil = ConcurrentHashMap<String, Long>()

    fun validateModelForProvider(provider: String, model: String): Result<String> {
        val clean = model.trim()
        if (clean.isEmpty()) {
            return Result.failure(
                ProviderException(ErrorKind.INVALID_MODEL, "Model ID is empty for provider '$provider'.", provider)
            )
        }
        if (clean.contains(" ") || clean.length > 120) {
            return Result.failure(
                ProviderException(ErrorKind.INVALID_MODEL, "Invalid model ID format: '$clean'.", provider)
            )
        }
        // Reject known invalid patterns
        val lower = clean.lowercase()
        if (lower.contains("hydrogen")) {
            return Result.failure(
                ProviderException(
                    ErrorKind.INVALID_MODEL,
                    "Model '$clean' is not a valid provider model ID. Please select a valid model in Settings.",
                    provider
                )
            )
        }
        when (provider.lowercase()) {
            "gemini" -> {
                if (clean.contains("/")) {
                    return Result.failure(
                        ProviderException(
                            ErrorKind.INVALID_MODEL,
                            "Google Gemini does not accept slashed model IDs ('$clean'). Use format like 'gemini-2.0-flash'.",
                            provider
                        )
                    )
                }
            }
            "openai" -> {
                if (clean.contains("/")) {
                    return Result.failure(
                        ProviderException(
                            ErrorKind.INVALID_MODEL,
                            "OpenAI does not accept '$clean'. Use format like 'gpt-4o-mini'.",
                            provider
                        )
                    )
                }
            }
            "openrouter" -> {
                if (!clean.contains("/")) {
                    return Result.failure(
                        ProviderException(
                            ErrorKind.INVALID_MODEL,
                            "OpenRouter requires 'vendor/model' format (e.g. 'google/gemini-2.0-flash-001').",
                            provider
                        )
                    )
                }
            }
        }
        // Allow custom models - validation happens at API call time
        return Result.success(clean)
    }

    fun resolveTargets(): List<ProviderTarget> {
        val primaryProvider = settings.llmProvider.lowercase()
        val primaryKey = settings.llmApiKey
        val primaryModel = settings.effectiveModel()

        val targets = mutableListOf<ProviderTarget>()
        if (primaryKey.isNotBlank() && !isProviderOnCooldown(primaryProvider)) {
            targets.add(ProviderTarget(primaryProvider, primaryModel, primaryKey))
        }

        if (settings.fallbackProvidersEnabled) {
            val fallbacks = listOf("gemini", "groq", "openai", "openrouter")
                .filter { it != primaryProvider }
            for (fb in fallbacks) {
                val fbKey = settings.secureStorage.getSecret("llm_api_key_$fb")
                if (fbKey.isNotBlank() && !isProviderOnCooldown(fb)) {
                    targets.add(ProviderTarget(fb, settings.defaultModelForProvider(fb), fbKey))
                }
            }
        }
        return targets
    }

    fun isQuotaExhausted(provider: String): Boolean {
        val until = quotaExhaustedUntil[provider.lowercase()] ?: return false
        if (System.currentTimeMillis() >= until) {
            quotaExhaustedUntil.remove(provider.lowercase())
            return false
        }
        return true
    }

    private val providerCooldownUntil = ConcurrentHashMap<String, Long>()

    fun isProviderOnCooldown(provider: String): Boolean {
        val until = providerCooldownUntil[provider.lowercase()] ?: return false
        if (System.currentTimeMillis() >= until) {
            providerCooldownUntil.remove(provider.lowercase())
            return false
        }
        return true
    }

    fun setProviderCooldown(provider: String, cooldownMs: Long) {
        providerCooldownUntil[provider.lowercase()] = System.currentTimeMillis() + cooldownMs
    }

    fun endpointFor(provider: String, model: String, apiKey: String): String {
        return when (provider.lowercase()) {
            "gemini" -> "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            "groq" -> "https://api.groq.com/openai/v1/chat/completions"
            "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
            "openai" -> "https://api.openai.com/v1/chat/completions"
            else -> throw ProviderException(ErrorKind.INVALID_MODEL, "Unsupported AI provider: $provider", provider)
        }
    }

    fun headersFor(provider: String, apiKey: String): Map<String, String> {
        return when (provider.lowercase()) {
            "gemini" -> emptyMap()
            "openrouter" -> mapOf(
                "Authorization" to "Bearer $apiKey",
                "HTTP-Referer" to "https://syna.assistant.local",
                "X-Title" to "SYNA 3.1"
            )
            else -> mapOf("Authorization" to "Bearer $apiKey")
        }
    }

    fun postJsonWithRetry(
        provider: String,
        url: String,
        payload: JSONObject,
        headers: Map<String, String>,
        maxRetries: Int = 2,
        onAttemptFailure: ((ErrorKind, Boolean) -> Unit)? = null
    ): Result<JSONObject> {
        if (isQuotaExhausted(provider)) {
            return Result.failure(
                ProviderException(
                    ErrorKind.DAILY_QUOTA_EXHAUSTED,
                    "Daily quota exhausted for $provider. Please switch provider or try again later.",
                    provider
                )
            )
        }

        var attempt = 0
        var delayMs = 800L

        while (true) {
            val res = executeSinglePost(provider, url, payload, headers)
            if (res.isSuccess) return res

            val ex = res.exceptionOrNull() as? ProviderException
            val shouldRetry = ex != null &&
                (ex.kind == ErrorKind.RATE_LIMITED || ex.kind == ErrorKind.PROVIDER_UNAVAILABLE || ex.kind == ErrorKind.TIMEOUT) &&
                attempt < maxRetries
            if (ex != null) onAttemptFailure?.invoke(ex.kind, shouldRetry)

            if (!shouldRetry) {
                if (ex != null) {
                    diagnostics?.recordError(
                        type = "AIProvider:${ex.kind.name}",
                        message = ex.message ?: "Provider error",
                        source = provider
                    )
                    // Set cooldown for non-retryable provider failures
                    when (ex.kind) {
                        ErrorKind.INVALID_API_KEY,
                        ErrorKind.INSUFFICIENT_CREDITS,
                        ErrorKind.INVALID_MODEL -> {
                            setProviderCooldown(provider, 30_000) // 30 second cooldown
                        }
                        else -> {
                            // No cooldown for retryable errors
                        }
                    }
                }
                return res
            }

            val waitMs = if (ex!!.retryAfterSeconds in 1..8) ex.retryAfterSeconds * 1000L else delayMs
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                return res
            }
            attempt++
            delayMs *= 2
        }
    }

    private fun executeSinglePost(
        provider: String,
        url: String,
        payload: JSONObject,
        headers: Map<String, String>
    ): Result<JSONObject> {
        return try {
            val builder = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            headers.forEach { (k, v) -> builder.addHeader(k, v) }

            client.newCall(builder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return Result.failure(classifyHttpError(provider, resp.code, bodyStr, resp.header("Retry-After")))
                }
                val json = runCatching { JSONObject(bodyStr) }.getOrElse {
                    return Result.failure(
                        ProviderException(ErrorKind.MALFORMED_RESPONSE, "Invalid JSON response from $provider.", provider)
                    )
                }
                extractUsage(provider, json)
                Result.success(json)
            }
        } catch (e: SocketTimeoutException) {
            Result.failure(
                ProviderException(ErrorKind.TIMEOUT, "Request to $provider timed out. Please try again.", provider)
            )
        } catch (e: IOException) {
            Result.failure(
                ProviderException(
                    ErrorKind.NETWORK_ERROR,
                    "Network error reaching $provider: ${PrivacyController.sanitizeForLogs(e.message ?: "connection failed")}",
                    provider
                )
            )
        } catch (e: Exception) {
            Result.failure(
                ProviderException(
                    ErrorKind.MALFORMED_RESPONSE,
                    PrivacyController.sanitizeForLogs(e.message ?: "Unexpected provider error"),
                    provider
                )
            )
        }
    }

    fun classifyHttpError(
        provider: String,
        code: Int,
        bodyStr: String,
        retryAfterHeader: String?
    ): ProviderException {
        val rawMessage = runCatching {
            val obj = JSONObject(bodyStr)
            obj.optJSONObject("error")?.optString("message")
                ?: obj.optString("message")
        }.getOrNull().orEmpty().ifBlank { "HTTP $code" }

        val safeMessage = PrivacyController.sanitizeForLogs(rawMessage)
        val lower = safeMessage.lowercase()
        val retryAfter = retryAfterHeader?.toLongOrNull() ?: 0L

        return when (code) {
            401, 403 -> ProviderException(
                ErrorKind.INVALID_API_KEY,
                "Invalid or unauthorized API key for $provider. Please check Settings.",
                provider
            )
            402 -> ProviderException(
                ErrorKind.INSUFFICIENT_CREDITS,
                "Insufficient credits on $provider account: $safeMessage",
                provider
            )
            400, 404 -> {
                if (lower.contains("model") || lower.contains("not found") || lower.contains("invalid")) {
                    ProviderException(ErrorKind.INVALID_MODEL, "Invalid model for $provider: $safeMessage", provider)
                } else {
                    ProviderException(ErrorKind.MALFORMED_RESPONSE, "$provider rejected request ($code): $safeMessage", provider)
                }
            }
            429 -> {
                val isDaily = lower.contains("daily") ||
                    lower.contains("per-day") ||
                    lower.contains("quota") ||
                    retryAfter > 3600L
                if (isDaily) {
                    quotaExhaustedUntil[provider.lowercase()] = System.currentTimeMillis() + 15 * 60_000L
                    ProviderException(
                        ErrorKind.DAILY_QUOTA_EXHAUSTED,
                        "Daily rate limit/quota reached for $provider ($safeMessage). Switch provider or wait for quota reset.",
                        provider,
                        retryAfter
                    )
                } else {
                    ProviderException(
                        ErrorKind.RATE_LIMITED,
                        "Rate limited by $provider. Retrying shortly.",
                        provider,
                        retryAfter
                    )
                }
            }
            in 500..599 -> ProviderException(
                ErrorKind.PROVIDER_UNAVAILABLE,
                "$provider service temporarily unavailable ($code).",
                provider
            )
            else -> ProviderException(
                ErrorKind.MALFORMED_RESPONSE,
                "$provider error ($code): $safeMessage",
                provider
            )
        }
    }

    private fun extractUsage(provider: String, json: JSONObject) {
        if (provider.lowercase() == "gemini") {
            val meta = json.optJSONObject("usageMetadata") ?: return
            tokenManager.recordUsage(
                meta.optInt("promptTokenCount", 0),
                meta.optInt("candidatesTokenCount", 0)
            )
        } else {
            val usage = json.optJSONObject("usage") ?: return
            tokenManager.recordUsage(
                usage.optInt("prompt_tokens", 0),
                usage.optInt("completion_tokens", 0)
            )
        }
    }

    fun getStatusJson(): JSONObject = JSONObject().apply {
        put("activeProvider", settings.llmProvider)
        put("activeModel", settings.effectiveModel())
        put("apiKeyConfigured", settings.llmApiKey.isNotBlank())
        put("health", if (settings.llmApiKey.isBlank()) "MISSING_CREDENTIAL" else "CONFIGURED_NOT_PROBED")
        put("fallbackEnabled", settings.fallbackProvidersEnabled)
        put("quotaExhausted", isQuotaExhausted(settings.llmProvider))
        put("usage", tokenManager.getUsageJson())
    }
}
