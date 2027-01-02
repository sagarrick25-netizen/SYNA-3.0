package com.syna.assistant.google

/** Minimal, capability-based OAuth scope planning. No service requests all scopes upfront. */
object GoogleScopePolicy {

    fun scopesForGmail(capabilities: Set<String>): List<String> {
        val normalized = capabilities.map { it.trim().lowercase() }.toSet()
        val scopes = LinkedHashSet<String>()
        scopes += GoogleServiceRegistry.GMAIL_READ_SCOPE
        if (GoogleServiceRegistry.ROLE_COMPOSE in normalized) {
            scopes += GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE
        }
        if (GoogleServiceRegistry.ROLE_SEND in normalized) {
            scopes += GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE
            scopes += GoogleServiceRegistry.GMAIL_SEND_SCOPE
        }
        if (GoogleServiceRegistry.ROLE_ORGANIZE in normalized) {
            scopes += GoogleServiceRegistry.GMAIL_MODIFY_SCOPE
        }
        return scopes.toList()
    }

    fun scopesForYouTube(capabilities: Set<String>): List<String> {
        val normalized = capabilities.map { it.trim().lowercase() }.toSet()
        val scopes = LinkedHashSet<String>()
        scopes += GoogleServiceRegistry.YOUTUBE_READ_SCOPE
        if (GoogleServiceRegistry.ROLE_ANALYTICS in normalized || GoogleServiceRegistry.ROLE_REPORTING in normalized) {
            scopes += GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE
        }
        return scopes.toList()
    }

    fun scopesFor(serviceId: String, capabilities: Set<String> = emptySet()): List<String> = when (serviceId.lowercase()) {
        "gmail" -> scopesForGmail(capabilities)
        "youtube", "youtube_data" -> scopesForYouTube(capabilities.filter { it != GoogleServiceRegistry.ROLE_ANALYTICS && it != GoogleServiceRegistry.ROLE_REPORTING }.toSet())
        "youtube_analytics" -> scopesForYouTube(setOf(GoogleServiceRegistry.ROLE_ANALYTICS))
        "youtube_reporting" -> scopesForYouTube(setOf(GoogleServiceRegistry.ROLE_REPORTING))
        "google_drive" -> GoogleServiceRegistry.get("google_drive")?.baseScopes.orEmpty()
        else -> emptyList() // capability-only services never request scopes upfront
    }

    /** Scope required for a specific allowlisted operation. */
    fun requiredScope(serviceId: String, operation: String): String? = when (serviceId.lowercase()) {
        "gmail" -> when (operation) {
            "search_messages", "get_message", "get_thread", "list_labels", "list_drafts", "get_draft",
            "list_attachments", "download_attachment" -> GoogleServiceRegistry.GMAIL_READ_SCOPE
            "create_draft", "update_draft", "create_reply_draft" -> GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE
            "send_draft" -> GoogleServiceRegistry.GMAIL_SEND_SCOPE
            "modify_message", "trash_message" -> GoogleServiceRegistry.GMAIL_MODIFY_SCOPE
            else -> null
        }
        "youtube_data" -> when (operation) {
            "youtube_search", "youtube_video_info", "youtube_channel_info", "youtube_comments" ->
                GoogleServiceRegistry.YOUTUBE_READ_SCOPE
            else -> null
        }
        "youtube_analytics" -> when (operation) {
            "youtube_analytics_report" -> GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE
            else -> null
        }
        "youtube_reporting" -> when (operation) {
            "youtube_reporting_types", "youtube_reporting_jobs", "youtube_reporting_job",
            "youtube_reporting_create", "youtube_reporting_reports", "youtube_reporting_download" ->
                GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE
            else -> null
        }
        else -> null
    }

    /** A broader Gmail scope can satisfy read access; otherwise require the exact scope. */
    fun scopeSatisfied(granted: Collection<String>, required: String): Boolean {
        if (granted.any { it == required }) return true
        if (required == GoogleServiceRegistry.GMAIL_READ_SCOPE) {
            return granted.any {
                it == GoogleServiceRegistry.GMAIL_MODIFY_SCOPE ||
                    it == "https://mail.google.com/"
            }
        }
        if (required == GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE) {
            return granted.any { it == GoogleServiceRegistry.GMAIL_MODIFY_SCOPE || it == "https://mail.google.com/" }
        }
        if (required == GoogleServiceRegistry.GMAIL_SEND_SCOPE ||
            required == GoogleServiceRegistry.GMAIL_MODIFY_SCOPE
        ) {
            return granted.any { it == "https://mail.google.com/" }
        }
        return false
    }

    fun hasCapability(serviceId: String, capabilities: Collection<String>, capability: String): Boolean =
        capabilities.any { it.trim().lowercase() == capability.trim().lowercase() }

    fun capabilityForScope(scope: String): String? = when (scope) {
        GoogleServiceRegistry.GMAIL_READ_SCOPE -> "read"
        GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE -> "compose"
        GoogleServiceRegistry.GMAIL_SEND_SCOPE -> "send"
        GoogleServiceRegistry.GMAIL_MODIFY_SCOPE -> "organize"
        GoogleServiceRegistry.YOUTUBE_READ_SCOPE -> "youtube_data"
        GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE -> "youtube_analytics"
        else -> null
    }
}
