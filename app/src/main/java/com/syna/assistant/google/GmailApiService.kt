package com.syna.assistant.google

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * Allowlisted Gmail API operations. All calls are account-scoped through
 * [GoogleAccountStore] + [GoogleAuthorizedApi]; tokens never enter tool results.
 */
class GmailApiService(
    private val accounts: GoogleAccountStore,
    private val api: GoogleAuthorizedApi,
    private val sendGuard: GmailSendGuard,
    private val attachmentRoot: File? = null
) {
    companion object {
        const val SERVICE = "gmail"
        private const val API = "https://gmail.googleapis.com/gmail/v1/users/me"
        private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
    }

    fun execute(operation: String, args: JSONObject, sourceUserText: String, userConfirmed: Boolean): JSONObject = try {
        when (operation) {
            "search_messages" -> searchMessages(args, sourceUserText)
            "get_message" -> getMessage(args, sourceUserText)
            "get_thread" -> getThread(args, sourceUserText)
            "list_labels" -> listLabels(args, sourceUserText)
            "list_drafts" -> listDrafts(args, sourceUserText)
            "get_draft" -> getDraft(args, sourceUserText)
            "create_draft" -> createDraft(args, sourceUserText)
            "update_draft" -> updateDraft(args, sourceUserText)
            "create_reply_draft" -> createReplyDraft(args, sourceUserText)
            "send_draft" -> sendDraft(args, sourceUserText, userConfirmed)
            "modify_message" -> modifyMessage(args, sourceUserText)
            "trash_message" -> trashMessage(args, sourceUserText, userConfirmed)
            "list_attachments" -> listAttachments(args, sourceUserText)
            "download_attachment" -> downloadAttachment(args, sourceUserText)
            else -> failure(operation, "unsupported_operation", "This Gmail operation is not allowlisted.")
        }
    } catch (e: Exception) {
        failure(operation, "failed", "Gmail operation failed: ${e.javaClass.simpleName}")
    }

    /** Read-only summary used to enrich the native confirmation dialog before sending. */
    fun approvalPreview(args: JSONObject, sourceUserText: String): Pair<String, JSONObject> {
        val draftId = args.optString("draft_id").trim()
        if (!idPattern.matches(draftId)) return "Send Gmail draft (preview unavailable)" to JSONObject()
        val (account, error) = selectAccount(args, sourceUserText)
        if (account == null) return "Send Gmail draft (${error?.optString("state") ?: "account unavailable"})" to JSONObject()
        val result = api.json(
            service = SERVICE, operation = "get_draft_preview", slot = account.slot, accountId = account.email,
            method = "GET", url = draftUrl(draftId).addQueryParameter("format", "full").build()
        )
        val messageJson = result.json?.let { extractDraftMessage(it) }
            ?: return "Send Gmail draft from ${account.email}" to JSONObject()
        val parsed = GmailMessageParser.parseMessage(messageJson, maxBodyChars = 600)
        val to = parsed.optString("to").ifBlank { "(recipient unknown)" }
        val subject = parsed.optString("subject").ifBlank { "(no subject)" }
        val bodyPreview = parsed.optString("bodyText").replace(Regex("\\s+"), " ").take(180)
        val summary = "Send email from ${account.email}\nTo: $to\nSubject: $subject\nPreview: $bodyPreview"
        val extra = JSONObject()
            .put("_approval_to", to)
            .put("_approval_subject", subject)
            .put("_approval_body", bodyPreview)
            .put("_approval_account", account.email)
        return summary to extra
    }

    // ------------------------------------------------------------------
    // Account/scope preflight
    // ------------------------------------------------------------------

    private fun selectAccount(args: JSONObject, sourceUserText: String): Pair<GoogleAccount?, JSONObject?> {
        val connected = accounts.connectedAccounts(SERVICE)
        if (connected.isEmpty()) {
            return null to failure("preflight", "not_connected",
                "No Gmail account is connected. Connect Gmail in Settings > Cloud Connections > Email Connections.")
        }
        return when (val selected = GoogleAccountSelector.select(SERVICE, connected, args.optString("account").ifBlank { null }, sourceUserText)) {
            is GoogleAccountSelector.Result.Selected -> selected.account to null
            is GoogleAccountSelector.Result.NeedsSelection -> null to JSONObject()
                .put("ok", false)
                .put("service", SERVICE)
                .put("state", "account_selection_required")
                .put("question", "Which Gmail account should I use?")
                .put("accounts", JSONArray().apply {
                    selected.accounts.forEach { put(JSONObject().put("slot", it.slot).put("email", it.email)) }
                })
                .put("error", "Multiple Gmail accounts are connected. Ask which account to use or specify the account email.")
            is GoogleAccountSelector.Result.None -> null to failure("preflight", "not_connected",
                "No connected Gmail account matches the request.")
        }
    }

    private fun preflight(operation: String, args: JSONObject, sourceUserText: String): Pair<GoogleAccount?, JSONObject?> {
        val (account, error) = selectAccount(args, sourceUserText)
        if (account == null) return null to error
        val requiredScope = GoogleScopePolicy.requiredScope(SERVICE, operation)
        if (requiredScope != null && !GoogleScopePolicy.scopeSatisfied(account.scopes, requiredScope)) {
            val capability = GoogleServiceRegistry.requiredCapabilityForOperation(SERVICE, operation) ?: "read"
            return null to failure(operation, "permission_required",
                "Gmail '$capability' permission is not granted for ${account.email}. Authorize this capability in Settings > Cloud Connections > Email Connections.")
                .put("requiredScope", requiredScope)
                .put("requiredCapability", capability)
                .put("account", account.email)
        }
        return account to null
    }

    private fun scopeErrorForPreview(account: GoogleAccount, operation: String, args: JSONObject): JSONObject? {
        val requiredScope = GoogleScopePolicy.requiredScope(SERVICE, operation) ?: return null
        if (GoogleScopePolicy.scopeSatisfied(account.scopes, requiredScope)) return null
        val capability = GoogleServiceRegistry.requiredCapabilityForOperation(SERVICE, operation) ?: "read"
        return failure(operation, "permission_required",
            "Gmail '$capability' permission is not granted for ${account.email}. Authorize this capability in Settings > Cloud Connections > Email Connections.")
            .put("requiredScope", requiredScope).put("requiredCapability", capability).put("account", account.email)
    }

    // ------------------------------------------------------------------
    // Read operations
    // ------------------------------------------------------------------

    private fun searchMessages(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("search_messages", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "search_messages", args)?.let { return it }
        val filters = GmailQueryBuilder.Filters(
            keyword = args.optString("query"),
            from = args.optString("from"),
            to = args.optString("to"),
            subject = args.optString("subject"),
            after = args.optString("after"),
            before = args.optString("before"),
            unread = args.optBoolean("unread", false),
            hasAttachment = args.optBoolean("has_attachment", false),
            label = args.optString("label"),
            mailbox = args.optString("mailbox")
        )
        val q = runCatching { GmailQueryBuilder.build(filters) }.getOrElse { e ->
            return failure("search_messages", "invalid_arguments", e.message ?: "Invalid Gmail search filter")
        }
        val maxResults = args.optInt("max_results", 5).coerceIn(1, 25)
        val builder = messagesUrl().addQueryParameter("maxResults", maxResults.toString())
        if (q.isNotBlank()) builder.addQueryParameter("q", q)
        args.optString("page_token").trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("pageToken", it.take(256)) }
        if (filters.mailbox.lowercase() in setOf("spam", "trash", "all")) builder.addQueryParameter("includeSpamTrash", "true")
        val listResult = api.json(SERVICE, "search_messages", account.slot, account.email, "GET", builder.build())
        if (!listResult.success) return httpFailure("search_messages", listResult, account)
        val raw = listResult.json ?: return failure("search_messages", "invalid_response", "Gmail returned no search result.")
        val ids = raw.optJSONArray("messages") ?: JSONArray()
        val summaries = JSONArray()
        val metadataLimit = minOf(ids.length(), 10)
        var metadataUnavailable = 0
        for (i in 0 until metadataLimit) {
            val id = ids.optJSONObject(i)?.optString("id").orEmpty()
            if (!idPattern.matches(id)) continue
            val metaUrl = messageUrl(id).addQueryParameter("format", "metadata").apply {
                listOf("From", "To", "Subject", "Date").forEach { addQueryParameter("metadataHeaders", it) }
            }.build()
            val meta = api.json(SERVICE, "search_message_metadata", account.slot, account.email, "GET", metaUrl)
            if (meta.success && meta.json != null) {
                summaries.put(GmailMessageParser.parseMetadataSummary(meta.json))
            } else metadataUnavailable++
        }
        return success("search_messages", account)
            .put("data", GmailMessageParser.parseMessageList(raw, (0 until summaries.length()).map { summaries.getJSONObject(it) })
                .put("metadataLimited", ids.length() > metadataLimit)
                .put("metadataUnavailable", metadataUnavailable))
    }

    private fun getMessage(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("get_message", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "get_message", args)?.let { return it }
        val id = args.optString("id").trim()
        if (!idPattern.matches(id)) return failure("get_message", "invalid_arguments", "A valid Gmail message id is required.")
        val result = api.json(SERVICE, "get_message", account.slot, account.email, "GET",
            messageUrl(id).addQueryParameter("format", "full").build())
        if (!result.success) return httpFailure("get_message", result, account)
        val json = result.json ?: return failure("get_message", "invalid_response", "Gmail returned no message.")
        return success("get_message", account).put("data", GmailMessageParser.parseMessage(json, includeHtmlText = true))
    }

    private fun getThread(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("get_thread", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "get_thread", args)?.let { return it }
        val id = args.optString("thread_id").ifBlank { args.optString("id") }.trim()
        if (!idPattern.matches(id)) return failure("get_thread", "invalid_arguments", "A valid Gmail thread id is required.")
        val result = api.json(SERVICE, "get_thread", account.slot, account.email, "GET",
            threadsUrl().addPathSegment(id).addQueryParameter("format", "full").build())
        if (!result.success) return httpFailure("get_thread", result, account)
        val json = result.json ?: return failure("get_thread", "invalid_response", "Gmail returned no thread.")
        return success("get_thread", account).put("data", GmailMessageParser.parseThread(json))
    }

    private fun listLabels(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("list_labels", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "list_labels", args)?.let { return it }
        val result = api.json(SERVICE, "list_labels", account.slot, account.email, "GET", labelsUrl().build())
        if (!result.success) return httpFailure("list_labels", result, account)
        val labels = GmailMessageParser.parseLabels(result.json ?: JSONObject())
        return success("list_labels", account).put("data", JSONObject().put("labels", labels))
    }

    private fun listDrafts(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("list_drafts", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "list_drafts", args)?.let { return it }
        val builder = HttpUrl.Builder().scheme("https").host("gmail.googleapis.com")
            .addPathSegment("gmail").addPathSegment("v1").addPathSegment("users").addPathSegment("me").addPathSegment("drafts")
            .addQueryParameter("maxResults", args.optInt("max_results", 10).coerceIn(1, 25).toString())
        args.optString("page_token").trim().takeIf(String::isNotBlank)?.let { builder.addQueryParameter("pageToken", it.take(256)) }
        val result = api.json(SERVICE, "list_drafts", account.slot, account.email, "GET", builder.build())
        if (!result.success) return httpFailure("list_drafts", result, account)
        val arr = result.json?.optJSONArray("drafts") ?: JSONArray()
        val drafts = JSONArray()
        for (i in 0 until minOf(arr.length(), 25)) {
            val draft = arr.optJSONObject(i) ?: continue
            val msg = draft.optJSONObject("message")
            drafts.put(JSONObject().put("draftId", draft.optString("id")).put("messageId", msg?.optString("id").orEmpty())
                .put("threadId", msg?.optString("threadId").orEmpty()))
        }
        return success("list_drafts", account).put("data", JSONObject()
            .put("drafts", drafts).put("nextPageToken", result.json?.optString("nextPageToken").orEmpty()))
    }

    private fun getDraft(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("get_draft", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "get_draft", args)?.let { return it }
        val id = args.optString("draft_id").ifBlank { args.optString("id") }.trim()
        if (!idPattern.matches(id)) return failure("get_draft", "invalid_arguments", "A valid Gmail draft id is required.")
        val result = api.json(SERVICE, "get_draft", account.slot, account.email, "GET",
            draftUrl(id).addQueryParameter("format", "full").build())
        if (!result.success) return httpFailure("get_draft", result, account)
        val json = result.json ?: return failure("get_draft", "invalid_response", "Gmail returned no draft.")
        val message = extractDraftMessage(json)
            ?: return failure("get_draft", "invalid_response", "Gmail draft did not contain a message.")
        return success("get_draft", account).put("data", JSONObject()
            .put("draftId", json.optString("id").ifBlank { id })
            .put("message", GmailMessageParser.parseMessage(message, includeHtmlText = true)))
    }

    // ------------------------------------------------------------------
    // Draft/send operations
    // ------------------------------------------------------------------

    private fun createDraft(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("create_draft", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "create_draft", args)?.let { return it }
        val message = runCatching {
            GmailMimeBuilder.Message(
                to = parseRecipients(args.optString("to")),
                cc = parseRecipients(args.optString("cc")),
                bcc = parseRecipients(args.optString("bcc")),
                subject = args.optString("subject"),
                body = args.optString("body")
            )
        }.getOrElse { e ->
            return failure("create_draft", "invalid_arguments", e.message ?: "Invalid draft fields")
        }
        val raw = runCatching { GmailMimeBuilder.buildRaw(message) }
            .getOrElse { e -> return failure("create_draft", "invalid_arguments", e.message ?: "Invalid draft message") }
        val body = JSONObject().put("message", JSONObject().put("raw", raw))
        val result = api.json(SERVICE, "create_draft", account.slot, account.email, "POST", draftsUrl().build(), body)
        if (!result.success) return httpFailure("create_draft", result, account)
        val json = result.json ?: return failure("create_draft", "invalid_response", "Gmail returned no draft.")
        val draftMessage = extractDraftMessage(json)
        return success("create_draft", account).put("data", JSONObject()
            .put("draftId", json.optString("id"))
            .put("messageId", draftMessage?.optString("id").orEmpty())
            .put("threadId", draftMessage?.optString("threadId").orEmpty())
            .put("to", message.to.joinToString(", "))
            .put("cc", message.cc.joinToString(", "))
            .put("bcc", message.bcc.joinToString(", "))
            .put("subject", message.subject))
    }

    private fun updateDraft(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("update_draft", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "update_draft", args)?.let { return it }
        val draftId = args.optString("draft_id").ifBlank { args.optString("id") }.trim()
        if (!idPattern.matches(draftId)) return failure("update_draft", "invalid_arguments", "A valid Gmail draft id is required.")
        val existingResult = api.json(SERVICE, "get_draft_before_update", account.slot, account.email, "GET",
            draftUrl(draftId).addQueryParameter("format", "full").build())
        if (!existingResult.success) return httpFailure("update_draft", existingResult, account)
        val existingDraft = existingResult.json ?: JSONObject()
        val existingMessage = extractDraftMessage(existingDraft) ?: JSONObject()
        val existingParsed = GmailMessageParser.parseMessage(existingMessage, maxBodyChars = 100_000)
        val to = if (args.has("to")) args.optString("to") else existingParsed.optString("to")
        val cc = if (args.has("cc")) args.optString("cc") else existingParsed.optString("cc")
        val bcc = if (args.has("bcc")) args.optString("bcc") else existingParsed.optString("bcc")
        val subject = if (args.has("subject")) args.optString("subject") else existingParsed.optString("subject")
        val bodyText = if (args.has("body")) args.optString("body") else existingParsed.optString("bodyText")
        val message = runCatching {
            GmailMimeBuilder.Message(
                to = parseRecipients(to), cc = parseRecipients(cc), bcc = parseRecipients(bcc),
                subject = subject, body = bodyText,
                inReplyTo = existingParsed.optString("inReplyTo"),
                references = existingParsed.optString("references").split(Regex("\\s+")).filter(String::isNotBlank)
            )
        }.getOrElse { e -> return failure("update_draft", "invalid_arguments", e.message ?: "Invalid draft fields") }
        val raw = runCatching { GmailMimeBuilder.buildRaw(message) }
            .getOrElse { e -> return failure("update_draft", "invalid_arguments", e.message ?: "Invalid draft message") }
        val body = JSONObject().put("message", JSONObject().put("raw", raw).put("threadId", existingMessage.optString("threadId")))
        val result = api.json(SERVICE, "update_draft", account.slot, account.email, "PUT", draftUrl(draftId).build(), body)
        if (!result.success) return httpFailure("update_draft", result, account)
        val updated = extractDraftMessage(result.json ?: JSONObject())
        return success("update_draft", account).put("data", JSONObject()
            .put("draftId", result.json?.optString("id").orEmpty().ifBlank { draftId })
            .put("messageId", updated?.optString("id").orEmpty())
            .put("threadId", updated?.optString("threadId").orEmpty())
            .put("to", message.to.joinToString(", "))
            .put("cc", message.cc.joinToString(", "))
            .put("bcc", message.bcc.joinToString(", "))
            .put("subject", message.subject))
    }

    private fun createReplyDraft(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("create_reply_draft", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "create_reply_draft", args)?.let { return it }
        val originalId = args.optString("message_id").trim()
        if (!idPattern.matches(originalId)) return failure("create_reply_draft", "invalid_arguments", "A valid original Gmail message_id is required.")
        val mode = args.optString("mode", "reply").trim().lowercase()
        if (mode !in setOf("reply", "reply_all", "forward")) {
            return failure("create_reply_draft", "invalid_arguments", "mode must be reply, reply_all or forward.")
        }
        val sourceResult = api.json(SERVICE, "get_message_for_reply", account.slot, account.email, "GET",
            messageUrl(originalId).addQueryParameter("format", "full").build())
        if (!sourceResult.success) return httpFailure("create_reply_draft", sourceResult, account)
        val sourceJson = sourceResult.json ?: return failure("create_reply_draft", "invalid_response", "Original message was unavailable.")
        val original = GmailMessageParser.parseMessage(sourceJson, maxBodyChars = 4_000)
        val self = account.email.lowercase()
        val fromAddrs = extractAddresses(original.optString("from"))
        val toAddrs = extractAddresses(original.optString("to"))
        val ccAddrs = extractAddresses(original.optString("cc"))
        val originalSubject = original.optString("subject")
        val userBody = args.optString("body")
        val originalBody = original.optString("bodyText").trim().take(4_000)
        val quoted = if (originalBody.isBlank()) "" else
            "\n\nOn ${original.optString("date")}, ${original.optString("from")} wrote:\n" +
                originalBody.lines().take(60).joinToString("\n") { "> $it" }
        val to: List<String>
        val cc: List<String>
        val subject: String
        val body: String
        when (mode) {
            "forward" -> {
                to = runCatching { parseRecipients(args.optString("to")) }
                    .getOrElse { e -> return failure("create_reply_draft", "invalid_arguments", "Forwarding requires a valid To recipient.") }
                cc = runCatching { parseRecipients(args.optString("cc")) }
                    .getOrElse { e -> return failure("create_reply_draft", "invalid_arguments", e.message ?: "Invalid Cc recipient") }
                subject = prefixSubject(originalSubject, "Fwd: ")
                body = buildString {
                    if (userBody.isNotBlank()) append(userBody).append("\n\n")
                    append("---------- Forwarded message ----------\n")
                    append("From: ").append(original.optString("from")).append('\n')
                    append("Date: ").append(original.optString("date")).append('\n')
                    append("Subject: ").append(originalSubject).append('\n')
                    append("To: ").append(original.optString("to")).append("\n\n")
                    append(originalBody)
                }
            }
            "reply_all" -> {
                val primaryTo = if (fromAddrs.any { it == self } && toAddrs.isNotEmpty()) toAddrs.first() else fromAddrs.firstOrNull()
                    ?: return failure("create_reply_draft", "invalid_response", "Original message has no reply address.")
                to = listOf(primaryTo)
                cc = (toAddrs + ccAddrs).map { it.lowercase() }.filter { it != self && it != primaryTo.lowercase() }.distinct()
                subject = prefixSubject(originalSubject, "Re: ")
                body = userBody + quoted
            }
            else -> {
                val primaryTo = if (fromAddrs.any { it == self } && toAddrs.isNotEmpty()) toAddrs.first() else fromAddrs.firstOrNull()
                    ?: return failure("create_reply_draft", "invalid_response", "Original message has no reply address.")
                to = listOf(primaryTo)
                cc = emptyList()
                subject = prefixSubject(originalSubject, "Re: ")
                body = userBody + quoted
            }
        }
        val references = original.optString("references").split(Regex("\\s+")).filter(String::isNotBlank) +
            listOfNotNull(original.optString("messageId").takeIf(String::isNotBlank))
        val message = GmailMimeBuilder.Message(
            to = to, cc = cc, subject = subject, body = body,
            inReplyTo = original.optString("messageId"), references = references
        )
        val raw = runCatching { GmailMimeBuilder.buildRaw(message) }
            .getOrElse { e -> return failure("create_reply_draft", "invalid_arguments", e.message ?: "Invalid reply message") }
        val threadId = original.optString("threadId").takeIf(String::isNotBlank) ?: sourceJson.optString("threadId")
        val requestBody = JSONObject().put("message", JSONObject().apply {
            put("raw", raw)
            if (threadId.isNotBlank()) put("threadId", threadId)
        })
        val result = api.json(SERVICE, "create_reply_draft", account.slot, account.email, "POST", draftsUrl().build(), requestBody)
        if (!result.success) return httpFailure("create_reply_draft", result, account)
        val json = result.json ?: return failure("create_reply_draft", "invalid_response", "Gmail returned no draft.")
        val draftMessage = extractDraftMessage(json)
        return success("create_reply_draft", account).put("data", JSONObject()
            .put("draftId", json.optString("id"))
            .put("messageId", draftMessage?.optString("id").orEmpty())
            .put("threadId", draftMessage?.optString("threadId").orEmpty().ifBlank { threadId })
            .put("mode", mode)
            .put("to", to.joinToString(", "))
            .put("cc", cc.joinToString(", "))
            .put("subject", subject))
    }

    private fun sendDraft(args: JSONObject, sourceUserText: String, userConfirmed: Boolean): JSONObject {
        if (!userConfirmed) {
            return failure("send_draft", "confirmation_required",
                "Sending email requires explicit user confirmation. The message was not sent.")
        }
        val (account, error) = preflight("send_draft", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "send_draft", args)?.let { return it }
        val draftId = args.optString("draft_id").ifBlank { args.optString("id") }.trim()
        if (!idPattern.matches(draftId)) return failure("send_draft", "invalid_arguments", "A valid Gmail draft id is required.")
        val fingerprint = sendGuard.fingerprint(account.slot, draftId)
        if (!sendGuard.beginSend(fingerprint)) {
            val existingState = sendGuard.stateOf(fingerprint)
            return failure("send_draft", "duplicate_send_blocked",
                "This draft was already sent, is being sent, or has an unknown send outcome ($existingState). Check Gmail Sent before creating a new message.")
                .put("sendGuardState", existingState)
        }
        val body = JSONObject().put("id", draftId)
        val result = api.json(SERVICE, "send_draft", account.slot, account.email, "POST", draftsSendUrl().build(), body)
        if (result.success) {
            sendGuard.markSent(fingerprint)
            val messageJson = result.json ?: JSONObject()
            return success("send_draft", account).put("data", JSONObject()
                .put("messageId", messageJson.optString("id"))
                .put("threadId", messageJson.optString("threadId"))
                .put("draftId", draftId)
                .put("sent", true))
        }
        val status = result.httpStatus
        if (status in 400..499 && status != 408) {
            sendGuard.markFailed(fingerprint)
            return httpFailure("send_draft", result, account)
        }
        // Timeout, network failure, 5xx or other ambiguous outcome: the server
        // may have accepted the message. Never retry automatically.
        sendGuard.markUnknown(fingerprint)
        return failure("send_draft", "send_outcome_unknown",
            "The send result is unknown because the request failed ambiguously. Do not retry automatically; check Gmail Sent first.")
            .put("httpStatus", status)
    }

    private fun modifyMessage(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("modify_message", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "modify_message", args)?.let { return it }
        val id = args.optString("id").trim()
        if (!idPattern.matches(id)) return failure("modify_message", "invalid_arguments", "A valid Gmail message id is required.")
        val action = args.optString("action").trim().lowercase()
        val add = JSONArray()
        val remove = JSONArray()
        when (action) {
            "archive" -> remove.put("INBOX")
            "mark_read" -> remove.put("UNREAD")
            "mark_unread" -> add.put("UNREAD")
            "star" -> add.put("STARRED")
            "unstar" -> remove.put("STARRED")
            else -> return failure("modify_message", "invalid_arguments",
                "action must be archive, mark_read, mark_unread, star or unstar.")
        }
        val body = JSONObject().put("addLabelIds", add).put("removeLabelIds", remove)
        val result = api.json(SERVICE, "modify_message", account.slot, account.email, "POST", modifyUrl(id).build(), body)
        if (!result.success) return httpFailure("modify_message", result, account)
        return success("modify_message", account).put("data", JSONObject()
            .put("id", result.json?.optString("id").orEmpty().ifBlank { id })
            .put("threadId", result.json?.optString("threadId").orEmpty())
            .put("action", action))
    }

    private fun trashMessage(args: JSONObject, sourceUserText: String, userConfirmed: Boolean): JSONObject {
        if (!userConfirmed) {
            return failure("trash_message", "confirmation_required",
                "Moving a message to Trash requires explicit user confirmation. Nothing was changed.")
        }
        val (account, error) = preflight("trash_message", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "trash_message", args)?.let { return it }
        val id = args.optString("id").trim()
        if (!idPattern.matches(id)) return failure("trash_message", "invalid_arguments", "A valid Gmail message id is required.")
        val result = api.json(SERVICE, "trash_message", account.slot, account.email, "POST", trashUrl(id).build(), JSONObject())
        if (!result.success) return httpFailure("trash_message", result, account)
        return success("trash_message", account).put("data", JSONObject()
            .put("id", result.json?.optString("id").orEmpty().ifBlank { id })
            .put("trash", true)
            .put("labelIds", result.json?.optJSONArray("labelIds") ?: JSONArray()))
    }

    // ------------------------------------------------------------------
    // Attachments
    // ------------------------------------------------------------------

    private fun listAttachments(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("list_attachments", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "list_attachments", args)?.let { return it }
        val id = args.optString("message_id").ifBlank { args.optString("id") }.trim()
        if (!idPattern.matches(id)) return failure("list_attachments", "invalid_arguments", "A valid Gmail message id is required.")
        val result = api.json(SERVICE, "list_attachments", account.slot, account.email, "GET",
            messageUrl(id).addQueryParameter("format", "full").build())
        if (!result.success) return httpFailure("list_attachments", result, account)
        val parsed = GmailMessageParser.parseMessage(result.json ?: JSONObject(), maxBodyChars = 100)
        return success("list_attachments", account).put("data", JSONObject()
            .put("messageId", id).put("attachments", parsed.optJSONArray("attachments") ?: JSONArray()))
    }

    private fun downloadAttachment(args: JSONObject, sourceUserText: String): JSONObject {
        val (account, error) = preflight("download_attachment", args, sourceUserText)
        if (account == null) return error!!
        scopeErrorForPreview(account, "download_attachment", args)?.let { return it }
        val messageId = args.optString("message_id").ifBlank { args.optString("id") }.trim()
        val attachmentId = args.optString("attachment_id").trim()
        if (!idPattern.matches(messageId) || attachmentId.isBlank() || attachmentId.length > 1_000 ||
            attachmentId.any { it.isISOControl() || it.isWhitespace() || it == '/' || it == '\\' }) {
            return failure("download_attachment", "invalid_arguments", "Valid message_id and attachment_id are required.")
        }
        val messageResult = api.json(SERVICE, "get_message_for_attachment", account.slot, account.email, "GET",
            messageUrl(messageId).addQueryParameter("format", "full").build())
        if (!messageResult.success) return httpFailure("download_attachment", messageResult, account)
        val parsed = GmailMessageParser.parseMessage(messageResult.json ?: JSONObject(), maxBodyChars = 100)
        val attachments = parsed.optJSONArray("attachments") ?: JSONArray()
        var meta: JSONObject? = null
        for (i in 0 until attachments.length()) {
            val item = attachments.optJSONObject(i) ?: continue
            if (item.optString("attachmentId") == attachmentId) { meta = item; break }
        }
        val attachment = meta ?: return failure("download_attachment", "not_found", "Attachment metadata was not found in this message.")
        val filename = args.optString("filename").trim().ifBlank { attachment.optString("filename") }
        val validation = GmailAttachmentPolicy.validate(filename, attachment.optString("mimeType"), attachment.optLong("size", 0L))
        if (!validation.ok) {
            return failure("download_attachment", validation.reason,
                "Attachment was blocked by the safe attachment policy (${validation.reason}).")
                .put("policyReason", validation.reason)
        }
        val url = HttpUrl.Builder().scheme("https").host("gmail.googleapis.com")
            .addPathSegment("gmail").addPathSegment("v1").addPathSegment("users").addPathSegment("me")
            .addPathSegment("messages").addPathSegment(messageId).addPathSegment("attachments").addPathSegment(attachmentId)
            .build()
        val result = api.json(SERVICE, "download_attachment", account.slot, account.email, "GET", url, maxBytes = 15 * 1024 * 1024)
        if (!result.success) return httpFailure("download_attachment", result, account)
        val dataField = result.json?.optString("data").orEmpty()
        val bytes = GmailMessageParser.decodeBase64Url(dataField)
            ?: return failure("download_attachment", "invalid_response", "Attachment data could not be decoded.")
        try {
            if (bytes.size > GmailAttachmentPolicy.MAX_ATTACHMENT_BYTES) {
                return failure("download_attachment", "attachment_too_large", "Attachment exceeds the safe download size limit.")
            }
            if (attachment.optLong("size", 0L) > 0 && bytes.size.toLong() > attachment.optLong("size", 0L)) {
                return failure("download_attachment", "attachment_size_mismatch", "Attachment size did not match its metadata.")
            }
            var saved = false
            var savedName = validation.safeFilename
            if (attachmentRoot != null) {
                val target = GmailAttachmentPolicy.safeSavePath(attachmentRoot, account.slot, messageId, validation.safeFilename)
                    ?: return failure("download_attachment", "unsafe_path", "Attachment path validation failed.")
                target.outputStream().use { it.write(bytes) }
                saved = true
                savedName = target.name
            }
            val out = JSONObject()
                .put("messageId", messageId)
                .put("attachmentId", attachmentId)
                .put("filename", savedName)
                .put("mimeType", attachment.optString("mimeType"))
                .put("size", bytes.size)
                .put("savedToAppPrivate", saved)
            if (GmailAttachmentPolicy.isPlainTextMime(attachment.optString("mimeType"))) {
                out.put("textPreview", String(bytes, Charsets.UTF_8).take(8_000))
                out.put("textPreviewTruncated", bytes.size > 8_000)
            }
            return success("download_attachment", account).put("data", out)
        } finally {
            bytes.fill(0)
        }
    }

    // ------------------------------------------------------------------
    // URL + response helpers
    // ------------------------------------------------------------------

    private fun baseUrl(): HttpUrl.Builder = HttpUrl.Builder().scheme("https").host("gmail.googleapis.com")
        .addPathSegment("gmail").addPathSegment("v1").addPathSegment("users").addPathSegment("me")

    private fun messagesUrl(): HttpUrl.Builder = baseUrl().addPathSegment("messages")
    private fun messageUrl(id: String): HttpUrl.Builder = messagesUrl().addPathSegment(id)
    private fun modifyUrl(id: String): HttpUrl.Builder = messageUrl(id).addPathSegment("modify")
    private fun trashUrl(id: String): HttpUrl.Builder = messageUrl(id).addPathSegment("trash")
    private fun threadsUrl(): HttpUrl.Builder = baseUrl().addPathSegment("threads")
    private fun labelsUrl(): HttpUrl.Builder = baseUrl().addPathSegment("labels")
    private fun draftsUrl(): HttpUrl.Builder = baseUrl().addPathSegment("drafts")
    private fun draftUrl(id: String): HttpUrl.Builder = draftsUrl().addPathSegment(id)
    private fun draftsSendUrl(): HttpUrl.Builder = draftsUrl().addPathSegment("send")

    private fun parseRecipients(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(',', ';').map { it.trim() }.filter(String::isNotBlank)
            .map(GmailQueryBuilder::validateAddressOrThrow)
    }

    private fun extractAddresses(header: String): List<String> {
        if (header.isBlank()) return emptyList()
        val out = mutableListOf<String>()
        val regex = Regex("[A-Za-z0-9._%+'-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        regex.findAll(header).forEach { match ->
            val addr = match.value.lowercase()
            if (addr !in out) out += addr
        }
        return out
    }

    private fun prefixSubject(original: String, prefix: String): String {
        val clean = original.filterNot { it == '\r' || it == '\n' || it == '\u0000' }.trim()
        val base = if (clean.startsWith(prefix.trim(), ignoreCase = true)) clean else prefix + clean
        return base.take(500)
    }

    private fun extractDraftMessage(json: JSONObject): JSONObject? =
        json.optJSONObject("message") ?: json.optJSONObject("draft")?.optJSONObject("message")

    private fun failure(operation: String, state: String, message: String): JSONObject = JSONObject()
        .put("ok", false).put("service", SERVICE).put("operation", operation)
        .put("state", state).put("error", message)

    private fun success(operation: String, account: GoogleAccount): JSONObject = JSONObject()
        .put("ok", true).put("service", SERVICE).put("operation", operation)
        .put("state", "executed").put("account", account.email)
        .put("accountSlot", account.slot)

    private fun httpFailure(operation: String, result: GoogleHttpResult, account: GoogleAccount?): JSONObject {
        val state = when (result.httpStatus) {
            401 -> "auth_required"
            403 -> "permission_or_quota"
            404 -> "not_found"
            429 -> "rate_limited"
            else -> result.errorCategory.ifBlank { "failed" }
        }
        return failure(operation, state, result.safeMessage.ifBlank { "Gmail request failed." })
            .put("httpStatus", result.httpStatus)
            .put("retryCount", result.retryCount)
            .apply { if (account != null) put("account", account.email) }
    }
}
