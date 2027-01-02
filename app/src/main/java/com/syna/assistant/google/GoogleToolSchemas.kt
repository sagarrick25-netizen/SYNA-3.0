package com.syna.assistant.google

import org.json.JSONArray
import org.json.JSONObject

/**
 * Allowlisted Google tool declarations registered in ToolRegistry.
 * Every argument is validated by ToolCallValidator against these schemas;
 * models never submit arbitrary URLs, HTTP methods or raw API parameters.
 */
object GoogleToolSchemas {
    private fun decl(
        name: String,
        description: String,
        props: Map<String, Pair<String, String>>,
        required: List<String>
    ): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, v) -> properties.put(k, JSONObject().put("type", v.first).put("description", v.second)) }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", properties).apply {
                if (required.isNotEmpty()) put("required", JSONArray(required))
            })
    }

    private val accountProp = "account" to ("string" to "Optional connected Gmail/Google account email or slot (1 or 2). Required when multiple accounts could match the request.")
    private val pageTokenProp = "page_token" to ("string" to "Optional pagination token from a previous response")

    private val gmailDeclarations: List<JSONObject> = listOf(
        decl("gmail_search", "Search Gmail messages in a connected Gmail account. Returns message IDs and bounded metadata; never downloads the full mailbox.",
            mapOf(
                accountProp,
                "query" to ("string" to "Keyword search text (Gmail query text is escaped as literal words)"),
                "from" to ("string" to "Sender email address"),
                "to" to ("string" to "Recipient email address"),
                "subject" to ("string" to "Subject words"),
                "after" to ("string" to "Messages on/after date YYYY/MM/DD"),
                "before" to ("string" to "Messages before date YYYY/MM/DD"),
                "unread" to ("boolean" to "Only unread messages"),
                "has_attachment" to ("boolean" to "Only messages with attachments"),
                "label" to ("string" to "Label name"),
                "mailbox" to ("string" to "inbox, sent, drafts, trash, spam, all, starred or important"),
                "max_results" to ("integer" to "1 to 25 results (default 5)"),
                pageTokenProp
            ), emptyList()),
        decl("gmail_read_message", "Read one Gmail message: headers, safe plain text, HTML converted to text, and attachment metadata.",
            mapOf(accountProp, "id" to ("string" to "Gmail message id")), listOf("id")),
        decl("gmail_read_thread", "Read a Gmail thread with bounded message bodies.",
            mapOf(accountProp, "thread_id" to ("string" to "Gmail thread id")), listOf("thread_id")),
        decl("gmail_list_labels", "List Gmail labels and unread counts.",
            mapOf(accountProp), emptyList()),
        decl("gmail_list_drafts", "List Gmail drafts in a connected account.",
            mapOf(accountProp, "max_results" to ("integer" to "1 to 25 (default 10)"), pageTokenProp), emptyList()),
        decl("gmail_get_draft", "Read one Gmail draft.",
            mapOf(accountProp, "draft_id" to ("string" to "Gmail draft id")), listOf("draft_id")),
        decl("gmail_create_draft", "Create a Gmail draft (does not send).",
            mapOf(
                accountProp,
                "to" to ("string" to "Comma-separated To recipients"),
                "cc" to ("string" to "Comma-separated Cc recipients"),
                "bcc" to ("string" to "Comma-separated Bcc recipients"),
                "subject" to ("string" to "Subject"),
                "body" to ("string" to "Plain-text body")
            ), listOf("to", "body")),
        decl("gmail_update_draft", "Update an existing Gmail draft. Omitted fields keep their existing values.",
            mapOf(
                accountProp,
                "draft_id" to ("string" to "Gmail draft id"),
                "to" to ("string" to "Comma-separated To recipients"),
                "cc" to ("string" to "Comma-separated Cc recipients"),
                "bcc" to ("string" to "Comma-separated Bcc recipients"),
                "subject" to ("string" to "Subject"),
                "body" to ("string" to "Plain-text body")
            ), listOf("draft_id")),
        decl("gmail_reply_draft", "Create a reply, reply-all or forward draft for an existing message with correct thread and headers.",
            mapOf(
                accountProp,
                "message_id" to ("string" to "Original Gmail message id"),
                "mode" to ("string" to "reply, reply_all or forward"),
                "body" to ("string" to "New reply/forward text"),
                "to" to ("string" to "Required for forward: comma-separated recipients"),
                "cc" to ("string" to "Optional Cc recipients for forward")
            ), listOf("message_id", "mode", "body")),
        decl("gmail_send_draft", "Send an existing Gmail draft. Requires explicit user confirmation showing recipient, subject and preview. Never auto-sends.",
            mapOf(accountProp, "draft_id" to ("string" to "Gmail draft id to send")), listOf("draft_id")),
        decl("gmail_modify_message", "Change Gmail message state: archive, mark_read, mark_unread, star or unstar.",
            mapOf(accountProp, "id" to ("string" to "Gmail message id"), "action" to ("string" to "archive, mark_read, mark_unread, star or unstar")),
            listOf("id", "action")),
        decl("gmail_trash_message", "Move a Gmail message to Trash. Destructive; requires explicit user confirmation.",
            mapOf(accountProp, "id" to ("string" to "Gmail message id")), listOf("id")),
        decl("gmail_list_attachments", "List attachment metadata for a Gmail message.",
            mapOf(accountProp, "message_id" to ("string" to "Gmail message id")), listOf("message_id")),
        decl("gmail_download_attachment", "Download a Gmail attachment after MIME/size/filename safety validation. Unsafe types are refused; text preview is bounded.",
            mapOf(
                accountProp,
                "message_id" to ("string" to "Gmail message id"),
                "attachment_id" to ("string" to "Gmail attachment id"),
                "filename" to ("string" to "Optional safe filename override")
            ), listOf("message_id", "attachment_id"))
    )

    private val youtubeDeclarations: List<JSONObject> = listOf(
        decl("youtube_search", "Search real YouTube videos, channels or playlists using YouTube Data API v3. Returns canonical links and metadata only.",
            mapOf(
                accountProp,
                "query" to ("string" to "Search query"),
                "type" to ("string" to "video, channel or playlist"),
                "channel_id" to ("string" to "Restrict to a channel id"),
                "playlist_id" to ("string" to "Restrict to a playlist id"),
                "order" to ("string" to "relevance, date, viewCount, rating, title, videoCount with optional leading -"),
                "published_after" to ("string" to "ISO-8601 UTC timestamp, e.g. 2025-01-01T00:00:00Z"),
                "video_duration" to ("string" to "short, medium, long or any"),
                "channel_type" to ("string" to "channel search type: any, video or playlist"),
                "max_results" to ("integer" to "1 to 25 (default 5)"),
                pageTokenProp
            ), emptyList()),
        decl("youtube_video_info", "Get real metadata and statistics for up to 20 YouTube videos.",
            mapOf(accountProp, "video_ids" to ("string" to "Comma-separated 11-character video ids")), listOf("video_ids")),
        decl("youtube_channel_info", "Get real metadata and statistics for YouTube channels.",
            mapOf(
                accountProp,
                "channel_id" to ("string" to "Channel id"),
                "channel_ids" to ("string" to "Comma-separated channel ids"),
                "handle" to ("string" to "Channel handle like @name"),
                "mine" to ("boolean" to "Use the authenticated account's channel")
            ), emptyList()),
        decl("youtube_comments", "List public comment threads for a YouTube video with pagination.",
            mapOf(accountProp, "video_id" to ("string" to "11-character video id"),
                "order" to ("string" to "relevance or time"),
                "max_results" to ("integer" to "1 to 25 (default 10)"), pageTokenProp),
            listOf("video_id")),
        decl("youtube_analytics_report", "Get authenticated channel-owner YouTube Analytics metrics (views, watch time, subscribers gained/lost, engagement) for a date range.",
            mapOf(
                accountProp,
                "start_date" to ("string" to "YYYY-MM-DD"),
                "end_date" to ("string" to "YYYY-MM-DD"),
                "metrics" to ("string" to "Comma-separated supported metrics; default views,estimatedMinutesWatched,subscribersGained,subscribersLost"),
                "dimensions" to ("string" to "Optional dimensions: day, video, country, deviceType, insightTrafficSourceType"),
                "sort" to ("string" to "Optional -metric or metric"),
                "max_results" to ("integer" to "1 to 200 (default 50)"),
                "currency" to ("string" to "Optional ISO currency code"),
                "compare_start_date" to ("string" to "Optional comparison period start YYYY-MM-DD (requires compare_end_date)"),
                "compare_end_date" to ("string" to "Optional comparison period end YYYY-MM-DD (requires compare_start_date)")
            ), listOf("start_date", "end_date")),
        decl("youtube_reporting_types", "Discover available YouTube Reporting bulk report types.",
            mapOf(accountProp, "max_results" to ("integer" to "1 to 100"), pageTokenProp), emptyList()),
        decl("youtube_reporting_jobs", "List YouTube Reporting jobs and their metadata.",
            mapOf(accountProp, "max_results" to ("integer" to "1 to 100"), pageTokenProp), emptyList()),
        decl("youtube_reporting_job", "Get metadata/status for one YouTube Reporting job.",
            mapOf(accountProp, "job_id" to ("string" to "Reporting job id")), listOf("job_id")),
        decl("youtube_reporting_create", "Create a YouTube Reporting job for a discovered report type id. Requires user confirmation.",
            mapOf(accountProp, "report_type_id" to ("string" to "Report type id from youtube_reporting_types"),
                "name" to ("string" to "Optional job name")),
            listOf("report_type_id")),
        decl("youtube_reporting_reports", "List generated YouTube Reporting reports for a job.",
            mapOf(accountProp, "job_id" to ("string" to "Reporting job id"),
                "created_after" to ("string" to "Optional ISO-8601 UTC timestamp"),
                "max_results" to ("integer" to "1 to 100"), pageTokenProp),
            listOf("job_id")),
        decl("youtube_reporting_download", "Download and safely preview a CSV YouTube Reporting report. Binary report types are refused.",
            mapOf(accountProp, "job_id" to ("string" to "Reporting job id"),
                "report_id" to ("string" to "Report id"),
                "max_rows" to ("integer" to "1 to 500 preview rows (default 50)"),
                "save" to ("boolean" to "Save the CSV to app-private storage")),
            listOf("job_id", "report_id"))
    )

    fun declarations(): JSONArray = JSONArray().apply {
        gmailDeclarations.forEach(::put)
        youtubeDeclarations.forEach(::put)
    }
}
