package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.security.PrivacyController
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.InterruptedIOException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Routes AI requests across Gemini, OpenAI, Groq, and OpenRouter with model validation,
 * rate-limit classification, backoff, quota tracking, and safe fallback.
 */
class AIProviderRouter(
    private val settings: SettingsStore,
    private val tokenManager: TokenManager,
    private val diagnostics: DiagnosticsManager? = null,
    private val networkAvailable: () -> Boolean = { true }
) {
    enum class ErrorKind {
        INVALID_MODEL,
        INVALID_API_KEY,
        HTTP_400_BAD_REQUEST,
        HTTP_401_UNAUTHORIZED,
        HTTP_403_FORBIDDEN,
        INSUFFICIENT_CREDITS,
        DAILY_QUOTA_EXHAUSTED,
        RATE_LIMITED,
        PROVIDER_UNAVAILABLE,
        OFFLINE_DEVICE,
        DNS_FAILURE,
        CONNECTION_FAILURE,
        CONNECTION_TIMEOUT,
        READ_TIMEOUT,
        CALL_TIMEOUT,
        CANCELLED,
        NETWORK_ERROR,
        TIMEOUT,
        MALFORMED_RESPONSE
    }

    class ProviderException(
        val kind: ErrorKind,
        message: String,
        val provider: String,
        val retryAfterSeconds: Long = 0L,
        val httpCode: Int? = null,
        val requestId: String = ""
    ) : Exception(message)

    data class ProviderTarget(
        val provider: String,
        val model: String,
        val apiKey: String
    )

    companion object {
        internal const val MAX_RETRIES = 1

        internal fun classifyNetworkFailure(error: IOException, networkAvailable: Boolean): ErrorKind {
            if (!networkAvailable) return ErrorKind.OFFLINE_DEVICE
            return when (error) {
                is UnknownHostException -> ErrorKind.DNS_FAILURE
                is ConnectException -> ErrorKind.CONNECTION_FAILURE
                is SocketTimeoutException -> ErrorKind.READ_TIMEOUT
                is InterruptedIOException -> ErrorKind.CALL_TIMEOUT
                else -> ErrorKind.NETWORK_ERROR
            }
        }

        internal fun isRetryable(kind: ErrorKind): Boolean = kind in setOf(
            ErrorKind.DNS_FAILURE, ErrorKind.CONNECTION_FAILURE, ErrorKind.CONNECTION_TIMEOUT,
            ErrorKind.READ_TIMEOUT, ErrorKind.CALL_TIMEOUT, ErrorKind.RATE_LIMITED,
            ErrorKind.PROVIDER_UNAVAILABLE
        )

        internal fun retryDelayMs(attempt: Int, jitterMs: Long = Random.nextLong(0L, 251L)): Long =
            minOf(250L * (1L shl attempt.coerceIn(0, 8)), 1_500L) + jitterMs.coerceIn(0L, 250L)
    }

    private class AttemptTiming {
        @Volatile var dnsStartNanos: Long = 0L
        @Volatile var dnsDurationNanos: Long = 0L
        @Volatile var connectStartNanos: Long = 0L
        @Volatile var connectDurationNanos: Long = 0L

        fun finishPending(now: Long = System.nanoTime()) {
            if (dnsStartNanos != 0L && dnsDurationNanos == 0L) dnsDurationNanos = now - dnsStartNanos
            if (connectStartNanos != 0L && connectDurationNanos == 0L) connectDurationNanos = now - connectStartNanos
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .eventListenerFactory { call ->
            val timing = call.request().tag(AttemptTiming::class.java)
            if (timing == null) EventListener.NONE else object : EventListener() {
                override fun dnsStart(call: Call, domainName: String) {
                    timing.dnsStartNanos = System.nanoTime()
                }

                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                    val start = timing.dnsStartNanos
                    if (start != 0L) timing.dnsDurationNanos += System.nanoTime() - start
                    timing.dnsStartNanos = 0L
                }

                override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: Proxy) {
                    timing.connectStartNanos = System.nanoTime()
                }

                override fun connectEnd(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: Proxy, protocol: okhttp3.Protocol?) {
                    val start = timing.connectStartNanos
                    if (start != 0L) timing.connectDurationNanos += System.nanoTime() - start
                    timing.connectStartNanos = 0L
                }

                override fun callFailed(call: Call, ioe: IOException) = timing.finishPending()
            }
        }
        .build()

    private val quotaExhaustedUntil = ConcurrentHashMap<String, Long>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val cancelledRequests = ConcurrentHashMap.newKeySet<String>()

    fun cancelRequest(requestId: String) {
        if (requestId.isNotBlank()) {
            cancelledRequests.add(requestId)
            activeCalls.remove(requestId)?.cancel()
        }
    }

    fun clearCancellation(requestId: String) { cancelledRequests.remove(requestId) }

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
        maxRetries: Int = MAX_RETRIES,
        onAttemptFailure: ((ErrorKind, Boolean) -> Unit)? = null,
        requestId: String = "",
        requestDeadlineNanos: Long = Long.MAX_VALUE,
        onAttemptMetrics: ((durationMs: Long, dnsMs: Long?, connectMs: Long?, errorKind: ErrorKind?, retrying: Boolean) -> Unit)? = null
    ): Result<JSONObject> {
        if (requestId.isNotBlank() && requestId in cancelledRequests) return Result.failure(
            ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId)
        )
        if (!networkAvailable()) {
            return Result.failure(ProviderException(ErrorKind.OFFLINE_DEVICE,
                "This device has no active internet connection. Reconnect and retry.", provider, requestId = requestId))
        }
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
        val retryLimit = maxRetries.coerceIn(0, MAX_RETRIES)
        while (true) {
            if (requestId.isNotBlank() && requestId in cancelledRequests) return Result.failure(
                ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId)
            )
            val remainingNanos = requestDeadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                return Result.failure(ProviderException(ErrorKind.CALL_TIMEOUT,
                    "The $provider request exceeded SYNA's response time limit. Please retry or choose another configured provider.",
                    provider, requestId = requestId))
            }
            val timing = AttemptTiming()
            val attemptStarted = System.nanoTime()
            val res = executeSinglePost(provider, url, payload, headers, timing, requestId,
                minOf(18_000L, (remainingNanos / 1_000_000L).coerceAtLeast(1L)))
            if (res.isSuccess) {
                onAttemptMetrics?.invoke(
                    (System.nanoTime() - attemptStarted) / 1_000_000L,
                    timing.dnsDurationNanos.takeIf { it > 0L }?.div(1_000_000L),
                    timing.connectDurationNanos.takeIf { it > 0L }?.div(1_000_000L),
                    null,
                    false
                )
                return res
            }

            val ex = res.exceptionOrNull() as? ProviderException
            val shouldRetry = ex != null && isRetryable(ex.kind) && attempt < retryLimit &&
                (ex.kind != ErrorKind.RATE_LIMITED || ex.retryAfterSeconds in 0..2) &&
                requestDeadlineNanos - System.nanoTime() > 300_000_000L
            onAttemptMetrics?.invoke(
                (System.nanoTime() - attemptStarted) / 1_000_000L,
                timing.dnsDurationNanos.takeIf { it > 0L }?.div(1_000_000L),
                timing.connectDurationNanos.takeIf { it > 0L }?.div(1_000_000L),
                ex?.kind,
                shouldRetry
            )
            if (ex != null) onAttemptFailure?.invoke(ex.kind, shouldRetry)

            if (!shouldRetry) {
                if (ex != null) {
                    diagnostics?.recordError(
                        type = "AIProvider:${ex.kind.name}",
                        message = ex.message ?: "Provider error",
                        source = provider,
                        category = "ERROR",
                        severity = "ERROR",
                        metadata = JSONObject().put("errorKind", ex.kind.name).put("httpCode", ex.httpCode ?: JSONObject.NULL)
                            .put("provider", provider).put("modelUrlHost", runCatching { url.toHttpUrl().host }.getOrDefault("unknown"))
                            .put("dnsMs", timing.dnsDurationNanos.takeIf { it > 0L }?.div(1_000_000L) ?: JSONObject.NULL)
                            .put("connectMs", timing.connectDurationNanos.takeIf { it > 0L }?.div(1_000_000L) ?: JSONObject.NULL).toString(),
                        sessionId = requestId,
                        correlationId = requestId
                    )
                    // Set cooldown for non-retryable provider failures
                    when (ex.kind) {
                        ErrorKind.INVALID_API_KEY,
                        ErrorKind.INSUFFICIENT_CREDITS,
                        ErrorKind.INVALID_MODEL, ErrorKind.HTTP_401_UNAUTHORIZED,
                        ErrorKind.HTTP_403_FORBIDDEN -> {
                            setProviderCooldown(provider, 30_000) // 30 second cooldown
                        }
                        else -> {
                            // No cooldown for retryable errors
                        }
                    }
                }
                return res
            }

            val waitMs = if (ex!!.kind == ErrorKind.RATE_LIMITED && ex.retryAfterSeconds in 1..2) {
                ex.retryAfterSeconds * 1_000L
            } else retryDelayMs(attempt)
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result.failure(ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId))
            }
            attempt++
        }
    }

    private fun executeSinglePost(
        provider: String,
        url: String,
        payload: JSONObject,
        headers: Map<String, String>,
        timing: AttemptTiming,
        requestId: String,
        callTimeoutMs: Long
    ): Result<JSONObject> {
        return try {
            val builder = Request.Builder()
                .url(url)
                .tag(AttemptTiming::class.java, timing)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            headers.forEach { (k, v) -> builder.addHeader(k, v) }

            val call = client.newCall(builder.build())
            call.timeout().timeout(callTimeoutMs, NANOSECONDS)
            if (requestId.isNotBlank()) activeCalls[requestId] = call
            try { call.execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return Result.failure(classifyHttpError(provider, resp.code, bodyStr, resp.header("Retry-After"), requestId))
                }
                val json = runCatching { JSONObject(bodyStr) }.getOrElse {
                    return Result.failure(
                        ProviderException(ErrorKind.MALFORMED_RESPONSE, "Invalid JSON response from $provider.", provider)
                    )
                }
                extractUsage(provider, json)
                Result.success(json)
            } } finally {
                if (requestId.isNotBlank()) activeCalls.remove(requestId, call)
            }
        } catch (e: UnknownHostException) {
            timing.finishPending()
            Result.failure(ProviderException(ErrorKind.DNS_FAILURE,
                "DNS could not resolve ${runCatching { url.toHttpUrl().host }.getOrDefault("provider host")}. Check the device's DNS/internet connection.",
                provider, requestId = requestId))
        } catch (e: SocketTimeoutException) {
            timing.finishPending()
            val kind = if (timing.connectStartNanos != 0L) ErrorKind.CONNECTION_TIMEOUT else ErrorKind.READ_TIMEOUT
            Result.failure(ProviderException(kind, "$provider request ${if (kind == ErrorKind.CONNECTION_TIMEOUT) "connection" else "response"} timed out. Please retry.", provider, requestId = requestId))
        } catch (e: InterruptedIOException) {
            timing.finishPending()
            val kind = if (e.message?.contains("cancel", true) == true) ErrorKind.CANCELLED else ErrorKind.CALL_TIMEOUT
            Result.failure(ProviderException(kind, if (kind == ErrorKind.CANCELLED) "Request cancelled." else "$provider request exceeded its time limit.", provider, requestId = requestId))
        } catch (e: IOException) {
            timing.finishPending()
            val kind = if (requestId.isNotBlank() && requestId in cancelledRequests) ErrorKind.CANCELLED
                else classifyNetworkFailure(e, networkAvailable())
            val msg = when (kind) {
                ErrorKind.CANCELLED -> "Request cancelled."
                ErrorKind.OFFLINE_DEVICE -> "This device is offline. Reconnect to the internet and retry."
                ErrorKind.CONNECTION_FAILURE -> "Could not connect to $provider. Check your connection and retry."
                else -> "Network error reaching $provider: ${PrivacyController.sanitizeForLogs(e.message ?: "connection failed")}"
            }
            Result.failure(ProviderException(kind, msg, provider, requestId = requestId))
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
        retryAfterHeader: String?,
        requestId: String = ""
    ): ProviderException {
        val rawMessage = runCatching {
            val obj = JSONObject(bodyStr)
            obj.optJSONObject("error")?.optString("message")
                ?: obj.optString("message")
        }.getOrNull().orEmpty().ifBlank { "HTTP $code" }

        val safeMessage = PrivacyController.sanitizeForLogs(rawMessage)
        val lower = safeMessage.lowercase()
        val retryAfter = retryAfterHeader?.toLongOrNull() ?: 0L

        val invalidKeyInBody = (lower.contains("api key") || lower.contains("apikey") || lower.contains("credential")) &&
            (lower.contains("invalid") || lower.contains("incorrect") || lower.contains("malformed") || lower.contains("not valid"))
        if (invalidKeyInBody) return ProviderException(
            ErrorKind.INVALID_API_KEY,
            "The API key for $provider was rejected. Check Settings.",
            provider, httpCode = code, requestId = requestId
        )
        return when (code) {
            401 -> ProviderException(
                if (invalidKeyInBody) ErrorKind.INVALID_API_KEY else ErrorKind.HTTP_401_UNAUTHORIZED,
                if (invalidKeyInBody) "The API key for $provider was rejected. Check Settings." else "$provider returned HTTP 401 Unauthorized. Check the configured API key and account access.",
                provider, httpCode = code, requestId = requestId
            )
            403 -> ProviderException(
                if (invalidKeyInBody) ErrorKind.INVALID_API_KEY else ErrorKind.HTTP_403_FORBIDDEN,
                if (invalidKeyInBody) "The API key for $provider was rejected. Check Settings." else "$provider returned HTTP 403 Forbidden. Check key permissions, project access, and regional availability.",
                provider, httpCode = code, requestId = requestId
            )
            402 -> ProviderException(
                ErrorKind.INSUFFICIENT_CREDITS,
                "Insufficient credits on $provider account: $safeMessage",
                provider, httpCode = code, requestId = requestId
            )
            400, 404 -> {
                val identifiesInvalidModel = lower.contains("model") &&
                    (lower.contains("not found") || lower.contains("invalid") || lower.contains("unsupported") || lower.contains("unknown"))
                if (identifiesInvalidModel) {
                    ProviderException(ErrorKind.INVALID_MODEL, "Invalid model for $provider: $safeMessage", provider, httpCode = code, requestId = requestId)
                } else if (code == 400) {
                    ProviderException(ErrorKind.HTTP_400_BAD_REQUEST, "$provider rejected the request (HTTP 400): $safeMessage", provider, httpCode = code, requestId = requestId)
                } else {
                    ProviderException(ErrorKind.MALFORMED_RESPONSE, "$provider rejected request ($code): $safeMessage", provider, httpCode = code, requestId = requestId)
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
                        retryAfter,
                        httpCode = code,
                        requestId = requestId
                    )
                } else {
                    ProviderException(
                        ErrorKind.RATE_LIMITED,
                        "Rate limited by $provider. Retrying shortly.",
                        provider,
                        retryAfter,
                        httpCode = code,
                        requestId = requestId
                    )
                }
            }
            in 500..599 -> ProviderException(
                ErrorKind.PROVIDER_UNAVAILABLE,
                "$provider service temporarily unavailable ($code).",
                provider, httpCode = code, requestId = requestId
            )
            else -> ProviderException(
                ErrorKind.MALFORMED_RESPONSE,
                "$provider error ($code): $safeMessage",
                provider, httpCode = code, requestId = requestId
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
