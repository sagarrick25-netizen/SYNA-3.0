package com.syna.assistant.google

import com.syna.assistant.brain.ToolCallValidator
import com.syna.assistant.config.RootConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class GoogleA1Test {

    private class MemSecret : GoogleSecretStore {
        val map = HashMap<String, String>()
        override fun get(key: String): String = map[key].orEmpty()
        override fun put(key: String, value: String) { map[key] = value }
        override fun delete(key: String) { map.remove(key) }
    }

    private class MemState : GoogleStateStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String = map[key].orEmpty()
        override fun putString(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private val webId = "1234567890-abcdefghijklmnop.apps.googleusercontent.com"
    private val redirect = "https://broker.example.com/oauth/google/callback"
    private fun config() = GoogleOAuthConfig(
        gmailWebClientId = webId,
        gmailRedirectUri = redirect,
        gmailBrokerBaseUrl = "https://broker.example.com"
    )

    @Test
    fun `oauth config validates public values and ignores web secret`() {
        val cfg = GoogleOAuthConfig.fromEnv(
            mapOf(
                "GOOGLE_ANDROID_CLIENT_ID" to webId,
                "GOOGLE_GMAIL_WEB_CLIENT_ID" to webId,
                "GOOGLE_GMAIL_REDIRECT_URI" to redirect,
                "GOOGLE_GMAIL_WEB_CLIENT_SECRET" to "must-not-be-stored"
            )
        )
        assertTrue(cfg.gmailConfigured)
        assertTrue(cfg.secretProvidedToAppIgnored)
        assertFalse(cfg.publicStatus().getBoolean("gmailWebClientSecretOnDevice"))
        assertFalse(GoogleOAuthConfig.fromEnv(mapOf("GOOGLE_GMAIL_WEB_CLIENT_ID" to webId, "GOOGLE_GMAIL_REDIRECT_URI" to "http://broker.example.com/cb")).gmailConfigured)
        assertTrue(GoogleOAuthConfig.isValidWebClientId(webId))
        assertFalse(GoogleOAuthConfig.isValidWebClientId("client-id"))
        assertFalse(GoogleOAuthConfig.isValidHttpsRedirect("https://broker.example.com/cb?x=1"))
        assertFalse(GoogleOAuthConfig.isValidHttpsOrigin("https://broker.example.com/path"))
    }

    @Test
    fun `env import keeps public Google values and never imports web secret`() {
        val models = """{"providers":{}}"""
        val root = RootConfig.create("", models)
        val slots = root.recognizedCredentialSlots(
            """
            GOOGLE_ANDROID_CLIENT_ID=$webId
            GOOGLE_GMAIL_WEB_CLIENT_ID=$webId
            GOOGLE_GMAIL_REDIRECT_URI=$redirect
            GOOGLE_GMAIL_WEB_CLIENT_SECRET=super-secret
            """.trimIndent()
        )
        assertEquals(webId, slots[GoogleOAuthConfig.SECRET_ANDROID_CLIENT_ID])
        assertEquals(webId, slots[GoogleOAuthConfig.SECRET_GMAIL_WEB_CLIENT_ID])
        assertEquals(redirect, slots[GoogleOAuthConfig.SECRET_GMAIL_REDIRECT_URI])
        assertEquals("https://broker.example.com", slots[GoogleOAuthConfig.SECRET_GMAIL_BROKER_URL])
        assertTrue(slots.none { it.value == "super-secret" || it.key.contains("secret", ignoreCase = true) })
    }

    @Test
    fun `account store isolates services and slots and disconnect affects only one`() {
        val secrets = MemSecret(); val state = MemState()
        val store = GoogleAccountStore(secrets, state) { 1_000_000L }
        assertTrue(store.connect("gmail", 1, "a@gmail.com", "tok-a", "ref-a", 3_600_000L, listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE)))
        assertTrue(store.connect("gmail", 2, "b@gmail.com", "tok-b", "ref-b", 3_600_000L, listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE)))
        assertTrue(store.connect("youtube", 1, "b@gmail.com", "tok-y", "ref-y", 3_600_000L, listOf(GoogleServiceRegistry.YOUTUBE_READ_SCOPE)))
        assertEquals(2, store.connectedAccounts("gmail").size)
        assertEquals("tok-a", store.accessToken("gmail", 1))
        assertEquals("tok-b", store.accessToken("gmail", 2))
        assertEquals("tok-y", store.accessToken("youtube", 1))
        store.disconnect("gmail", 1)
        assertNull(store.account("gmail", 1))
        assertEquals("b@gmail.com", store.account("gmail", 2)?.email)
        assertEquals("tok-b", store.accessToken("gmail", 2))
        assertEquals("b@gmail.com", store.account("youtube", 1)?.email)
        assertTrue(store.statusJson().toString().contains("a@gmail.com").not())
        store.clearAll()
        assertNull(store.account("gmail", 2))
        assertNull(store.account("youtube", 1))
    }

    @Test
    fun `account selector asks when multiple connected and never switches silently`() {
        val a1 = GoogleAccount("gmail", 1, "personal@gmail.com", emptyList(), 1L, 2L)
        val a2 = GoogleAccount("gmail", 2, "work@gmail.com", emptyList(), 1L, 2L)
        val need = GoogleAccountSelector.select("gmail", listOf(a1, a2), null, "check my email")
        assertTrue(need is GoogleAccountSelector.Result.NeedsSelection)
        val explicit = GoogleAccountSelector.select("gmail", listOf(a1, a2), null, "search work@gmail.com for invoices")
        assertTrue(explicit is GoogleAccountSelector.Result.Selected && (explicit as GoogleAccountSelector.Result.Selected).account.email == "work@gmail.com")
        val bySlot = GoogleAccountSelector.select("gmail", listOf(a1, a2), "1", "check mail")
        assertTrue(bySlot is GoogleAccountSelector.Result.Selected && (bySlot as GoogleAccountSelector.Result.Selected).account.slot == 1)
        val unmatched = GoogleAccountSelector.select("gmail", listOf(a1, a2), "other@gmail.com", "check mail")
        assertTrue(unmatched is GoogleAccountSelector.Result.NeedsSelection)
        val single = GoogleAccountSelector.select("gmail", listOf(a1), null, "check mail")
        assertTrue(single is GoogleAccountSelector.Result.Selected)
    }

    @Test
    fun `gmail service returns account clarification question before any network call`() {
        val secrets = MemSecret(); val state = MemState()
        val store = GoogleAccountStore(secrets, state) { 1_000_000L }
        assertTrue(store.connect("gmail", 1, "personal@gmail.com", "tok-a", "ref-a", 3_600_000L, listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE)))
        assertTrue(store.connect("gmail", 2, "work@gmail.com", "tok-b", "ref-b", 3_600_000L, listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE)))
        val api = GoogleAuthorizedApi(GoogleApiClient(nowMs = { 1_000_000L }), GoogleTokenAccess { _, _, _ -> null })
        val service = GmailApiService(store, api, GmailSendGuard(state), attachmentRoot = null)
        val result = service.execute("search_messages", JSONObject(), "check my inbox", false)
        assertFalse(result.getBoolean("ok"))
        assertEquals("account_selection_required", result.getString("state"))
        assertEquals("Which Gmail account should I use?", result.getString("question"))
        assertEquals(2, result.getJSONArray("accounts").length())
        // Send always requires confirmation even before account/network work.
        val send = service.execute("send_draft", JSONObject().put("draft_id", "draft1"), "send it", false)
        assertEquals("confirmation_required", send.getString("state"))
        val trash = service.execute("trash_message", JSONObject().put("id", "msg1"), "delete it", false)
        assertEquals("confirmation_required", trash.getString("state"))
    }

    @Test
    fun `oauth protocol builds https pkce url and validates state`() {
        val verifier = GoogleOAuthProtocol.newCodeVerifier()
        val challenge = GoogleOAuthProtocol.challengeFor(verifier)
        assertTrue(challenge.length in 43..128)
        val state = GoogleOAuthProtocol.newState()
        val url = GoogleOAuthProtocol.buildAuthorizeUrl(config(), "gmail", listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE), state, challenge)
        assertTrue(url.startsWith("https://broker.example.com/oauth/google/start?"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("redirect_uri=https%3A%2F%2Fbroker.example.com%2Foauth%2Fgoogle%2Fcallback"))
        val ok = GoogleOAuthProtocol.parseCallback("syna://cloud-oauth?provider=gmail&state=$state&handshake=abc123", state, "gmail")
        assertEquals("abc123", ok?.handshake)
        assertNull(GoogleOAuthProtocol.parseCallback("syna://cloud-oauth?provider=gmail&state=wrong&handshake=abc", state, "gmail"))
        assertNull(GoogleOAuthProtocol.parseCallback("syna://cloud-oauth?provider=youtube&state=$state&handshake=abc", state, "gmail"))
        val denied = GoogleOAuthProtocol.parseCallback("syna://cloud-oauth?provider=gmail&state=$state&error=access_denied", state, "gmail")
        assertTrue(denied?.cancelled == true)
    }

    @Test
    fun `token response validation requires valid access token and email`() {
        val base = JSONObject().put("access_token", "ya29.token").put("refresh_token", "1//refresh")
            .put("expires_in", 3600).put("scope", GoogleServiceRegistry.GMAIL_READ_SCOPE).put("email", "user@gmail.com")
        val ok = GoogleOAuthProtocol.parseTokenResponse(base, requireEmail = true, nowMs = 1L)
        assertNotNull(ok)
        assertEquals("user@gmail.com", ok?.email)
        assertNull(GoogleOAuthProtocol.parseTokenResponse(JSONObject(base.toString()).apply { remove("email") }, requireEmail = true, nowMs = 1L))
        assertNull(GoogleOAuthProtocol.parseTokenResponse(JSONObject(base.toString()).put("expires_in", -5), requireEmail = true, nowMs = 1L))
    }

    @Test
    fun `scope policy requests minimal capability scopes and none for capability-only services`() {
        assertEquals(listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE), GoogleScopePolicy.scopesForGmail(setOf("read")))
        val sendScopes = GoogleScopePolicy.scopesForGmail(setOf("read", "send"))
        assertTrue(sendScopes.contains(GoogleServiceRegistry.GMAIL_SEND_SCOPE))
        assertTrue(sendScopes.contains(GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE))
        assertFalse(sendScopes.contains(GoogleServiceRegistry.GMAIL_MODIFY_SCOPE))
        assertEquals(listOf(GoogleServiceRegistry.YOUTUBE_READ_SCOPE), GoogleScopePolicy.scopesForYouTube(setOf("read")))
        assertTrue(GoogleScopePolicy.scopesForYouTube(setOf("analytics")).contains(GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE))
        assertTrue(GoogleScopePolicy.scopesFor("google_calendar").isEmpty())
        assertTrue(GoogleScopePolicy.scopeSatisfied(listOf(GoogleServiceRegistry.GMAIL_MODIFY_SCOPE), GoogleServiceRegistry.GMAIL_READ_SCOPE))
        assertFalse(GoogleScopePolicy.scopeSatisfied(listOf(GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE), GoogleServiceRegistry.GMAIL_READ_SCOPE))
        assertEquals(GoogleServiceRegistry.YOUTUBE_READ_SCOPE, GoogleScopePolicy.requiredScope("youtube_data", "youtube_search"))
        assertEquals(GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE, GoogleScopePolicy.requiredScope("youtube_analytics", "youtube_analytics_report"))
        assertEquals(GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE, GoogleScopePolicy.requiredScope("youtube_reporting", "youtube_reporting_job"))
        assertNull(GoogleScopePolicy.requiredScope("gmail", "delete_forever"))
    }

    @Test
    fun `registry exposes implemented and capability-only services accurately`() {
        val gmail = GoogleServiceRegistry.get("gmail")
        assertNotNull(gmail)
        assertTrue(gmail!!.apiAvailable && !gmail.capabilityOnly)
        assertTrue(GoogleServiceRegistry.supportsOperation("gmail", "send_draft"))
        assertFalse(GoogleServiceRegistry.supportsOperation("gmail", "delete_permanently"))
        assertTrue(GoogleServiceRegistry.supportsOperation("youtube_data", "youtube_search"))
        assertTrue(GoogleServiceRegistry.supportsOperation("youtube_reporting", "youtube_reporting_job"))
        assertEquals("read", GoogleServiceRegistry.requiredCapabilityForOperation("youtube_data", "youtube_search"))
        assertEquals("analytics", GoogleServiceRegistry.requiredCapabilityForOperation("youtube_analytics", "youtube_analytics_report"))
        assertEquals("reporting", GoogleServiceRegistry.requiredCapabilityForOperation("youtube_reporting", "youtube_reporting_download"))
        val calendar = GoogleServiceRegistry.get("google_calendar")!!
        assertTrue(calendar.capabilityOnly)
        assertFalse(calendar.apiAvailable)
        assertTrue(calendar.operations.isEmpty())
        assertTrue(calendar.baseScopes.isEmpty())
        assertEquals("google_calendar", GoogleServiceRegistry.findByCapability("calendar_events_read").single().id)
        val snapshot = GoogleServiceRegistry.snapshot().toString()
        assertTrue(snapshot.contains("gmail") && snapshot.contains("youtube_reporting"))
        assertTrue(snapshot.contains("capability_registered_not_implemented"))
    }

    @Test
    fun `gmail query builder escapes text and validates filters`() {
        val q = GmailQueryBuilder.build(
            GmailQueryBuilder.Filters(
                keyword = "invoice \"march\"", from = "billing@example.com", subject = "due now",
                after = "2025/01/01", unread = true, mailbox = "inbox"
            )
        )
        assertEquals("\"invoice \\\"march\\\"\" from:billing@example.com subject:\"due now\" after:2025/01/01 is:unread in:inbox", q)
        assertTrue(runCatching { GmailQueryBuilder.build(GmailQueryBuilder.Filters(from = "a@b.com\r\nBcc:evil@x.com")) }.isFailure)
        assertTrue(runCatching { GmailQueryBuilder.build(GmailQueryBuilder.Filters(after = "2025/02/30")) }.isFailure)
        assertTrue(runCatching { GmailQueryBuilder.build(GmailQueryBuilder.Filters(mailbox = "inbox\r\n")) }.isFailure)
    }

    @Test
    fun `gmail mime builder produces raw message and strips header injection`() {
        val raw = GmailMimeBuilder.buildRaw(
            GmailMimeBuilder.Message(
                to = listOf("to@example.com"), cc = listOf("cc@example.com"), bcc = listOf("bcc@example.com"),
                subject = "Hello\r\nBcc: attacker@example.com", body = "Line 1\nLine 2",
                inReplyTo = "<msg1@example.com>", references = listOf("<root@example.com>")
            )
        )
        val decoded = String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8)
        assertTrue(decoded.contains("To: to@example.com"))
        assertTrue(decoded.contains("Cc: cc@example.com"))
        assertTrue(decoded.contains("Bcc: bcc@example.com"))
        assertFalse(decoded.lines().any { it.startsWith("Bcc: attacker") })
        assertTrue(decoded.contains("In-Reply-To: <msg1@example.com>"))
        assertTrue(decoded.contains("References: <root@example.com> <msg1@example.com>"))
        assertTrue(runCatching { GmailMimeBuilder.buildRaw(GmailMimeBuilder.Message(to = emptyList(), body = "x")) }.isFailure)
    }

    private fun b64Url(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(StandardCharsets.UTF_8))

    @Test
    fun `gmail message parser decodes body strips html scripts and lists attachments`() {
        val json = JSONObject()
            .put("id", "msg1").put("threadId", "thr1").put("labelIds", JSONArray().put("UNREAD"))
            .put("snippet", "preview")
            .put("payload", JSONObject()
                .put("mimeType", "multipart/mixed")
                .put("headers", JSONArray()
                    .put(JSONObject().put("name", "From").put("value", "Alice <alice@example.com>"))
                    .put(JSONObject().put("name", "Subject").put("value", "Test subject")))
                .put("parts", JSONArray()
                    .put(JSONObject().put("mimeType", "text/plain").put("body", JSONObject().put("data", b64Url("Hello plain"))))
                    .put(JSONObject().put("mimeType", "text/html").put("body", JSONObject().put("data", b64Url("<script>alert(1)</script><p>Hello <b>HTML</b></p>"))))
                    .put(JSONObject().put("mimeType", "application/pdf").put("filename", "report.pdf")
                        .put("body", JSONObject().put("attachmentId", "att1").put("size", 1200)))))
        val parsed = GmailMessageParser.parseMessage(json, maxBodyChars = 1000, includeHtmlText = true)
        assertEquals("Alice <alice@example.com>", parsed.getString("from"))
        assertEquals("Test subject", parsed.getString("subject"))
        assertEquals("Hello plain", parsed.getString("bodyText"))
        assertTrue(parsed.getString("bodyHtmlAsText").contains("Hello HTML"))
        assertFalse(parsed.getString("bodyHtmlAsText").contains("alert"))
        assertTrue(parsed.getBoolean("unread"))
        assertEquals(1, parsed.getJSONArray("attachments").length())
        assertEquals("att1", parsed.getJSONArray("attachments").getJSONObject(0).getString("attachmentId"))
        assertEquals("report.pdf", GmailAttachmentPolicy.sanitizeFilename("../../report.pdf"))
        assertNull(GmailAttachmentPolicy.sanitizeFilename(".."))
        assertTrue(GmailAttachmentPolicy.validate("evil.exe", "application/pdf", 100).ok.not())
        assertFalse(GmailAttachmentPolicy.validate("report.pdf", "application/octet-stream", 100).ok)
        assertTrue(GmailAttachmentPolicy.validate("report.pdf", "application/pdf", 100).ok)
        assertFalse(GmailAttachmentPolicy.validate("report.pdf", "application/pdf", Long.MAX_VALUE).ok)
    }

    @Test
    fun `youtube analytics parser marks missing metrics unavailable instead of zero`() {
        val json = JSONObject()
            .put("columnHeaders", JSONArray()
                .put(JSONObject().put("name", "day"))
                .put(JSONObject().put("name", "views"))
                .put(JSONObject().put("name", "subscribersGained")))
            .put("rows", JSONArray()
                .put(JSONArray().put("2026-01-01").put(10).put(JSONObject.NULL))
                .put(JSONArray().put("2026-01-02").put(5).put(2)))
        val parsed = YouTubeParsers.parseAnalyticsReport(json, listOf("views", "subscribersGained", "likes"))
        assertEquals(2, parsed.getInt("rowCount"))
        val unavailable = parsed.getJSONArray("unavailableMetrics")
        val values = (0 until unavailable.length()).map { unavailable.getString(it) }
        assertTrue(values.contains("subscribersGained"))
        assertTrue(values.contains("likes"))
        assertTrue(parsed.getJSONArray("rows").getJSONObject(0).isNull("subscribersGained"))
        val previous = YouTubeParsers.parseAnalyticsReport(
            JSONObject()
                .put("columnHeaders", JSONArray().put(JSONObject().put("name", "day"))
                    .put(JSONObject().put("name", "views")).put(JSONObject().put("name", "subscribersGained")))
                .put("rows", JSONArray().put(JSONArray().put("2025-12-01").put(8).put(2))),
            listOf("views", "subscribersGained")
        )
        val comparison = YouTubeParsers.compareAnalyticsReports(parsed, previous, listOf("views", "subscribersGained", "likes"))
        assertEquals(15.0, comparison.getJSONObject("metrics").getJSONObject("views").getDouble("current"), 0.001)
        assertEquals(8.0, comparison.getJSONObject("metrics").getJSONObject("views").getDouble("previous"), 0.001)
        assertEquals(7.0, comparison.getJSONObject("metrics").getJSONObject("views").getDouble("delta"), 0.001)
        assertTrue(comparison.getJSONObject("metrics").getJSONObject("subscribersGained").isNull("delta"))
        assertTrue(comparison.getJSONObject("metrics").getJSONObject("likes").isNull("current"))
    }

    @Test
    fun `youtube search and reporting parsers return real links and bound csv safely`() {
        val search = JSONObject().put("items", JSONArray().put(JSONObject()
            .put("id", JSONObject().put("kind", "youtube#video").put("videoId", "dQw4w9WgXcQ"))
            .put("snippet", JSONObject().put("title", "Real video").put("channelTitle", "Channel"))))
        val parsed = YouTubeParsers.parseSearchResponse(search)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", parsed.getJSONArray("items").getJSONObject(0).getString("url"))
        assertTrue(YouTubeParsers.isAllowedReportDownloadUrl("https://youtubereporting.googleapis.com/v1/reports/x"))
        assertFalse(YouTubeParsers.isAllowedReportDownloadUrl("http://youtubereporting.googleapis.com/v1/reports/x"))
        assertFalse(YouTubeParsers.isAllowedReportDownloadUrl("https://evil.example.com/report.csv"))
        val csv = YouTubeParsers.parseCsv("day,views\n2026-01-01,10\n=cmd|' /C calc'!A0,=1+1\n", maxRows = 10)
        assertEquals(2, csv.getInt("rowCount"))
        assertEquals("'=cmd|' /C calc'!A0", csv.getJSONArray("rows").getJSONArray(1).getString(0))
        assertEquals("'=1+1", csv.getJSONArray("rows").getJSONArray(1).getString(1))
        val truncated = YouTubeParsers.parseCsv("a,b\n1,2\n3,4\n", maxRows = 2)
        assertTrue(truncated.getBoolean("truncated"))
    }

    @Test
    fun `retry policy retries only idempotent reads and send guard blocks ambiguous duplicates`() {
        assertTrue(GoogleRetryPolicy.shouldRetry("GET", 429, 0))
        assertTrue(GoogleRetryPolicy.shouldRetry("GET", 503, 1))
        assertFalse(GoogleRetryPolicy.shouldRetry("GET", 503, GoogleRetryPolicy.MAX_RETRIES))
        assertFalse(GoogleRetryPolicy.shouldRetry("POST", 503, 0))
        assertFalse(GoogleRetryPolicy.shouldRetry("GET", 404, 0))
        assertEquals("auth_expired", GoogleRetryPolicy.categoryForStatus(401))
        assertEquals("permission_or_quota", GoogleRetryPolicy.categoryForStatus(403))
        assertTrue(GoogleRetryPolicy.backoffMs(1) <= GoogleRetryPolicy.MAX_BACKOFF_MS)

        val state = MemState()
        val guard = GmailSendGuard(state)
        val fp = guard.fingerprint(1, "draft123")
        assertTrue(guard.beginSend(fp))
        assertFalse(guard.beginSend(fp))
        guard.markFailed(fp)
        assertTrue(guard.beginSend(fp))
        guard.markUnknown(fp)
        assertFalse(guard.beginSend(fp))
        assertEquals("unknown", guard.stateOf(fp))
        assertFalse(guard.fingerprint(1, "draft123") == guard.fingerprint(2, "draft123"))
    }

    @Test
    fun `reset clears Google accounts pending oauth send guard and saved files`() {
        val secrets = MemSecret()
        val state = MemState()
        val accounts = GoogleAccountStore(secrets, state) { 1_000_000L }
        val oauth = GoogleOAuthManager(
            configProvider = { config() },
            accounts = accounts,
            secrets = secrets,
            state = state,
            now = { 1_000_000L }
        )
        assertTrue(accounts.connect("gmail", 1, "personal@gmail.com", "tok-a", "ref-a", 3_600_000L, listOf(GoogleServiceRegistry.GMAIL_READ_SCOPE)))
        assertTrue(accounts.connect("youtube", 2, "work@gmail.com", "tok-y", "ref-y", 3_600_000L, listOf(GoogleServiceRegistry.YOUTUBE_READ_SCOPE)))
        assertTrue(oauth.beginAuthorization("gmail", 2, setOf("read")).getBoolean("ok"))
        assertTrue(oauth.hasPending())
        val guard = GmailSendGuard(state)
        val fingerprint = guard.fingerprint(1, "draft123")
        assertTrue(guard.beginSend(fingerprint))
        guard.markUnknown(fingerprint)
        val filesDir = java.nio.file.Files.createTempDirectory("syna-google-reset").toFile()
        val attachment = java.io.File(filesDir, "gmail_attachments/account_1/msg/report.pdf")
        val report = java.io.File(filesDir, "youtube_reports/account_2/job_report.csv")
        try {
            attachment.parentFile?.mkdirs(); attachment.writeText("pdf")
            report.parentFile?.mkdirs(); report.writeText("csv")
            GoogleServices.clearLocalState(oauth, accounts, guard, filesDir)
            assertFalse(oauth.hasPending())
            assertNull(accounts.account("gmail", 1))
            assertNull(accounts.account("youtube", 2))
            assertTrue(accounts.connectedAccounts("gmail").isEmpty())
            assertTrue(accounts.connectedAccounts("youtube").isEmpty())
            assertFalse(secrets.map.values.any { it.contains("tok-") || it.contains("ref-") })
            assertFalse(state.map.keys.any { it.contains("pending") })
            assertTrue(state.getString("google_account_metadata_v1").isBlank())
            assertTrue(state.getString("gmail_send_guard_v1").isBlank())
            assertEquals("", guard.stateOf(fingerprint))
            assertFalse(attachment.exists())
            assertFalse(report.exists())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `google tool schemas validate allowlisted args and reject unknown fields`() {
        val decls = GoogleToolSchemas.declarations()
        assertNull(ToolCallValidator.validateArguments("gmail_search", JSONObject().put("query", "invoice").put("unread", true), decls))
        assertNull(ToolCallValidator.validateArguments("gmail_search", JSONObject().put("query", "invoice").put("max_results", 5), decls))
        assertEquals("invalid_argument_value", ToolCallValidator.validateArguments("gmail_search", JSONObject().put("max_results", 100), decls)?.category)
        assertEquals("unknown_argument", ToolCallValidator.validateArguments("gmail_search", JSONObject().put("url", "https://evil.example"), decls)?.category)
        assertEquals("unknown_tool", ToolCallValidator.validateArguments("gmail_http_get", JSONObject(), decls)?.category)
        assertEquals("missing_required_argument", ToolCallValidator.validateArguments("gmail_send_draft", JSONObject(), decls)?.category)
        assertEquals("invalid_argument_value", ToolCallValidator.validateArguments("gmail_modify_message", JSONObject().put("id", "m1").put("action", "delete_forever"), decls)?.category)
        assertNull(ToolCallValidator.validateArguments("gmail_modify_message", JSONObject().put("id", "m1").put("action", "archive"), decls))
        assertNull(ToolCallValidator.validateArguments("youtube_analytics_report",
            JSONObject().put("start_date", "2026-01-01").put("end_date", "2026-01-31")
                .put("compare_start_date", "2025-12-01").put("compare_end_date", "2025-12-31"), decls))
        assertNull(ToolCallValidator.validateArguments("youtube_search", JSONObject().put("query", "cats").put("order", "viewCount"), decls))
        assertNull(ToolCallValidator.validateArguments("youtube_reporting_job", JSONObject().put("job_id", "job-123"), decls))
        assertEquals("missing_required_argument", ToolCallValidator.validateArguments("youtube_reporting_job", JSONObject(), decls)?.category)
        assertEquals("unknown_tool", ToolCallValidator.validateArguments("gmail_delete_all", JSONObject(), decls)?.category)
        assertEquals(GoogleServices.ALL_TOOL_NAMES.size, decls.length())
    }
}
