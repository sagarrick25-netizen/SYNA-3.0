package com.syna.assistant.google

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Allowlisted YouTube Data v3, Analytics v2 and Reporting v1 operations.
 * Only real API metadata/links are returned; unavailable metrics are marked
 * unavailable rather than fabricated.
 */
class YouTubeApiService(
    private val accounts: GoogleAccountStore,
    private val api: GoogleAuthorizedApi,
    private val attachmentRoot: java.io.File? = null
) {
    companion object {
        const val DATA_SERVICE = "youtube_data"
        const val ANALYTICS_SERVICE = "youtube_analytics"
        const val REPORTING_SERVICE = "youtube_reporting"
        private const val ACCOUNT_SERVICE = "youtube"
        private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")
        private val channelIdPattern = Regex("[A-Za-z0-9_-]{1,80}")
        private val playlistIdPattern = Regex("[A-Za-z0-9_-]{1,120}")
        private val jobIdPattern = Regex("[A-Za-z0-9_-]{1,120}")
        private val reportTypePattern = Regex("[A-Za-z0-9._-]{1,120}")
        private val datePattern = Regex("\\d{4}-\\d{2}-\\d{2}")
        private val allowedMetrics = setOf(
            "views", "estimatedMinutesWatched", "averageViewDuration", "averageViewPercentage",
            "subscribersGained", "subscribersLost", "likes", "dislikes", "comments", "shares",
            "annotationImpressions", "annotationClickThroughRate", "videoThumbnailImpressions"
        )
        private val allowedDimensions = setOf("day", "video", "country", "deviceType", "insightTrafficSourceType")
        private val allowedSortOptions = setOf(
            "date", "-date", "viewCount", "-viewCount", "rating", "-rating", "relevance", "-relevance",
            "title", "-title", "videoCount", "-videoCount"
        )
    }

    fun execute(operation: String, args: JSONObject, sourceUserText: String): JSONObject = try {
        when (operation) {
            "youtube_search" -> search(args)
            "youtube_video_info" -> videoInfo(args)
            "youtube_channel_info" -> channelInfo(args)
            "youtube_comments" -> comments(args)
            "youtube_analytics_report" -> analyticsReport(args, sourceUserText)
            "youtube_reporting_types" -> reportingTypes(args, sourceUserText)
            "youtube_reporting_jobs" -> reportingJobs(args, sourceUserText)
            "youtube_reporting_job" -> reportingJob(args, sourceUserText)
            "youtube_reporting_create" -> reportingCreate(args, sourceUserText)
            "youtube_reporting_reports" -> reportingReports(args, sourceUserText)
            "youtube_reporting_download" -> reportingDownload(args, sourceUserText)
            else -> error(operation, "unsupported_operation", "This YouTube operation is not allowlisted.")
        }
    } catch (e: Exception) {
        error(operation, "failed", "YouTube operation failed: ${e.javaClass.simpleName}")
    }

    private fun selectAccount(service: String, operation: String, args: JSONObject, sourceUserText: String, capability: String): Pair<GoogleAccount?, JSONObject?> {
        val connected = accounts.connectedAccounts(ACCOUNT_SERVICE)
        if (connected.isEmpty()) {
            return null to error(operation, "not_connected",
                "No YouTube Google account is connected. Connect a Google account for YouTube in Settings > Cloud Connections.", service)
        }
        val selected = when (val result = GoogleAccountSelector.select(ACCOUNT_SERVICE, connected, args.optString("account").ifBlank { null }, sourceUserText)) {
            is GoogleAccountSelector.Result.Selected -> result.account
            is GoogleAccountSelector.Result.NeedsSelection -> return null to JSONObject()
                .put("ok", false).put("service", service).put("operation", operation)
                .put("state", "account_selection_required")
                .put("question", "Which Google account should I use?")
                .put("accounts", JSONArray().apply {
                    result.accounts.forEach { put(JSONObject().put("slot", it.slot).put("email", it.email)) }
                })
                .put("error", "Multiple YouTube-authorized Google accounts are connected. Ask which account to use.")
            is GoogleAccountSelector.Result.None -> return null to error(operation, "not_connected", "No connected account matches the request.", service)
        }
        val required = GoogleScopePolicy.requiredScope(service, operation)
        if (required != null && !GoogleScopePolicy.scopeSatisfied(selected.scopes, required)) {
            val neededCapability = when (service) {
                ANALYTICS_SERVICE -> "analytics"
                REPORTING_SERVICE -> "reporting"
                else -> "read"
            }
            return null to error(operation, "permission_required",
                "YouTube '$neededCapability' permission is not granted for ${selected.email}. Authorize this capability in Settings > Cloud Connections.", service)
                .put("requiredScope", required)
                .put("requiredCapability", neededCapability)
                .put("account", selected.email)
        }
        return selected to null
    }

    // ------------------------------------------------------------------
    // YouTube Data API v3
    // ------------------------------------------------------------------

    private fun search(args: JSONObject): JSONObject {
        val (account, err) = selectAccount(DATA_SERVICE, "youtube_search", args, "", "read")
        if (account == null) return err!!
        val query = args.optString("query").trim()
        val channelId = args.optString("channel_id").trim()
        if (query.isBlank() && channelId.isBlank() && args.optString("playlist_id").isBlank()) {
            return error("youtube_search", "invalid_arguments", "Provide a search query, channel_id or playlist_id.", DATA_SERVICE)
        }
        if (query.length > 200) return error("youtube_search", "invalid_arguments", "Search query is too long.", DATA_SERVICE)
        val type = args.optString("type", "video").trim().lowercase()
        if (args.has("type") && type !in setOf("video", "channel", "playlist")) {
            return error("youtube_search", "invalid_arguments", "type must be video, channel or playlist.", DATA_SERVICE)
        }
        val order = args.optString("order", "relevance").trim()
        if (order !in allowedSortOptions) return error("youtube_search", "invalid_arguments", "Unsupported order option.", DATA_SERVICE)
        val publishedAfter = args.optString("published_after").trim()
        if (publishedAfter.isNotBlank() && !validIsoDate(publishedAfter, allowDateTime = true)) {
            return error("youtube_search", "invalid_arguments", "published_after must be an ISO-8601 UTC timestamp.", DATA_SERVICE)
        }
        val url = "https://www.googleapis.com/youtube/v3/search".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet")
            .addQueryParameter("maxResults", args.optInt("max_results", 5).coerceIn(1, 25).toString())
            .addQueryParameter("type", if (args.has("type")) type else if (channelId.isNotBlank() || args.optString("playlist_id").isNotBlank()) "" else "video")
            .addQueryParameter("order", order)
            .apply {
                if (query.isNotBlank()) addQueryParameter("q", query)
                if (channelId.isNotBlank()) addQueryParameter("channelId", validateChannelId(channelId) ?: return error("youtube_search", "invalid_arguments", "Invalid channel_id.", DATA_SERVICE))
                val playlistId = args.optString("playlist_id").trim()
                if (playlistId.isNotBlank()) addQueryParameter("playlistId", validatePlaylistId(playlistId) ?: return error("youtube_search", "invalid_arguments", "Invalid playlist_id.", DATA_SERVICE))
                if (publishedAfter.isNotBlank()) addQueryParameter("publishedAfter", publishedAfter)
                if (args.has("video_duration")) {
                    val duration = args.optString("video_duration").trim().lowercase()
                    if (duration !in setOf("short", "medium", "long", "any")) {
                        return error("youtube_search", "invalid_arguments", "video_duration must be short, medium, long or any.", DATA_SERVICE)
                    }
                    addQueryParameter("videoDuration", duration)
                }
                if (args.has("channel_type")) {
                    val channelType = args.optString("channel_type").trim().lowercase()
                    if (channelType !in setOf("any", "video", "channel", "playlist")) {
                        return error("youtube_search", "invalid_arguments", "Invalid channel_type.", DATA_SERVICE)
                    }
                    addQueryParameter("channelType", channelType)
                }
                args.optString("page_token").trim().takeIf(String::isNotBlank)?.let { addQueryParameter("pageToken", validatePageToken(it) ?: return error("youtube_search", "invalid_arguments", "Invalid page_token.", DATA_SERVICE)) }
                if (channelId.isNotBlank() || args.optString("playlist_id").isNotBlank()) {
                    // Remove empty type param added above when not requested.
                    if (!args.has("type")) removeAllQueryParameters("type")
                }
            }.build()
        val result = api.json(DATA_SERVICE, "youtube_search", account.slot, account.email, "GET", url, maxBytes = 2 * 1024 * 1024)
        if (!result.success) return httpError("youtube_search", result, DATA_SERVICE)
        val data = YouTubeParsers.parseSearchResponse(result.json ?: JSONObject())
        return success("youtube_search", account, DATA_SERVICE).put("data", data)
    }

    private fun videoInfo(args: JSONObject): JSONObject {
        val (account, err) = selectAccount(DATA_SERVICE, "youtube_video_info", args, "", "read")
        if (account == null) return err!!
        val ids = parseIds(args.optString("video_ids").ifBlank { args.optString("video_id").ifBlank { args.optString("id") } }, videoIdPattern, 20)
            ?: return error("youtube_video_info", "invalid_arguments", "Provide 1-20 valid 11-character video IDs.", DATA_SERVICE)
        val url = "https://www.googleapis.com/youtube/v3/videos".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet,contentDetails,statistics")
            .addQueryParameter("id", ids.joinToString(","))
            .build()
        val result = api.json(DATA_SERVICE, "youtube_video_info", account.slot, account.email, "GET", url, maxBytes = 2 * 1024 * 1024)
        if (!result.success) return httpError("youtube_video_info", result, DATA_SERVICE)
        return success("youtube_video_info", account, DATA_SERVICE).put("data", YouTubeParsers.parseVideoResponse(result.json ?: JSONObject()))
    }

    private fun channelInfo(args: JSONObject): JSONObject {
        val (account, err) = selectAccount(DATA_SERVICE, "youtube_channel_info", args, "", "read")
        if (account == null) return err!!
        val q = args.optString("channel_ids").ifBlank { args.optString("channel_id").ifBlank { args.optString("id") } }.trim()
        val builder = "https://www.googleapis.com/youtube/v3/channels".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet,statistics")
        if (q.isNotBlank()) {
            if (q.contains(',')) {
                val ids = parseIds(q, channelIdPattern, 20)
                    ?: return error("youtube_channel_info", "invalid_arguments", "Invalid channel IDs.", DATA_SERVICE)
                builder.addQueryParameter("id", ids.joinToString(","))
            } else {
                val id = validateChannelId(q)
                    ?: return error("youtube_channel_info", "invalid_arguments", "Invalid channel_id.", DATA_SERVICE)
                builder.addQueryParameter("id", id)
            }
        } else {
            val handle = args.optString("handle").trim()
            if (handle.isNotBlank()) {
                if (!Regex("@?[A-Za-z0-9._-]{3,100}").matches(handle)) {
                    return error("youtube_channel_info", "invalid_arguments", "Invalid channel handle.", DATA_SERVICE)
                }
                builder.addQueryParameter("forHandle", if (handle.startsWith("@")) handle else "@$handle")
            } else if (args.optBoolean("mine", false)) {
                builder.addQueryParameter("mine", "true")
            } else {
                return error("youtube_channel_info", "invalid_arguments", "Provide channel_id, handle or mine=true.", DATA_SERVICE)
            }
        }
        val result = api.json(DATA_SERVICE, "youtube_channel_info", account.slot, account.email, "GET", builder.build(), maxBytes = 2 * 1024 * 1024)
        if (!result.success) return httpError("youtube_channel_info", result, DATA_SERVICE)
        return success("youtube_channel_info", account, DATA_SERVICE).put("data", YouTubeParsers.parseChannelResponse(result.json ?: JSONObject()))
    }

    private fun comments(args: JSONObject): JSONObject {
        val (account, err) = selectAccount(DATA_SERVICE, "youtube_comments", args, "", "read")
        if (account == null) return err!!
        val videoId = args.optString("video_id").trim()
        if (!videoIdPattern.matches(videoId)) {
            return error("youtube_comments", "invalid_arguments", "A valid 11-character video_id is required.", DATA_SERVICE)
        }
        val order = args.optString("order", "relevance").trim().lowercase()
        if (order !in setOf("relevance", "time")) {
            return error("youtube_comments", "invalid_arguments", "order must be relevance or time.", DATA_SERVICE)
        }
        val builder = "https://www.googleapis.com/youtube/v3/commentThreads".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet,replies")
            .addQueryParameter("videoId", videoId)
            .addQueryParameter("maxResults", args.optInt("max_results", 10).coerceIn(1, 25).toString())
            .addQueryParameter("order", order)
            .addQueryParameter("textFormat", "plainText")
        args.optString("page_token").trim().takeIf(String::isNotBlank)?.let {
            builder.addQueryParameter("pageToken", validatePageToken(it)
                ?: return error("youtube_comments", "invalid_arguments", "Invalid page_token.", DATA_SERVICE))
        }
        val result = api.json(DATA_SERVICE, "youtube_comments", account.slot, account.email, "GET", builder.build(), maxBytes = 2 * 1024 * 1024)
        if (!result.success) return httpError("youtube_comments", result, DATA_SERVICE)
        return success("youtube_comments", account, DATA_SERVICE).put("data", YouTubeParsers.parseCommentThreads(result.json ?: JSONObject()))
            .put("videoUrl", "https://www.youtube.com/watch?v=$videoId")
    }

    // ------------------------------------------------------------------
    // YouTube Analytics API v2 (channel owner only)
    // ------------------------------------------------------------------

    private fun analyticsReport(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(ANALYTICS_SERVICE, "youtube_analytics_report", args, sourceUserText, "analytics")
        if (account == null) return err!!
        val start = args.optString("start_date").trim()
        val end = args.optString("end_date").trim()
        if (!validIsoDate(start) || !validIsoDate(end)) {
            return error("youtube_analytics_report", "invalid_arguments", "start_date and end_date must use YYYY-MM-DD.", ANALYTICS_SERVICE)
        }
        val startDate = LocalDate.parse(start)
        val endDate = LocalDate.parse(end)
        if (endDate.isBefore(startDate)) {
            return error("youtube_analytics_report", "invalid_arguments", "end_date cannot be before start_date.", ANALYTICS_SERVICE)
        }
        if (startDate.plusYears(5).isBefore(endDate)) {
            return error("youtube_analytics_report", "invalid_arguments", "Date range is too large.", ANALYTICS_SERVICE)
        }
        val requestedMetrics = args.optString("metrics", "views,estimatedMinutesWatched,subscribersGained,subscribersLost")
            .split(',').map { it.trim() }.filter(String::isNotBlank).distinct()
        if (requestedMetrics.isEmpty() || requestedMetrics.size > 12 || requestedMetrics.any { it !in allowedMetrics }) {
            return error("youtube_analytics_report", "invalid_arguments",
                "metrics must be 1-12 supported channel metrics (${allowedMetrics.sorted().joinToString(", ")}).", ANALYTICS_SERVICE)
        }
        val dimensions = args.optString("dimensions").trim()
            .split(',').map { it.trim() }.filter(String::isNotBlank).distinct()
        if (dimensions.size > 3 || dimensions.any { it !in allowedDimensions }) {
            return error("youtube_analytics_report", "invalid_arguments",
                "dimensions must be supported values (${allowedDimensions.sorted().joinToString(", ")}).", ANALYTICS_SERVICE)
        }
        val sort = args.optString("sort").trim()
        if (sort.isNotBlank() && sort !in requestedMetrics && sort.removePrefix("-") !in requestedMetrics &&
            sort !in allowedDimensions && sort.removePrefix("-") !in allowedDimensions) {
            return error("youtube_analytics_report", "invalid_arguments", "sort must reference a requested metric or dimension.", ANALYTICS_SERVICE)
        }
        val maxResults = args.optInt("max_results", 50).coerceIn(1, 200)
        val currency = args.optString("currency").trim().takeIf { it.matches(Regex("[A-Z]{3}")) }
        // Optional comparison period for period-over-period deltas.
        val compareStart = args.optString("compare_start_date").trim()
        val compareEnd = args.optString("compare_end_date").trim()
        if (compareStart.isNotBlank() || compareEnd.isNotBlank()) {
            if (compareStart.isBlank() || compareEnd.isBlank()) {
                return error("youtube_analytics_report", "invalid_arguments",
                    "Provide both compare_start_date and compare_end_date for a period comparison.", ANALYTICS_SERVICE)
            }
            if (!validIsoDate(compareStart) || !validIsoDate(compareEnd)) {
                return error("youtube_analytics_report", "invalid_arguments",
                    "compare_start_date and compare_end_date must use YYYY-MM-DD.", ANALYTICS_SERVICE)
            }
            val compareStartDate = LocalDate.parse(compareStart)
            val compareEndDate = LocalDate.parse(compareEnd)
            if (compareEndDate.isBefore(compareStartDate)) {
                return error("youtube_analytics_report", "invalid_arguments",
                    "compare_end_date cannot be before compare_start_date.", ANALYTICS_SERVICE)
            }
            if (compareStartDate.plusYears(5).isBefore(compareEndDate)) {
                return error("youtube_analytics_report", "invalid_arguments",
                    "Comparison date range is too large.", ANALYTICS_SERVICE)
            }
        }
        fun buildReportUrl(rangeStart: String, rangeEnd: String): HttpUrl {
            val builder = "https://youtubeanalytics.googleapis.com/v2/reports".toHttpUrl().newBuilder()
                .addQueryParameter("ids", "channel==MINE")
                .addQueryParameter("startDate", rangeStart)
                .addQueryParameter("endDate", rangeEnd)
                .addQueryParameter("metrics", requestedMetrics.joinToString(","))
            if (dimensions.isNotEmpty()) builder.addQueryParameter("dimensions", dimensions.joinToString(","))
            if (sort.isNotBlank()) builder.addQueryParameter("sort", sort)
            if (dimensions.isNotEmpty()) builder.addQueryParameter("maxResults", maxResults.toString())
            if (currency != null) builder.addQueryParameter("currency", currency)
            return builder.build()
        }
        val result = api.json(ANALYTICS_SERVICE, "youtube_analytics_report", account.slot, account.email, "GET",
            buildReportUrl(start, end), maxBytes = 3 * 1024 * 1024)
        if (!result.success) return httpError("youtube_analytics_report", result, ANALYTICS_SERVICE)
        val parsed = YouTubeParsers.parseAnalyticsReport(result.json ?: JSONObject(), requestedMetrics)
        val out = success("youtube_analytics_report", account, ANALYTICS_SERVICE).put("data", parsed)
            .put("period", JSONObject().put("startDate", start).put("endDate", end))
        if (compareStart.isNotBlank() && compareEnd.isNotBlank()) {
            val comparisonPeriod = JSONObject().put("startDate", compareStart).put("endDate", compareEnd)
            val compareResult = api.json(ANALYTICS_SERVICE, "youtube_analytics_report", account.slot, account.email, "GET",
                buildReportUrl(compareStart, compareEnd), maxBytes = 3 * 1024 * 1024)
            if (!compareResult.success) {
                out.put("comparisonPeriod", comparisonPeriod)
                out.put("comparisonUnavailable", true)
                out.put("comparisonError", compareResult.safeMessage.ifBlank { "Comparison period request failed." })
            } else {
                val previous = YouTubeParsers.parseAnalyticsReport(compareResult.json ?: JSONObject(), requestedMetrics)
                out.put("comparisonPeriod", comparisonPeriod)
                out.put("comparison", YouTubeParsers.compareAnalyticsReports(parsed, previous, requestedMetrics))
                out.put("comparisonUnavailable", false)
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // YouTube Reporting API v1 (asynchronous bulk reports)
    // ------------------------------------------------------------------

    private fun reportingTypes(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(REPORTING_SERVICE, "youtube_reporting_types", args, sourceUserText, "reporting")
        if (account == null) return err!!
        val builder = "https://youtubereporting.googleapis.com/v1/reportTypes".toHttpUrl().newBuilder()
            .addQueryParameter("pageSize", args.optInt("max_results", 50).coerceIn(1, 100).toString())
        args.optString("page_token").trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("pageToken", it.take(512)) }
        val result = api.json(REPORTING_SERVICE, "youtube_reporting_types", account.slot, account.email, "GET", builder.build())
        if (!result.success) return httpError("youtube_reporting_types", result, REPORTING_SERVICE)
        return success("youtube_reporting_types", account, REPORTING_SERVICE)
            .put("data", YouTubeParsers.parseReportTypes(result.json ?: JSONObject()))
    }

    private fun reportingJobs(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(REPORTING_SERVICE, "youtube_reporting_jobs", args, sourceUserText, "reporting")
        if (account == null) return err!!
        val builder = "https://youtubereporting.googleapis.com/v1/jobs".toHttpUrl().newBuilder()
            .addQueryParameter("pageSize", args.optInt("max_results", 50).coerceIn(1, 100).toString())
        args.optString("page_token").trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("pageToken", it.take(512)) }
        val result = api.json(REPORTING_SERVICE, "youtube_reporting_jobs", account.slot, account.email, "GET", builder.build())
        if (!result.success) return httpError("youtube_reporting_jobs", result, REPORTING_SERVICE)
        return success("youtube_reporting_jobs", account, REPORTING_SERVICE)
            .put("data", YouTubeParsers.parseReportingJobs(result.json ?: JSONObject()))
    }

    private fun reportingJob(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(REPORTING_SERVICE, "youtube_reporting_job", args, sourceUserText, "reporting")
        if (account == null) return err!!
        val jobId = validateJobId(args.optString("job_id")) ?: return error(
            "youtube_reporting_job", "invalid_arguments", "A valid job_id is required.", REPORTING_SERVICE
        )
        val url = "https://youtubereporting.googleapis.com/v1/jobs/${encodeSegment(jobId)}".toHttpUrl()
        val result = api.json(REPORTING_SERVICE, "youtube_reporting_job", account.slot, account.email, "GET", url)
        if (!result.success) return httpError("youtube_reporting_job", result, REPORTING_SERVICE)
        return success("youtube_reporting_job", account, REPORTING_SERVICE)
            .put("data", YouTubeParsers.parseJob(result.json ?: JSONObject()))
            .put("jobStatus", "job metadata retrieved; reports are listed via youtube_reporting_reports")
    }

    private fun reportingCreate(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(REPORTING_SERVICE, "youtube_reporting_create", args, sourceUserText, "reporting")
        if (account == null) return err!!
        val reportTypeId = args.optString("report_type_id").trim()
        if (!reportTypePattern.matches(reportTypeId)) {
            return error("youtube_reporting_create", "invalid_arguments", "A valid report_type_id is required.", REPORTING_SERVICE)
        }
        val name = args.optString("name").trim().ifBlank { "SYNA report $reportTypeId" }.take(100)
        val url = "https://youtubereporting.googleapis.com/v1/jobs".toHttpUrl()
        val body = JSONObject().put("reportTypeId", reportTypeId).put("name", name)
        val result = api.json(REPORTING_SERVICE, "youtube_reporting_create", account.slot, account.email, "POST", url, body)
        if (!result.success) return httpError("youtube_reporting_create", result, REPORTING_SERVICE)
        return success("youtube_reporting_create", account, REPORTING_SERVICE)
            .put("data", YouTubeParsers.parseJob(result.json ?: JSONObject()))
    }

    private fun reportingReports(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(REPORTING_SERVICE, "youtube_reporting_reports", args, sourceUserText, "reporting")
        if (account == null) return err!!
        val jobId = validateJobId(args.optString("job_id")) ?: return error("youtube_reporting_reports", "invalid_arguments", "A valid job_id is required.", REPORTING_SERVICE)
        val builder = "https://youtubereporting.googleapis.com/v1/jobs/${encodeSegment(jobId)}/reports".toHttpUrl().newBuilder()
            .addQueryParameter("pageSize", args.optInt("max_results", 20).coerceIn(1, 100).toString())
        args.optString("page_token").trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("pageToken", it.take(512)) }
        args.optString("created_after").trim().takeIf { it.isNotBlank() && validIsoDate(it, allowDateTime = true) }
            ?.let { builder.addQueryParameter("createdAfter", it) }
        val result = api.json(REPORTING_SERVICE, "youtube_reporting_reports", account.slot, account.email, "GET", builder.build())
        if (!result.success) return httpError("youtube_reporting_reports", result, REPORTING_SERVICE)
        return success("youtube_reporting_reports", account, REPORTING_SERVICE)
            .put("data", YouTubeParsers.parseReports(result.json ?: JSONObject()))
    }

    private fun reportingDownload(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, err) = selectAccount(REPORTING_SERVICE, "youtube_reporting_download", args, sourceUserText, "reporting")
        if (account == null) return err!!
        val jobId = validateJobId(args.optString("job_id")) ?: return error("youtube_reporting_download", "invalid_arguments", "A valid job_id is required.", REPORTING_SERVICE)
        val reportId = validateJobId(args.optString("report_id")) ?: return error("youtube_reporting_download", "invalid_arguments", "A valid report_id is required.", REPORTING_SERVICE)
        val url = "https://youtubereporting.googleapis.com/v1/jobs/${encodeSegment(jobId)}/reports/${encodeSegment(reportId)}".toHttpUrl()
        val result = api.json(REPORTING_SERVICE, "youtube_reporting_download", account.slot, account.email, "GET", url)
        if (!result.success) return httpError("youtube_reporting_download", result, REPORTING_SERVICE)
        val report = YouTubeParsers.parseReport(result.json ?: JSONObject())
        val finalUrl = report.optString("downloadUrl")
        if (finalUrl.isBlank() || !YouTubeParsers.isAllowedReportDownloadUrl(finalUrl)) {
            return error("youtube_reporting_download", "invalid_download_url", "Report did not provide an allowlisted HTTPS download URL.", REPORTING_SERVICE)
        }
        val bytesResult = api.bytes(REPORTING_SERVICE, "youtube_reporting_download", account.slot, account.email,
            "GET", finalUrl.toHttpUrl(), maxBytes = 20 * 1024 * 1024)
        if (!bytesResult.success) return httpError("youtube_reporting_download", bytesResult, REPORTING_SERVICE)
        val bytes = bytesResult.bytes ?: return error("youtube_reporting_download", "invalid_response", "Report download was empty.", REPORTING_SERVICE)
        val contentType = bytesResult.contentType.lowercase()
        val isCsv = contentType.contains("csv") || contentType.contains("text/") ||
            (bytes.isNotEmpty() && String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8).substringBefore('\n').count { it == ',' } >= 1)
        if (!isCsv) {
            return error("youtube_reporting_download", "unsupported_report_format",
                "Only CSV report previews are supported; binary report files are not opened.", REPORTING_SERVICE)
        }
        val text = String(bytes, Charsets.UTF_8).take(2_000_000)
        val maxRows = args.optInt("max_rows", 50).coerceIn(1, 500)
        val preview = YouTubeParsers.parseCsv(text, maxRows = maxRows)
        var saved = false
        if (attachmentRoot != null && args.optBoolean("save", false)) {
            val target = safeReportSavePath(attachmentRoot, account.slot, jobId, reportId)
            if (target != null) {
                target.outputStream().use { it.write(bytes) }
                saved = true
                preview.put("savedToAppPrivate", true).put("filename", target.name)
            }
        }
        if (!saved) preview.put("savedToAppPrivate", false)
        return success("youtube_reporting_download", account, REPORTING_SERVICE)
            .put("data", preview.put("report", report).put("bytes", bytes.size))
    }

    private fun safeReportSavePath(root: java.io.File, slot: Int, jobId: String, reportId: String): java.io.File? = runCatching {
        val base = java.io.File(root, "youtube_reports").canonicalFile
        val target = java.io.File(java.io.File(base, "account_$slot"), "${jobId}_${reportId}.csv").canonicalFile
        if (!target.path.startsWith(base.path + java.io.File.separator)) null else {
            target.parentFile?.mkdirs()
            target
        }
    }.getOrNull()

    // ------------------------------------------------------------------
    // Validation/response helpers
    // ------------------------------------------------------------------

    private fun validateChannelId(raw: String): String? = raw.trim().takeIf { channelIdPattern.matches(it) }
    private fun validatePlaylistId(raw: String): String? = raw.trim().takeIf { playlistIdPattern.matches(it) }
    private fun validateJobId(raw: String): String? = raw.trim().takeIf { jobIdPattern.matches(it) }
    private fun validatePageToken(raw: String): String? =
        raw.trim().takeIf { it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) && it.none { c -> c.isWhitespace() } }
    private fun encodeSegment(value: String): String = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseIds(raw: String, pattern: Regex, max: Int): List<String>? {
        val ids = raw.split(',').map { it.trim() }.filter(String::isNotBlank).distinct()
        if (ids.isEmpty() || ids.size > max || ids.any { !pattern.matches(it) }) return null
        return ids
    }

    private fun validIsoDate(value: String, allowDateTime: Boolean = false): Boolean {
        if (allowDateTime) {
            return Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})").matches(value)
        }
        if (!datePattern.matches(value)) return false
        return try {
            LocalDate.parse(value)
            true
        } catch (_: DateTimeParseException) {
            false
        }
    }

    private fun success(operation: String, account: GoogleAccount, service: String): JSONObject = JSONObject()
        .put("ok", true).put("service", service).put("operation", operation)
        .put("state", "executed").put("account", account.email).put("accountSlot", account.slot)

    private fun error(operation: String, state: String, message: String, service: String = DATA_SERVICE): JSONObject = JSONObject()
        .put("ok", false).put("service", service).put("operation", operation)
        .put("state", state).put("error", message)

    private fun httpError(operation: String, result: GoogleHttpResult, service: String): JSONObject {
        val state = when (result.httpStatus) {
            401 -> "auth_required"
            403 -> "permission_or_quota"
            404 -> "not_found"
            429 -> "rate_limited"
            else -> result.errorCategory.ifBlank { "failed" }
        }
        return error(operation, state, result.safeMessage.ifBlank { "YouTube request failed." }, service)
            .put("httpStatus", result.httpStatus)
            .put("retryCount", result.retryCount)
    }
}
