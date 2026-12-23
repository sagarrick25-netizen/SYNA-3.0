package com.syna.assistant.memory

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.syna.assistant.security.SecureStorage
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.net.URLEncoder
import java.util.Base64

/** OAuth token vault and encrypted-token provider for Drive and pCloud. No account secrets leave Keystore. */
class CloudAccountManager(context: Context, private val secure: SecureStorage) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences("syna_cloud_oauth", Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS).build()

    fun authorizationUrl(provider: String, account: Int = 1): String {
        val stateBytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val state = b64(stateBytes)
        val normalized = provider.lowercase()
        require(normalized == "pcloud") { "Google Drive authorization is provided by Google Identity Services on Android." }
        val clientId = secure.getSecret("cloud_pcloud_client_id")
        require(clientId.isNotBlank()) { "pCloud OAuth client ID is not configured. Import the documented client ID in a protected .env file." }
        prefs.edit().putString("pending_state", state).putString("pending_provider", normalized).putInt("pending_account", 1).apply()
        return Uri.parse("https://my.pcloud.com/oauth2/authorize").buildUpon()
            .appendQueryParameter("client_id", clientId).appendQueryParameter("response_type", "token")
            .appendQueryParameter("redirect_uri", REDIRECT).appendQueryParameter("state", state).build().toString()
    }

    /** True while a pCloud OAuth handshake with a persisted state nonce is pending. */
    fun hasPendingAuthorization(): Boolean =
        prefs.getString("pending_provider", "").orEmpty() == "pcloud" &&
            prefs.getString("pending_state", "").orEmpty().isNotBlank()

    /** Clears an unfinished OAuth handshake when the user cancels or the flow times out. */
    fun cancelAuthorization() {
        prefs.edit().remove("pending_state").remove("pending_provider").remove("pending_account").apply()
    }

    /** Must be invoked on an IO dispatcher. The redirect URI carries only a short-lived OAuth result. */
    fun completeAuthorization(uri: Uri): Boolean {
        if (uri.scheme != "syna" || uri.host != "cloud-oauth") return false
        val expectedState = prefs.getString("pending_state", "").orEmpty()
        val provider = prefs.getString("pending_provider", "").orEmpty()
        val response = if (uri.fragment.isNullOrBlank()) uri else Uri.parse("https://syna.invalid/?${uri.fragment}")
        val receivedState = response.getQueryParameter("state").orEmpty()
        if (expectedState.isBlank() || receivedState != expectedState || provider != "pcloud") return false
        return when (provider) {
            "pcloud" -> {
                val token = response.getQueryParameter("access_token").orEmpty().trim()
                val host = normalizePcloudHost(response.getQueryParameter("hostname"))
                if (token.isBlank() || host == null || !validatePcloudToken(token, host)) false else {
                    secure.putSecret("cloud_pcloud_access_token", token)
                    secure.putSecret("cloud_pcloud_api_host", host)
                    prefs.edit().putString("pcloud_location_id", response.getQueryParameter("locationid").orEmpty()).apply()
                    // Verify secure readback before reporting authorization success. Never
                    // leave an unverified token stored that status() could later report.
                    if (pcloudToken() != token) {
                        listOf("cloud_pcloud_access_token", "cloud_pcloud_api_host").forEach(secure::deleteSecret)
                        false
                    } else true
                }
            }
            else -> false
        }.also {
            // Consume the pending state after any callback attempt so a failed or
            // replayed redirect cannot be reused; success is determined by readback.
            prefs.edit().remove("pending_state").remove("pending_provider").remove("pending_account").apply()
        }
    }

    fun driveAccessToken(account: Int): String? {
        val slot = account.coerceIn(1, 2)
        val expiry = secure.getSecret("cloud_google_drive_${slot}_expires").toLongOrNull() ?: 0L
        val current = secure.getSecret("cloud_google_drive_${slot}_access")
        return current.takeIf { it.isNotBlank() && expiry > System.currentTimeMillis() + 60_000L }
    }

    fun storeDriveAccess(account: Int, token: String, accountName: String) {
        val slot = account.coerceIn(1, 2)
        require(token.isNotBlank() && accountName.isNotBlank())
        secure.putSecret("cloud_google_drive_${slot}_access", token)
        secure.putSecret("cloud_google_drive_${slot}_expires", (System.currentTimeMillis() + 50L * 60L * 1000L).toString())
        secure.putSecret("cloud_google_drive_${slot}_account", accountName)
    }

    fun driveAccountName(account: Int): String? = secure.getSecret("cloud_google_drive_${account.coerceIn(1, 2)}_account").takeIf(String::isNotBlank)

    /** True only after a non-blank token and account name were stored and read back from secure storage. */
    fun isDriveConnected(account: Int): Boolean = driveAccessTokenStatus(account.coerceIn(1, 2))

    fun pcloudToken(): String? = secure.getSecret("cloud_pcloud_access_token").takeIf(String::isNotBlank)
    fun pcloudHost(): String = normalizePcloudHost(secure.getSecret("cloud_pcloud_api_host")) ?: "https://api.pcloud.com"

    fun disconnect(provider: String, account: Int = 1) {
        if (provider == "google_drive") { val n = account.coerceIn(1, 2); listOf("access", "expires", "account").forEach { secure.deleteSecret("cloud_google_drive_${n}_$it") } }
        if (provider == "pcloud") listOf("cloud_pcloud_access_token", "cloud_pcloud_api_host").forEach(secure::deleteSecret)
    }

    fun status(): JSONObject = JSONObject().put("googleDriveAccounts", org.json.JSONArray().apply {
        (1..2).forEach { n -> put(JSONObject().put("account", n).put("connected", driveAccessTokenStatus(n))) }
    }).put("pcloudConnected", pcloudToken() != null).put("androidAuthorization", "Google Identity Services").put("oauthClientIdsConfigured", JSONObject()
        .put("googleDrive", true).put("pcloud", secure.getSecret("cloud_pcloud_client_id").isNotBlank()))

    private fun driveAccessTokenStatus(account: Int): Boolean = driveAccessToken(account) != null && driveAccountName(account) != null

    /** Verifies a freshly returned pCloud token with the provider before storing or reporting success. */
    private fun validatePcloudToken(token: String, host: String): Boolean = runCatching {
        val encodedToken = URLEncoder.encode(token, Charsets.UTF_8.name())
        val request = Request.Builder().url("${host.trimEnd('/')}/userinfo?access_token=$encodedToken").get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use false
            JSONObject(response.body?.string().orEmpty()).optInt("result", -1) == 0
        }
    }.getOrElse { false }

    private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        const val REDIRECT = "syna://cloud-oauth"
        const val DRIVE_SCOPES = "https://www.googleapis.com/auth/drive.file https://www.googleapis.com/auth/drive.metadata.readonly"

        /**
         * Normalizes the pCloud API host returned by OAuth and rejects arbitrary
         * schemes/hosts so a crafted custom-scheme redirect cannot redirect tokens
         * or uploads to a non-pCloud endpoint.
         */
        internal fun normalizePcloudHost(raw: String?): String? {
            val candidate = raw?.trim().orEmpty()
            if (candidate.isEmpty()) return "https://api.pcloud.com"
            val withScheme = if (candidate.contains("://")) candidate else "https://$candidate"
            val parsed = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
            if (!parsed.scheme.equals("https", ignoreCase = true)) return null
            if (parsed.port != -1 && parsed.port != 443) return null
            if (!parsed.rawUserInfo.isNullOrBlank() || !parsed.rawQuery.isNullOrBlank() || !parsed.rawFragment.isNullOrBlank()) return null
            if (!parsed.rawPath.isNullOrEmpty() && parsed.rawPath != "/") return null
            val host = parsed.host?.lowercase() ?: return null
            if (host != "pcloud.com" && !host.endsWith(".pcloud.com")) return null
            if (!host.matches(Regex("[a-z0-9.-]+"))) return null
            return "https://$host"
        }
    }
}

/** Uploads Normal Mode datasets only; retains local originals until a full remote SHA-256 readback succeeds. */
class CloudArchiveService(
    private val accounts: CloudAccountManager,
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).build(),
    private val cacheStore: CentralMemory? = null
) {
    data class VerifiedArchive(val remoteId: String, val sha256: String, val account: Int, val manifestVersion: Int = 0)
    data class RetrievedDataset(
        val datasetId: String, val name: String, val mimeType: String, val sourceReference: String,
        val content: ByteArray, val fromCache: Boolean = false
    )
    data class RetrievedChunk(
        val datasetId: String, val name: String, val mimeType: String, val sourceReference: String,
        val chunkIndex: Int, val text: String, val chunkSha256: String, val contentSha256: String,
        val fromCache: Boolean, val verified: Boolean = true
    )

    fun archiveDataset(dataset: CentralMemory.DatasetToArchive, safetyBufferBytes: Long = 50L * 1024 * 1024): VerifiedArchive? {
        val hash = sha256(dataset.content)
        if (!hash.equals(dataset.sha256, true)) return null
        for (account in 1..2) {
            val token = runCatching { accounts.driveAccessToken(account) }.getOrNull() ?: continue
            val quota = driveQuota(token) ?: continue
            if (quota.limit > 0 && quota.used + dataset.content.size + safetyBufferBytes > quota.limit) continue
            val folderId = ensureSynaFolder(token) ?: continue
            val id = upsertDriveFile(token, folderId, dataset, hash) ?: continue
            val downloaded = downloadDrive(token, id) ?: continue
            val verified = sha256(downloaded)
            downloaded.fill(0)
            if (!verified.equals(hash, true)) continue
            val now = System.currentTimeMillis()
            val chunkEntries = JSONArray()
            ChunkIntegrity.plan(dataset.content).forEach { chunk ->
                chunkEntries.put(JSONObject()
                    .put("index", chunk.index).put("offset", chunk.offset)
                    .put("length", chunk.length).put("sha256", chunk.sha256))
            }
            val entry = JSONObject()
                .put("datasetId", dataset.id)
                .put("name", dataset.name)
                .put("mimeType", dataset.mimeType)
                .put("sha256", verified)
                .put("fileId", id)
                .put("remoteId", "drive:$account:$id")
                .put("account", account)
                .put("archivedAt", now)
                .put("archivedAtUtc", java.time.Instant.ofEpochMilli(now).toString())
                .put("chunkSize", ChunkIntegrity.DRIVE_CHUNK_BYTES)
                .put("chunks", chunkEntries)
            val manifestVersion = updateManifest(token, folderId, entry) ?: continue
            return VerifiedArchive("drive:$account:$id", verified, account, manifestVersion)
        }
        return null
    }

    /**
     * Fetches only a previously verified Drive archive. A verified temporary local cache
     * may satisfy the request for 3 days; on a miss the file metadata, versioned manifest
     * and downloaded SHA-256 must all agree before bytes are cached or returned.
     */
    fun retrieveDriveArchive(remoteReference: String): RetrievedDataset? {
        val parts = remoteReference.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != "drive") return null
        val account = parts[1].toIntOrNull()?.takeIf { it in 1..2 } ?: return null
        val fileId = parts[2].takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
        cacheStore?.getCloudRetrievalCache(remoteReference)?.let { cached ->
            return RetrievedDataset(cached.datasetId, cached.name, cached.mimeType, remoteReference, cached.payload, fromCache = true)
        }
        val token = accounts.driveAccessToken(account) ?: return null
        val metadataRequest = Request.Builder().url("https://www.googleapis.com/drive/v3/files/${enc(fileId)}?fields=id,name,mimeType,appProperties,parents")
            .header("Authorization", "Bearer $token").get().build()
        val metadata = client.newCall(metadataRequest).execute().use { if (!it.isSuccessful) return null else JSONObject(it.body?.string().orEmpty()) }
        val props = metadata.optJSONObject("appProperties") ?: return null
        val expectedHash = props.optString("synaSha256").takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) } ?: return null
        val datasetId = props.optString("synaDatasetId").takeIf(String::isNotBlank) ?: return null
        val parentId = metadata.optJSONArray("parents")?.optString(0)?.takeIf(String::isNotBlank) ?: return null
        val manifest = downloadManifest(token, parentId) ?: return null
        if (!DriveManifest.verifiedEntry(manifest, datasetId, fileId, expectedHash)) return null
        val expectedChunks = DriveManifest.chunkDescriptorsFor(manifest, datasetId, fileId)
        val bytes = downloadDriveChunked(token, fileId, expectedHash, expectedChunks) ?: return null
        if (!sha256(bytes).equals(expectedHash, true)) { bytes.fill(0); return null }
        val name = metadata.optString("name")
        val mimeType = metadata.optString("mimeType", "application/octet-stream")
        cacheStore?.putCloudRetrievalCache(remoteReference, datasetId, name, mimeType, expectedHash, bytes)
        return RetrievedDataset(datasetId, name, mimeType, remoteReference, bytes, fromCache = false)
    }

    /**
     * Automatic Drive fallback: searches the versioned manifest index in each
     * connected account, then downloads only matching archives through the
     * integrity-verified chunked path. A 3-day local cache hit avoids network;
     * an expired cache entry is deleted and transparently refetched.
     */
    fun searchDriveArchives(query: String, maxArchives: Int = 3, maxChunksPerArchive: Int = 4): List<RetrievedChunk> {
        val results = mutableListOf<RetrievedChunk>()
        val seenRefs = mutableSetOf<String>()
        val archiveLimit = maxArchives.coerceIn(1, 8)
        for (account in 1..2) {
            if (results.size >= archiveLimit * maxChunksPerArchive) break
            val token = runCatching { accounts.driveAccessToken(account) }.getOrNull() ?: continue
            val folderId = runCatching { findSynaFolder(token) }.getOrNull() ?: continue
            val manifest = runCatching { downloadManifest(token, folderId) }.getOrNull() ?: continue
            val entries = DriveManifest.searchEntries(manifest, query, archiveLimit)
            for (entry in entries) {
                if (results.size >= archiveLimit * maxChunksPerArchive) break
                val fileId = entry.optString("fileId").ifBlank { entry.optString("remoteId").substringAfterLast(':') }
                if (fileId.isBlank()) continue
                val remoteReference = entry.optString("remoteId").takeIf { it.startsWith("drive:") }
                    ?: "drive:$account:$fileId"
                if (!seenRefs.add(remoteReference)) continue
                val retrieved = runCatching { retrieveDriveArchive(remoteReference) }.getOrNull() ?: continue
                try {
                    val mime = retrieved.mimeType.lowercase()
                    val extension = retrieved.name.substringAfterLast('.', "").lowercase()
                    val textLike = mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") ||
                        extension in setOf("txt", "md", "csv", "json", "xml", "log")
                    if (!textLike) continue
                    val text = runCatching {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(retrieved.content)).toString()
                    }.getOrNull() ?: continue
                    if (MemoryStoragePolicy.appearsToContainSecret(text)) continue
                    val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text))
                    if (!ContentChunker.verify(chunks)) continue
                    val selected = RelevantChunkSelector.select(chunks, query, maxChunksPerArchive)
                    for ((chunk, _) in selected) {
                        if (!ContentChunker.verify(listOf(chunk))) continue
                        results += RetrievedChunk(
                            datasetId = retrieved.datasetId,
                            name = retrieved.name,
                            mimeType = retrieved.mimeType,
                            sourceReference = retrieved.sourceReference,
                            chunkIndex = chunk.index,
                            text = chunk.text,
                            chunkSha256 = chunk.sha256,
                            contentSha256 = sha256(retrieved.content),
                            fromCache = retrieved.fromCache
                        )
                    }
                } finally {
                    retrieved.content.fill(0)
                }
            }
        }
        return results
    }

    private fun findSynaFolder(token: String): String? {
        val query = "name='${DriveManifest.driveQueryLiteral(DriveManifest.FOLDER_NAME)}' and mimeType='application/vnd.google-apps.folder' and trashed=false and 'root' in parents"
        return listDriveFileIds(token, query)?.firstOrNull()
    }

    /**
     * Reads a Drive file in bounded byte ranges. Each range is verified against
     * manifest chunk digests when present; the reassembled bytes must match the
     * authoritative full-file SHA-256. Servers that ignore Range fall back to a
     * single bounded body with the same full-hash check.
     */
    private fun downloadDriveChunked(
        token: String,
        fileId: String,
        expectedHash: String,
        expectedChunks: List<ChunkIntegrity.ByteChunk>
    ): ByteArray? {
        if (expectedChunks.isNotEmpty()) {
            val total = expectedChunks.maxOf { it.offset + it.length }
            if (total <= 0L || total > 32L * 1024 * 1024) return null
            val out = ByteArray(total.toInt())
            for (chunk in expectedChunks) {
                val end = chunk.offset + chunk.length - 1
                val request = Request.Builder()
                    .url("https://www.googleapis.com/drive/v3/files/${enc(fileId)}?alt=media")
                    .header("Authorization", "Bearer $token")
                    .header("Range", "bytes=${chunk.offset}-$end").get().build()
                val bytes = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return null
                    val body = response.body ?: return null
                    if (body.contentLength() > 32L * 1024 * 1024) return null
                    if (response.code == 200) {
                        val whole = body.bytes().takeIf { it.size <= 32 * 1024 * 1024 } ?: return null
                        if (!sha256(whole).equals(expectedHash, true)) { whole.fill(0); return null }
                        return whole
                    }
                    if (response.code != 206) return null
                    val part = body.bytes()
                    if (!ChunkIntegrity.verifyByteChunk(part, chunk)) return null
                    part
                } ?: return null
                if (bytes.size == out.size && chunk.offset == 0L && chunk.index == 0 && bytes.size != chunk.length) {
                    // 200 response already contains the full verified body.
                    return bytes
                }
                System.arraycopy(bytes, 0, out, chunk.offset.toInt(), bytes.size)
                bytes.fill(0)
            }
            if (!sha256(out).equals(expectedHash, true)) { out.fill(0); return null }
            return out
        }
        val out = ByteArrayOutputStream()
        var offset = 0L
        var total = -1L
        while (total < 0L || offset < total) {
            val end = offset + ChunkIntegrity.DRIVE_CHUNK_BYTES - 1
            val request = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files/${enc(fileId)}?alt=media")
                .header("Authorization", "Bearer $token")
                .header("Range", "bytes=$offset-$end").get().build()
            val result = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (body.contentLength() > 32L * 1024 * 1024) return null
                val bytes = body.bytes()
                if (bytes.size > 32 * 1024 * 1024) return null
                if (response.code == 200) {
                    if (offset != 0L) return null
                    if (!sha256(bytes).equals(expectedHash, true)) { bytes.fill(0); return null }
                    return bytes
                }
                if (response.code != 206 || bytes.isEmpty()) return null
                val range = response.header("Content-Range").orEmpty()
                val parsedTotal = range.substringAfter('/', "-").toLongOrNull() ?: return null
                if (parsedTotal <= 0L || parsedTotal > 32L * 1024 * 1024) return null
                if (offset + bytes.size > parsedTotal) return null
                total = parsedTotal
                bytes
            } ?: return null
            out.write(result)
            result.fill(0)
            offset += result.size
        }
        val full = out.toByteArray()
        if (!sha256(full).equals(expectedHash, true)) { full.fill(0); return null }
        return full
    }

    private fun downloadManifest(token: String, folderId: String): JSONObject? {
        val query = "name='${DriveManifest.driveQueryLiteral(DriveManifest.FILE_NAME)}' and trashed=false and '${DriveManifest.driveQueryLiteral(folderId)}' in parents"
        val manifestId = listDriveFileIds(token, query)?.firstOrNull() ?: return null
        val request = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/${enc(manifestId)}?alt=media")
            .header("Authorization", "Bearer $token").get().build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
        }
    }

    fun archivePrivate(record: PrivateModeManager.EncryptedPrivateRecord, accounts: CloudAccountManager): String? {
        val token = accounts.pcloudToken() ?: return null
        val host = accounts.pcloudHost().trimEnd('/')
        val requestBody = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("nopartial", "1").addFormDataPart("filename", "syna-private-${record.id}.enc")
            .addFormDataPart("file", "syna-private-${record.id}.enc", record.ciphertext.toRequestBody("application/octet-stream".toMediaType())).build()
        val url = "$host/uploadfile?access_token=${enc(token)}"
        val request = Request.Builder().url(url).post(requestBody).build()
        val responseJson = client.newCall(request).execute().use { if (!it.isSuccessful) return null else JSONObject(it.body?.string().orEmpty()) }
        if (responseJson.optInt("result", -1) != 0) return null
        val metadata = responseJson.optJSONArray("metadata")?.optJSONObject(0) ?: return null
        val fileId = metadata.optLong("fileid", 0L)
        if (fileId <= 0L) return null
        val linkRequest = Request.Builder().url("$host/getfilelink?access_token=${enc(token)}&fileid=$fileId&forcedownload=1").get().build()
        val link = client.newCall(linkRequest).execute().use { if (!it.isSuccessful) return null else JSONObject(it.body?.string().orEmpty()) }
        if (link.optInt("result", -1) != 0) return null
        val fileHost = link.optJSONArray("hosts")?.optString(0).orEmpty(); val path = link.optString("path")
        if (fileHost.isBlank() || path.isBlank()) return null
        val downloaded = client.newCall(Request.Builder().url("https://$fileHost$path").get().build()).execute().use { if (!it.isSuccessful) return null else it.body?.bytes() ?: return null }
        val hash = sha256(downloaded); downloaded.fill(0)
        return if (hash.equals(record.ciphertextSha256, true)) fileId.toString() else null
    }

    /** Downloads ciphertext only. Plaintext is decrypted by PrivateModeManager after device authentication. */
    fun downloadPrivate(remoteId: String, accounts: CloudAccountManager): ByteArray? {
        val fileId = remoteId.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val token = accounts.pcloudToken() ?: return null
        val host = accounts.pcloudHost().trimEnd('/')
        val linkRequest = Request.Builder().url("$host/getfilelink?access_token=${enc(token)}&fileid=$fileId&forcedownload=1").get().build()
        val link = client.newCall(linkRequest).execute().use { if (!it.isSuccessful) return null else JSONObject(it.body?.string().orEmpty()) }
        if (link.optInt("result", -1) != 0) return null
        val fileHost = link.optJSONArray("hosts")?.optString(0).orEmpty()
        val path = link.optString("path")
        if (fileHost.isBlank() || path.isBlank()) return null
        return client.newCall(Request.Builder().url("https://$fileHost$path").get().build()).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.bytes()?.takeIf { it.size <= 2 * 1024 * 1024 }
        }
    }

    private data class DriveQuota(val used: Long, val limit: Long)
    private fun driveQuota(token: String): DriveQuota? {
        val req = Request.Builder().url("https://www.googleapis.com/drive/v3/about?fields=storageQuota(limit,usage)").header("Authorization", "Bearer $token").get().build()
        return client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty()).optJSONObject("storageQuota")?.let {
                DriveQuota(
                    it.optString("usage").toLongOrNull() ?: return@let null,
                    // Drive may omit `limit` for unlimited storage; treat that as no cap
                    // so the safety check below does not reject a valid upload.
                    it.optString("limit").toLongOrNull() ?: 0L
                )
            }
        }
    }

    /** Finds or creates the dedicated SYNA folder inside the authorized account's Drive root. */
    private fun ensureSynaFolder(token: String): String? {
        val query = "name='${DriveManifest.driveQueryLiteral(DriveManifest.FOLDER_NAME)}' and mimeType='application/vnd.google-apps.folder' and trashed=false and 'root' in parents"
        listDriveFileIds(token, query)?.firstOrNull()?.let { return it }
        val metadata = JSONObject()
            .put("name", DriveManifest.FOLDER_NAME)
            .put("mimeType", "application/vnd.google-apps.folder")
            .put("appProperties", JSONObject().put("synaRole", "dataset_folder"))
        val request = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?fields=id")
            .header("Authorization", "Bearer $token")
            .post(jsonBody(metadata))
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optString("id").takeIf(String::isNotBlank)
        }
    }

    /** Idempotent upload keyed by the dataset UUID stored in Drive appProperties. */
    private fun upsertDriveFile(token: String, folderId: String, data: CentralMemory.DatasetToArchive, hash: String): String? {
        val appProperties = JSONObject().put("synaSha256", hash).put("synaDatasetId", data.id)
        val existing = listDriveFileIds(
            token,
            "appProperties has { key='synaDatasetId' and value='${DriveManifest.driveQueryLiteral(data.id)}' } and trashed=false and '${DriveManifest.driveQueryLiteral(folderId)}' in parents"
        )?.firstOrNull()
        if (existing != null) {
            val metadata = JSONObject().put("name", data.name).put("mimeType", data.mimeType).put("appProperties", appProperties)
            val metaRequest = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files/${enc(existing)}?fields=id")
                .header("Authorization", "Bearer $token").patch(jsonBody(metadata)).build()
            val metaOk = client.newCall(metaRequest).execute().use { it.isSuccessful }
            if (!metaOk) return null
            val mediaRequest = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files/${enc(existing)}?uploadType=media&fields=id")
                .header("Authorization", "Bearer $token")
                .patch(data.content.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            return client.newCall(mediaRequest).execute().use { response ->
                if (!response.isSuccessful) null
                else JSONObject(response.body?.string().orEmpty()).optString("id").takeIf(String::isNotBlank) ?: existing
            }
        }
        val metadata = JSONObject()
            .put("name", data.name)
            .put("mimeType", data.mimeType)
            .put("parents", JSONArray().put(folderId))
            .put("appProperties", appProperties)
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(metadata.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addPart(data.content.toRequestBody("application/octet-stream".toMediaType())).build()
        val request = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
            .header("Authorization", "Bearer $token").post(body).build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty()).optString("id").takeIf(String::isNotBlank)
        }
    }

    /** Updates the versioned manifest in the SYNA folder after a verified upload. */
    private fun updateManifest(token: String, folderId: String, entry: JSONObject): Int? {
        val query = "name='${DriveManifest.driveQueryLiteral(DriveManifest.FILE_NAME)}' and trashed=false and '${DriveManifest.driveQueryLiteral(folderId)}' in parents"
        val existingId = listDriveFileIds(token, query)?.firstOrNull()
        val previous = if (existingId != null) {
            val download = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files/${enc(existingId)}?alt=media")
                .header("Authorization", "Bearer $token").get().build()
            client.newCall(download).execute().use { response ->
                if (!response.isSuccessful) return null
                runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            }
        } else null
        val next = DriveManifest.nextManifest(previous, entry)
        val version = next.optInt("manifestVersion", 0).takeIf { it > 0 } ?: return null
        val bytes = next.toString().toByteArray(Charsets.UTF_8)
        return if (existingId != null) {
            val request = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files/${enc(existingId)}?uploadType=media&fields=id")
                .header("Authorization", "Bearer $token")
                .patch(bytes.toRequestBody(DriveManifest.MIME_TYPE.toMediaType())).build()
            client.newCall(request).execute().use { if (it.isSuccessful) version else null }
        } else {
            val metadata = JSONObject()
                .put("name", DriveManifest.FILE_NAME)
                .put("mimeType", DriveManifest.MIME_TYPE)
                .put("parents", JSONArray().put(folderId))
                .put("appProperties", JSONObject().put("synaRole", "dataset_manifest").put("synaManifestVersion", version))
            val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(metadata.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .addPart(bytes.toRequestBody(DriveManifest.MIME_TYPE.toMediaType())).build()
            val request = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
                .header("Authorization", "Bearer $token").post(body).build()
            client.newCall(request).execute().use { if (it.isSuccessful) version else null }
        }
    }

    private fun listDriveFileIds(token: String, query: String): List<String>? {
        val request = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?q=${enc(query)}&pageSize=10&fields=${enc("files(id,name)")}")
            .header("Authorization", "Bearer $token").get().build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val files = JSONObject(response.body?.string().orEmpty()).optJSONArray("files") ?: return emptyList()
            (0 until files.length()).mapNotNull { files.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank) }
        }
    }

    private fun jsonBody(value: JSONObject) =
        value.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

    private fun downloadDrive(token: String, id: String): ByteArray? {
        val request = Request.Builder().url("https://www.googleapis.com/drive/v3/files/${enc(id)}?alt=media").header("Authorization", "Bearer $token").get().build()
        return client.newCall(request).execute().use { if (!it.isSuccessful) null else it.body?.bytes()?.takeIf { bytes -> bytes.size <= 32 * 1024 * 1024 } }
    }
    private fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
}
