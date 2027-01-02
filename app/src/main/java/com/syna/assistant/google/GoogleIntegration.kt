package com.syna.assistant.google

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.security.SecureStorage
import org.json.JSONArray
import org.json.JSONObject

/** SharedPreferences-backed non-secret state for OAuth pending/send-guard metadata. */
class SharedPrefsGoogleStateStore(
    private val prefs: SharedPreferences
) : GoogleStateStore {
    override fun getString(key: String): String = prefs.getString(key, "").orEmpty()
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/** Android Keystore SecureStorage adapter; only tokens and short-lived PKCE material use it. */
class SecureGoogleSecretStore(private val secure: SecureStorage) : GoogleSecretStore {
    override fun get(key: String): String = secure.getSecret(key)
    override fun put(key: String, value: String) = secure.putSecret(key, value)
    override fun delete(key: String) = secure.deleteSecret(key)
}

/**
 * Android wiring for Gmail, YouTube and the service registry.
 * Tokens stay in Keystore-backed storage and are never returned in status JSON.
 */
class GoogleServices(
    context: Context,
    private val settings: SettingsStore,
    private val diagnostics: DiagnosticsManager? = null
) {
    private val appContext = context.applicationContext
    private val secure = SecureGoogleSecretStore(settings.secureStorage)
    private val state = SharedPrefsGoogleStateStore(
        appContext.getSharedPreferences("syna_google_state", Context.MODE_PRIVATE)
    )
    private val accounts = GoogleAccountStore(secure, state)
    private val http = GoogleOAuthManager.defaultHttpClient()
    private val configProvider: () -> GoogleOAuthConfig = {
        GoogleOAuthConfig(
            androidClientId = settings.secureStorage.getSecret(GoogleOAuthConfig.SECRET_ANDROID_CLIENT_ID).trim(),
            gmailWebClientId = settings.secureStorage.getSecret(GoogleOAuthConfig.SECRET_GMAIL_WEB_CLIENT_ID).trim(),
            gmailRedirectUri = settings.secureStorage.getSecret(GoogleOAuthConfig.SECRET_GMAIL_REDIRECT_URI).trim(),
            gmailBrokerBaseUrl = settings.secureStorage.getSecret(GoogleOAuthConfig.SECRET_GMAIL_BROKER_URL).trim()
        )
    }
    val oauth = GoogleOAuthManager(configProvider, accounts, secure, state, http, diagnostics)
    private val tokens = GoogleTokenManager(configProvider, accounts, http, diagnostics)
    private val apiClient = GoogleApiClient(diagnostics, http)
    private val api = GoogleAuthorizedApi(apiClient, tokens)
    private val sendGuard = GmailSendGuard(state)
    private val gmailService = GmailApiService(accounts, api, sendGuard, appContext.filesDir)
    private val youtubeService = YouTubeApiService(accounts, api, appContext.filesDir)

    fun oauthConfig(): GoogleOAuthConfig = configProvider()

    fun beginAuthorization(service: String, slot: Int, capabilities: Set<String>): JSONObject =
        oauth.beginAuthorization(service, slot, capabilities)

    fun completeAuthorization(uri: String): JSONObject = oauth.completeAuthorization(uri)

    fun hasPendingAuthorization(): Boolean = oauth.hasPending()

    fun cancelAuthorization() = oauth.cancelPending()

    /** Destructive local reset: clears Google tokens, account metadata, pending OAuth, send guard and downloaded files. */
    fun clearAll() {
        clearLocalState(oauth, accounts, sendGuard, appContext.filesDir)
    }

    fun disconnect(service: String, slot: Int): JSONObject {
        val clean = service.trim().lowercase()
        if (clean != GoogleAccountStore.SERVICE_GMAIL && clean != GoogleAccountStore.SERVICE_YOUTUBE) {
            return JSONObject().put("ok", false).put("error", "Unsupported Google service.")
        }
        if (slot !in 1..2) return JSONObject().put("ok", false).put("error", "Account slot must be 1 or 2.")
        tokens.revokeAndDisconnect(clean, slot)
        return JSONObject().put("ok", true).put("service", clean).put("slot", slot)
            .put("status", statusJson())
    }

    /** Returns null when [name] is not a Google tool so ToolRegistry can handle other tools. */
    fun executeTool(name: String, args: JSONObject, sourceUserText: String, approved: Boolean): JSONObject? {
        val gmailOperation = GMAIL_TOOL_OPERATIONS[name]
        if (gmailOperation != null) {
            return gmailService.execute(gmailOperation, args, sourceUserText, approved)
        }
        val youtubeOperation = YOUTUBE_TOOL_OPERATIONS[name]
        if (youtubeOperation != null) {
            return youtubeService.execute(youtubeOperation, args, sourceUserText)
        }
        return null
    }

    /** Enriches only the native confirmation prompt for Gmail send; never logs email body. */
    fun approvalArgs(name: String, args: JSONObject, sourceUserText: String): JSONObject {
        if (name != "gmail_send_draft") return args
        val copy = JSONObject(args.toString())
        runCatching {
            val (summary, _) = gmailService.approvalPreview(args, sourceUserText)
            copy.put("_approval_summary", summary.take(800))
        }
        return copy
    }

    fun isGoogleTool(name: String): Boolean = name in GMAIL_TOOL_OPERATIONS || name in YOUTUBE_TOOL_OPERATIONS

    fun statusJson(driveStatus: JSONObject? = null): JSONObject {
        val config = configProvider()
        val gmailAccounts = accounts.connectedAccounts(GoogleAccountStore.SERVICE_GMAIL)
        val youtubeAccounts = accounts.connectedAccounts(GoogleAccountStore.SERVICE_YOUTUBE)
        val driveConnected = driveStatus?.optJSONArray("googleDriveAccounts")?.let { arr ->
            (0 until arr.length()).any { arr.optJSONObject(it)?.optBoolean("connected", false) == true }
        } ?: false
        val gmailAuthState = when {
            gmailAccounts.isNotEmpty() -> "connected"
            config.gmailConfigured -> "not_connected"
            else -> "not_configured"
        }
        val youtubeRead = youtubeAccounts.any { account ->
            GoogleScopePolicy.scopeSatisfied(account.scopes, GoogleServiceRegistry.YOUTUBE_READ_SCOPE)
        }
        val youtubeAnalytics = youtubeAccounts.any { account ->
            GoogleScopePolicy.scopeSatisfied(account.scopes, GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE)
        }
        val authStates = mapOf(
            "google_drive" to JSONObject()
                .put("authorized", driveConnected)
                .put("authState", if (driveConnected) "connected" else "not_connected"),
            "gmail" to JSONObject()
                .put("authorized", gmailAccounts.isNotEmpty())
                .put("authState", gmailAuthState)
                .put("connectedCount", gmailAccounts.size)
                .put("grantedScopes", JSONArray(gmailAccounts.flatMap { it.scopes }.distinct())),
            "youtube_data" to JSONObject()
                .put("authorized", youtubeRead)
                .put("authState", if (youtubeRead) "connected" else if (youtubeAccounts.isNotEmpty()) "permission_required" else "not_connected"),
            "youtube_analytics" to JSONObject()
                .put("authorized", youtubeAnalytics)
                .put("authState", if (youtubeAnalytics) "connected" else if (youtubeAccounts.isNotEmpty()) "permission_required" else "not_connected")
                .put("implementation", "channel_owner_reports"),
            "youtube_reporting" to JSONObject()
                .put("authorized", youtubeAnalytics)
                .put("authState", if (youtubeAnalytics) "connected" else if (youtubeAccounts.isNotEmpty()) "permission_required" else "not_connected")
                .put("implementation", "async_bulk_reports"),
            "google_calendar" to JSONObject().put("authorized", false)
                .put("authState", "capability_registered_not_implemented"),
            "google_sheets" to JSONObject().put("authorized", false)
                .put("authState", "capability_registered_not_implemented"),
            "google_docs" to JSONObject().put("authorized", false)
                .put("authState", "capability_registered_not_implemented"),
            "google_people" to JSONObject().put("authorized", false)
                .put("authState", "capability_registered_not_implemented"),
            "google_tasks" to JSONObject().put("authorized", false)
                .put("authState", "capability_registered_not_implemented")
        )
        return JSONObject()
            .put("gmailAccounts", accounts.statusJson().optJSONArray("gmailAccounts") ?: JSONArray())
            .put("youtubeAccounts", accounts.statusJson().optJSONArray("youtubeAccounts") ?: JSONArray())
            .put("oauth", config.publicStatus())
            .put("serviceRegistry", GoogleServiceRegistry.snapshot(authStates))
            .put("pendingAuthorization", oauth.hasPending())
    }

    private fun capabilityJson(scopes: Collection<String>): JSONObject = JSONObject()
        .put("read", GoogleScopePolicy.scopeSatisfied(scopes, GoogleServiceRegistry.GMAIL_READ_SCOPE))
        .put("compose", GoogleScopePolicy.scopeSatisfied(scopes, GoogleServiceRegistry.GMAIL_COMPOSE_SCOPE))
        .put("send", GoogleScopePolicy.scopeSatisfied(scopes, GoogleServiceRegistry.GMAIL_SEND_SCOPE))
        .put("organize", GoogleScopePolicy.scopeSatisfied(scopes, GoogleServiceRegistry.GMAIL_MODIFY_SCOPE))
        .put("youtubeRead", GoogleScopePolicy.scopeSatisfied(scopes, GoogleServiceRegistry.YOUTUBE_READ_SCOPE))
        .put("youtubeAnalytics", GoogleScopePolicy.scopeSatisfied(scopes, GoogleServiceRegistry.YOUTUBE_ANALYTICS_SCOPE))

    companion object {
        internal fun clearLocalState(
            oauth: GoogleOAuthManager,
            accounts: GoogleAccountStore,
            sendGuard: GmailSendGuard,
            filesDir: java.io.File? = null
        ) {
            oauth.cancelPending()
            accounts.clearAll()
            sendGuard.clearAll()
            if (filesDir != null) {
                listOf("gmail_attachments", "youtube_reports").forEach { name ->
                    runCatching { java.io.File(filesDir, name).deleteRecursively() }
                }
            }
        }

        val GMAIL_TOOL_OPERATIONS: Map<String, String> = mapOf(
            "gmail_search" to "search_messages",
            "gmail_read_message" to "get_message",
            "gmail_read_thread" to "get_thread",
            "gmail_list_labels" to "list_labels",
            "gmail_list_drafts" to "list_drafts",
            "gmail_get_draft" to "get_draft",
            "gmail_create_draft" to "create_draft",
            "gmail_update_draft" to "update_draft",
            "gmail_reply_draft" to "create_reply_draft",
            "gmail_send_draft" to "send_draft",
            "gmail_modify_message" to "modify_message",
            "gmail_trash_message" to "trash_message",
            "gmail_list_attachments" to "list_attachments",
            "gmail_download_attachment" to "download_attachment"
        )
        val YOUTUBE_TOOL_OPERATIONS: Map<String, String> = mapOf(
            "youtube_search" to "youtube_search",
            "youtube_video_info" to "youtube_video_info",
            "youtube_channel_info" to "youtube_channel_info",
            "youtube_comments" to "youtube_comments",
            "youtube_analytics_report" to "youtube_analytics_report",
            "youtube_reporting_types" to "youtube_reporting_types",
            "youtube_reporting_jobs" to "youtube_reporting_jobs",
            "youtube_reporting_job" to "youtube_reporting_job",
            "youtube_reporting_create" to "youtube_reporting_create",
            "youtube_reporting_reports" to "youtube_reporting_reports",
            "youtube_reporting_download" to "youtube_reporting_download"
        )
        val ALL_TOOL_NAMES: Set<String> = GMAIL_TOOL_OPERATIONS.keys + YOUTUBE_TOOL_OPERATIONS.keys
    }
}
