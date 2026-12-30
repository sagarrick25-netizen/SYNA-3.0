package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.config.ModelRole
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
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Routes configured AI providers using the root catalog with model validation,
 * rate-limit classification, backoff, quota tracking, and safe fallback.
 */
class AIProviderRouter(
    private val settings: SettingsStore,
    private val tokenManager: TokenManager,
    private val diagnostics: DiagnosticsManager? = null,
    credentialManager: CredentialManager? = null,
    modelSelector: ModelSelector? = null,
    // Kept last so existing trailing-lambda call sites keep working.
    private val networkAvailable: () -> Boolean = { true }
) {
    /** Per-credential rotation and cooldowns (Batch 3). */
    private val creds: CredentialManager by lazy {
        credentialManager ?: CredentialManager(
            rootConfig = settings.rootConfig,
            legacyKeys = { key -> settings.secureStorage.getSecret(key) },
            legacyProvider = { settings.legacyLlmProvider }
        )
    }

    /** Task-aware model selection from the central catalog (Batch 3). */
    private val selector: ModelSelector by lazy {
        modelSelector ?: ModelSelector(
            settings.rootConfig.catalog,
            catalogAvailability = ::catalogModelAvailable,
            catalogContextWindow = ::catalogContextWindow
        )
    }
    private val quotaManager: QuotaManager by lazy { QuotaManager(settings.quotaStore()) }
    @Volatile private var knownCatalogModels: Map<String, Set<String>>? = null

    private fun catalogModelAvailable(provider: String, model: String): Boolean? =
        knownCatalogModels?.get(provider.lowercase())?.contains(model)

    private fun catalogContextWindow(provider: String, model: String): Int? = runCatching {
        val providers = JSONObject(settings.readProviderCatalogCache()).optJSONObject("providers") ?: return@runCatching null
        val models = providers.optJSONObject(provider.lowercase())?.optJSONArray("models") ?: return@runCatching null
        for (index in 0 until models.length()) {
            val entry = models.optJSONObject(index) ?: continue
            if (entry.optString("id") == model) {
                val context = if (entry.isNull("contextTokens")) 0L else entry.optLong("contextTokens")
                return@runCatching context.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
            }
        }
        null
    }.getOrNull()

    private fun refreshKnownCatalogModels() {
        val parsed: Map<String, Set<String>>? = runCatching {
            val providers = JSONObject(settings.readProviderCatalogCache()).optJSONObject("providers")
                ?: return@runCatching null
            buildMap<String, Set<String>> {
                val keys = providers.keys()
                while (keys.hasNext()) {
                    val provider = keys.next().lowercase()
                    val entry = providers.optJSONObject(provider) ?: continue
                    if (entry.optLong("refreshed_at") <= 0) continue
                    val models = entry.optJSONArray("models") ?: continue
                    put(provider, (0 until models.length()).mapNotNull { models.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank) }.toSet())
                }
            }
        }.getOrNull()
        knownCatalogModels = parsed
    }
    /**
     * Provider error taxonomy (Phase 2). Each kind carries an explicit policy:
     * [Policy.RETRYABLE] can be retried on the same target, [Policy.FALLBACK]
     * may try another configured provider, [Policy.FATAL] stops the request.
     */
    enum class ErrorKind {
        // --- Configuration / permanent ---
        INVALID_MODEL,
        INVALID_API_KEY,
        MODEL_NOT_AVAILABLE,
        HTTP_400_BAD_REQUEST,
        HTTP_401_UNAUTHORIZED,
        HTTP_403_FORBIDDEN,
        INVALID_REQUEST,
        TOKEN_LIMIT_EXCEEDED,
        PAYMENT_REQUIRED,
        INSUFFICIENT_CREDITS,

        // --- Quota / rate limiting ---
        DAILY_QUOTA_EXHAUSTED,
        RATE_LIMITED,

        // --- Network / temporary ---
        SERVER_ERROR,
        PROVIDER_UNAVAILABLE,
        OFFLINE_DEVICE,
        DNS_FAILURE,
        CONNECTION_FAILURE,
        CONNECTION_TIMEOUT,
        READ_TIMEOUT,
        CALL_TIMEOUT,
        REQUEST_TIMEOUT,
        CONNECTION_ERROR,
        NETWORK_ERROR,
        TIMEOUT,
        CANCELLED,

        /** The route was rejected by the zero-price policy before any call. */
        FREE_POLICY_BLOCKED,

        /** No configured route passed cooldown/credential/capability checks. */
        NO_ELIGIBLE_ROUTE,

        // --- Parsing / unknown ---
        MALFORMED_RESPONSE,
        UNKNOWN_ERROR
    }

    class ProviderException(
        val kind: ErrorKind,
        message: String,
        val provider: String,
        val retryAfterSeconds: Long = 0L,
        val httpCode: Int? = null,
        val requestId: String = "",
        val model: String = ""
    ) : Exception(message)

    data class ProviderTarget(
        val provider: String,
        val model: String,
        val apiKey: String,
        /** Non-reversible credential fingerprint (never the key itself). */
        val credentialId: String = "",
        val emergencyCredential: Boolean = false
    )

    companion object {
        internal const val MAX_RETRIES = 1

        /**
         * A 429 with a short Retry-After can be retried on the same target. Longer
         * waits are delegated to an eligible alternate provider instead of freezing
         * the foreground request; the target still enters quota cooldown.
         */
        internal const val MAX_INLINE_RETRY_AFTER_SECONDS = 3L

        /**
         * True when trying another configured provider could plausibly succeed.
         * Malformed requests, cancelled requests and offline devices will fail
         * everywhere, so they must not cycle through every provider.
         */
        internal fun isFallbackEligible(kind: ErrorKind): Boolean = when (kind) {
            ErrorKind.OFFLINE_DEVICE, ErrorKind.CANCELLED, ErrorKind.INVALID_REQUEST,
            ErrorKind.TOKEN_LIMIT_EXCEEDED, ErrorKind.HTTP_400_BAD_REQUEST,
            ErrorKind.MALFORMED_RESPONSE -> false
            else -> true
        }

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
            ErrorKind.PROVIDER_UNAVAILABLE, ErrorKind.SERVER_ERROR
        )

        /**
         * A rate-limited route must never be retried inside the same request:
         * the correct recovery is an immediate switch to another eligible
         * route. Only transient transport/service failures are retried on the
         * same target, and always under the bounded retry limit.
         */
        internal fun shouldRetrySameTarget(kind: ErrorKind): Boolean =
            isRetryable(kind) &&
                kind != ErrorKind.RATE_LIMITED &&
                kind != ErrorKind.DAILY_QUOTA_EXHAUSTED

        /** True when the failure means "this route cannot serve this request now". */
        internal fun isRateLimitLike(kind: ErrorKind): Boolean =
            kind == ErrorKind.RATE_LIMITED || kind == ErrorKind.DAILY_QUOTA_EXHAUSTED

        /**
         * Route-scoped cooldown after a failure. `retryAfterSeconds` is honoured
         * exactly; only when the provider gives no window do we use a small
         * conservative default. Zero means "do not cool this route".
         */
        internal fun routeCooldownMs(kind: ErrorKind, retryAfterSeconds: Long): Long = when (kind) {
            ErrorKind.RATE_LIMITED, ErrorKind.DAILY_QUOTA_EXHAUSTED ->
                if (retryAfterSeconds > 0L) minOf(retryAfterSeconds, 86_400L) * 1_000L else 20_000L
            ErrorKind.PROVIDER_UNAVAILABLE, ErrorKind.SERVER_ERROR -> 15_000L
            ErrorKind.DNS_FAILURE, ErrorKind.CONNECTION_FAILURE, ErrorKind.CONNECTION_ERROR,
            ErrorKind.CONNECTION_TIMEOUT, ErrorKind.READ_TIMEOUT, ErrorKind.CALL_TIMEOUT,
            ErrorKind.REQUEST_TIMEOUT, ErrorKind.TIMEOUT, ErrorKind.NETWORK_ERROR -> 8_000L
            else -> 0L
        }

        /**
         * Provider-wide cooldown is reserved for evidence that the whole
         * provider endpoint is unhealthy. A 429 or a single model failure must
         * never disable unrelated models or credentials on that provider.
         */
        internal fun providerCooldownMs(kind: ErrorKind, retryAfterSeconds: Long): Long =
            when (kind) {
                ErrorKind.PROVIDER_UNAVAILABLE, ErrorKind.SERVER_ERROR ->
                    if (retryAfterSeconds in 1..300) retryAfterSeconds * 1_000L else 15_000L
                else -> 0L
            }

        internal fun canRetryStreamFailure(hasVisibleText: Boolean, kind: ErrorKind): Boolean =
            !hasVisibleText && shouldRetrySameTarget(kind)

        internal fun classifyStreamFailureKind(status: Int?, code: String?, type: String?, message: String): ErrorKind {
            val signature = "${code.orEmpty()} ${type.orEmpty()} $message".lowercase()
            if (listOf("invalid_api_key", "invalid api key", "api key invalid", "authentication failed").any(signature::contains)) return ErrorKind.INVALID_API_KEY
            if (status == 401) return ErrorKind.HTTP_401_UNAUTHORIZED
            if (status == 403) return ErrorKind.HTTP_403_FORBIDDEN
            val dailySignature = listOf(
                "daily", "per-day", "per day", "per 24 hours", "requests per day",
                "tokens per day", "rpd", "tpd"
            ).any(signature::contains)
            if (status == 429) return if (dailySignature) ErrorKind.DAILY_QUOTA_EXHAUSTED else ErrorKind.RATE_LIMITED
            if (status != null && status in 500..599) return ErrorKind.PROVIDER_UNAVAILABLE
            return when {
                listOf("unauthorized", "authentication").any(signature::contains) -> ErrorKind.INVALID_API_KEY
                listOf("quota", "resource_exhausted", "rate_limit", "rate limit", "too many requests").any(signature::contains) ->
                    if (dailySignature) ErrorKind.DAILY_QUOTA_EXHAUSTED else ErrorKind.RATE_LIMITED
                listOf("model_not_found", "model unavailable", "model is unavailable", "unknown model", "model not found").any(signature::contains) -> ErrorKind.MODEL_NOT_AVAILABLE
                listOf("context length", "context window", "token limit", "maximum context").any(signature::contains) -> ErrorKind.TOKEN_LIMIT_EXCEEDED
                listOf("unsupported parameter", "unknown field", "invalid argument").any(signature::contains) -> ErrorKind.INVALID_REQUEST
                listOf("unavailable", "internal", "server error", "temporarily unavailable").any(signature::contains) -> ErrorKind.PROVIDER_UNAVAILABLE
                else -> ErrorKind.SERVER_ERROR
            }
        }

        internal fun retryDelayMs(attempt: Int, jitterMs: Long = Random.nextLong(0L, 251L)): Long =
            minOf(250L * (1L shl attempt.coerceIn(0, 8)), 1_500L) + jitterMs.coerceIn(0L, 250L)

        /**
         * Per-call timeout in MILLISECONDS, bounded by the remaining request
         * deadline. Always >= 1 ms so a call is never given a zero/nanosecond
         * budget (the Phase 1 shared-transport bug applied this value as
         * NANOSECONDS, expiring every provider call almost instantly).
         */
        internal fun effectiveCallTimeoutMs(perCallLimitMs: Long, remainingNanos: Long): Long =
            minOf(perCallLimitMs, (remainingNanos / 1_000_000L).coerceAtLeast(1L))

        internal fun parseRetryAfterSeconds(value: String?, nowMs: Long = System.currentTimeMillis()): Long {
            val raw = value?.trim().orEmpty()
            if (raw.isEmpty()) return 0L
            // RFC 7231 allows either delay-seconds or an HTTP-date. Dates contain
            // a comma ("Thu, 01 Jan ..."), so try the full value as a date before
            // treating a comma-separated list as multiple delay values.
            raw.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
            runCatching {
                java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli()
            }.getOrNull()?.let { resetAt ->
                return ((resetAt - nowMs) / 1_000L).coerceAtLeast(0L)
            }
            raw.split(',').firstNotNullOfOrNull { it.trim().toLongOrNull() }?.let { return it.coerceAtLeast(0L) }
            return 0L
        }

        /**
         * Best-effort extraction of a retry hint from a provider error message.
         * Groq commonly reports "Please try again in 2s" / "1m2.4s" in the body
         * even when no Retry-After header is present. Returns 0 when no explicit
         * hint exists; never guesses from unrelated numbers.
         */
        internal fun parseRetryAfterFromMessage(message: String?): Long {
            val text = message.orEmpty().take(2000)
            if (text.isBlank()) return 0L
            Regex("(?i)retry[_-]?after[\"']?\\s*[:=]?\\s*(\\d{1,6})").find(text)?.let { match ->
                return match.groupValues[1].toLongOrNull()?.coerceIn(1L, 86_400L) ?: 0L
            }
            val marker = Regex("(?i)(?:try again in|retry after|retry in|wait)\\s+([0-9][0-9a-zA-Z.,\\s]{0,40})").find(text)
                ?: return 0L
            var raw = marker.groupValues[1].lowercase()
                .replace("milliseconds", "ms").replace("millisecond", "ms")
                .replace("seconds", "s").replace("second", "s").replace("secs", "s").replace("sec", "s")
                .replace("minutes", "m").replace("minute", "m").replace("mins", "m").replace("min", "m")
                .replace("hours", "h").replace("hour", "h")
                .replace(Regex("\\s+"), "")
            // Stop at the first character that cannot be part of a duration.
            raw = raw.takeWhile { it.isDigit() || it == '.' || it == 'm' || it == 's' || it == 'h' }
                .trimEnd('.', ',', ';', ':')
            if (raw.isBlank()) return 0L
            val part = Regex("(\\d+(?:\\.\\d+)?)(ms|h|m|s)")
            var index = 0
            var totalMs = 0.0
            while (index < raw.length) {
                val match = part.find(raw, index) ?: return 0L
                if (match.range.first != index) return 0L
                val amount = match.groupValues[1].toDoubleOrNull() ?: return 0L
                totalMs += when (match.groupValues[2]) {
                    "ms" -> amount
                    "s" -> amount * 1_000.0
                    "m" -> amount * 60_000.0
                    "h" -> amount * 3_600_000.0
                    else -> return 0L
                }
                index = match.range.last + 1
            }
            if (totalMs <= 0.0) return 0L
            return kotlin.math.ceil(totalMs / 1_000.0).toLong().coerceIn(1L, 86_400L)
        }

        internal fun classifyRateLimitError(
            provider: String,
            message: String,
            retryAfterSeconds: Long,
            requestId: String = "",
            model: String = ""
        ): ProviderException {
            val lower = message.lowercase()
            val explicitDaily = listOf(
                "daily", "per-day", "per day", "per 24 hours", "daily quota",
                "requests per day", "tokens per day", "rpd", "tpd"
            ).any(lower::contains)
            val explicitShortWindow = listOf(
                "per-minute", "per minute", "per-second", "per second",
                "tokens/minute", "requests/minute", "rpm", "tpm"
            ).any(lower::contains)
            val isDaily = explicitDaily || (retryAfterSeconds > 3_600L && !explicitShortWindow)
            val safeDetail = PrivacyController.sanitizeForLogs(message).take(220)
            return if (isDaily) ProviderException(
                ErrorKind.DAILY_QUOTA_EXHAUSTED,
                "Daily rate limit/quota reached for $provider" +
                    (if (retryAfterSeconds > 0) " (reported wait ${retryAfterSeconds}s)" else "") +
                    ": $safeDetail. Use another configured free model or wait for the reset.",
                provider, retryAfterSeconds, httpCode = 429, requestId = requestId, model = model
            ) else ProviderException(
                ErrorKind.RATE_LIMITED,
                "Rate limited by $provider" +
                    (if (retryAfterSeconds > 0) " (reported wait ${retryAfterSeconds}s)" else "") +
                    ": $safeDetail. SYNA will not retry this route until its cooldown ends.",
                provider, retryAfterSeconds, httpCode = 429, requestId = requestId, model = model
            )
        }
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

    private val targetCooldownUntil = ConcurrentHashMap<String, Long>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val cancelledRequests = ConcurrentHashMap.newKeySet<String>()

    fun cancelRequest(requestId: String) {
        if (requestId.isNotBlank()) {
            cancelledRequests.add(requestId)
            activeCalls.remove(requestId)?.cancel()
            diagnostics?.recordEvent("EVENT", "INFO", "UniversalStreaming", "StreamCancelled", "Provider request cancellation requested", sessionId = requestId, correlationId = requestId, outcome = "cancel_requested")
        }
    }

    fun clearCancellation(requestId: String) { cancelledRequests.remove(requestId) }

    fun isCancelled(requestId: String): Boolean =
        requestId.isNotBlank() && requestId in cancelledRequests

    /**
     * Sleep in short slices so Stop is honoured even though the worker thread is
     * not interrupted by coroutine cancellation.
     *
     * @return false when the request was cancelled while waiting.
     */
    private fun sleepUnlessCancelled(requestId: String, waitMs: Long): Boolean {
        var remaining = waitMs.coerceAtLeast(0L)
        while (remaining > 0L) {
            if (isCancelled(requestId)) return false
            val slice = minOf(remaining, 50L)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            remaining -= slice
        }
        return !isCancelled(requestId)
    }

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
        if (provider.lowercase() !in setOf("nvidia", "gemini", "groq", "openrouter", "huggingface", "sambanova", "openai")) {
            return Result.failure(ProviderException(ErrorKind.INVALID_REQUEST, "Unsupported provider '$provider'.", provider))
        }
        if (settings.rootConfig.catalog.enabledModels(provider).none { it.id == clean }) {
            return Result.failure(ProviderException(
                ErrorKind.INVALID_MODEL,
                "Model '$clean' is not enabled in the configured models.json catalog for $provider.",
                provider
            ))
        }
        when (provider.lowercase()) {
            "gemini" -> {
                if (clean.contains("/")) {
                    return Result.failure(
                        ProviderException(
                            ErrorKind.INVALID_MODEL,
                            "Google Gemini model IDs in models.json must not contain a slash.",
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
                            "OpenAI model IDs in models.json must not contain a slash.",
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
                            "OpenRouter model IDs in models.json must include a vendor prefix.",
                            provider
                        )
                    )
                }
            }
        }
        // Allow custom models - validation happens at API call time
        return Result.success(clean)
    }

    /** Configured model priority, then that provider's credential rounds, then next provider. */
    fun resolveTargets(task: String = "normal"): List<ProviderTarget> {
        if (!settings.rootConfig.routerEnabled()) return emptyList()
        refreshKnownCatalogModels()
        val catalog = settings.rootConfig.catalog
        val primaryProvider = settings.rootConfig.primaryProvider(settings.llmProvider)
        val credentials = catalog.enabledProviderIds().associateWith { creds.eligibleCredentials(it) }
        return ConfiguredRoutePlanner.plan(catalog, primaryProvider, credentials) { provider ->
            selector.selectModels(provider, task)
        }.map { ProviderTarget(it.provider, it.model, it.credential.apiKey, it.credential.id) }
    }

    fun resolveTargets(task: TaskSpec): List<ProviderTarget> {
        val selectionStartedNanos = System.nanoTime()
        if (!settings.rootConfig.routerEnabled()) return emptyList()
        refreshKnownCatalogModels()
        val catalog = settings.rootConfig.catalog
        val primaryProvider = settings.rootConfig.primaryProvider(settings.llmProvider)
        val credentialMap = catalog.enabledProviderIds().associateWith { provider ->
            creds.eligibleCredentials(provider).take(1)
        }
        val primaryTargets = ConfiguredRoutePlanner.plan(catalog, primaryProvider, credentialMap) { provider ->
            selector.selectModels(provider, task)
        }.filter { quotaManager.isEligible(it.provider, it.model, it.credential.id) }
            .map { ProviderTarget(it.provider, it.model, it.credential.apiKey, it.credential.id) }
        val widened = RouteWidening.widen(task)?.let { widenedTask ->
            ConfiguredRoutePlanner.plan(catalog, primaryProvider, credentialMap) { provider ->
                selector.selectModels(provider, widenedTask)
            }.filter { quotaManager.isEligible(it.provider, it.model, it.credential.id) }
                .map { ProviderTarget(it.provider, it.model, it.credential.apiKey, it.credential.id) }
        }.orEmpty()
        val targets = (primaryTargets + widened).distinctBy { targetKey(it) }
        runCatching {
            diagnostics?.recordEvent("EVENT", "INFO", "AIProviderRouter", "RouteCandidatesResolved",
                "Configured role candidates resolved", metadata = JSONObject().put("role", task.primaryRole.name)
                    .put("candidateCount", targets.size).put("providerOrder", catalog.routing.providerPriority)
                    .put("selectionMs", (System.nanoTime() - selectionStartedNanos) / 1_000_000L)
                    .put("selected", targets.map { "${it.provider}/${it.model}" }).toString(), outcome = "resolved")
        }
        return targets
    }

    /** Emergency credentials form a final route phase and never load-balance normal requests. */
    fun resolveEmergencyTargets(task: TaskSpec): List<ProviderTarget> {
        refreshKnownCatalogModels()
        val catalog = settings.rootConfig.catalog
        val order = (catalog.routing.providerPriority + catalog.routing.fallbackOrder + catalog.enabledProviderIds()).distinct()
        return order.flatMap { provider ->
            if (catalog.providers[provider]?.enabled != true) return@flatMap emptyList()
            val credential = creds.emergencyCredentialFor(provider) ?: return@flatMap emptyList()
            selector.selectModels(provider, task).filter { quotaManager.isEligible(provider, it.id, credential.id) }
                .map { ProviderTarget(provider, it.id, credential.apiKey, credential.id, emergencyCredential = true) }
        }
    }

    /**
     * Explain why no route is currently eligible, using only observable
     * configuration and cooldown state (see [RouteDiagnosis]).
     */
    fun explainNoEligibleRoute(task: TaskSpec): String {
        return RouteDiagnosis.explain(
            RouteDiagnosis.Input(
                catalog = settings.rootConfig.catalog,
                task = task,
                routerEnabled = settings.rootConfig.routerEnabled(),
                credentialFor = { provider -> creds.credentialsFor(provider).firstOrNull() },
                credentialCooldownMs = { credentialId -> creds.remainingCooldownMs(credentialId) },
                providerCooldownMs = ::providerCooldownRemainingMs,
                modelCooling = { provider, model -> selector.isModelCooling(provider, model) },
                quotaCooldownMs = { provider, model, credentialId ->
                    quotaManager.remainingCooldownMs(provider, model, credentialId)
                }
            )
        )
    }

    /**
     * Record a target attempt outcome so later requests rotate away from a bad
     * credential/model. Credential errors cool only that credential; model
     * errors cool only that model. `kind == null` means success.
     */
    fun onTargetResult(
        target: ProviderTarget,
        kind: ErrorKind?,
        retryAfterSeconds: Long = 0L,
        requestId: String = ""
    ) {
        val targetKey = targetKey(target)
        if (kind == null) {
            creds.markSuccess(target.credentialId)
            quotaManager.recordSuccess(target.provider, target.model, target.credentialId)
            targetCooldownUntil.remove(targetKey)
            return
        }
        val effectiveRetryAfter = if (kind == ErrorKind.RATE_LIMITED || kind == ErrorKind.DAILY_QUOTA_EXHAUSTED) {
            retryAfterSeconds.takeIf { it > 0L } ?: (routeCooldownMs(kind, 0L) / 1_000L).coerceAtLeast(1L)
        } else retryAfterSeconds
        if (kind == ErrorKind.RATE_LIMITED || kind == ErrorKind.DAILY_QUOTA_EXHAUSTED) {
            quotaManager.recordRateLimit(
                target.provider,
                target.model,
                target.credentialId,
                effectiveRetryAfter,
                dailyExhausted = (kind == ErrorKind.DAILY_QUOTA_EXHAUSTED)
            )
            runCatching {
                diagnostics?.recordEvent("EVENT", "WARNING", "QuotaManager", "ProviderQuotaCooldown",
                    "A model and credential route entered quota cooldown",
                    metadata = JSONObject().put("provider", target.provider).put("model", target.model)
                        .put("credentialClass", if (target.emergencyCredential) "emergency" else "primary")
                        .put("retryAfterSeconds", effectiveRetryAfter)
                        .put("reportedRetryAfterSeconds", retryAfterSeconds.coerceAtLeast(0)).toString(),
                    sessionId = requestId, correlationId = requestId, outcome = "cooldown",
                    recoveryAction = "route_around_cooling_target"
                )
            }
        }
        val providerCooldown = providerCooldownMs(kind, effectiveRetryAfter)
        if (providerCooldown > 0L) {
            setProviderCooldown(target.provider, providerCooldown)
        }
        when (kind) {
            ErrorKind.INVALID_MODEL, ErrorKind.MODEL_NOT_AVAILABLE ->
                selector.markModelFailed(target.provider, target.model)
            ErrorKind.INVALID_API_KEY, ErrorKind.HTTP_401_UNAUTHORIZED,
            ErrorKind.HTTP_403_FORBIDDEN, ErrorKind.PAYMENT_REQUIRED ->
                creds.markFailure(target.credentialId, kind, retryAfterSeconds)
            else -> {
                val duration = routeCooldownMs(kind, retryAfterSeconds)
                if (duration > 0L) {
                    val proposed = System.currentTimeMillis() + duration
                    targetCooldownUntil[targetKey] = maxOf(targetCooldownUntil[targetKey] ?: 0L, proposed)
                }
                if (duration > 0L) runCatching {
                    diagnostics?.recordEvent(
                        "EVENT", "WARNING", "AIProviderRouter", "ProviderTargetCooldown",
                        "A configured provider target entered temporary cooldown",
                        metadata = JSONObject().put("provider", target.provider).put("model", target.model)
                            .put("errorKind", kind.name).put("cooldownMs", duration).toString()
                    )
                }
            }
        }
    }

    /** Re-check cooldowns immediately before each attempt; route lists can be stale. */
    fun isTargetEligible(target: ProviderTarget): Boolean {
        val definition = settings.rootConfig.catalog.providers[target.provider.lowercase()]
        if (!FreeModelPolicy.isFreeEligible(target.provider, target.model, definition)) return false
        if (isProviderOnCooldown(target.provider) || creds.isOnCooldown(target.credentialId) || selector.isModelCooling(target.provider, target.model) ||
            !quotaManager.isEligible(target.provider, target.model, target.credentialId)) return false
        val until = targetCooldownUntil[targetKey(target)] ?: return true
        if (System.currentTimeMillis() >= until) {
            targetCooldownUntil.remove(targetKey(target), until)
            return true
        }
        return false
    }

    private fun targetKey(target: ProviderTarget) =
        "${target.provider.lowercase()}|${target.model}|${target.credentialId}"

    internal fun observeQuotaHeaders(provider: String, model: String, credentialId: String, headers: Map<String, String>) =
        quotaManager.observeHeaders(provider, model, credentialId, headers)

    internal fun catalogApiKey(provider: String): String = creds.credentialsFor(provider).firstOrNull()?.apiKey.orEmpty()

    fun isQuotaExhausted(provider: String): Boolean {
        val models = settings.rootConfig.catalog.enabledModels(provider).map { it.id }
        val credentials = creds.credentialsFor(provider)
        if (models.isEmpty() || credentials.isEmpty()) return false
        return models.all { model -> credentials.all { credential ->
            !quotaManager.isEligible(provider, model, credential.id)
        } }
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
        val id = provider.lowercase()
        val proposed = System.currentTimeMillis() + cooldownMs
        providerCooldownUntil[id] = maxOf(providerCooldownUntil[id] ?: 0L, proposed)
    }

    /** Remaining provider-wide cooldown for diagnostics, or 0. */
    fun providerCooldownRemainingMs(provider: String): Long {
        val id = provider.lowercase()
        val until = providerCooldownUntil[id] ?: return 0L
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0L) {
            providerCooldownUntil.remove(id, until)
            return 0L
        }
        return remaining
    }

    /**
     * Resolve the request endpoint.
     *
     * `models.json` is the only endpoint source. Gemini uses its native
     * generateContent endpoint; other listed providers use its compatible API.
     */
    fun endpointFor(provider: String, model: String, apiKey: String): String {
        val id = provider.lowercase()
        val definition = settings.rootConfig.catalog.providers[id]
            ?: throw ProviderException(ErrorKind.INVALID_REQUEST, "Provider '$provider' is not configured in models.json.", provider)
        if (!definition.enabled) throw ProviderException(ErrorKind.INVALID_REQUEST, "Provider '$provider' is disabled in models.json.", provider)
        val base = definition.baseUrl.trim().trimEnd('/')
        if (base.isBlank()) throw ProviderException(ErrorKind.INVALID_REQUEST, "No endpoint is configured for $provider in models.json.", provider)
        val apiFamily = definition.models.firstOrNull { it.id == model }?.apiFamily.orEmpty()
        return ProviderStreamingTransport.endpoint(id, base, model, apiFamily)
    }

    fun headersFor(provider: String, apiKey: String): Map<String, String> {
        return when (provider.lowercase()) {
            "gemini" -> mapOf("x-goog-api-key" to apiKey)
            "openrouter" -> mapOf(
                "Authorization" to "Bearer $apiKey",
                "HTTP-Referer" to "https://syna.assistant.local",
                "X-Title" to "SYNA 3.2"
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
        onAttemptMetrics: ((durationMs: Long, dnsMs: Long?, connectMs: Long?, errorKind: ErrorKind?, retrying: Boolean) -> Unit)? = null,
        onTextDelta: ((String) -> Unit)? = null,
        onStreamReset: (() -> Unit)? = null,
        credentialId: String = ""
    ): Result<JSONObject> {
        val requestModel = payload.optString("model").ifBlank {
            if (provider.equals("gemini", true)) url.substringAfter("/models/", "").substringBefore(':') else ""
        }
        if (requestId.isNotBlank() && requestId in cancelledRequests) return Result.failure(
            ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId, model = requestModel)
        )
        if (!networkAvailable()) {
            return Result.failure(ProviderException(ErrorKind.OFFLINE_DEVICE,
                "This device has no active internet connection. Reconnect and retry.", provider, requestId = requestId, model = requestModel))
        }
        // Final boundary free-only enforcement: every provider goes through the
        // same check, so a stale route list cannot bypass the policy.
        val definition = settings.rootConfig.catalog.providers[provider.lowercase()]
        if (!FreeModelPolicy.isFreeEligible(provider, requestModel, definition)) {
            runCatching {
                diagnostics?.recordEvent(
                    "EVENT", "WARNING", "AIProviderRouter", "ModelBlockedByFreePolicy",
                    "${provider.replaceFirstChar { it.uppercaseChar() }} request rejected by the free-only policy",
                    metadata = JSONObject().put("provider", provider.lowercase())
                        .put("model", requestModel.ifBlank { "missing" })
                        .put("reason", "model is not eligible under the free-only policy").toString(),
                    sessionId = requestId, correlationId = requestId
                )
            }
            return Result.failure(ProviderException(
                ErrorKind.FREE_POLICY_BLOCKED,
                "${provider.replaceFirstChar { it.uppercaseChar() }} free-only policy blocked this model because its exact identity and zero pricing are not verified.",
                provider, requestId = requestId, model = requestModel
            ))
        }
        if (requestModel.isNotBlank() && credentialId.isNotBlank() &&
            !quotaManager.isEligible(provider, requestModel, credentialId)) {
            val remainingMs = quotaManager.remainingCooldownMs(provider, requestModel, credentialId)
            val remainingSeconds = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
            return Result.failure(
                ProviderException(
                    ErrorKind.RATE_LIMITED,
                    "Configured quota state says this $provider model and credential are cooling down for ${remainingSeconds}s.",
                    provider,
                    retryAfterSeconds = remainingSeconds,
                    httpCode = 429,
                    requestId = requestId,
                    model = requestModel
                )
            )
        }

        var attempt = 0
        var visibleOutputDelivered = false
        val retryLimit = maxRetries.coerceIn(0, MAX_RETRIES)
        while (true) {
            if (requestId.isNotBlank() && requestId in cancelledRequests) return Result.failure(
                ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId, model = requestModel)
            )
            val remainingNanos = requestDeadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                return Result.failure(ProviderException(ErrorKind.CALL_TIMEOUT,
                    "The $provider request exceeded SYNA's response time limit. Please retry or choose another configured provider.",
                    provider, requestId = requestId, model = requestModel))
            }
            val timing = AttemptTiming()
            val attemptStarted = System.nanoTime()
            val modelId = if (provider.equals("gemini", true)) url.substringAfter("/models/").substringBefore(":") else payload.optString("model")
            val selectedModel = settings.rootConfig.catalog.enabledModels(provider).firstOrNull { it.id == modelId }
            val streaming = onTextDelta != null && selectedModel?.capabilities?.streaming == true &&
                (!payload.has("tools") || selectedModel.capabilities.streamingTools)
            val perCallLimitMs = if (streaming) 90_000L else 18_000L
            val deltaCallback: ((String) -> Unit)? = if (streaming) ({ delta ->
                if (delta.isNotEmpty()) visibleOutputDelivered = true
                onTextDelta?.invoke(delta)
            }) else null
            val res = if (streaming) executeStreamingPost(
                provider, url, payload, headers, timing, requestId,
                effectiveCallTimeoutMs(perCallLimitMs, remainingNanos),
                deltaCallback!!, onStreamReset, modelId, credentialId
            ) else executeSinglePost(provider, url, payload, headers, timing, requestId,
                effectiveCallTimeoutMs(perCallLimitMs, remainingNanos), modelId, credentialId)
            if (res.isSuccess) {
                if (isCancelled(requestId)) return Result.failure(
                    ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId, model = modelId)
                )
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
            // Rate limits never retry the same target: the route enters
            // cooldown and the brain moves immediately to another eligible
            // configured model/provider. Only transient transport failures use
            // the single bounded inline retry.
            val shouldRetry = ex != null && !isCancelled(requestId) &&
                canRetryStreamFailure(visibleOutputDelivered, ex.kind) && attempt < retryLimit &&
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
                        stackTrace = ex.stackTraceToString().take(2500),
                        category = "ERROR",
                        severity = "ERROR",
                        metadata = JSONObject()
                            .put("component", "AIProviderRouter")
                            .put("operation", "provider_request")
                            .put("provider", provider)
                            .put("model", modelId.ifBlank { "unknown" })
                            .put("errorKind", ex.kind.name)
                            .put("errorCategory", if (isRateLimitLike(ex.kind)) "rate_limit" else "provider_error")
                            .put("httpStatus", ex.httpCode ?: JSONObject.NULL)
                            .put("retryAfterSeconds", ex.retryAfterSeconds.coerceAtLeast(0))
                            .put("retryState", if (ex.retryAfterSeconds > 0L) "cooldown_until_reported_reset" else "final_failure")
                            .put("recoveryAction", if (isFallbackEligible(ex.kind)) "route_to_eligible_fallback" else "stop_request")
                            .put("timestamp", System.currentTimeMillis())
                            .put("modelUrlHost", runCatching { url.toHttpUrl().host }.getOrDefault("unknown"))
                            .put("dnsMs", timing.dnsDurationNanos.takeIf { it > 0L }?.div(1_000_000L) ?: JSONObject.NULL)
                            .put("connectMs", timing.connectDurationNanos.takeIf { it > 0L }?.div(1_000_000L) ?: JSONObject.NULL)
                            .put("sessionId", requestId)
                            .put("correlationId", requestId).toString(),
                        sessionId = requestId,
                        correlationId = requestId,
                        outcome = "failure",
                        recoveryAction = if (isFallbackEligible(ex.kind)) "route_to_eligible_fallback" else "stop_request",
                        recoverySucceeded = false
                    )
                }
                return res
            }

            val waitMs = retryDelayMs(attempt)
            if (waitMs >= (requestDeadlineNanos - System.nanoTime()) / 1_000_000L) {
                return res
            }
            runCatching {
                diagnostics?.recordEvent(
                    "EVENT", "INFO", "AIProviderRouter", "ProviderRetryScheduled",
                    "A bounded provider retry was scheduled",
                    metadata = JSONObject().put("provider", provider).put("errorKind", ex.kind.name)
                        .put("attempt", attempt + 1).put("waitMs", waitMs).toString(),
                    sessionId = requestId, correlationId = requestId
                )
            }
            if (!sleepUnlessCancelled(requestId, waitMs)) {
                return Result.failure(ProviderException(ErrorKind.CANCELLED, "Request cancelled.", provider, requestId = requestId, model = modelId))
            }
            attempt++
        }
    }

    private fun executeStreamingPost(
        provider: String,
        url: String,
        payload: JSONObject,
        headers: Map<String, String>,
        timing: AttemptTiming,
        requestId: String,
        callTimeoutMs: Long,
        onTextDelta: (String) -> Unit,
        onStreamReset: (() -> Unit)?,
        modelId: String,
        credentialId: String
    ): Result<JSONObject> = try {
        val streamStartNanos = System.nanoTime()
        val apiFamily = settings.rootConfig.catalog.providers[provider.lowercase()]?.models
            ?.firstOrNull { it.id == modelId }?.apiFamily.orEmpty()
        val request = ProviderStreamingTransport.buildRequest(provider, url, payload, headers, apiFamily)
            .newBuilder().tag(AttemptTiming::class.java, timing).build()
        // callTimeoutMs is in MILLISECONDS. Applying it as NANOSECONDS made
        // every provider call expire almost instantly (shared-transport bug).
        val call = client.newCall(request).also { it.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS) }
        if (requestId.isNotBlank()) activeCalls[requestId] = call
        try {
            call.execute().use { response ->
                val responseHeaders = response.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }
                observeQuotaHeaders(provider, modelId, credentialId, responseHeaders)
                if (!response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    return Result.failure(classifyHttpError(provider, response.code, body, response.header("Retry-After"), requestId, responseHeaders, modelId))
                }
                val body = response.body ?: return Result.failure(ProviderException(ErrorKind.MALFORMED_RESPONSE, "Empty streaming response from $provider.", provider, requestId = requestId, model = modelId))
                diagnostics?.recordEvent("EVENT", "INFO", "UniversalStreaming", "StreamStarted", "Provider response stream opened", metadata = JSONObject().put("provider", provider).toString(), sessionId = requestId, correlationId = requestId)
                var firstTextRecorded = false
                var eventCount = 0
                val json = ProviderStreamingTransport.read(
                    body.byteStream(), provider, requestId,
                    isCancelled = { requestId.isNotBlank() && requestId in cancelledRequests },
                    onToolCallsCompleted = { onStreamReset?.invoke() },
                    apiFamily = apiFamily
                ) { event ->
                    eventCount++
                    if (event is StreamEvent.TextDelta) {
                        if (!firstTextRecorded) {
                            firstTextRecorded = true
                            diagnostics?.recordEvent("PERFORMANCE", "INFO", "UniversalStreaming", "FirstTextDelta", "First provider text delta received", metadata = JSONObject().put("provider", provider).put("firstTextMs", (System.nanoTime() - streamStartNanos) / 1_000_000L).toString(), sessionId = requestId, correlationId = requestId)
                        }
                        onTextDelta(event.text)
                    }
                }
                extractUsage(provider, json)
                diagnostics?.recordEvent("PERFORMANCE", "INFO", "UniversalStreaming", "StreamCompleted", "Provider stream completed", metadata = JSONObject().put("provider", provider).put("normalizedEventCount", eventCount).put("totalStreamMs", (System.nanoTime() - streamStartNanos) / 1_000_000L).toString(), sessionId = requestId, correlationId = requestId)
                Result.success(json)
            }
        } finally { if (requestId.isNotBlank()) activeCalls.remove(requestId, call) }
    } catch (e: ProviderStreamFailure) {
        val kind = classifyStreamFailureKind(e.status, e.code, e.type, e.message.orEmpty())
        val retryAfter = maxOf(e.retryAfterSeconds, parseRetryAfterFromMessage(e.message))
        Result.failure(ProviderException(kind,
            "$provider stream failed: ${PrivacyController.sanitizeForLogs(e.message.orEmpty())}",
            provider, retryAfterSeconds = retryAfter, httpCode = e.status, requestId = requestId, model = modelId))
    } catch (e: java.io.EOFException) {
        Result.failure(ProviderException(ErrorKind.MALFORMED_RESPONSE,
            "$provider stream ended before its documented terminal event.", provider, requestId = requestId, model = modelId))
    } catch (e: UnknownHostException) {
        timing.finishPending(); Result.failure(ProviderException(ErrorKind.DNS_FAILURE, "DNS could not resolve ${runCatching { url.toHttpUrl().host }.getOrDefault("provider host") }.", provider, requestId = requestId, model = modelId))
    } catch (e: SocketTimeoutException) {
        timing.finishPending(); Result.failure(ProviderException(ErrorKind.READ_TIMEOUT, "$provider stream timed out.", provider, requestId = requestId, model = modelId))
    } catch (e: InterruptedIOException) {
        timing.finishPending(); Result.failure(ProviderException(if (requestId in cancelledRequests) ErrorKind.CANCELLED else ErrorKind.CALL_TIMEOUT,
            if (requestId in cancelledRequests) "Request cancelled." else "$provider stream timed out.", provider, requestId = requestId, model = modelId))
    } catch (e: IOException) {
        timing.finishPending(); Result.failure(ProviderException(classifyNetworkFailure(e, networkAvailable()),
            "Network error while streaming from $provider.", provider, requestId = requestId, model = modelId))
    } catch (e: Exception) {
        Result.failure(ProviderException(ErrorKind.MALFORMED_RESPONSE, "Could not parse $provider streaming response: ${PrivacyController.sanitizeForLogs(e.message.orEmpty())}", provider, requestId = requestId, model = modelId))
    }

    private fun executeSinglePost(
        provider: String,
        url: String,
        payload: JSONObject,
        headers: Map<String, String>,
        timing: AttemptTiming,
        requestId: String,
        callTimeoutMs: Long,
        modelId: String,
        credentialId: String
    ): Result<JSONObject> {
        return try {
            val apiFamily = settings.rootConfig.catalog.providers[provider.lowercase()]?.models
                ?.firstOrNull { it.id == modelId }?.apiFamily.orEmpty()
            val requestPayload = if (provider.equals("opencode_zen", true) && apiFamily.equals("responses", true)) {
                OpenCodeResponsesProtocol.toRequest(payload)
            } else payload
            val builder = Request.Builder()
                .url(url)
                .tag(AttemptTiming::class.java, timing)
                .post(requestPayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            headers.forEach { (k, v) -> builder.addHeader(k, v) }

            val call = client.newCall(builder.build())
            // callTimeoutMs is in MILLISECONDS (see the streaming call site fix).
            call.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            if (requestId.isNotBlank()) activeCalls[requestId] = call
            try { call.execute().use { resp ->
                val respHeaders = resp.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }
                observeQuotaHeaders(provider, modelId, credentialId, respHeaders)
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return Result.failure(classifyHttpError(provider, resp.code, bodyStr, resp.header("Retry-After"), requestId, respHeaders, modelId))
                }
                val rawJson = runCatching { JSONObject(bodyStr) }.getOrElse {
                    return Result.failure(
                        ProviderException(ErrorKind.MALFORMED_RESPONSE, "Invalid JSON response from $provider.", provider, model = modelId)
                    )
                }
                val json = if (provider.equals("opencode_zen", true) && apiFamily.equals("responses", true)) {
                    OpenCodeResponsesProtocol.normalizeResponse(rawJson)
                } else rawJson
                extractUsage(provider, json)
                Result.success(json)
            } } finally {
                if (requestId.isNotBlank()) activeCalls.remove(requestId, call)
            }
        } catch (e: UnknownHostException) {
            timing.finishPending()
            Result.failure(ProviderException(ErrorKind.DNS_FAILURE,
                "DNS could not resolve ${runCatching { url.toHttpUrl().host }.getOrDefault("provider host")}. Check the device's DNS/internet connection.",
                provider, requestId = requestId, model = modelId))
        } catch (e: SocketTimeoutException) {
            timing.finishPending()
            val kind = if (timing.connectStartNanos != 0L) ErrorKind.CONNECTION_TIMEOUT else ErrorKind.READ_TIMEOUT
            Result.failure(ProviderException(kind, "$provider request ${if (kind == ErrorKind.CONNECTION_TIMEOUT) "connection" else "response"} timed out. Please retry.", provider, requestId = requestId, model = modelId))
        } catch (e: InterruptedIOException) {
            timing.finishPending()
            val kind = if (e.message?.contains("cancel", true) == true) ErrorKind.CANCELLED else ErrorKind.CALL_TIMEOUT
            Result.failure(ProviderException(kind, if (kind == ErrorKind.CANCELLED) "Request cancelled." else "$provider request exceeded its time limit.", provider, requestId = requestId, model = modelId))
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
            Result.failure(ProviderException(kind, msg, provider, requestId = requestId, model = modelId))
        } catch (e: Exception) {
            Result.failure(
                ProviderException(
                    ErrorKind.MALFORMED_RESPONSE,
                    PrivacyController.sanitizeForLogs(e.message ?: "Unexpected provider error"),
                    provider, model = modelId
                )
            )
        }
    }

    fun classifyHttpError(
        provider: String,
        code: Int,
        bodyStr: String,
        retryAfterHeader: String?,
        requestId: String = "",
        headers: Map<String, String> = emptyMap(),
        model: String = ""
    ): ProviderException {
        val rawMessage = runCatching {
            val obj = JSONObject(bodyStr)
            obj.optJSONObject("error")?.optString("message")
                ?: obj.optString("message")
        }.getOrNull().orEmpty().ifBlank { "HTTP $code" }

        val safeMessage = PrivacyController.sanitizeForLogs(rawMessage)
        val lower = safeMessage.lowercase()
        val lowerHeaders = headers.entries.associate { it.key.lowercase() to it.value }
        fun resetHeaderSeconds(vararg names: String): Long {
            val raw = names.firstNotNullOfOrNull { lowerHeaders[it] } ?: return 0L
            val resetAt = QuotaManager.parseResetMillis(raw) ?: return 0L
            return ((resetAt - System.currentTimeMillis() + 999L) / 1_000L).coerceAtLeast(0L)
        }
        val headerRetry = parseRetryAfterSeconds(retryAfterHeader ?: lowerHeaders["retry-after"])
        val resetRetry = maxOf(
            resetHeaderSeconds("x-ratelimit-reset-requests", "ratelimit-reset-requests", "x-ratelimit-reset"),
            resetHeaderSeconds("x-ratelimit-reset-tokens", "ratelimit-reset-tokens")
        )
        val bodyRetry = parseRetryAfterFromMessage(safeMessage)
        val retryAfter = maxOf(headerRetry, resetRetry, bodyRetry)

        val invalidKeyInBody = (lower.contains("api key") || lower.contains("apikey") || lower.contains("credential")) &&
            (lower.contains("invalid") || lower.contains("incorrect") || lower.contains("malformed") || lower.contains("not valid"))
        if (invalidKeyInBody) return ProviderException(
            ErrorKind.INVALID_API_KEY,
            "The API key for $provider was rejected. Check Settings.",
            provider, httpCode = code, requestId = requestId, model = model
        )
        return when (code) {
            401 -> ProviderException(
                if (invalidKeyInBody) ErrorKind.INVALID_API_KEY else ErrorKind.HTTP_401_UNAUTHORIZED,
                if (invalidKeyInBody) "The API key for $provider was rejected. Check Settings." else "$provider returned HTTP 401 Unauthorized. Check the configured API key and account access.",
                provider, httpCode = code, requestId = requestId, model = model
            )
            403 -> ProviderException(
                if (invalidKeyInBody) ErrorKind.INVALID_API_KEY else ErrorKind.HTTP_403_FORBIDDEN,
                if (invalidKeyInBody) "The API key for $provider was rejected. Check Settings." else "$provider returned HTTP 403 Forbidden. Check key permissions, project access, and regional availability.",
                provider, httpCode = code, requestId = requestId, model = model
            )
            402 -> ProviderException(
                ErrorKind.INSUFFICIENT_CREDITS,
                "Insufficient credits on $provider account: $safeMessage",
                provider, httpCode = code, requestId = requestId, model = model
            )
            400, 404 -> {
                val tokenLimit = (lower.contains("token") || lower.contains("context window")) &&
                    listOf("limit", "maximum", "too long", "exceed").any(lower::contains)
                if (tokenLimit) return ProviderException(
                    ErrorKind.TOKEN_LIMIT_EXCEEDED,
                    "$provider rejected the request because its configured context or token limit was exceeded.",
                    provider, httpCode = code, requestId = requestId, model = model
                )
                val unsupportedParameter = listOf("unsupported parameter", "unknown field", "unknown parameter", "invalid argument")
                    .any(lower::contains)
                if (code == 400 && unsupportedParameter) return ProviderException(
                    ErrorKind.INVALID_REQUEST,
                    "$provider rejected an unsupported request parameter: $safeMessage",
                    provider, httpCode = code, requestId = requestId, model = model
                )
                val identifiesInvalidModel = lower.contains("model") &&
                    (lower.contains("not found") || lower.contains("invalid") || lower.contains("unsupported") || lower.contains("unknown") || lower.contains("unavailable"))
                if (identifiesInvalidModel) {
                    val kind = if (lower.contains("unavailable") || lower.contains("not available")) ErrorKind.MODEL_NOT_AVAILABLE else ErrorKind.INVALID_MODEL
                    ProviderException(kind, "Model is unavailable for $provider: $safeMessage", provider, httpCode = code, requestId = requestId, model = model)
                } else if (code == 400) {
                    ProviderException(ErrorKind.HTTP_400_BAD_REQUEST, "$provider rejected the request (HTTP 400): $safeMessage", provider, httpCode = code, requestId = requestId, model = model)
                } else {
                    ProviderException(ErrorKind.MALFORMED_RESPONSE, "$provider rejected request ($code): $safeMessage", provider, httpCode = code, requestId = requestId, model = model)
                }
            }
            429 -> {
                classifyRateLimitError(provider, safeMessage, retryAfter, requestId, model)
            }
            in 500..599 -> ProviderException(
                ErrorKind.PROVIDER_UNAVAILABLE,
                "$provider service temporarily unavailable ($code).",
                provider, httpCode = code, requestId = requestId, model = model
            )
            else -> ProviderException(
                ErrorKind.MALFORMED_RESPONSE,
                "$provider error ($code): $safeMessage",
                provider, httpCode = code, requestId = requestId, model = model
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
