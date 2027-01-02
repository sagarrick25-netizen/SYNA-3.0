package com.syna.assistant.google

import java.io.File

/** Validates Gmail attachment metadata and app-private save paths. No unsafe execution. */
object GmailAttachmentPolicy {
    const val MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024
    const val MAX_TEXT_PREVIEW_CHARS = 256 * 1024

    private val allowedMimeTypes = setOf(
        "text/plain", "text/csv", "text/markdown", "application/json",
        "application/pdf", "image/png", "image/jpeg", "image/webp",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    )
    private val blockedExtensions = setOf(
        "apk", "exe", "dex", "so", "bat", "cmd", "sh", "bash", "zsh", "js", "mjs", "jse",
        "html", "htm", "svg", "php", "py", "pl", "rb", "jar", "msi", "dll", "scr", "ps1",
        "vbs", "vbe", "com", "pif", "lnk", "reg", "elf", "bin"
    )
    private val unsafeChars = Regex("[^A-Za-z0-9._ ()\\-+]")

    data class Validation(val ok: Boolean, val safeFilename: String = "", val reason: String = "")

    fun sanitizeFilename(raw: String): String? {
        val noNulls = raw.filterNot { it.isISOControl() || it == '\u0000' }.trim()
        if (noNulls.isEmpty() || noNulls.length > 240) return null
        // Strip every path component using both separators before validating.
        val base = noNulls.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isEmpty() || base == "." || base == ".." || base.contains("..")) return null
        val cleaned = unsafeChars.replace(base, "_").trim('.', ' ')
        if (cleaned.isEmpty() || cleaned.length > 120) return null
        if (cleaned.count { it == '.' } > 3) return null
        return cleaned
    }

    fun validate(filename: String, mimeType: String, size: Long): Validation {
        val safe = sanitizeFilename(filename)
            ?: return Validation(false, reason = "invalid_attachment_filename")
        if (size < 0L) return Validation(false, reason = "invalid_attachment_size")
        if (size > MAX_ATTACHMENT_BYTES) return Validation(false, reason = "attachment_too_large")
        val ext = safe.substringAfterLast('.', "").lowercase()
        if (ext in blockedExtensions) return Validation(false, reason = "unsafe_attachment_type")
        val normalizedMime = mimeType.trim().lowercase().substringBefore(';').trim()
        if (normalizedMime !in allowedMimeTypes) {
            return Validation(false, reason = "unsupported_attachment_mime_type")
        }
        if (normalizedMime == "text/html" || normalizedMime == "image/svg+xml") {
            return Validation(false, reason = "unsafe_attachment_type")
        }
        return Validation(true, safe)
    }

    fun safeSavePath(root: File, accountSlot: Int, messageId: String, filename: String): File? {
        if (accountSlot !in 1..2) return null
        if (!Regex("[A-Za-z0-9_-]{1,128}").matches(messageId)) return null
        val safe = sanitizeFilename(filename) ?: return null
        return runCatching {
            val baseDir = File(root, "gmail_attachments")
            val canonicalRoot = baseDir.canonicalFile
            val target = File(File(File(canonicalRoot, "account_$accountSlot"), messageId), safe).canonicalFile
            val rootPath = canonicalRoot.path + File.separator
            if (!target.path.startsWith(rootPath)) null else {
                target.parentFile?.mkdirs()
                target
            }
        }.getOrNull()
    }

    fun isPlainTextMime(mimeType: String): Boolean {
        val mime = mimeType.trim().lowercase().substringBefore(';').trim()
        return mime == "text/plain" || mime == "text/csv" || mime == "text/markdown" || mime == "application/json"
    }
}
