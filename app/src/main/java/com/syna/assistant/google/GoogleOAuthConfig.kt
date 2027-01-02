package com.syna.assistant.google

import java.net.URI

/**
 * Non-secret OAuth configuration for Google services.
 *
 * The Gmail Web OAuth client secret is intentionally never accepted, stored or
 * packaged by the app. It belongs only in the HTTPS OAuth broker's environment.
 * The app imports public identifiers and the HTTPS broker callback URL.
 */
data class GoogleOAuthConfig(
    val androidClientId: String = "",
    val gmailWebClientId: String = "",
    val gmailRedirectUri: String = "",
    val gmailBrokerBaseUrl: String = "",
    val secretProvidedToAppIgnored: Boolean = false
) {
    val gmailConfigured: Boolean
        get() = isValidWebClientId(gmailWebClientId) && isValidHttpsRedirect(gmailRedirectUri) && isValidHttpsOrigin(gmailBrokerBaseUrl)

    val errors: List<String>
        get() = buildList {
            if (gmailWebClientId.isNotBlank() && !isValidWebClientId(gmailWebClientId)) add("invalid_web_client_id")
            if (gmailRedirectUri.isNotBlank() && !isValidHttpsRedirect(gmailRedirectUri)) add("invalid_redirect_uri")
            if (gmailBrokerBaseUrl.isNotBlank() && !isValidHttpsOrigin(gmailBrokerBaseUrl)) add("invalid_broker_url")
            if (gmailWebClientId.isBlank()) add("missing_web_client_id")
            if (gmailRedirectUri.isBlank()) add("missing_redirect_uri")
        }

    fun publicStatus(): org.json.JSONObject = org.json.JSONObject()
        .put("androidClientIdConfigured", androidClientId.isNotBlank())
        .put("gmailWebClientIdConfigured", isValidWebClientId(gmailWebClientId))
        .put("gmailRedirectUriConfigured", isValidHttpsRedirect(gmailRedirectUri))
        .put("gmailBrokerConfigured", gmailConfigured)
        .put("gmailWebClientSecretOnDevice", false)
        .put("clientSecretIgnoredFromImport", secretProvidedToAppIgnored)
        .put("errors", org.json.JSONArray(errors))

    companion object {
        const val ENV_ANDROID_CLIENT_ID = "GOOGLE_ANDROID_CLIENT_ID"
        const val ENV_GMAIL_WEB_CLIENT_ID = "GOOGLE_GMAIL_WEB_CLIENT_ID"
        const val ENV_GMAIL_WEB_CLIENT_SECRET = "GOOGLE_GMAIL_WEB_CLIENT_SECRET"
        const val ENV_GMAIL_REDIRECT_URI = "GOOGLE_GMAIL_REDIRECT_URI"
        const val ENV_GMAIL_OAUTH_BROKER_URL = "GOOGLE_GMAIL_OAUTH_BROKER_URL"

        const val SECRET_ANDROID_CLIENT_ID = "cloud_google_android_client_id"
        const val SECRET_GMAIL_WEB_CLIENT_ID = "google_gmail_web_client_id"
        const val SECRET_GMAIL_REDIRECT_URI = "google_gmail_redirect_uri"
        const val SECRET_GMAIL_BROKER_URL = "google_gmail_broker_url"

        private val webClientIdPattern = Regex("[A-Za-z0-9._-]{10,200}\\.apps\\.googleusercontent\\.com")
        private val hostPattern = Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")

        fun fromEnv(env: Map<String, String>): GoogleOAuthConfig {
            val webClientId = env[ENV_GMAIL_WEB_CLIENT_ID]?.trim().orEmpty()
            val redirectUri = env[ENV_GMAIL_REDIRECT_URI]?.trim().orEmpty()
            val explicitBroker = env[ENV_GMAIL_OAUTH_BROKER_URL]?.trim().orEmpty()
            val broker = when {
                isValidHttpsOrigin(explicitBroker) -> explicitBroker.trimEnd('/')
                isValidHttpsRedirect(redirectUri) -> originOf(redirectUri)
                else -> ""
            }
            return GoogleOAuthConfig(
                androidClientId = env[ENV_ANDROID_CLIENT_ID]?.trim().orEmpty(),
                gmailWebClientId = webClientId,
                gmailRedirectUri = redirectUri,
                gmailBrokerBaseUrl = broker,
                secretProvidedToAppIgnored = !env[ENV_GMAIL_WEB_CLIENT_SECRET].isNullOrBlank()
            )
        }

        fun isValidWebClientId(value: String): Boolean =
            value.isNotBlank() && value.length <= 200 && webClientIdPattern.matches(value)

        fun isValidHttpsRedirect(value: String): Boolean {
            if (value.isBlank() || value.length > 512) return false
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.host.isNullOrBlank() || !hostPattern.matches(uri.host.lowercase())) return false
            if (uri.port != -1 && uri.port != 443) return false
            if (!uri.rawUserInfo.isNullOrBlank() || !uri.rawQuery.isNullOrBlank() || !uri.rawFragment.isNullOrBlank()) return false
            if (uri.rawPath.isNullOrBlank() || uri.rawPath == "/") return false
            if (uri.rawPath.contains("..")) return false
            return true
        }

        fun isValidHttpsOrigin(value: String): Boolean {
            if (value.isBlank() || value.length > 256) return false
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.host.isNullOrBlank() || !hostPattern.matches(uri.host.lowercase())) return false
            if (uri.port != -1 && uri.port != 443) return false
            if (!uri.rawUserInfo.isNullOrBlank() || !uri.rawQuery.isNullOrBlank() || !uri.rawFragment.isNullOrBlank()) return false
            if (!uri.rawPath.isNullOrBlank() && uri.rawPath != "/") return false
            return true
        }

        fun originOf(url: String): String {
            val uri = runCatching { URI(url) }.getOrNull() ?: return ""
            val host = uri.host?.lowercase() ?: return ""
            val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
            return "https://$host$port"
        }

        /** Never read or persist the Web Client Secret on-device. */
        fun isForbiddenDeviceSecretKey(key: String): Boolean =
            key.trim().uppercase() == ENV_GMAIL_WEB_CLIENT_SECRET ||
                key.contains("CLIENT_SECRET", ignoreCase = true)
    }
}
