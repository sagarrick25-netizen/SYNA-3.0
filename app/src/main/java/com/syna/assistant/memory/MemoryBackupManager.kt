package com.syna.assistant.memory

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Versioned one-file SYNA local knowledge backup. It never contains provider/cloud credentials. */
class MemoryBackupManager(context: Context, private val memory: CentralMemory) {
    private val backupDir = File(context.filesDir, "memory-backups")
    private val appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }.getOrDefault("unknown")

    data class Preview(val valid: Boolean, val manifest: JSONObject, val snapshot: JSONObject?, val error: String = "")

    fun createBackup(passphrase: CharArray? = null, includeWorkingDatasets: Boolean = true, scope: String = DataExportPolicy.PERSONAL): File {
        backupDir.mkdirs()
        val finalFile = File(backupDir, "SYNA_Memory_Backup.syna")
        val tempFile = File(backupDir, "${finalFile.name}.tmp")
        val snapshot = memory.exportCompleteSnapshot(includeWorkingDatasets, scope)
        val payload = snapshot.toString().toByteArray(Charsets.UTF_8)
        try {
            require(payload.size <= MAX_BACKUP_BYTES) { "Backup exceeds the supported 192 MiB size." }
            val manifest = manifestFor(payload, snapshot)
            FileOutputStream(tempFile).use { raw -> writeBackup(raw, payload, manifest, passphrase) }
            try {
                Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return finalFile
        } catch (error: Throwable) {
            tempFile.delete()
            throw error
        } finally {
            payload.fill(0)
            passphrase?.fill('\u0000')
        }
    }

    fun preview(input: InputStream, passphrase: CharArray? = null, targetScope: String = DataExportPolicy.PERSONAL): Preview = try {
        runCatching {
            val decoded = readBackup(input, passphrase)
            val manifest = decoded.first
            val snapshot = try { JSONObject(String(decoded.second, Charsets.UTF_8)) } finally { decoded.second.fill(0) }
            require(snapshot.optInt("schemaVersion", -1) == 1) { "Unsupported memory backup schema." }
            val snapshotScope = DataExportPolicy.normalizeScope(snapshot.optString("exportScope", DataExportPolicy.PERSONAL))
            val normalizedTarget = DataExportPolicy.normalizeScope(targetScope)
            require(DataExportPolicy.isCompatibleRestore(snapshotScope, normalizedTarget)) { "Backup export scope '$snapshotScope' is incompatible with target scope '$normalizedTarget'." }
            require(snapshot.optInt("learningEngineVersion", 1) <= SUPPORTED_LEARNING_ENGINE_VERSION) { "Backup learning engine version is newer than this app supports." }
            require(snapshot.optInt("databaseSchemaVersion", memory.currentSchemaVersion()) <= memory.currentSchemaVersion()) { "Backup memory database schema is newer than this app supports." }
            val facts = snapshot.optJSONArray("facts") ?: error("Backup is missing its facts section.")
            val messages = snapshot.optJSONArray("messages") ?: error("Backup is missing chat history metadata.")
            Preview(true, manifest, snapshot, "").also {
                manifest.put("exportScope", snapshotScope)
                manifest.put("targetScope", normalizedTarget)
                manifest.put("sanitizationAudit", snapshot.optJSONObject("sanitizationAudit") ?: JSONObject())
                // Count the validated contents, not untrusted manifest claims.
                manifest.put("recordCounts", JSONObject()
                    .put("facts", facts.length()).put("messages", messages.length())
                    .put("workingDatasets", snapshot.optJSONArray("workingDatasets")?.length() ?: 0)
                    .put("learningReview", snapshot.optJSONArray("learningReview")?.length() ?: 0)
                    .put("temporaryMemories", snapshot.optJSONArray("temporaryMemories")?.length() ?: 0)
                    .put("learningOperations", snapshot.optJSONArray("learningHistory")?.length() ?: 0)
                    .put("relationships", snapshot.optJSONArray("knowledgeRelationships")?.length() ?: 0)
                    .put("memoryRevisions", snapshot.optJSONArray("memoryRevisions")?.length() ?: 0))
            }
        }.getOrElse { Preview(false, JSONObject(), null, it.message ?: "Backup validation failed.") }
    } finally { passphrase?.fill('\u0000') }

    fun restore(preview: Preview, replace: Boolean, targetScope: String = DataExportPolicy.PERSONAL): JSONObject {
        if (!preview.valid || preview.snapshot == null) return JSONObject().put("ok", false).put("error", "Validate a backup before restore.")
        val snapshotScope = DataExportPolicy.normalizeScope(preview.snapshot.optString("exportScope", DataExportPolicy.PERSONAL))
        val normalizedTarget = DataExportPolicy.normalizeScope(targetScope)
        if (!DataExportPolicy.isCompatibleRestore(snapshotScope, normalizedTarget)) {
            return JSONObject().put("ok", false).put("error", "Backup export scope '$snapshotScope' is incompatible with target scope '$normalizedTarget'")
                .put("snapshotScope", snapshotScope).put("targetScope", normalizedTarget)
        }
        return memory.restoreCompleteSnapshot(preview.snapshot, replace, normalizedTarget)
    }

    fun exportSnapshotTo(output: OutputStream, snapshot: JSONObject, passphrase: CharArray? = null) {
        val payload = snapshot.toString().toByteArray(Charsets.UTF_8)
        try {
            require(payload.size <= MAX_BACKUP_BYTES) { "Backup exceeds the supported 192 MiB size." }
            val manifest = manifestFor(payload, snapshot)
            writeBackup(output, payload, manifest, passphrase)
        }
        finally { payload.fill(0); passphrase?.fill('\u0000') }
    }

    private fun manifestFor(payload: ByteArray, snapshot: JSONObject): JSONObject = JSONObject().apply {
        put("format", FORMAT); put("version", VERSION); put("createdAt", System.currentTimeMillis())
        put("applicationVersion", appVersion); put("databaseSchemaVersion", snapshot.optInt("databaseSchemaVersion", 0))
        put("learningEngineVersion", snapshot.optInt("learningEngineVersion", 1)); put("snapshotSchemaVersion", snapshot.optInt("schemaVersion", 1))
        put("sha256", sha256(payload)); put("payloadBytes", payload.size)
        put("recordCounts", JSONObject().put("facts", snapshot.optJSONArray("facts")?.length() ?: 0)
            .put("messages", snapshot.optJSONArray("messages")?.length() ?: 0)
            .put("workingDatasets", snapshot.optJSONArray("workingDatasets")?.length() ?: 0)
            .put("learningReview", snapshot.optJSONArray("learningReview")?.length() ?: 0)
            .put("temporaryMemories", snapshot.optJSONArray("temporaryMemories")?.length() ?: 0)
            .put("learningOperations", snapshot.optJSONArray("learningHistory")?.length() ?: 0)
            .put("relationships", snapshot.optJSONArray("knowledgeRelationships")?.length() ?: 0)
            .put("memoryRevisions", snapshot.optJSONArray("memoryRevisions")?.length() ?: 0))
        put("privateContentIncluded", false); put("credentialsIncluded", false); put("modelWeightsIncluded", false)
        put("exportScope", DataExportPolicy.normalizeScope(snapshot.optString("exportScope", DataExportPolicy.PERSONAL)))
        put("containsPersonalOnlyData", snapshot.optBoolean("containsPersonalOnlyData", true))
        put("sanitizationAudit", snapshot.optJSONObject("sanitizationAudit") ?: JSONObject())
    }

    private fun writeBackup(output: OutputStream, payload: ByteArray, manifest: JSONObject, passphrase: CharArray?) {
        val out = BufferedOutputStream(output)
        out.write(MAGIC)
        if (passphrase == null || passphrase.isEmpty()) {
            out.write(0)
            ZipOutputStream(out).use { zip -> writeZip(zip, payload, manifest) }
        } else {
            val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
            val iv = ByteArray(IV_BYTES).also(SecureRandom()::nextBytes)
            out.write(1); out.write(salt); out.write(iv); out.write(intBytes(PBKDF2_ITERATIONS)); out.flush()
            val cipher = cipher(Cipher.ENCRYPT_MODE, passphrase, salt, iv)
            ZipOutputStream(CipherOutputStream(out, cipher)).use { zip -> writeZip(zip, payload, manifest) }
        }
    }

    private fun writeZip(zip: ZipOutputStream, payload: ByteArray, manifest: JSONObject) {
        zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
        zip.putNextEntry(ZipEntry("memory.json")); zip.write(payload); zip.closeEntry()
    }

    private fun readBackup(input: InputStream, passphrase: CharArray?): Pair<JSONObject, ByteArray> {
        val raw = BufferedInputStream(input)
        val magic = ByteArray(MAGIC.size); readFully(raw, magic)
        require(magic.contentEquals(MAGIC)) { "This is not a SYNA memory backup." }
        val encrypted = raw.read()
        require(encrypted == 0 || encrypted == 1) { "Backup encryption header is invalid." }
        val decodedInput: InputStream = if (encrypted == 0) raw else {
            require(passphrase != null && passphrase.isNotEmpty()) { "This backup requires its passphrase." }
            val salt = ByteArray(SALT_BYTES); readFully(raw, salt)
            val iv = ByteArray(IV_BYTES); readFully(raw, iv)
            val rounds = readInt(raw)
            require(rounds in 100_000..500_000) { "Backup key derivation parameters are not supported." }
            CipherInputStream(raw, cipher(Cipher.DECRYPT_MODE, passphrase ?: error("Backup passphrase is required."), salt, iv, rounds))
        }
        var manifest: JSONObject? = null
        var payload: ByteArray? = null
        ZipInputStream(decodedInput).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(entry.name == "manifest.json" || entry.name == "memory.json") { "Unexpected backup entry." }
                val data = readBounded(zip, if (entry.name == "manifest.json") MAX_MANIFEST_BYTES else MAX_BACKUP_BYTES)
                if (entry.name == "manifest.json") manifest = JSONObject(String(data, Charsets.UTF_8)) else payload = data
                zip.closeEntry()
            }
        }
        val verifiedManifest = manifest ?: error("Backup manifest is missing.")
        val verifiedPayload = payload ?: error("Backup content is missing.")
        require(verifiedManifest.optString("format") == FORMAT && verifiedManifest.optInt("version") == VERSION) { "Unsupported SYNA backup format." }
        require(sha256(verifiedPayload).equals(verifiedManifest.optString("sha256"), true)) { "Backup integrity verification failed." }
        require(verifiedManifest.optInt("payloadBytes", -1) == verifiedPayload.size) { "Backup size does not match its manifest." }
        return verifiedManifest to verifiedPayload
    }

    private fun cipher(mode: Int, passphrase: CharArray, salt: ByteArray, iv: ByteArray, rounds: Int = PBKDF2_ITERATIONS): Cipher {
        val spec = PBEKeySpec(passphrase, salt, rounds, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }.also { key.fill(0) }
    }

    private fun readBounded(input: InputStream, maximum: Int): ByteArray = ByteArrayOutputStream().also { out ->
        val buffer = ByteArray(8192); var total = 0
        while (true) { val count = input.read(buffer); if (count < 0) break; total += count; require(total <= maximum) { "Backup entry exceeds its size limit." }; out.write(buffer, 0, count) }
    }.toByteArray()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun intBytes(value: Int): ByteArray = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
    private fun readInt(input: InputStream): Int { val b = ByteArray(4); readFully(input, b); return ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255) }
    private fun readFully(input: InputStream, bytes: ByteArray) { var offset = 0; while (offset < bytes.size) { val count = input.read(bytes, offset, bytes.size - offset); require(count > 0) { "Backup file is truncated." }; offset += count } }

    companion object {
        private const val FORMAT = "SYNA_PERSONAL_KNOWLEDGE_BACKUP"
        private const val VERSION = 1
        private const val PBKDF2_ITERATIONS = 210_000
        // Base64 expands working dataset payloads by roughly one third. This allows
        // a complete backup from the configured 100 MiB SQLite storage budget.
        private const val MAX_BACKUP_BYTES = 192 * 1024 * 1024
        private const val MAX_MANIFEST_BYTES = 64 * 1024
        private const val SUPPORTED_LEARNING_ENGINE_VERSION = 1
        private const val SALT_BYTES = 16
        private const val IV_BYTES = 12
        private val MAGIC = "SYNA-MEMORY-V1\n".toByteArray(Charsets.US_ASCII)
    }
}
