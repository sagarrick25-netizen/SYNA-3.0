package com.syna.assistant.google

import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.security.PrivacyController
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Bounded retry policy: idempotent reads only, never email send or other side-effecting writes. */
object GoogleRetryPolicy {
    const val MAX_RETRIES = 2
    const val MAX_BACKOFF_MS = 1_500L

    fun isIdempotent(method: String): Boolean = method.trim().uppercase() in setOf("GET", "HEAD")

    fun shouldRetry(method: String, httpStatus: Int, retriesAlreadyDone: Int): Boolean {
        if (retriesAlreadyDone >= MAX_RETRIES || !isIdempotent(method)) return false
        return httpStatus == 429 || httpStatus in 500..599
    }

    fun shouldRetryException(method: String, retriesAlreadyDone: Int): Boolean =
        retriesAlreadyDone < MAX_RETRIES && isIdempotent(method)

    fun backoffMs(retryNumber: Int, retryAfterSeconds: Long? = null): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return (retryAfterSeconds * 1_000L).coerceAtMost(MAX_BACKOFF_MS)
        }
        val exponent = (retryNumber - 1).coerceIn(0, 3)
        return minOf(MAX_BACKOFF_MS, 150L * (1L shl exponent))
    }

    fun categoryForStatus(status: Int): String = when {
        status == 401 -> "auth_expired"
        status == 403 -> "permission_or_quota"
        status == 404 -> "not_found"
        status == 429 -> "rate_limited"
        status in 500..599 -> "server_error"
        status == 400 -> "invalid_request"
        status in 400..499 -> "client_error"
        else -> "ok"
    }

    fun safeMessageFor(category: String, status: Int): String = when (category) {
        "auth_expired" -> "Google authorization expired or is invalid."
        "permission_or_quota" -> "Google API permission was denied or the API quota is restricted."
        "not_found" -> "The requested Google resource was not found."
        "rate_limited" -> "Google API rate limit or quota was exceeded. Try again later."
        "server_error" -> "Google API server error (HTTP $status)."
        "invalid_request" -> "Google API rejected the request parameters (HTTP $status)."
        "client_error" -> "Google API request failed (HTTP $status)."
        "timeout" -> "Google API request timed out."
        "network" -> "Google API network request failed."
        "auth_required" -> "Google account authorization is required."
        "not_connected" -> "No connected Google account is available for this service."
        else -> "Google API request failed."
    }
}

data class GoogleHttpResult(
    val success: Boolean,
    val httpStatus: Int,
    val json: JSONObject? = null,
    val bytes: ByteArray? = null,
    val contentType: String = "",
    val errorCategory: String = "none",
    val safeMessage: String = "",
    val retryCount: Int = 0,
    val durationMs: Long = 0L
)

fun interface GoogleTokenAccess {
    /** Returns a usable access token; [forceRefresh] is honored only when a safe refresh is available. */
    fun token(service: String, slot: Int, forceRefresh: Boolean): String?
}

class GoogleApiClient(
    private val diagnostics: DiagnosticsManager? = null,
    private val http: OkHttpClient = defaultHttpClient(),
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        private val ALLOWED_EXTRA_HEADERS = setOf("Content-Type", "If-Match", "Range")
    }

    fun executeJson(
        method: String,
        url: HttpUrl,
        token: String?,
        service: String,
        operation: String,
        accountId: String,
        correlationId: String = UUID.randomUUID().toString().take(12),
        body: JSONObject? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        maxBytes: Int = 4 * 1024 * 1024
    ): GoogleHttpResult = execute(
        method = method,
        url = url,
        token = token,
        service = service,
        operation = operation,
        accountId = accountId,
        correlationId = correlationId,
        body = body,
        extraHeaders = extraHeaders,
        parseJson = true,
        maxBytes = maxBytes.coerceIn(1_024, 20 * 1024 * 1024)
    )

    fun executeBytes(
        method: String,
        url: HttpUrl,
        token: String?,
        service: String,
        operation: String,
        accountId: String,
        correlationId: String = UUID.randomUUID().toString().take(12),
        maxBytes: Int,
        extraHeaders: Map<String, String> = emptyMap()
    ): GoogleHttpResult = execute(
        method = method,
        url = url,
        token = token,
        service = service,
        operation = operation,
        accountId = accountId,
        correlationId = correlationId,
        body = null,
        extraHeaders = extraHeaders,
        parseJson = false,
        maxBytes = maxBytes.coerceIn(1_024, 25 * 1024 * 1024)
    )

    private fun execute(
        method: String,
        url: HttpUrl,
        token: String?,
        service: String,
        operation: String,
        accountId: String,
        correlationId: String,
        body: JSONObject?,
        extraHeaders: Map<String, String>,
        parseJson: Boolean,
        maxBytes: Int
    ): GoogleHttpResult {
        val started = System.currentTimeMillis()
        val cleanMethod = method.trim().uppercase()
        val cleanAccount = sanitizeAccountId(accountId)
        var retries = 0
        var status = 0
        var lastCategory = "none"
        var lastMessage = ""
        while (true) {
            try {
                val builder = Request.Builder().url(url).header("Accept", if (parseJson) "application/json" else "*/*")
                if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
                extraHeaders.forEach { (k, v) -> if (k in ALLOWED_EXTRA_HEADERS && !v.contains('\n') && !v.contains('\r')) builder.header(k, v) }
                val requestBody = body?.toString()?.toByteArray(Charsets.UTF_8)?.toRequestBody("application/json; charset=utf-8".toMediaType())
                when (cleanMethod) {
                    "GET", "HEAD" -> builder.method(cleanMethod, null)
                    "POST", "PUT", "PATCH", "DELETE" -> builder.method(cleanMethod, requestBody ?: ByteArray(0).toRequestBody(null))
                    else -> throw IllegalArgumentException("Unsupported HTTP method")
                }
                http.newCall(builder.build()).execute().use { response ->
                    status = response.code
                    if (response.isSuccessful) {
                        val bytes = readBounded(response, maxBytes)
                        if (bytes == null) {
                            lastCategory = "response_too_large"
                            lastMessage = "Google API response exceeded the size limit."
                            finishDiagnostics(service, operation, cleanAccount, status, lastCategory, retries, started, correlationId, success = false)
                            return GoogleHttpResult(false, status, errorCategory = lastCategory, safeMessage = lastMessage,
                                retryCount = retries, durationMs = nowMs() - started)
                        }
                        val json = if (parseJson) runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() else null
                        if (parseJson && json == null) {
                            lastCategory = "invalid_response"
                            lastMessage = "Google API returned an unreadable JSON response."
                            finishDiagnostics(service, operation, cleanAccount, status, lastCategory, retries, started, correlationId, success = false)
                            return GoogleHttpResult(false, status, errorCategory = lastCategory, safeMessage = lastMessage,
                                retryCount = retries, durationMs = nowMs() - started)
                        }
                        finishDiagnostics(service, operation, cleanAccount, status, "ok", retries, started, correlationId, success = true)
                        val result = GoogleHttpResult(
                            success = true, httpStatus = status, json = json,
                            bytes = if (parseJson) null else bytes,
                            contentType = response.header("Content-Type").orEmpty(),
                            errorCategory = "ok", retryCount = retries, durationMs = nowMs() - started
                        )
                        if (parseJson) java.util.Arrays.fill(bytes, 0)
                        return result
                    }
                    val errorBytes = readBounded(response, 64 * 1024)
                    val errorJson = runCatching { JSONObject(String(errorBytes ?: ByteArray(0), Charsets.UTF_8)) }.getOrNull()
                    val category = GoogleRetryPolicy.categoryForStatus(response.code)
                    val safeMessage = GoogleRetryPolicy.safeMessageFor(category, response.code)
                    if (GoogleRetryPolicy.shouldRetry(cleanMethod, response.code, retries)) {
                        val retryAfter = response.header("Retry-After")?.trim()?.toLongOrNull()
                        retries++
                        status = response.code
                        lastCategory = category
                        lastMessage = safeMessage
                        sleepQuietly(GoogleRetryPolicy.backoffMs(retries, retryAfter))
                        return@use // continue while loop
                    }
                    finishDiagnostics(service, operation, cleanAccount, response.code, category, retries, started, correlationId, success = false)
                    return GoogleHttpResult(false, response.code, json = errorJson, errorCategory = category,
                        safeMessage = safeMessage, retryCount = retries, durationMs = nowMs() - started)
                }
            } catch (e: IOException) {
                lastCategory = if (e is SocketTimeoutException || e.message?.contains("timeout", true) == true) "timeout" else "network"
                lastMessage = GoogleRetryPolicy.safeMessageFor(lastCategory, status)
                if (GoogleRetryPolicy.shouldRetryException(cleanMethod, retries)) {
                    retries++
                    sleepQuietly(GoogleRetryPolicy.backoffMs(retries))
                    continue
                }
                finishDiagnostics(service, operation, cleanAccount, status, lastCategory, retries, started, correlationId, success = false)
                return GoogleHttpResult(false, status, errorCategory = lastCategory, safeMessage = lastMessage,
                    retryCount = retries, durationMs = nowMs() - started)
            } catch (e: Exception) {
                lastCategory = "client_error"
                lastMessage = "Google API request could not be prepared."
                finishDiagnostics(service, operation, cleanAccount, status, lastCategory, retries, started, correlationId, success = false)
                return GoogleHttpResult(false, status, errorCategory = lastCategory, safeMessage = lastMessage,
                    retryCount = retries, durationMs = nowMs() - started)
            }
        }
    }

    private fun readBounded(response: Response, maxBytes: Int): ByteArray? {
        val body = response.body ?: return ByteArray(0)
        val declared = body.contentLength()
        if (declared > maxBytes) return null
        val out = java.io.ByteArrayOutputStream(minOf(declared.takeIf { it > 0 }?.toInt() ?: 8192, maxBytes))
        response.body?.byteStream()?.use { stream ->
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun sanitizeAccountId(raw: String): String {
        val clean = PrivacyController.sanitizeForLogs(raw).trim().take(80)
        return if (clean.contains('@')) {
            val local = clean.substringBefore('@')
            val domain = clean.substringAfter('@')
            val maskedLocal = if (local.length <= 2) "**" else local.take(1) + "***" + local.takeLast(1)
            "$maskedLocal@$domain"
        } else clean.ifBlank { "account" }
    }

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms.coerceAtLeast(1L)) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun finishDiagnostics(
        service: String,
        operation: String,
        accountId: String,
        httpStatus: Int,
        errorCategory: String,
        retries: Int,
        startedAt: Long,
        correlationId: String,
        success: Boolean
    ) {
        val metadata = JSONObject()
            .put("service", service)
            .put("operation", operation)
            .put("accountId", accountId)
            .put("httpStatus", httpStatus)
            .put("errorCategory", errorCategory)
            .put("timestamp", startedAt)
            .put("durationMs", (nowMs() - startedAt).coerceAtLeast(0L))
            .put("retryCount", retries)
            .put("correlationId", correlationId)
        diagnostics?.recordEvent(
            category = if (success) "EVENT" else "ERROR",
            severity = if (success) "INFO" else "WARNING",
            component = "GoogleApi",
            eventType = operation.take(64),
            message = if (success) "Google API request completed: $service/${operation.take(64)}"
            else "Google API request failed: $service/${operation.take(64)} ($errorCategory)",
            metadata = metadata.toString(),
            correlationId = correlationId,
            outcome = if (success) "success" else errorCategory
        )
    }

}

/** Executes authorized calls and performs at most one token refresh after a 401. */
class GoogleAuthorizedApi(
    private val client: GoogleApiClient,
    private val tokens: GoogleTokenAccess
) {
    fun json(
        service: String,
        operation: String,
        slot: Int,
        accountId: String,
        method: String,
        url: HttpUrl,
        body: JSONObject? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        correlationId: String = UUID.randomUUID().toString().take(12),
        maxBytes: Int = 4 * 1024 * 1024
    ): GoogleHttpResult {
        val token = tokens.token(service, slot, false)
            ?: return GoogleHttpResult(false, 0, errorCategory = "auth_required",
                safeMessage = GoogleRetryPolicy.safeMessageFor("auth_required", 0))
        val first = client.executeJson(method, url, token, service, operation, accountId, correlationId, body, extraHeaders, maxBytes)
        if (first.httpStatus != 401) return first
        val refreshed = tokens.token(service, slot, true) ?: return first
        if (refreshed == token) return first
        return client.executeJson(method, url, refreshed, service, operation, accountId, correlationId, body, extraHeaders, maxBytes)
    }

    fun bytes(
        service: String,
        operation: String,
        slot: Int,
        accountId: String,
        method: String,
        url: HttpUrl,
        maxBytes: Int,
        correlationId: String = UUID.randomUUID().toString().take(12)
    ): GoogleHttpResult {
        val token = tokens.token(service, slot, false)
            ?: return GoogleHttpResult(false, 0, errorCategory = "auth_required",
                safeMessage = GoogleRetryPolicy.safeMessageFor("auth_required", 0))
        val first = client.executeBytes(method, url, token, service, operation, accountId, correlationId, maxBytes)
        if (first.httpStatus != 401) return first
        val refreshed = tokens.token(service, slot, true) ?: return first
        if (refreshed == token) return first
        return client.executeBytes(method, url, refreshed, service, operation, accountId, correlationId, maxBytes)
    }
}
