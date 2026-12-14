package com.syna.assistant.diagnostics

import java.security.MessageDigest
import java.util.Locale

/**
 * Stable diagnostic grouping keys.
 *
 * Errors and warnings are grouped by root cause (type + redacted message +
 * component) across requests, so a repeated failure increments one record
 * instead of filling the retention budget with identical copies.
 *
 * Timeline events keep request identity and metadata in the key, because each
 * event is evidence for one request and must not be collapsed into another.
 */
object DiagnosticFingerprint {

    fun compute(
        category: String,
        type: String,
        message: String,
        source: String,
        correlationId: String,
        metadata: String = "{}"
    ): String {
        val base = "${type.lowercase(Locale.ROOT)}|${message.lowercase(Locale.ROOT)}|${source.lowercase(Locale.ROOT)}"
        val input = if (category == "EVENT") {
            "$base|${correlationId.lowercase(Locale.ROOT)}|${metadata.lowercase(Locale.ROOT)}"
        } else {
            base
        }
        return MessageDigest.getInstance("MD5").digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
