package com.syna.assistant.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.ContentValues
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Separate encrypted file and retrieval boundary for time-limited Private Mode context. */
class PrivateModeManager(context: Context) {
    private val appContext = context.applicationContext
    private val db = PrivateVaultDb(appContext)
    @Volatile private var active = false
    @Volatile private var expiresAt = 0L
    @Volatile private var expiredSession = false

    fun isActive(now: Long = System.currentTimeMillis()): Boolean {
        if (!active) return false
        if (expiresAt <= now) {
            // Expiry is a terminal session boundary: mark it so the next user turn
            // cannot silently fall through into Normal Mode and leak private text to an AI provider.
            active = false
            expiresAt = 0L
            expiredSession = true
            clearChatRecords()
            return false
        }
        return true
    }

    /** True once after an authenticated session expires, until reported to the UI. */
    @Synchronized fun consumeExpiredSession(): Boolean {
        val wasExpired = expiredSession
        expiredSession = false
        return wasExpired
    }

    fun sessionExpiredPending(): Boolean = expiredSession

    /** The host must perform Android device authentication before calling this when available. */
    @Synchronized fun enable(authenticated: Boolean): Boolean {
        val keyguard = appContext.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        if (keyguard.isDeviceSecure && !authenticated) return false
        expireChatIfNeeded()
        active = true
        expiredSession = false
        expiresAt = System.currentTimeMillis() + MemoryLifecyclePolicy.PRIVATE_TTL_MS
        return true
    }

    @Synchronized fun disableAndClearChat() {
        active = false; expiresAt = 0L; expiredSession = false
        clearChatRecords()
    }

    /** Destroy all encrypted private records during an explicit Reset Application action. */
    @Synchronized fun clearAll() {
        active = false; expiresAt = 0L; expiredSession = false
        runCatching { db.writableDatabase.delete("private_records", null, null) }
    }

    private fun clearChatRecords() {
        runCatching { db.writableDatabase.delete("private_records", "kind='chat'", null) }
    }

    fun rememberPrivate(text: String, requireActiveSession: Boolean = true): String? {
        if ((requireActiveSession && !isActive()) || text.isBlank() || text.length > 32_000) return null
        // Secret-shaped material remains local and AES-GCM encrypted; callers must not
        // echo, log, or send it to a model or ordinary diagnostics.
        return runCatching {
            val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
            val plain = text.toByteArray(Charsets.UTF_8)
            val encrypted = encrypt(plain); plain.fill(0)
            try {
                db.writableDatabase.insertOrThrow("private_records", null, ContentValues().apply {
                    put("stable_id", id); put("kind", "private_archive_pending"); put("ciphertext", encrypted)
                    put("content_hash", sha256(encrypted)); put("created_at", now); put("expires_at", 0L); put("remote_id", "")
                })
            } finally { encrypted.fill(0) }
            id
        }.getOrNull()
    }

    /** Local-only encrypted storage for an explicitly requested sensitive private note. */
    fun rememberSensitivePrivate(text: String): String? =
        rememberPrivate(text, requireActiveSession = false)

    /**
     * Verifies a local encrypted record decrypts back to the expected submitted private content.
     * This readback check is allowed independently of an active UI session; it never exposes
     * the decrypted record to callers or logs.
     */
    fun verifyPrivateRecord(id: String, expectedText: String): Boolean {
        if (id.isBlank() || expectedText.isEmpty()) return false
        val stored = runCatching {
            db.readableDatabase.rawQuery(
                "SELECT ciphertext FROM private_records WHERE stable_id=? AND kind='private_archive_pending' LIMIT 1",
                arrayOf(id.trim())
            ).use { c ->
                if (!c.moveToFirst()) return@runCatching null
                val encrypted = c.getBlob(0)
                val plain = try { decrypt(encrypted) } finally { encrypted.fill(0) } ?: return@runCatching null
                try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
            }
        }.getOrNull() ?: return false
        val a = stored.toByteArray(Charsets.UTF_8)
        val b = expectedText.toByteArray(Charsets.UTF_8)
        return try {
            MessageDigest.isEqual(a, b)
        } finally {
            a.fill(0); b.fill(0)
        }
    }

    /** Session chat history kept only in the encrypted private vault (never Normal Mode). */
    fun privateChatHistory(limit: Int = 12): List<Pair<String, String>> = runCatching {
        val rows = mutableListOf<Pair<String, String>>()
        db.readableDatabase.rawQuery(
            "SELECT remote_id,ciphertext FROM private_records WHERE kind='chat' ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 40).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val encrypted = c.getBlob(1)
                val plain = try { decrypt(encrypted) } finally { encrypted.fill(0) } ?: continue
                val text = try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
                if (text.isNotBlank()) rows += (c.getString(0).ifBlank { "user" } to text)
            }
        }
        rows.asReversed()
    }.getOrDefault(emptyList())

    fun appendPrivateChat(role: String, text: String): Boolean {
        if (!isActive() || text.isBlank() || text.length > 16_000) return false
        return runCatching {
            val now = System.currentTimeMillis(); val plain = text.toByteArray(Charsets.UTF_8)
            val encrypted = encrypt(plain); plain.fill(0)
            try {
                db.writableDatabase.insertOrThrow("private_records", null, ContentValues().apply {
                    put("stable_id", UUID.randomUUID().toString()); put("kind", "chat"); put("ciphertext", encrypted)
                    put("content_hash", ""); put("created_at", now); put("expires_at", expiresAt); put("remote_id", role.take(12))
                })
            } finally { encrypted.fill(0) }
            true
        }.getOrDefault(false)
    }

    /** Retrieval is impossible unless this session has passed its device-auth gate and remains active. */
    fun retrievePrivate(query: String, limit: Int = 8): JSONArray {
        val out = JSONArray()
        if (!isActive()) return out
        val profile = QueryUnderstanding.analyze(query)
        val terms = profile.terms.ifEmpty {
            Regex("[\\p{L}\\p{M}\\p{N}]{2,}").findAll(query.lowercase()).map { QueryUnderstanding.canonical(it.value) }.filter { it !in setOf("what", "when", "where", "which", "who", "how", "the", "and", "for", "with") }.distinct().take(12).toList()
        }
        runCatching {
            db.readableDatabase.rawQuery("SELECT stable_id,ciphertext,created_at FROM private_records WHERE kind='private_archive_pending' ORDER BY created_at DESC LIMIT 500", null).use { c ->
                val matches = mutableListOf<Pair<Int, JSONObject>>()
                while (c.moveToNext()) {
                    val encrypted = c.getBlob(1)
                    val plain = try { decrypt(encrypted) } finally { encrypted.fill(0) } ?: continue
                    val text = String(plain, Charsets.UTF_8); plain.fill(0)
                    val lower = text.lowercase()
                    val score = terms.count { QueryUnderstanding.textMatchesTerm(lower, it) }
                    if (query.isBlank() || score > 0) matches += score to JSONObject()
                        .put("id", c.getString(0))
                        .put("stableId", c.getString(0))
                        .put("text", text)
                        .put("createdAt", c.getLong(2))
                        .put("createdAtUtc", java.time.Instant.ofEpochMilli(c.getLong(2)).toString())
                }
                matches.sortedByDescending { it.first }.take(limit.coerceIn(1, 20)).forEach { out.put(it.second) }
            }
        }
        return out
    }

    /** Exact lookup by stable record id. Remote-only references return null and are fetched by the host. */
    fun retrievePrivateById(id: String): JSONObject? {
        if (!isActive() || id.isBlank()) return null
        return runCatching {
            db.readableDatabase.rawQuery(
                "SELECT stable_id,ciphertext,created_at FROM private_records WHERE stable_id=? AND kind='private_archive_pending' LIMIT 1",
                arrayOf(id.trim())
            ).use { c ->
                if (!c.moveToFirst()) return@runCatching null
                val encrypted = c.getBlob(1)
                val plain = try { decrypt(encrypted) } finally { encrypted.fill(0) } ?: return@runCatching null
                val text = try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
                JSONObject().put("id", c.getString(0)).put("stableId", c.getString(0))
                    .put("text", text).put("createdAt", c.getLong(2))
                    .put("createdAtUtc", java.time.Instant.ofEpochMilli(c.getLong(2)).toString())
            }
        }.getOrNull()
    }

    fun isLocalPrivateRecord(id: String): Boolean = runCatching {
        db.readableDatabase.rawQuery(
            "SELECT 1 FROM private_records WHERE stable_id=? AND kind='private_archive_pending' LIMIT 1",
            arrayOf(id.trim())
        ).use { it.moveToFirst() }
    }.getOrDefault(false)

    fun privateStatus(): JSONObject {
        val now = System.currentTimeMillis()
        val activeNow = isActive(now)
        return JSONObject().put("active", activeNow).put("expiresAt", if (activeNow) expiresAt else 0L)
            .put("expiresAtUtc", if (activeNow) java.time.Instant.ofEpochMilli(expiresAt).toString() else "")
            .put("expiresInSeconds", if (activeNow) ((expiresAt - now) / 1000L).coerceAtLeast(0L) else 0L)
            .put("expired", expiredSession)
            .put("pendingEncryptedArchives", runCatching { db.count("private_archive_pending") }.getOrDefault(0L))
            .put("verifiedRemoteArchives", runCatching { db.count("private_archive_ref") }.getOrDefault(0L))
            .put("privateContentExposedInNormalMode", false)
    }

    fun pendingEncryptedArchives(limit: Int = 10): List<EncryptedPrivateRecord> = runCatching {
        buildList {
            db.readableDatabase.rawQuery("SELECT stable_id,ciphertext,content_hash,created_at FROM private_records WHERE kind='private_archive_pending' ORDER BY created_at LIMIT ?", arrayOf(limit.coerceIn(1, 20).toString())).use { c ->
                while (c.moveToNext()) add(EncryptedPrivateRecord(c.getString(0), c.getBlob(1), c.getString(2), c.getLong(3)))
            }
        }
    }.getOrDefault(emptyList())

    fun pendingEncryptedArchive(id: String): EncryptedPrivateRecord? = runCatching {
        db.readableDatabase.rawQuery(
            "SELECT stable_id,ciphertext,content_hash,created_at FROM private_records WHERE stable_id=? AND kind='private_archive_pending' LIMIT 1",
            arrayOf(id)
        ).use { c ->
            if (c.moveToFirst()) EncryptedPrivateRecord(c.getString(0), c.getBlob(1), c.getString(2), c.getLong(3)) else null
        }
    }.getOrNull()

    fun markPrivateArchiveUploaded(id: String, remoteId: String, verifiedHash: String): Boolean {
        if (remoteId.isBlank()) return false
        val row = pendingEncryptedArchives(500).firstOrNull { it.id == id } ?: return false
        if (!row.ciphertextSha256.equals(verifiedHash, true)) return false
        // Retain only the verified cloud reference locally; the encrypted payload is now recoverable from pCloud.
        return runCatching {
            db.writableDatabase.update("private_records", ContentValues().apply {
                put("kind", "private_archive_ref"); put("ciphertext", ByteArray(0)); put("remote_id", remoteId)
            }, "stable_id=? AND content_hash=? AND kind='private_archive_pending'", arrayOf(id, verifiedHash)) == 1
        }.getOrDefault(false)
    }

    fun privateArchiveReferences(limit: Int = 100): List<PrivateArchiveReference> = runCatching {
        buildList {
            db.readableDatabase.rawQuery("SELECT stable_id,remote_id,content_hash,created_at FROM private_records WHERE kind='private_archive_ref' ORDER BY created_at DESC LIMIT ?", arrayOf(limit.coerceIn(1, 250).toString())).use { c ->
                while (c.moveToNext()) add(PrivateArchiveReference(c.getString(0), c.getString(1), c.getString(2), c.getLong(3)))
            }
        }
    }.getOrDefault(emptyList())

    fun decryptArchived(ciphertext: ByteArray): String? {
        if (!isActive()) return null
        val plain = decrypt(ciphertext) ?: return null
        return try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
    }

    fun expireChatIfNeeded(now: Long = System.currentTimeMillis()): Int = runCatching {
        db.writableDatabase.delete("private_records", "kind='chat' AND expires_at<=?", arrayOf(now.toString()))
    }.getOrDefault(0)

    private fun encrypt(input: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey())
        return cipher.iv + cipher.doFinal(input)
    }

    private fun decrypt(input: ByteArray): ByteArray? = runCatching {
        require(input.size > 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, privateKey(), GCMParameterSpec(128, input.copyOfRange(0, 12)))
        cipher.doFinal(input.copyOfRange(12, input.size))
    }.getOrNull()

    private fun privateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
    }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    data class EncryptedPrivateRecord(val id: String, val ciphertext: ByteArray, val ciphertextSha256: String, val createdAt: Long)
    data class PrivateArchiveReference(val id: String, val remoteId: String, val ciphertextSha256: String, val createdAt: Long)

    private class PrivateVaultDb(context: Context) : SQLiteOpenHelper(context, "syna_private_vault.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE TABLE private_records(stable_id TEXT PRIMARY KEY, kind TEXT NOT NULL, ciphertext BLOB NOT NULL, content_hash TEXT NOT NULL, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, remote_id TEXT NOT NULL DEFAULT '')"); db.execSQL("CREATE INDEX private_records_kind_expiry ON private_records(kind,expires_at)") }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        fun count(kind: String): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM private_records WHERE kind=?", arrayOf(kind)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    }

    companion object { private const val KEY_ALIAS = "syna_private_vault_aes_gcm_v1" }
}
