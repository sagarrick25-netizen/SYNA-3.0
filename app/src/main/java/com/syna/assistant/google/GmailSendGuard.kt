package com.syna.assistant.google

import org.json.JSONObject
import java.security.MessageDigest

/**
 * Prevents duplicate Gmail sends after ambiguous failures/timeouts. An ambiguous
 * send is persisted as `unknown` and is never retried automatically.
 */
class GmailSendGuard(private val state: GoogleStateStore) {
    companion object {
        private const val KEY = "gmail_send_guard_v1"
        private const val MAX_ENTRIES = 80
        const val STATE_SENDING = "sending"
        const val STATE_SENT = "sent"
        const val STATE_UNKNOWN = "unknown"
    }

    fun fingerprint(accountSlot: Int, draftId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("gmail:$accountSlot:draft:$draftId".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    @Synchronized
    fun beginSend(fingerprint: String): Boolean {
        val map = load()
        val existing = map.optJSONObject(fingerprint)
        if (existing != null && existing.optString("state") in setOf(STATE_SENDING, STATE_UNKNOWN, STATE_SENT)) {
            return false
        }
        map.put(fingerprint, JSONObject().put("state", STATE_SENDING).put("updatedAt", System.currentTimeMillis()))
        trim(map)
        save(map)
        return true
    }

    @Synchronized
    fun markSent(fingerprint: String) = update(fingerprint, STATE_SENT)

    @Synchronized
    fun markUnknown(fingerprint: String) = update(fingerprint, STATE_UNKNOWN)

    @Synchronized
    fun markFailed(fingerprint: String) {
        val map = load()
        map.remove(fingerprint)
        save(map)
    }

    @Synchronized
    fun stateOf(fingerprint: String): String = load().optJSONObject(fingerprint)?.optString("state").orEmpty()

    @Synchronized
    fun clearAll() {
        state.remove(KEY)
    }

    private fun update(fingerprint: String, newState: String) {
        val map = load()
        map.put(fingerprint, JSONObject().put("state", newState).put("updatedAt", System.currentTimeMillis()))
        trim(map)
        save(map)
    }

    private fun trim(map: JSONObject) {
        if (map.length() <= MAX_ENTRIES) return
        val entries = map.keys().asSequence().mapNotNull { key ->
            val obj = map.optJSONObject(key) ?: return@mapNotNull null
            key to obj.optLong("updatedAt", 0L)
        }.sortedByDescending { it.second }.toList()
        entries.drop(MAX_ENTRIES).forEach { map.remove(it.first) }
    }

    private fun load(): JSONObject = runCatching { JSONObject(state.getString(KEY).ifBlank { "{}" }) }.getOrDefault(JSONObject())

    private fun save(map: JSONObject) {
        state.putString(KEY, map.toString())
    }
}
