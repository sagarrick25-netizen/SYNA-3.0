package com.syna.assistant.google

import org.json.JSONArray
import org.json.JSONObject

/**
 * Extensible registry of Google API integrations. Each service declares its
 * API surface, required scopes, capabilities, required account type, supported
 * operations and whether authentication is currently available.
 *
 * Capability-only entries (Calendar, Sheets, Docs, People, Tasks) register
 * their intended capability metadata without claiming working operations or
 * requesting their OAuth scopes upfront.
 */
object GoogleServiceRegistry {

    data class ServiceDefinition(
        val id: String,
        val displayName: String,
        val apiAvailable: Boolean,
        val apiBaseUrl: String,
        val baseScopes: List<String>,
        val capabilityScopes: Map<String, List<String>>,
        val capabilities: List<String>,
        val registeredOnlyCapabilities: List<String> = emptyList(),
        val requiredAccountType: String,
        val operations: List<String>,
        val accountServiceKey: String?,
        val capabilityOnly: Boolean = false,
        val notes: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("displayName", displayName)
            .put("apiAvailable", apiAvailable)
            .put("apiBaseUrl", apiBaseUrl)
            .put("baseScopes", JSONArray(baseScopes))
            .put("capabilityScopes", JSONObject().apply {
                capabilityScopes.forEach { (key, value) -> put(key, JSONArray(value)) }
            })
            .put("capabilities", JSONArray(capabilities))
            .put("registeredOnlyCapabilities", JSONArray(registeredOnlyCapabilities))
            .put("requiredAccountType", requiredAccountType)
            .put("operations", JSONArray(operations))
            .put("capabilityOnly", capabilityOnly)
            .put("notes", notes)
    }

    const val GOOGLE_ACCOUNT_TYPE = "google_account"
    const val ROLE_READ = "read"
    const val ROLE_COMPOSE = "compose"
    const val ROLE_SEND = "send"
    const val ROLE_ORGANIZE = "organize"
    const val ROLE_ANALYTICS = "analytics"
    const val ROLE_REPORTING = "reporting"

    const val IDENTITY_OPENID_SCOPE = "openid"
    const val IDENTITY_EMAIL_SCOPE = "email"
    val GMAIL_READ_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"
    val GMAIL_COMPOSE_SCOPE = "https://www.googleapis.com/auth/gmail.compose"
    val GMAIL_SEND_SCOPE = "https://www.googleapis.com/auth/gmail.send"
    val GMAIL_MODIFY_SCOPE = "https://www.googleapis.com/auth/gmail.modify"
    val YOUTUBE_READ_SCOPE = "https://www.googleapis.com/auth/youtube.readonly"
    val YOUTUBE_ANALYTICS_SCOPE = "https://www.googleapis.com/auth/yt-analytics.readonly"

    private val definitions: LinkedHashMap<String, ServiceDefinition> = linkedMapOf(
        "google_drive" to ServiceDefinition(
            id = "google_drive",
            displayName = "Google Drive",
            apiAvailable = true,
            apiBaseUrl = "https://www.googleapis.com/drive/v3/",
            baseScopes = listOf(
                "https://www.googleapis.com/auth/drive.file",
                "https://www.googleapis.com/auth/drive.metadata.readonly"
            ),
            capabilityScopes = emptyMap(),
            capabilities = listOf("dataset_archive", "archive_retrieval", "quota_check"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = listOf("upload_verified", "download_verified_archive", "search_manifests", "quota_status"),
            accountServiceKey = "drive",
            notes = "Existing Phase 3 Drive archive flow; tokens are separate from Gmail and YouTube."
        ),
        "gmail" to ServiceDefinition(
            id = "gmail",
            displayName = "Gmail",
            apiAvailable = true,
            apiBaseUrl = "https://gmail.googleapis.com/gmail/v1/",
            baseScopes = listOf(GMAIL_READ_SCOPE),
            capabilityScopes = mapOf(
                ROLE_READ to listOf(GMAIL_READ_SCOPE),
                ROLE_COMPOSE to listOf(GMAIL_COMPOSE_SCOPE),
                ROLE_SEND to listOf(GMAIL_SEND_SCOPE, GMAIL_COMPOSE_SCOPE),
                ROLE_ORGANIZE to listOf(GMAIL_MODIFY_SCOPE)
            ),
            capabilities = listOf(
                "search_inbox", "read_message", "read_thread", "labels", "attachments",
                "draft_create", "draft_read", "draft_update", "reply_draft",
                "send_with_confirmation", "archive", "read_unread", "star", "trash"
            ),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = listOf(
                "search_messages", "get_message", "get_thread", "list_labels",
                "list_drafts", "create_draft", "get_draft", "update_draft", "create_reply_draft",
                "send_draft", "modify_message", "trash_message",
                "list_attachments", "download_attachment"
            ),
            accountServiceKey = "gmail",
            notes = "Web OAuth client secrets stay on the configured HTTPS OAuth broker; the APK stores only public identifiers and encrypted tokens."
        ),
        "youtube_data" to ServiceDefinition(
            id = "youtube_data",
            displayName = "YouTube Data API v3",
            apiAvailable = true,
            apiBaseUrl = "https://www.googleapis.com/youtube/v3/",
            baseScopes = listOf(YOUTUBE_READ_SCOPE),
            capabilityScopes = mapOf(ROLE_READ to listOf(YOUTUBE_READ_SCOPE)),
            capabilities = listOf("search_videos", "search_channels", "search_playlists", "recent_videos", "video_metadata", "channel_metadata", "public_comments"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = listOf("youtube_search", "youtube_video_info", "youtube_channel_info", "youtube_comments"),
            accountServiceKey = "youtube"
        ),
        "youtube_analytics" to ServiceDefinition(
            id = "youtube_analytics",
            displayName = "YouTube Analytics API",
            apiAvailable = true,
            apiBaseUrl = "https://youtubeanalytics.googleapis.com/v2/",
            baseScopes = listOf(YOUTUBE_ANALYTICS_SCOPE),
            capabilityScopes = mapOf(ROLE_ANALYTICS to listOf(YOUTUBE_ANALYTICS_SCOPE)),
            capabilities = listOf("channel_owner_views", "watch_time", "subscribers_gained_lost", "engagement", "video_level_report", "date_report", "period_comparison"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = listOf("youtube_analytics_report"),
            accountServiceKey = "youtube",
            notes = "Authenticated channel-owner reports only; unavailable metrics are reported as unavailable, never fabricated."
        ),
        "youtube_reporting" to ServiceDefinition(
            id = "youtube_reporting",
            displayName = "YouTube Reporting API",
            apiAvailable = true,
            apiBaseUrl = "https://youtubereporting.googleapis.com/v1/",
            baseScopes = listOf(YOUTUBE_ANALYTICS_SCOPE),
            capabilityScopes = mapOf(ROLE_REPORTING to listOf(YOUTUBE_ANALYTICS_SCOPE)),
            capabilities = listOf("discover_report_types", "job_list", "job_create", "job_status", "report_list", "report_metadata", "safe_report_download", "csv_parse"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = listOf("youtube_reporting_types", "youtube_reporting_jobs", "youtube_reporting_job", "youtube_reporting_create", "youtube_reporting_reports", "youtube_reporting_download"),
            accountServiceKey = "youtube",
            notes = "Asynchronous bulk reports, separate from real-time YouTube Analytics."
        ),
        "google_calendar" to ServiceDefinition(
            id = "google_calendar",
            displayName = "Google Calendar API",
            apiAvailable = false,
            apiBaseUrl = "https://www.googleapis.com/calendar/v3/",
            baseScopes = emptyList(),
            capabilityScopes = emptyMap(),
            capabilities = emptyList(),
            registeredOnlyCapabilities = listOf("calendar_events_read", "calendar_events_write"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = emptyList(),
            accountServiceKey = null,
            capabilityOnly = true,
            notes = "Capability registered only; operations are not implemented and scopes are not requested."
        ),
        "google_sheets" to ServiceDefinition(
            id = "google_sheets",
            displayName = "Google Sheets API",
            apiAvailable = false,
            apiBaseUrl = "https://sheets.googleapis.com/v4/",
            baseScopes = emptyList(),
            capabilityScopes = emptyMap(),
            capabilities = emptyList(),
            registeredOnlyCapabilities = listOf("spreadsheet_read", "spreadsheet_write"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = emptyList(),
            accountServiceKey = null,
            capabilityOnly = true,
            notes = "Capability registered only; operations are not implemented and scopes are not requested."
        ),
        "google_docs" to ServiceDefinition(
            id = "google_docs",
            displayName = "Google Docs API",
            apiAvailable = false,
            apiBaseUrl = "https://docs.googleapis.com/v1/",
            baseScopes = emptyList(),
            capabilityScopes = emptyMap(),
            capabilities = emptyList(),
            registeredOnlyCapabilities = listOf("document_read", "document_write"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = emptyList(),
            accountServiceKey = null,
            capabilityOnly = true,
            notes = "Capability registered only; operations are not implemented and scopes are not requested."
        ),
        "google_people" to ServiceDefinition(
            id = "google_people",
            displayName = "Google People API",
            apiAvailable = false,
            apiBaseUrl = "https://people.googleapis.com/v1/",
            baseScopes = emptyList(),
            capabilityScopes = emptyMap(),
            capabilities = emptyList(),
            registeredOnlyCapabilities = listOf("contacts_read"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = emptyList(),
            accountServiceKey = null,
            capabilityOnly = true,
            notes = "Capability registered only; operations are not implemented and scopes are not requested."
        ),
        "google_tasks" to ServiceDefinition(
            id = "google_tasks",
            displayName = "Google Tasks API",
            apiAvailable = false,
            apiBaseUrl = "https://tasks.googleapis.com/tasks/v1/",
            baseScopes = emptyList(),
            capabilityScopes = emptyMap(),
            capabilities = emptyList(),
            registeredOnlyCapabilities = listOf("tasks_read", "tasks_write"),
            requiredAccountType = GOOGLE_ACCOUNT_TYPE,
            operations = emptyList(),
            accountServiceKey = null,
            capabilityOnly = true,
            notes = "Capability registered only; operations are not implemented and scopes are not requested."
        )
    )

    fun all(): List<ServiceDefinition> = definitions.values.toList()

    fun get(id: String): ServiceDefinition? = definitions[id.trim().lowercase()]

    fun findByCapability(capability: String): List<ServiceDefinition> {
        val wanted = capability.trim().lowercase()
        return definitions.values.filter { service ->
            service.capabilities.any { it.lowercase() == wanted } ||
                service.registeredOnlyCapabilities.any { it.lowercase() == wanted }
        }
    }

    fun supportsOperation(serviceId: String, operation: String): Boolean =
        get(serviceId)?.operations?.any { it == operation } == true

    fun requiredCapabilityForOperation(serviceId: String, operation: String): String? = when (serviceId.lowercase()) {
        "gmail" -> when (operation) {
            "search_messages", "get_message", "get_thread", "list_labels", "list_drafts", "get_draft",
            "list_attachments", "download_attachment" -> ROLE_READ
            "create_draft", "update_draft", "create_reply_draft" -> ROLE_COMPOSE
            "send_draft" -> ROLE_SEND
            "modify_message", "trash_message" -> ROLE_ORGANIZE
            else -> null
        }
        "youtube_data" -> if (operation in setOf("youtube_search", "youtube_video_info", "youtube_channel_info", "youtube_comments")) ROLE_READ else null
        "youtube_analytics" -> if (operation == "youtube_analytics_report") ROLE_ANALYTICS else null
        "youtube_reporting" -> if (operation in setOf(
                "youtube_reporting_types", "youtube_reporting_jobs", "youtube_reporting_job",
                "youtube_reporting_create", "youtube_reporting_reports", "youtube_reporting_download"
            )
        ) ROLE_REPORTING else null
        else -> null
    }

    /** Public, non-secret registry view enriched with live authorization state. */
    fun snapshot(authStates: Map<String, JSONObject> = emptyMap()): JSONObject = JSONObject().apply {
        put("services", JSONArray().apply {
            definitions.values.forEach { service ->
                val state = authStates[service.id] ?: JSONObject()
                    .put("authorized", false)
                    .put("authState", if (service.capabilityOnly) "capability_registered_not_implemented" else "not_connected")
                put(service.toJson().apply {
                    put("authorization", state)
                })
            }
        })
    }
}
