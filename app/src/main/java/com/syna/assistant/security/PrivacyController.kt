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
        private val SECRET_PATTERNS = listOf(
            Regex("AIza[0-9A-Za-z\\-_]{20,}"),
            Regex("sk-[A-Za-z0-9\\-_]{16,}"),
            Regex("gsk_[A-Za-z0-9\\-_]{16,}"),
            Regex("Bearer\\s+[A-Za-z0-9\\-._~+/]+=*", RegexOption.IGNORE_CASE),
            Regex("key=[A-Za-z0-9\\-_]{12,}", RegexOption.IGNORE_CASE)
        )

        fun sanitizeForLogs(input: String): String {
            var out = input
            for (pattern in SECRET_PATTERNS) {
                out = out.replace(pattern, "[REDACTED]")
            }
            return out
        }
    }
}
