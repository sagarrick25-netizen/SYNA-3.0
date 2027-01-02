package com.syna.assistant.google

import org.json.JSONArray
import org.json.JSONObject

/** Minimal secret storage seam (Android Keystore SecureStorage in production). */
interface GoogleSecretStore {
    fun get(key: String): String
    fun put(key: String, value: String)
    fun delete(key: String)
}

/** Minimal non-secret state seam for account metadata and OAuth handshakes. */
interface GoogleStateStore {
    fun getString(key: String): String
    fun putString(key: String, value: String)
    fun remove(key: String)
}

data class GoogleAccount(
    val service: String,
    val slot: Int,
    val email: String,
    val scopes: List<String>,
    val connectedAt: Long,
    val expiresAt: Long
) {
    fun publicJson(): JSONObject = JSONObject()
        .put("service", service)
        .put("slot", slot)
        .put("account", slot)
        .put("email", email)
        .put("connected", true)
        .put("scopes", JSONArray(scopes))
        .put("connectedAt", connectedAt)
        .put("tokenExpiresAt", expiresAt)
}

/**
 * Separate per-service, per-slot token and metadata vault for Gmail and YouTube.
 * Keys never overlap with Google Drive's legacy `cloud_google_drive_*` keys.
 * Tokens are stored only in [GoogleSecretStore] and are never included in status JSON.
 */
class GoogleAccountStore(
    private val secrets: GoogleSecretStore,
    private val state: GoogleStateStore,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val SERVICE_GMAIL = "gmail"
        const val SERVICE_YOUTUBE = "youtube"
        const val SLOT_COUNT = 2
        private const val META_KEY = "google_account_metadata_v1"
        val SUPPORTED_SERVICES = setOf(SERVICE_GMAIL, SERVICE_YOUTUBE)

        fun accessKey(service: String, slot: Int): String = "google_${normalizeService(service)}_${validSlot(slot)}_access"
        fun refreshKey(service: String, slot: Int): String = "google_${normalizeService(service)}_${validSlot(slot)}_refresh"
        fun expiryKey(service: String, slot: Int): String = "google_${normalizeService(service)}_${validSlot(slot)}_expires"

        private fun normalizeService(service: String): String {
            val normalized = service.trim().lowercase()
            require(normalized in SUPPORTED_SERVICES) { "Unsupported Google account service" }
            return normalized
        }

        private fun validSlot(slot: Int): Int {
            require(slot in 1..SLOT_COUNT) { "Google account slot must be 1 or 2" }
            return slot
        }
    }

    private fun metaKey(service: String, slot: Int) = "${normalizeService(service)}:${validSlot(slot)}"

    private fun readMetadata(): JSONObject {
        val raw = state.getString(META_KEY)
        if (raw.isBlank()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun writeMetadata(meta: JSONObject) {
        state.putString(META_KEY, meta.toString())
    }

    fun account(service: String, slot: Int): GoogleAccount? {
        val key = metaKey(service, slot)
        val meta = readMetadata().optJSONObject(key) ?: return null
        val email = meta.optString("email").trim()
        if (email.isBlank()) return null
        val access = secrets.get(accessKey(service, slot)).trim()
        val expiry = secrets.get(expiryKey(service, slot)).toLongOrNull() ?: 0L
        if (access.isBlank()) return null
        val scopes = mutableListOf<String>()
        val arr = meta.optJSONArray("scopes") ?: JSONArray()
        for (i in 0 until arr.length()) arr.optString(i).takeIf(String::isNotBlank)?.let(scopes::add)
        return GoogleAccount(
            service = normalizeService(service),
            slot = validSlot(slot),
            email = email,
            scopes = scopes.distinct(),
            connectedAt = meta.optLong("connectedAt", 0L),
            expiresAt = expiry
        )
    }

    fun connectedAccounts(service: String): List<GoogleAccount> =
        (1..SLOT_COUNT).mapNotNull { slot -> account(service, slot) }

    /** Returns a non-expired access token only. Never exposes the token to status/JS. */
    fun accessToken(service: String, slot: Int, safetyWindowMs: Long = 60_000L): String? {
        val expiry = secrets.get(expiryKey(service, slot)).toLongOrNull() ?: 0L
        if (expiry <= now() + safetyWindowMs) return null
        return secrets.get(accessKey(service, slot)).trim().takeIf(String::isNotBlank)
    }

    fun anyAccessToken(service: String, slot: Int): String? =
        secrets.get(accessKey(service, slot)).trim().takeIf(String::isNotBlank)

    fun refreshToken(service: String, slot: Int): String? =
        secrets.get(refreshKey(service, slot)).trim().takeIf(String::isNotBlank)

    fun expiry(service: String, slot: Int): Long = secrets.get(expiryKey(service, slot)).toLongOrNull() ?: 0L

    /**
     * Stores tokens and metadata with readback verification and rollback on failure.
     * A missing refreshToken preserves the previous Gmail refresh token (incremental re-consent).
     */
    fun connect(
        service: String,
        slot: Int,
        email: String,
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long,
        scopes: Collection<String>
    ): Boolean {
        val cleanService = normalizeService(service)
        val cleanSlot = validSlot(slot)
        val cleanEmail = email.trim()
        if (cleanEmail.isBlank() || !cleanEmail.contains('@') || accessToken.isBlank()) return false
        val cleanScopes = scopes.map(String::trim).filter(String::isNotBlank).distinct()
        if (cleanScopes.isEmpty()) return false
        val aKey = accessKey(cleanService, cleanSlot)
        val rKey = refreshKey(cleanService, cleanSlot)
        val eKey = expiryKey(cleanService, cleanSlot)
        val previousAccess = secrets.get(aKey)
        val previousRefresh = secrets.get(rKey)
        val previousExpiry = secrets.get(eKey)
        val previousMeta = readMetadata()
        try {
            secrets.put(aKey, accessToken)
            val effectiveRefresh = refreshToken?.takeIf(String::isNotBlank) ?: previousRefresh
            if (effectiveRefresh.isNotBlank()) secrets.put(rKey, effectiveRefresh)
            secrets.put(eKey, expiresAt.coerceAtLeast(now()).toString())
            if (secrets.get(aKey) != accessToken || secrets.get(eKey) != expiresAt.coerceAtLeast(now()).toString()) {
                throw IllegalStateException("Secure token readback failed")
            }
            val meta = JSONObject(previousMeta.toString())
            val key = metaKey(cleanService, cleanSlot)
            val prior = previousMeta.optJSONObject(key)
            meta.put(key, JSONObject()
                .put("email", cleanEmail)
                .put("scopes", JSONArray(cleanScopes))
                .put("connectedAt", prior?.optLong("connectedAt", 0L)?.takeIf { it > 0L } ?: now())
                .put("updatedAt", now()))
            writeMetadata(meta)
            val verified = account(cleanService, cleanSlot)
            return verified != null && verified.email == cleanEmail
        } catch (_: Throwable) {
            restore(secrets, aKey, previousAccess)
            restore(secrets, rKey, previousRefresh)
            restore(secrets, eKey, previousExpiry)
            writeMetadata(previousMeta)
            return false
        }
    }

    private fun restore(secrets: GoogleSecretStore, key: String, value: String) {
        runCatching { if (value.isBlank()) secrets.delete(key) else secrets.put(key, value) }
    }

    fun updateAccess(service: String, slot: Int, accessToken: String, expiresAt: Long, scopes: Collection<String>? = null): Boolean {
        val cleanService = normalizeService(service)
        val cleanSlot = validSlot(slot)
        if (accessToken.isBlank()) return false
        val aKey = accessKey(cleanService, cleanSlot)
        val eKey = expiryKey(cleanService, cleanSlot)
        val oldAccess = secrets.get(aKey)
        val oldExpiry = secrets.get(eKey)
        val previousMeta = readMetadata()
        try {
            secrets.put(aKey, accessToken)
            secrets.put(eKey, expiresAt.coerceAtLeast(now()).toString())
            if (secrets.get(aKey) != accessToken) throw IllegalStateException("Secure token readback failed")
            if (scopes != null && scopes.isNotEmpty()) {
                val key = metaKey(cleanService, cleanSlot)
                val meta = JSONObject(previousMeta.toString())
                val existing = previousMeta.optJSONObject(key) ?: return false
                existing.put("scopes", JSONArray(scopes.map(String::trim).filter(String::isNotBlank).distinct()))
                existing.put("updatedAt", now())
                meta.put(key, existing)
                writeMetadata(meta)
            }
            return true
        } catch (_: Throwable) {
            restore(secrets, aKey, oldAccess)
            restore(secrets, eKey, oldExpiry)
            writeMetadata(previousMeta)
            return false
        }
    }

    /** Revokes only one service+slot; other services and the other slot are untouched. */
    fun disconnect(service: String, slot: Int) {
        val cleanService = normalizeService(service)
        val cleanSlot = validSlot(slot)
        listOf(accessKey(cleanService, cleanSlot), refreshKey(cleanService, cleanSlot), expiryKey(cleanService, cleanSlot))
            .forEach(secrets::delete)
        val meta = readMetadata()
        meta.remove(metaKey(cleanService, cleanSlot))
        writeMetadata(meta)
    }

    fun clearAll() {
        SUPPORTED_SERVICES.forEach { service ->
            (1..SLOT_COUNT).forEach { slot ->
                listOf(accessKey(service, slot), refreshKey(service, slot), expiryKey(service, slot)).forEach(secrets::delete)
            }
        }
        state.remove(META_KEY)
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("gmailAccounts", JSONArray().apply {
            (1..SLOT_COUNT).forEach { slot ->
                val account = account(SERVICE_GMAIL, slot)
                put(if (account != null) account.publicJson() else JSONObject()
                    .put("service", SERVICE_GMAIL).put("slot", slot).put("account", slot)
                    .put("connected", false).put("email", "").put("scopes", JSONArray()))
            }
        })
        put("youtubeAccounts", JSONArray().apply {
            (1..SLOT_COUNT).forEach { slot ->
                val account = account(SERVICE_YOUTUBE, slot)
                put(if (account != null) account.publicJson() else JSONObject()
                    .put("service", SERVICE_YOUTUBE).put("slot", slot).put("account", slot)
                    .put("connected", false).put("email", "").put("scopes", JSONArray()))
            }
        })
    }
}

/** Deterministic account selection; never silently switches between Gmail accounts. */
object GoogleAccountSelector {
    sealed class Result {
        data class Selected(val account: GoogleAccount) : Result()
        data class NeedsSelection(val service: String, val accounts: List<GoogleAccount>) : Result()
        data class None(val service: String) : Result()
    }

    fun select(service: String, accounts: List<GoogleAccount>, requested: String?, sourceUserText: String): Result {
        val clean = accounts.filter { it.service == service && it.email.isNotBlank() }.distinctBy { it.slot }
        if (clean.isEmpty()) return Result.None(service)
        val req = requested?.trim().orEmpty()
        if (req.isNotEmpty()) {
            val numeric = req.toIntOrNull()
            if (numeric != null) {
                clean.firstOrNull { it.slot == numeric }?.let { return Result.Selected(it) }
            }
            clean.firstOrNull { it.email.equals(req, ignoreCase = true) }?.let { return Result.Selected(it) }
            // Do not silently fall back to a different account for an unmatched explicit request.
            return Result.NeedsSelection(service, clean)
        }
        val text = sourceUserText.lowercase()
        val mentioned = clean.filter { account ->
            val email = account.email.lowercase()
            val local = email.substringBefore('@')
            text.contains(email) || (local.length >= 4 && Regex("(^|[^a-z0-9._-])${Regex.escape(local)}($|[^a-z0-9._-])").containsMatchIn(text))
        }
        if (mentioned.size == 1) return Result.Selected(mentioned.first())
        if (clean.size == 1) return Result.Selected(clean.first())
        return Result.NeedsSelection(service, clean)
    }
}
