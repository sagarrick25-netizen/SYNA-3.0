package com.syna.assistant.google

import com.syna.assistant.diagnostics.DiagnosticsManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Public PKCE/state helpers for the Gmail/YouTube HTTPS OAuth broker.
 * The confidential Web OAuth client secret never exists on the device; the
 * broker performs the code exchange and refresh server-side.
 */
object GoogleOAuthProtocol {
    const val CALLBACK_SCHEME = "syna"
    const val CALLBACK_HOST = "cloud-oauth"
    const val PKCE_METHOD = "S256"

    fun newState(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return b64(bytes)
    }

    fun newCodeVerifier(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(48).also(random::nextBytes)
        return b64(bytes)
    }

    fun challengeFor(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return b64(digest)
    }

    private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun buildAuthorizeUrl(
        config: GoogleOAuthConfig,
        service: String,
        scopes: List<String>,
        state: String,
        challenge: String
    ): String {
        require(config.gmailConfigured) { "Google OAuth broker is not configured." }
        require(scopes.isNotEmpty()) { "At least one Google scope is required." }
        val query = linkedMapOf(
            "client_id" to config.gmailWebClientId,
            "redirect_uri" to config.gmailRedirectUri,
            "response_type" to "code",
            "scope" to scopes.joinToString(" "),
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to PKCE_METHOD,
            "access_type" to "offline",
            "prompt" to "consent",
            "service" to service
        )
        return config.gmailBrokerBaseUrl.trimEnd('/') + "/oauth/google/start?" +
            query.entries.joinToString("&") { (k, v) -> "$k=${java.net.URLEncoder.encode(v, "UTF-8")}" }
    }

    /** Validate the custom-scheme broker handoff; unsolicited/replayed state is rejected. */
    fun parseCallback(uri: String, expectedState: String, expectedService: String): Callback? {
        if (expectedState.isBlank()) return null
        val parsed = runCatching { URI(uri) }.getOrNull() ?: return null
        if (!parsed.scheme.equals(CALLBACK_SCHEME, ignoreCase = true)) return null
        if (!parsed.host.equals(CALLBACK_HOST, ignoreCase = true)) return null
        val params = parseQuery(parsed.rawQuery.orEmpty())
        val state = params["state"].orEmpty()
        if (state.isBlank() || !constantTimeEquals(state, expectedState)) return null
        val provider = params["provider"].orEmpty().trim().lowercase()
        if (provider.isNotBlank() && provider != expectedService) return null
        val error = params["error"].orEmpty()
        if (error.isNotBlank()) return Callback(error = error, cancelled = error == "access_denied")
        val handshake = params["handshake"].orEmpty().trim()
        if (handshake.isBlank() || handshake.length > 512 || handshake.any { it.isISOControl() }) {
            return Callback(error = "invalid_handshake")
        }
        return Callback(handshake = handshake)
    }

    fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val idx = pair.indexOf('=')
            val key = if (idx < 0) pair else pair.substring(0, idx)
            val value = if (idx < 0) "" else pair.substring(idx + 1)
            runCatching {
                java.net.URLDecoder.decode(key, "UTF-8") to java.net.URLDecoder.decode(value, "UTF-8")
            }.getOrNull()
        }.toMap()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        if (x.size != y.size) return false
        var diff = 0
        for (i in x.indices) diff = diff or (x[i].toInt() xor y[i].toInt())
        return diff == 0
    }

    data class Callback(
        val handshake: String = "",
        val error: String = "",
        val cancelled: Boolean = false
    )

    data class TokenPayload(
        val accessToken: String,
        val refreshToken: String,
        val expiresInSeconds: Long,
        val scopes: List<String>,
        val email: String
    )

    /** Parses and validates the broker's token response. Tokens are never logged. */
    fun parseTokenResponse(json: JSONObject, requireEmail: Boolean, nowMs: Long): TokenPayload? {
        val access = json.optString("access_token").trim()
        if (access.isBlank() || access.length > 8_000 || access.any { it.isISOControl() || it.isWhitespace() }) return null
        val refresh = json.optString("refresh_token").trim().takeIf {
            it.isNotBlank() && it.length <= 8_000 && it.none(Char::isISOControl) && it.none(Char::isWhitespace)
        }.orEmpty()
        val expiresIn = json.opt("expires_in")?.let { value ->
            when (value) {
                is Number -> value.toLong()
                is String -> value.trim().toLongOrNull()
                else -> null
            }
        } ?: 3_600L
        if (expiresIn <= 0L || expiresIn > 86_400L) return null
        val scopeText = json.optString("scope").trim()
        val scopes = scopeText.split(Regex("\\s+")).filter(String::isNotBlank).distinct()
        val email = json.optString("email").trim().lowercase()
        if (requireEmail && (email.isBlank() || !Regex("[a-z0-9._%+'-]+@[a-z0-9.-]+\\.[a-z]{2,}").matches(email))) return null
        if (email.isNotBlank() && !Regex("[a-z0-9._%+'-]+@[a-z0-9.-]+\\.[a-z]{2,}").matches(email)) return null
        return TokenPayload(access, refresh, expiresIn, scopes, email)
    }
}

/**
 * Device-side Gmail/YouTube OAuth broker client. Persists only a short-lived
 * PKCE verifier and pending state; exchanges the one-time handshake over TLS.
 */
class GoogleOAuthManager(
    private val configProvider: () -> GoogleOAuthConfig,
    private val accounts: GoogleAccountStore,
    private val secrets: GoogleSecretStore,
    private val state: GoogleStateStore,
    private val http: OkHttpClient = defaultHttpClient(),
    private val diagnostics: DiagnosticsManager? = null,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        private const val PENDING_STATE = "google_oauth_pending_state"
        private const val PENDING_SERVICE = "google_oauth_pending_service"
        private const val PENDING_SLOT = "google_oauth_pending_slot"
        private const val PENDING_SCOPES = "google_oauth_pending_scopes"
        private const val PENDING_CREATED = "google_oauth_pending_created"
        private const val PENDING_VERIFIER = "google_oauth_pending_verifier"
        private const val PENDING_TTL_MS = 10L * 60L * 1000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun hasPending(): Boolean = pendingState().isNotBlank() && pendingCreated() > 0L &&
        now() - pendingCreated() <= PENDING_TTL_MS

    fun cancelPending() {
        listOf(PENDING_STATE, PENDING_SERVICE, PENDING_SLOT, PENDING_SCOPES, PENDING_CREATED).forEach(state::remove)
        secrets.delete(PENDING_VERIFIER)
    }

    fun beginAuthorization(service: String, slot: Int, capabilities: Set<String>): JSONObject {
        val cleanService = service.trim().lowercase()
        if (cleanService != GoogleAccountStore.SERVICE_GMAIL && cleanService != GoogleAccountStore.SERVICE_YOUTUBE) {
            return error("unsupported_service", "Unsupported Google service for OAuth.")
        }
        if (slot !in 1..GoogleAccountStore.SLOT_COUNT) return error("invalid_slot", "Google account slot must be 1 or 2.")
        val config = configProvider()
        if (!config.gmailConfigured) {
            return error("not_configured",
                "Google OAuth broker is not configured. Import GOOGLE_GMAIL_WEB_CLIENT_ID, GOOGLE_GMAIL_REDIRECT_URI and GOOGLE_GMAIL_OAUTH_BROKER_URL (public values only).")
        }
        // Re-consent merges previously granted scopes so a capability addition
        // does not drop existing permissions.
        val existingScopes = accounts.account(cleanService, slot)?.scopes.orEmpty()
        val newScopes = if (cleanService == GoogleAccountStore.SERVICE_GMAIL) {
            GoogleScopePolicy.scopesForGmail(capabilities)
        } else {
            GoogleScopePolicy.scopesForYouTube(capabilities)
        }
        // openid/email identify the connected account for the local account slot.
        val scopes = (existingScopes + newScopes + GoogleServiceRegistry.get(cleanService)?.baseScopes.orEmpty() +
            listOf(GoogleServiceRegistry.IDENTITY_OPENID_SCOPE, GoogleServiceRegistry.IDENTITY_EMAIL_SCOPE)).distinct()
        val stateValue = GoogleOAuthProtocol.newState()
        val verifier = GoogleOAuthProtocol.newCodeVerifier()
        val challenge = GoogleOAuthProtocol.challengeFor(verifier)
        val url = runCatching {
            GoogleOAuthProtocol.buildAuthorizeUrl(config, cleanService, scopes, stateValue, challenge)
        }.getOrElse { return error("invalid_oauth_config", it.message ?: "Google OAuth configuration is invalid.") }
        secrets.put(PENDING_VERIFIER, verifier)
        state.putString(PENDING_STATE, stateValue)
        state.putString(PENDING_SERVICE, cleanService)
        state.putString(PENDING_SLOT, slot.toString())
        state.putString(PENDING_SCOPES, scopes.joinToString(" "))
        state.putString(PENDING_CREATED, now().toString())
        if (secrets.get(PENDING_VERIFIER) != verifier) {
            cancelPending()
            return error("storage_failed", "OAuth PKCE verifier could not be stored securely.")
        }
        return JSONObject().put("ok", true).put("authorizationUrl", url)
            .put("service", cleanService).put("slot", slot)
    }

    /**
     * Completes the broker handshake. Must run on an IO dispatcher. The pending
     * state is consumed on every callback attempt so redirects cannot replay.
     */
    fun completeAuthorization(uri: String): JSONObject {
        val expectedState = pendingState()
        val service = state.getString(PENDING_SERVICE).trim().lowercase()
        val slot = state.getString(PENDING_SLOT).toIntOrNull() ?: 0
        val scopes = state.getString(PENDING_SCOPES).split(Regex("\\s+")).filter(String::isNotBlank)
        val verifier = secrets.get(PENDING_VERIFIER)
        val created = pendingCreated()
        // Consume pending handshake before any network step.
        cancelPending()
        if (expectedState.isBlank() || service.isBlank() || slot !in 1..2 || verifier.isBlank() || created <= 0L) {
            return error("no_pending_authorization", "No Google authorization is pending.")
        }
        if (now() - created > PENDING_TTL_MS) {
            return error("authorization_expired", "Google authorization expired. Please try again.")
        }
        val parsed = GoogleOAuthProtocol.parseCallback(uri, expectedState, service)
            ?: return error("invalid_state", "Google authorization state validation failed.")
        if (parsed.cancelled) return error("cancelled", "Google authorization was cancelled.")
        if (parsed.error.isNotBlank()) return error("oauth_error", "Google authorization failed (${parsed.error.take(60)}).")
        val config = configProvider()
        if (!config.gmailConfigured) return error("not_configured", "Google OAuth broker is not configured.")
        val requestBody = JSONObject()
            .put("handshake", parsed.handshake)
            .put("state", expectedState)
            .put("code_verifier", verifier)
            .put("client_id", config.gmailWebClientId)
            .put("redirect_uri", config.gmailRedirectUri)
            .toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(config.gmailBrokerBaseUrl.trimEnd('/') + "/oauth/google/exchange")
            .header("Accept", "application/json")
            .post(requestBody)
            .build()
        return runCatching {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    diagnostics?.recordEvent("EVENT", "WARNING", "GoogleOAuth", "BrokerExchangeFailed",
                        "Google OAuth broker exchange failed",
                        metadata = JSONObject().put("service", service).put("slot", slot)
                            .put("httpStatus", response.code).toString(),
                        outcome = "failure")
                    return@use error("oauth_exchange_failed", "Google OAuth exchange failed (HTTP ${response.code}).")
                }
                val body = response.body?.string().orEmpty()
                if (body.length > 64 * 1024) return@use error("invalid_response", "Google OAuth broker response was too large.")
                val json = runCatching { JSONObject(body) }.getOrNull()
                    ?: return@use error("invalid_response", "Google OAuth broker returned invalid JSON.")
                val payload = GoogleOAuthProtocol.parseTokenResponse(json, requireEmail = true, nowMs = now())
                    ?: return@use error("invalid_token_response", "Google OAuth broker returned an invalid token response.")
                val granted = if (payload.scopes.isNotEmpty()) payload.scopes else scopes
                if (granted.isEmpty()) return@use error("missing_scopes", "Google authorization returned no scopes.")
                val expiresAt = now() + payload.expiresInSeconds * 1000L
                val stored = accounts.connect(
                    service = service,
                    slot = slot,
                    email = payload.email,
                    accessToken = payload.accessToken,
                    refreshToken = payload.refreshToken.ifBlank { null },
                    expiresAt = expiresAt,
                    scopes = granted
                )
                if (!stored) {
                    // Store the new refresh token when the broker rotated it but access failed.
                    return@use error("storage_failed", "Google tokens could not be verified after secure storage.")
                }
                JSONObject()
                    .put("ok", true)
                    .put("service", service)
                    .put("slot", slot)
                    .put("email", payload.email)
                    .put("scopes", org.json.JSONArray(granted))
                    .put("status", accounts.statusJson())
            }
        }.getOrElse {
            error("network_error", "Google OAuth broker could not be reached.")
        }
    }

    private fun pendingState(): String = state.getString(PENDING_STATE)
    private fun pendingCreated(): Long = state.getString(PENDING_CREATED).toLongOrNull() ?: 0L

    private fun error(state: String, message: String): JSONObject = JSONObject()
        .put("ok", false).put("state", state).put("error", message)
}

/** Refreshes/revokes tokens through the broker and supplies access tokens to API calls. */
class GoogleTokenManager(
    private val configProvider: () -> GoogleOAuthConfig,
    private val accounts: GoogleAccountStore,
    private val http: OkHttpClient = GoogleOAuthManager.defaultHttpClient(),
    private val diagnostics: DiagnosticsManager? = null,
    private val now: () -> Long = { System.currentTimeMillis() }
) : GoogleTokenAccess {

    private val lastRefreshAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun accountService(service: String): String = when (service.trim().lowercase()) {
        "youtube_data", "youtube_analytics", "youtube_reporting", "youtube" -> GoogleAccountStore.SERVICE_YOUTUBE
        else -> GoogleAccountStore.SERVICE_GMAIL
    }

    override fun token(service: String, slot: Int, forceRefresh: Boolean): String? {
        val normalized = accountService(service)
        if (!forceRefresh) {
            accounts.accessToken(normalized, slot)?.let { return it }
        }
        return refresh(normalized, slot)
    }

    @Synchronized
    fun refresh(service: String, slot: Int): String? {
        val normalized = accountService(service)
        val refreshToken = accounts.refreshToken(normalized, slot) ?: return null
        val config = configProvider()
        if (!config.gmailConfigured) return null
        // Avoid a refresh stampede per account slot across parallel reads.
        val refreshKey = "$normalized:$slot"
        val current = accounts.accessToken(normalized, slot)
        val lastRefresh = lastRefreshAt[refreshKey] ?: 0L
        if (current != null && now() - lastRefresh < 5_000L) return current
        val body = JSONObject()
            .put("refresh_token", refreshToken)
            .put("client_id", config.gmailWebClientId)
            .toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(config.gmailBrokerBaseUrl.trimEnd('/') + "/oauth/google/refresh")
            .header("Accept", "application/json")
            .post(body)
            .build()
        return runCatching {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    diagnostics?.recordEvent("EVENT", "WARNING", "GoogleOAuth", "TokenRefreshFailed",
                        "Google token refresh failed", metadata = JSONObject().put("service", service)
                            .put("slot", slot).put("httpStatus", response.code).toString(), outcome = "failure")
                    return@use null
                }
                val text = response.body?.string().orEmpty()
                val payload = GoogleOAuthProtocol.parseTokenResponse(
                    runCatching { JSONObject(text) }.getOrNull() ?: return@use null,
                    requireEmail = false,
                    nowMs = now()
                ) ?: return@use null
                val expiresAt = now() + payload.expiresInSeconds * 1000L
                if (!accounts.updateAccess(normalized, slot, payload.accessToken, expiresAt, payload.scopes.takeIf { it.isNotEmpty() })) {
                    return@use null
                }
                lastRefreshAt[refreshKey] = now()
                accounts.accessToken(normalized, slot, safetyWindowMs = 0L)
            }
        }.getOrElse {
            diagnostics?.recordEvent("EVENT", "WARNING", "GoogleOAuth", "TokenRefreshNetworkError",
                "Google token refresh network request failed",
                metadata = JSONObject().put("service", service).put("slot", slot).toString(), outcome = "failure")
            null
        }
    }

    /** Best-effort broker revocation followed by local token deletion for one slot only. */
    fun revokeAndDisconnect(service: String, slot: Int) {
        val refreshToken = accounts.refreshToken(service, slot)
        val config = configProvider()
        if (!refreshToken.isNullOrBlank() && config.gmailConfigured) {
            runCatching {
                val body = JSONObject().put("refresh_token", refreshToken)
                    .put("client_id", config.gmailWebClientId).toString()
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder()
                    .url(config.gmailBrokerBaseUrl.trimEnd('/') + "/oauth/google/revoke")
                    .post(body).build()
                http.newCall(request).execute().use { it.close() }
            }
        }
        accounts.disconnect(service, slot)
    }
}
