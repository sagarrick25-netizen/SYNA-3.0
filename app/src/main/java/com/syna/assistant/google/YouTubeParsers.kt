package com.syna.assistant.google

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Pure parsing/validation helpers for YouTube Data, Analytics and Reporting responses. */
object YouTubeParsers {

    fun parseSearchResponse(json: JSONObject): JSONObject {
        val items = JSONArray()
        val rawItems = json.optJSONArray("items") ?: JSONArray()
        for (i in 0 until minOf(rawItems.length(), 50)) {
            val item = rawItems.optJSONObject(i) ?: continue
            val type = item.optString("id", "").let { id ->
                item.optJSONObject("id")?.let { idObj ->
                    idObj.optString("kind").ifBlank { idObj.optString("videoId").ifBlank { idObj.optString("channelId").ifBlank { idObj.optString("playlistId") } } }
                } ?: ""
            }
            val idObj = item.optJSONObject("id")
            val videoId = idObj?.optString("videoId").orEmpty()
            val channelId = idObj?.optString("channelId").orEmpty()
            val playlistId = idObj?.optString("playlistId").orEmpty()
            val kind = idObj?.optString("kind").orEmpty().ifBlank { item.optString("kind") }
            val snippet = item.optJSONObject("snippet") ?: JSONObject()
            val resultType = when {
                videoId.isNotBlank() || kind.contains("video") -> "video"
                channelId.isNotBlank() || kind.contains("channel") -> "channel"
                playlistId.isNotBlank() || kind.contains("playlist") -> "playlist"
                else -> "unknown"
            }
            val id = when (resultType) {
                "video" -> videoId
                "channel" -> channelId
                "playlist" -> playlistId
                else -> ""
            }
            if (id.isBlank()) continue
            val url = when (resultType) {
                "video" -> "https://www.youtube.com/watch?v=$id"
                "channel" -> "https://www.youtube.com/channel/$id"
                "playlist" -> "https://www.youtube.com/playlist?list=$id"
                else -> ""
            }
            items.put(JSONObject()
                .put("type", resultType)
                .put("id", id)
                .put("title", snippet.optString("title").take(500))
                .put("description", snippet.optString("description").take(1_000))
                .put("channelId", snippet.optString("channelId").take(100))
                .put("channelTitle", snippet.optString("channelTitle").take(200))
                .put("publishedAt", snippet.optString("publishedAt").take(64))
                .put("url", url)
                .put("thumbnailUrl", snippet.optJSONObject("thumbnails")?.optJSONObject("medium")?.optString("url").orEmpty()))
        }
        return JSONObject()
            .put("items", items)
            .put("nextPageToken", json.optString("nextPageToken"))
            .put("prevPageToken", json.optString("prevPageToken"))
            .put("totalResults", if (json.has("pageInfo")) json.optJSONObject("pageInfo")?.optLong("totalResults", 0L) else JSONObject.NULL)
    }

    fun parseVideoResponse(json: JSONObject): JSONObject {
        val items = JSONArray()
        val raw = json.optJSONArray("items") ?: JSONArray()
        for (i in 0 until minOf(raw.length(), 20)) {
            val item = raw.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (!Regex("[A-Za-z0-9_-]{11}").matches(id)) continue
            val snippet = item.optJSONObject("snippet") ?: JSONObject()
            val stats = item.optJSONObject("statistics") ?: JSONObject()
            val contentDetails = item.optJSONObject("contentDetails") ?: JSONObject()
            val unavailable = JSONArray()
            val statsOut = JSONObject()
            listOf("viewCount", "likeCount", "commentCount").forEach { key ->
                val rawValue = if (stats.has(key) && !stats.isNull(key)) stats.optString(key) else null
                if (rawValue == null || rawValue.isBlank()) {
                    statsOut.put(key, JSONObject.NULL)
                    unavailable.put(key)
                } else {
                    statsOut.put(key, rawValue.toLongOrNull() ?: run {
                        unavailable.put(key)
                        JSONObject.NULL
                    })
                }
            }
            items.put(JSONObject()
                .put("id", id)
                .put("title", snippet.optString("title").take(500))
                .put("description", snippet.optString("description").take(2_000))
                .put("channelId", snippet.optString("channelId"))
                .put("channelTitle", snippet.optString("channelTitle"))
                .put("publishedAt", snippet.optString("publishedAt"))
                .put("duration", contentDetails.optString("duration"))
                .put("dimension", contentDetails.optString("dimension"))
                .put("definition", contentDetails.optString("definition"))
                .put("caption", contentDetails.optString("caption"))
                .put("liveBroadcastContent", snippet.optString("liveBroadcastContent"))
                .put("tags", snippet.optJSONArray("tags") ?: JSONArray())
                .put("url", "https://www.youtube.com/watch?v=$id")
                .put("statistics", statsOut)
                .put("unavailableStatistics", unavailable))
        }
        return JSONObject().put("items", items)
    }

    fun parseChannelResponse(json: JSONObject): JSONObject {
        val items = JSONArray()
        val raw = json.optJSONArray("items") ?: JSONArray()
        for (i in 0 until minOf(raw.length(), 10)) {
            val item = raw.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isBlank()) continue
            val snippet = item.optJSONObject("snippet") ?: JSONObject()
            val stats = item.optJSONObject("statistics") ?: JSONObject()
            val unavailable = JSONArray()
            val statsOut = JSONObject()
            listOf("viewCount", "subscriberCount", "videoCount").forEach { key ->
                val rawValue = if (stats.has(key) && !stats.isNull(key)) stats.optString(key) else null
                if (rawValue == null || rawValue.isBlank()) {
                    statsOut.put(key, JSONObject.NULL)
                    unavailable.put(key)
                } else {
                    statsOut.put(key, rawValue.toLongOrNull() ?: run { unavailable.put(key); JSONObject.NULL })
                }
            }
            val handle = snippet.optString("customUrl").trim()
            val url = if (handle.isNotBlank()) "https://www.youtube.com/${handle.removePrefix("/")}" else "https://www.youtube.com/channel/$id"
            items.put(JSONObject()
                .put("id", id)
                .put("title", snippet.optString("title").take(500))
                .put("description", snippet.optString("description").take(2_000))
                .put("customUrl", handle)
                .put("publishedAt", snippet.optString("publishedAt"))
                .put("country", snippet.optString("country"))
                .put("url", url)
                .put("statistics", statsOut)
                .put("unavailableStatistics", unavailable))
        }
        return JSONObject().put("items", items)
    }

    fun parseCommentThreads(json: JSONObject): JSONObject {
        val items = JSONArray()
        val raw = json.optJSONArray("items") ?: JSONArray()
        for (i in 0 until minOf(raw.length(), 50)) {
            val thread = raw.optJSONObject(i) ?: continue
            val top = thread.optJSONObject("snippet")?.optJSONObject("topLevelComment") ?: continue
            val topSnippet = top.optJSONObject("snippet") ?: JSONObject()
            val replies = JSONArray()
            val replyArr = thread.optJSONObject("replies")?.optJSONArray("comments") ?: JSONArray()
            for (r in 0 until minOf(replyArr.length(), 5)) {
                val reply = replyArr.optJSONObject(r)?.optJSONObject("snippet") ?: continue
                replies.put(JSONObject()
                    .put("id", replyArr.optJSONObject(r)?.optString("id").orEmpty())
                    .put("author", reply.optString("authorDisplayName").take(160))
                    .put("text", reply.optString("textDisplay").take(2_000))
                    .put("likeCount", reply.optLong("likeCount", 0L))
                    .put("publishedAt", reply.optString("publishedAt")))
            }
            items.put(JSONObject()
                .put("id", thread.optString("id"))
                .put("videoId", thread.optJSONObject("snippet")?.optString("videoId").orEmpty())
                .put("author", topSnippet.optString("authorDisplayName").take(160))
                .put("text", topSnippet.optString("textDisplay").take(2_000))
                .put("likeCount", topSnippet.optLong("likeCount", 0L))
                .put("publishedAt", topSnippet.optString("publishedAt"))
                .put("replyCount", thread.optJSONObject("snippet")?.optLong("totalReplyCount", 0L) ?: 0L)
                .put("replies", replies)
                .put("truncated", thread.optJSONObject("snippet")?.optLong("totalReplyCount", 0L)?.let { it > replies.length() } ?: false))
        }
        return JSONObject()
            .put("items", items)
            .put("nextPageToken", json.optString("nextPageToken"))
    }

    /**
     * Parses a YouTube Analytics report. Column headers are mapped to rows;
     * null/absent values are preserved as JSON null and listed in
     * `unavailableMetrics` instead of being fabricated as zero.
     */
    fun parseAnalyticsReport(json: JSONObject, requestedMetrics: List<String>): JSONObject {
        val headers = mutableListOf<String>()
        val headerArr = json.optJSONArray("columnHeaders") ?: JSONArray()
        for (i in 0 until headerArr.length()) {
            val name = headerArr.optJSONObject(i)?.optString("name").orEmpty().trim()
            if (name.isNotBlank()) headers += name
        }
        val rowsOut = JSONArray()
        val unavailable = LinkedHashSet<String>()
        val rows = json.optJSONArray("rows") ?: JSONArray()
        for (i in 0 until minOf(rows.length(), 500)) {
            val row = rows.optJSONArray(i) ?: continue
            val rowObj = JSONObject()
            for (c in 0 until headers.size) {
                val value: Any? = if (c < row.length() && !row.isNull(c)) row.opt(c) else null
                if (value == null) {
                    if (headers[c] in requestedMetrics) unavailable += headers[c]
                    rowObj.put(headers[c], JSONObject.NULL)
                } else {
                    rowObj.put(headers[c], value)
                }
            }
            rowsOut.put(rowObj)
        }
        requestedMetrics.filter { metric -> headers.none { it == metric } }.forEach { unavailable += it }
        return JSONObject()
            .put("columns", JSONArray(headers))
            .put("rows", rowsOut)
            .put("rowCount", rowsOut.length())
            .put("truncated", rows.length() > 500)
            .put("unavailableMetrics", JSONArray(unavailable.toList()))
            .put("requestedMetrics", JSONArray(requestedMetrics))
    }

    /**
     * Compares channel-owner metric totals between two Analytics periods.
     * Null/absent metrics stay null and are listed as unavailable; deltas are
     * only computed when both periods have real numeric values.
     */
    fun compareAnalyticsReports(current: JSONObject, previous: JSONObject, metrics: List<String>): JSONObject {
        fun unavailableSet(report: JSONObject): Set<String> {
            val arr = report.optJSONArray("unavailableMetrics") ?: JSONArray()
            val out = mutableSetOf<String>()
            for (i in 0 until arr.length()) arr.optString(i).takeIf(String::isNotBlank)?.let(out::add)
            return out
        }
        fun sumMetric(report: JSONObject, metric: String): Double? {
            val rows = report.optJSONArray("rows") ?: return null
            if (rows.length() == 0) return null
            var total = 0.0
            var found = false
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (!row.has(metric) || row.isNull(metric)) continue
                val value = when (val raw = row.opt(metric)) {
                    is Number -> raw.toDouble()
                    is String -> raw.trim().toDoubleOrNull()
                    else -> null
                } ?: continue
                total += value
                found = true
            }
            return if (found) total else null
        }
        val currentUnavailable = unavailableSet(current)
        val previousUnavailable = unavailableSet(previous)
        val changes = JSONObject()
        val unavailableMetrics = JSONArray()
        val unavailableCurrent = JSONArray()
        val unavailablePrevious = JSONArray()
        metrics.distinct().forEach { metric ->
            val cur = if (metric in currentUnavailable) null else sumMetric(current, metric)
            val prev = if (metric in previousUnavailable) null else sumMetric(previous, metric)
            val delta = if (cur != null && prev != null) cur - prev else null
            val percent = if (cur != null && prev != null && prev != 0.0) {
                ((cur - prev) / kotlin.math.abs(prev)) * 100.0
            } else null
            changes.put(metric, JSONObject()
                .put("current", cur ?: JSONObject.NULL)
                .put("previous", prev ?: JSONObject.NULL)
                .put("delta", delta ?: JSONObject.NULL)
                .put("percentChange", percent ?: JSONObject.NULL))
            if (cur == null) unavailableCurrent.put(metric)
            if (prev == null) unavailablePrevious.put(metric)
            if (cur == null || prev == null) unavailableMetrics.put(metric)
        }
        return JSONObject()
            .put("metrics", changes)
            .put("unavailableMetrics", unavailableMetrics)
            .put("currentUnavailableMetrics", unavailableCurrent)
            .put("previousUnavailableMetrics", unavailablePrevious)
            .put("currentRowCount", current.optInt("rowCount", 0))
            .put("previousRowCount", previous.optInt("rowCount", 0))
    }

    fun parseReportingJobs(json: JSONObject): JSONObject {
        val jobs = JSONArray()
        val arr = json.optJSONArray("jobs") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), 100)) {
            val job = arr.optJSONObject(i) ?: continue
            jobs.put(parseJob(job))
        }
        return JSONObject().put("jobs", jobs).put("nextPageToken", json.optString("nextPageToken"))
    }

    fun parseJob(job: JSONObject): JSONObject = JSONObject()
        .put("id", job.optString("id"))
        .put("name", job.optString("name").take(500))
        .put("reportTypeId", job.optString("reportTypeId"))
        .put("createTime", job.optString("createTime"))
        .put("expireTime", job.optString("expireTime"))
        .put("systemManaged", job.optBoolean("systemManaged", false))

    fun parseReportTypes(json: JSONObject): JSONObject {
        val types = JSONArray()
        val arr = json.optJSONArray("reportTypes") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), 100)) {
            val type = arr.optJSONObject(i) ?: continue
            types.put(JSONObject()
                .put("id", type.optString("id"))
                .put("name", type.optString("name").take(500))
                .put("systemManaged", type.optBoolean("systemManaged", false)))
        }
        return JSONObject().put("reportTypes", types).put("nextPageToken", json.optString("nextPageToken"))
    }

    fun parseReports(json: JSONObject): JSONObject {
        val reports = JSONArray()
        val arr = json.optJSONArray("reports") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), 100)) {
            val report = arr.optJSONObject(i) ?: continue
            reports.put(parseReport(report))
        }
        return JSONObject().put("reports", reports).put("nextPageToken", json.optString("nextPageToken"))
    }

    fun parseReport(report: JSONObject): JSONObject = JSONObject()
        .put("id", report.optString("id"))
        .put("jobId", report.optString("jobId"))
        .put("startTime", report.optString("startTime"))
        .put("endTime", report.optString("endTime"))
        .put("createTime", report.optString("createTime"))
        .put("downloadUrl", report.optString("downloadUrl"))

    /** Only HTTPS Google Reporting download hosts are accepted. */
    fun isAllowedReportDownloadUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.port != -1 && uri.port != 443) return false
        if (!uri.rawUserInfo.isNullOrBlank()) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "youtubereporting.googleapis.com" || host.endsWith(".googleapis.com")
    }

    fun parseCsv(text: String, maxRows: Int = 100, maxCols: Int = 50, maxChars: Int = 2_000_000): JSONObject {
        val bounded = text.take(maxChars)
        val rows = parseCsvRows(bounded, maxRows + 1, maxCols)
        val truncatedRows = rows.size > maxRows
        val selected = rows.take(maxRows).map { row ->
            JSONArray().apply { row.forEach { put(sanitizeCsvCell(it)) } }
        }
        val headers = selected.firstOrNull()?.let { header ->
            (0 until header.length()).map { i -> header.optString(i) }
        }.orEmpty()
        val dataRows = if (selected.size > 1) selected.drop(1) else emptyList()
        return JSONObject()
            .put("headers", JSONArray(headers))
            .put("rows", JSONArray().apply { dataRows.forEach { put(it) } })
            .put("rowCount", dataRows.size)
            .put("truncated", truncatedRows || text.length > maxChars)
            .put("maxRows", maxRows)
    }

    private fun parseCsvRows(text: String, maxRows: Int, maxCols: Int): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        fun endRow() {
            row.add(cell.toString().take(2_000))
            cell.setLength(0)
            if (row.size > maxCols) row = row.take(maxCols).toMutableList()
            rows.add(row)
            row = mutableListOf()
        }
        while (i < text.length && rows.size < maxRows) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"'); i++
                    } else inQuotes = false
                } else if (cell.length < 2_000) cell.append(ch)
            } else {
                when (ch) {
                    '"' -> if (cell.isEmpty()) inQuotes = true else cell.append(ch)
                    ',' -> {
                        row.add(cell.toString().take(2_000)); cell.setLength(0)
                    }
                    '\n' -> endRow()
                    '\r' -> { /* handled by \n or lone CR below */ if (i + 1 < text.length && text[i + 1] != '\n') endRow() }
                    else -> if (cell.length < 2_000) cell.append(ch)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }

    /** Prevent spreadsheet formula injection when reporting CSV previews are rendered/exported. */
    fun sanitizeCsvCell(raw: String): String {
        val clean = raw.filterNot { it == '\u0000' }
        return if (clean.isNotEmpty() && clean[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) "'$clean" else clean
    }
}
