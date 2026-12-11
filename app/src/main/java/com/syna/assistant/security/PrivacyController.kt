package com.syna.assistant.security

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Enforces privacy boundaries, consent gates, and secret redaction for logs/diagnostics.
 */
class PrivacyController(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("syna_privacy_prefs", Context.MODE_PRIVATE)

    var allowNotificationContentToAi: Boolean
        get() = prefs.getBoolean("allow_notif_content_ai", false)
        set(value) = prefs.edit().putBoolean("allow_notif_content_ai", value).apply()

    var allowCloudMemorySync: Boolean
        get() = prefs.getBoolean("allow_cloud_sync", false)
        set(value) = prefs.edit().putBoolean("allow_cloud_sync", value).apply()

    var allowProactiveSuggestions: Boolean
        get() = prefs.getBoolean("allow_proactive", true)
        set(value) = prefs.edit().putBoolean("allow_proactive", value).apply()

    var requireSensitiveActionApproval: Boolean
        get() = prefs.getBoolean("require_action_approval", true)
        set(value) = prefs.edit().putBoolean("require_action_approval", value).apply()

    fun toJson(): JSONObject = JSONObject().apply {
        put("allowNotificationContentToAi", allowNotificationContentToAi)
        put("allowCloudMemorySync", allowCloudMemorySync)
        put("allowProactiveSuggestions", allowProactiveSuggestions)
        put("requireSensitiveActionApproval", requireSensitiveActionApproval)
    }

    fun updateFromJson(json: JSONObject) {
        if (json.has("allowNotificationContentToAi")) {
            allowNotificationContentToAi = json.optBoolean("allowNotificationContentToAi", false)
        }
        if (json.has("allowCloudMemorySync")) {
            allowCloudMemorySync = json.optBoolean("allowCloudMemorySync", false)
        }
        if (json.has("allowProactiveSuggestions")) {
            allowProactiveSuggestions = json.optBoolean("allowProactiveSuggestions", true)
        }
        if (json.has("requireSensitiveActionApproval")) {
            requireSensitiveActionApproval = json.optBoolean("requireSensitiveActionApproval", true)
        }
    }

    companion object {
        /** Provider key shapes are redacted first, before generic label rules. */
        private val SECRET_PATTERNS = listOf(
            Regex("AIza[0-9A-Za-z\\-_]{20,}"),
            Regex("sk-[A-Za-z0-9\\-_]{16,}"),
            Regex("gsk_[A-Za-z0-9\\-_]{16,}"),
            Regex("nvapi-[A-Za-z0-9\\-_]{16,}"),
            Regex("hf_[A-Za-z0-9]{16,}"),
            Regex("xai-[A-Za-z0-9\\-_]{16,}"),
            Regex("pplx-[A-Za-z0-9\\-_]{16,}"),
            Regex("Bearer\\s+[A-Za-z0-9\\-._~+/]+=*", RegexOption.IGNORE_CASE),
            // URL-style query key, not the `api_key=` label (handled below).
            Regex("[?&]key=[A-Za-z0-9\\-_]{12,}", RegexOption.IGNORE_CASE)
        )

        /**
         * Catches labelled secrets that do not match a known key shape, e.g.
         * `API_KEY=...`, `Authorization: ...`, `password = ...`. The label is
         * preserved so diagnostics stay readable while the value is removed.
         */
        private val LABELLED_SECRET = Regex(
            "(?i)\\b(api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|token|secret|password|authorization)\\b" +
                "\\s*[:=]\\s*[\"']?[^\\s\"',;}]{4,}",
            RegexOption.IGNORE_CASE
        )

        fun sanitizeForLogs(input: String): String {
            var out = input
            for (pattern in SECRET_PATTERNS) {
                out = out.replace(pattern, "[REDACTED]")
            }
            out = out.replace(LABELLED_SECRET) { match ->
                "${match.groupValues[1]}=[REDACTED]"
            }
            return out
        }
    }
}
