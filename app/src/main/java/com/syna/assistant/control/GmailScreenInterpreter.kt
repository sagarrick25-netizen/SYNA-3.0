package com.syna.assistant.control

/**
 * Pure Kotlin accessibility-tree interpreter for Gmail (`com.google.android.gm`).
 *
 * Classifies the visible screen state and extracts only text that is actually
 * present in the accessibility nodes. Never invents or infers unseen content.
 */
object GmailScreenInterpreter {

    const val GMAIL_PACKAGE = "com.google.android.gm"

    enum class ScreenState {
        NOT_GMAIL,
        LOADING,
        LOGIN_REQUIRED,
        PERMISSION_REQUIRED,
        INBOX,
        MESSAGE_LIST,
        EMAIL_OPEN,
        UNSUPPORTED
    }

    data class ScreenNode(
        val text: String = "",
        val contentDescription: String = "",
        val viewId: String = "",
        val className: String = "",
        val clickable: Boolean = false
    ) {
        val visibleText: String
            get() = text.trim().ifEmpty { contentDescription.trim() }
    }

    data class ReadResult(
        val state: ScreenState,
        val sender: String? = null,
        val subject: String? = null,
        val messageBody: String? = null,
        val messageItems: List<String> = emptyList(),
        val reason: String = ""
    ) {
        val hasReadableContent: Boolean
            get() = !sender.isNullOrBlank() || !subject.isNullOrBlank() ||
                !messageBody.isNullOrBlank() || messageItems.isNotEmpty()
    }

    fun interpret(foregroundPackage: String?, nodes: List<ScreenNode>): ReadResult {
        if (!foregroundPackage.equals(GMAIL_PACKAGE, ignoreCase = true)) {
            return ReadResult(
                state = ScreenState.NOT_GMAIL,
                reason = "Foreground app is ${foregroundPackage ?: "unknown"}, not Gmail."
            )
        }
        if (nodes.isEmpty()) {
            return ReadResult(
                state = ScreenState.UNSUPPORTED,
                reason = "No accessible UI nodes were exposed by Gmail."
            )
        }

        val allTexts = nodes.mapNotNull { it.visibleText.takeIf(String::isNotBlank) }
        val joinedLower = allTexts.joinToString(" ").lowercase()
        val idsLower = nodes.map { it.viewId.lowercase() }

        if (allTexts.isEmpty() && idsLower.any { it.contains("progress") || it.contains("loading") }) {
            return ReadResult(ScreenState.LOADING, reason = "Gmail is still loading.")
        }
        if (joinedLower.contains("loading") || joinedLower.contains("syncing")) {
            return ReadResult(ScreenState.LOADING, reason = "Gmail is loading or syncing.")
        }
        if (joinedLower.contains("sign in") || joinedLower.contains("add an email address") ||
            joinedLower.contains("welcome to gmail")
        ) {
            return ReadResult(ScreenState.LOGIN_REQUIRED, reason = "Gmail requires sign-in.")
        }
        if (joinedLower.contains("allow gmail to") || joinedLower.contains("permission")) {
            return ReadResult(ScreenState.PERMISSION_REQUIRED, reason = "Gmail is showing a permission dialog.")
        }

        // Open email detection: look for subject/sender/body view IDs or reply/forward controls.
        val subjectNode = nodes.firstOrNull {
            it.viewId.contains("subject", ignoreCase = true) && it.visibleText.isNotBlank()
        }
        val senderNode = nodes.firstOrNull {
            (it.viewId.contains("sender", ignoreCase = true) || it.viewId.contains("from", ignoreCase = true)) &&
                it.visibleText.isNotBlank()
        }
        val bodyNodes = nodes.filter {
            (it.viewId.contains("body", ignoreCase = true) || it.viewId.contains("message", ignoreCase = true)) &&
                it.visibleText.isNotBlank()
        }
        val hasReplyAction = allTexts.any {
            it.equals("Reply", ignoreCase = true) || it.equals("Forward", ignoreCase = true)
        }

        if (subjectNode != null || (senderNode != null && (bodyNodes.isNotEmpty() || hasReplyAction))) {
            val body = bodyNodes.map { it.visibleText }.distinct().joinToString("\n").takeIf { it.isNotBlank() }
            return ReadResult(
                state = ScreenState.EMAIL_OPEN,
                sender = senderNode?.visibleText,
                subject = subjectNode?.visibleText,
                messageBody = body,
                reason = "Open email detected."
            )
        }

        // Inbox / message list detection.
        val isInbox = allTexts.any { it.equals("Inbox", ignoreCase = true) || it.contains("Search in mail", ignoreCase = true) }
        val listItems = nodes.filter {
            it.viewId.contains("conversation", ignoreCase = true) ||
                it.viewId.contains("thread", ignoreCase = true) ||
                (it.clickable && it.visibleText.length > 12 && !it.visibleText.equals("Search in mail", ignoreCase = true))
        }.map { it.visibleText }.distinct()

        if (isInbox && listItems.isNotEmpty()) {
            return ReadResult(
                state = ScreenState.INBOX,
                messageItems = listItems,
                reason = "Gmail inbox with ${listItems.size} visible item(s)."
            )
        }
        if (listItems.isNotEmpty()) {
            return ReadResult(
                state = ScreenState.MESSAGE_LIST,
                messageItems = listItems,
                reason = "Gmail message list with ${listItems.size} visible item(s)."
            )
        }

        return ReadResult(
            state = ScreenState.UNSUPPORTED,
            reason = "Gmail screen could not be classified into readable email content."
        )
    }
}
