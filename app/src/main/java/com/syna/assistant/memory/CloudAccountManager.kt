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
import java.io.IOException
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

/** Cache surface used by the Drive archive service; CentralMemory implements it in production. */
internal interface CloudArchiveCacheStore {
    fun get(remoteReference: String): CentralMemory.CachedCloudDataset?
    fun put(remoteReference: String, datasetId: String, name: String, mimeType: String, sha256: String, payload: ByteArray): Boolean
    fun importDiscoveredArchives(account: Int, archives: List<DriveManifest.DiscoveredArchive>): Int
}

internal class CentralMemoryCloudArchiveCache(private val memory: CentralMemory) : CloudArchiveCacheStore {
    override fun get(remoteReference: String): CentralMemory.CachedCloudDataset? =
        memory.getCloudRetrievalCache(remoteReference)
    override fun put(remoteReference: String, datasetId: String, name: String, mimeType: String, sha256: String, payload: ByteArray): Boolean =
        memory.putCloudRetrievalCache(remoteReference, datasetId, name, mimeType, sha256, payload)
    override fun importDiscoveredArchives(account: Int, archives: List<DriveManifest.DiscoveredArchive>): Int =
        memory.importDiscoveredCloudArchives(account, archives)
}

/** Uploads Normal Mode datasets only; retains local originals until a full remote SHA-256 readback succeeds. */
class CloudArchiveService internal constructor(
    private val tokenProvider: (Int) -> String?,
    private val client: OkHttpClient = defaultHttpClient(),
    private val cache: CloudArchiveCacheStore? = null
) {
    constructor(
        accounts: CloudAccountManager,
        client: OkHttpClient = defaultHttpClient(),
        cacheStore: CentralMemory? = null
    ) : this(
        tokenProvider = accountTokenProvider(accounts),
        client = client,
        cache = cacheStore?.let(::CentralMemoryCloudArchiveCache)
    )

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

    /** Redacted structured outcome for automatic Drive fallback and diagnostics. */
    data class DriveSearchResult(
        val chunks: List<RetrievedChunk> = emptyList(),
        val status: String = "no_matching_archive",
        val unavailableReason: String = "",
        val partialReasons: List<String> = emptyList(),
        val authenticatedAccounts: Int = 0,
        val foldersScanned: Int = 0,
        val manifestsVerified: Int = 0,
        val archiveCandidates: Int = 0,
        val archivesRetrieved: Int = 0,
        val chunksDownloaded: Int = 0,
        val chunksFromCache: Int = 0,
        val integrityFailures: Int = 0,
        val integrityReasons: List<String> = emptyList(),
        val retries: Int = 0,
        val transientFailures: Int = 0,
        val authUnavailable: Boolean = false,
        val networkUnavailable: Boolean = false,
        val cancelled: Boolean = false,
        val exceptionTypes: List<String> = emptyList(),
        val failedSteps: List<String> = emptyList(),
        val httpFailureCodes: List<Int> = emptyList()
    )

    private data class ArchiveCandidate(
        val account: Int, val folderId: String, val score: Double, val entry: JSONObject
    )
    private data class LocatedManifest(val id: String, val json: JSONObject?)
    private data class ArchiveRetrievalOutcome(
        val dataset: RetrievedDataset? = null,
        val failureCode: String = ""
    )

    /** Per-search counters. Never stores query text, tokens, file names or archive contents. */
    private class DriveSearchContext {
        var isExternallyCancelled: () -> Boolean = { false }
        var authenticatedAccounts = 0
        var foldersScanned = 0
        var manifestsVerified = 0
        var archiveCandidates = 0
        var archivesRetrieved = 0
        var integrityFailures = 0
        var authFailures = 0
        var retries = 0
        var transientFailures = 0
        var networkUnavailable = false
        var cancelled = false
        val integrityReasons = LinkedHashSet<String>()
        val exceptionTypes = LinkedHashSet<String>()
        val failedSteps = LinkedHashSet<String>()
        val httpFailureCodes = LinkedHashSet<Int>()

        fun recordHttpFailure(code: Int, step: String) {
            if (code >= 400) httpFailureCodes += code
            failedSteps += step.take(48)
            if (code == 401 || code == 403) authFailures++
        }

        fun recordException(error: Throwable, step: String) {
            exceptionTypes += error.javaClass.simpleName.take(80).ifBlank { "Exception" }
            failedSteps += step.take(48)
        }

        fun recordFailure(step: String) {
            failedSteps += step.take(48)
        }

        fun recordAuthFailure(step: String) {
            authFailures++
            failedSteps += step.take(48)
        }

        fun recordIntegrityFailure(reason: String) {
            integrityFailures++
            integrityReasons += reason.take(80)
            failedSteps += "integrity_check".take(48)
        }

        fun finalize(chunks: List<RetrievedChunk>): DriveSearchResult {
            val boundedChunks = chunks.take(32)
            val partial = LinkedHashSet<String>()
            if (authenticatedAccounts > 0 && authFailures > 0) partial += "auth_unavailable"
            if (networkUnavailable) partial += "network_unavailable"
            if (integrityFailures > 0) partial += "integrity_failure"
            val status = when {
                cancelled -> "cancelled"
                boundedChunks.isNotEmpty() -> "success"
                (authenticatedAccounts == 0 || authFailures > 0) -> "auth_unavailable"
                networkUnavailable -> "network_unavailable"
                integrityFailures > 0 -> "integrity_failure"
                exceptionTypes.isNotEmpty() -> "exception"
                archiveCandidates > 0 || failedSteps.any { it.contains("manifest") || it == "folder_scan" } -> "unavailable"
                else -> "no_matching_archive"
            }
            val unavailableReason = when {
                boundedChunks.isNotEmpty() -> ""
                status == "auth_unavailable" -> "Google Drive authentication is unavailable"
                status == "network_unavailable" -> "Google Drive network or service is unavailable"
                status == "integrity_failure" -> "Google Drive archive failed integrity verification"
                status == "cancelled" -> "Google Drive archive check was cancelled"
                status == "exception" -> "Google Drive archive check failed with an exception"
                status == "unavailable" && archiveCandidates > 0 -> "a matching archive existed but no verified excerpt could be loaded"
                status == "unavailable" -> "Google Drive archive metadata could not be checked"
                else -> ""
            }
            if (boundedChunks.isEmpty() && archiveCandidates > 0 && status == "no_matching_archive") {
                // Defensive; archive candidates without verified chunks should never look like a clean miss.
                return DriveSearchResult(
                    chunks = emptyList(),
                    status = "unavailable",
                    unavailableReason = "a matching archive existed but no verified excerpt could be loaded",
                    partialReasons = partial.toList(),
                    authenticatedAccounts = authenticatedAccounts,
                    foldersScanned = foldersScanned,
                    manifestsVerified = manifestsVerified,
                    archiveCandidates = archiveCandidates,
                    archivesRetrieved = archivesRetrieved,
                    chunksDownloaded = 0,
                    chunksFromCache = 0,
                    integrityFailures = integrityFailures,
                    integrityReasons = integrityReasons.take(12).toList(),
                    retries = retries,
                    transientFailures = transientFailures,
                    authUnavailable = (!cancelled && authenticatedAccounts == 0) || authFailures > 0,
                    networkUnavailable = networkUnavailable,
                    cancelled = cancelled,
                    exceptionTypes = exceptionTypes.take(10).toList(),
                    failedSteps = failedSteps.take(16).toList(),
                    httpFailureCodes = httpFailureCodes.take(10).toList()
                )
            }
            return DriveSearchResult(
                chunks = boundedChunks,
                status = status,
                unavailableReason = unavailableReason,
                partialReasons = partial.toList(),
                authenticatedAccounts = authenticatedAccounts,
                foldersScanned = foldersScanned,
                manifestsVerified = manifestsVerified,
                archiveCandidates = archiveCandidates,
                archivesRetrieved = archivesRetrieved,
                chunksDownloaded = boundedChunks.size,
                chunksFromCache = boundedChunks.count { it.fromCache },
                integrityFailures = integrityFailures,
                integrityReasons = integrityReasons.take(12).toList(),
                retries = retries,
                transientFailures = transientFailures,
                authUnavailable = (!cancelled && authenticatedAccounts == 0) || authFailures > 0,
                networkUnavailable = networkUnavailable,
                cancelled = cancelled,
                exceptionTypes = exceptionTypes.take(10).toList(),
                failedSteps = failedSteps.take(16).toList(),
                httpFailureCodes = httpFailureCodes.take(10).toList()
            )
        }
    }

    private fun driveToken(account: Int): String? =
        runCatching { tokenProvider(account) }.getOrNull()?.takeIf(String::isNotBlank)

    fun archiveDataset(dataset: CentralMemory.DatasetToArchive, safetyBufferBytes: Long = 50L * 1024 * 1024): VerifiedArchive? {
        val hash = sha256(dataset.content)
        if (!hash.equals(dataset.sha256, true)) return null
        for (account in 1..2) {
            val token = driveToken(account) ?: continue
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
            val entry = DriveManifest.archiveEntry(
                datasetId = dataset.id,
                name = dataset.name,
                mimeType = dataset.mimeType,
                sha256 = verified,
                fileId = id,
                account = account,
                archivedAt = now,
                createdAt = dataset.createdAt,
                chunkSize = ChunkIntegrity.DRIVE_CHUNK_BYTES,
                chunks = chunkEntries,
                metadata = DriveManifest.normalizedMetadata(dataset.metadata)
            )
            val manifestVersion = updateManifest(token, folderId, entry) ?: continue
            return VerifiedArchive("drive:$account:$id", verified, account, manifestVersion)
        }
        return null
    }

    /**
     * Fetches only a previously verified Drive archive. A verified temporary local cache
     * may satisfy the request for 3 days; on a miss or expiry the file metadata, versioned
     * manifest and downloaded SHA-256 must all agree before bytes are cached or returned.
     */
    fun retrieveDriveArchive(remoteReference: String): RetrievedDataset? =
        retrieveDriveArchiveInternal(remoteReference, null).dataset

    private fun retrieveDriveArchiveInternal(
        remoteReference: String,
        ctx: DriveSearchContext?
    ): ArchiveRetrievalOutcome {
        fun failed(code: String): ArchiveRetrievalOutcome {
            ctx?.recordFailure(code)
            return ArchiveRetrievalOutcome(failureCode = code)
        }
        val parts = remoteReference.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != "drive") return failed("invalid_reference")
        val account = parts[1].toIntOrNull()?.takeIf { it in 1..2 } ?: return failed("invalid_account")
        val fileId = parts[2].takeIf { it.isNotBlank() && it.length <= 256 && it.none { ch -> ch.isWhitespace() || ch == '/' } }
            ?: return failed("invalid_file")
        cache?.get(remoteReference)?.let { cached ->
            val cacheValid = cached.remoteReference == remoteReference && cached.payload.isNotEmpty() &&
                sha256(cached.payload).equals(cached.sha256, true)
            if (cacheValid) {
                return ArchiveRetrievalOutcome(
                    RetrievedDataset(cached.datasetId, cached.name, cached.mimeType, remoteReference, cached.payload, fromCache = true)
                )
            }
            cached.payload.fill(0)
            if (ctx != null) ctx.recordIntegrityFailure("cache_sha256_mismatch")
        }
        val token = driveToken(account) ?: run {
            ctx?.recordAuthFailure("token_unavailable")
            return ArchiveRetrievalOutcome(failureCode = "token_unavailable")
        }
        val metadata = getFileMetadata(token, fileId, ctx) ?: return failed("metadata_unavailable")
        if (metadata.optBoolean("trashed", false)) return failed("archive_trashed")
        val props = metadata.optJSONObject("appProperties") ?: return failed("metadata_properties_missing")
        val expectedHash = props.optString("synaSha256").trim().takeIf { DriveManifest.isSha256(it) }
            ?: return failed("metadata_hash_invalid")
        val datasetId = props.optString("synaDatasetId").trim().takeIf(String::isNotBlank)
            ?: return failed("metadata_dataset_missing")
        val parentId = metadata.optJSONArray("parents")?.optString(0)?.takeIf(String::isNotBlank)
            ?: return failed("metadata_parent_missing")
        // Only files still living inside a verified SYNA-owned folder are accepted.
        if (!isSynaOwnedFolder(token, parentId, ctx)) {
            ctx?.recordIntegrityFailure("folder_ownership_verification_failed")
            return ArchiveRetrievalOutcome(failureCode = "folder_ownership_verification_failed")
        }
        val manifest = loadManifestForFolder(token, parentId, account, repair = false, ctx = ctx)
        val manifestVerified = DriveManifest.verifiedEntry(manifest, datasetId, fileId, expectedHash)
        if (!manifestVerified) {
            // Backward compatibility for legacy archives whose manifest entry was missing
            // or interrupted: accept only the current file's own SYNA metadata, which
            // carries the same dataset id and SHA-256, inside the verified SYNA folder.
            val recovered = DriveManifest.recoveredEntryFromDriveMetadata(metadata, account)
            if (recovered == null || recovered.optString("datasetId") != datasetId ||
                recovered.optString("sha256") != expectedHash || recovered.optString("fileId") != fileId) {
                ctx?.recordIntegrityFailure("manifest_identity_verification_failed")
                return ArchiveRetrievalOutcome(failureCode = "manifest_identity_verification_failed")
            }
        }
        val expectedChunks = DriveManifest.chunkDescriptorsFor(manifest, datasetId, fileId)
        val bytes = downloadDriveChunked(token, fileId, expectedHash, expectedChunks, ctx)
            ?: return failed("chunk_download_failed")
        if (!sha256(bytes).equals(expectedHash, true)) {
            bytes.fill(0)
            ctx?.recordIntegrityFailure("full_sha256_mismatch")
            return ArchiveRetrievalOutcome(failureCode = "full_sha256_mismatch")
        }
        val name = metadata.optString("name")
        val mimeType = metadata.optString("mimeType", "application/octet-stream")
        runCatching { cache?.put(remoteReference, datasetId, name, mimeType, expectedHash, bytes) }
        return ArchiveRetrievalOutcome(
            RetrievedDataset(datasetId, name, mimeType, remoteReference, bytes, fromCache = false)
        )
    }

    /**
     * Automatic Drive fallback: discovers SYNA-owned folders/manifests in every connected
     * account, rebuilds local archive metadata from manifest entries, then downloads only
     * matching archives through the integrity-verified chunked path. Stored account slots
     * are ignored for source references; the current account's token is always used.
     */
    fun searchDriveArchives(query: String, maxArchives: Int = 3, maxChunksPerArchive: Int = 4): List<RetrievedChunk> =
        searchDriveArchivesDetailed(query, maxArchives = maxArchives, maxChunksPerArchive = maxChunksPerArchive).chunks

    /**
     * Same bounded fallback as [searchDriveArchives], additionally returning a redacted
     * structured status for diagnostics and unavailable-archive prompt notices.
     */
    fun searchDriveArchivesDetailed(
        query: String,
        requestId: String = "",
        maxArchives: Int = 3,
        maxChunksPerArchive: Int = 4,
        isCancelled: () -> Boolean = { false }
    ): DriveSearchResult {
        val ctx = DriveSearchContext()
        ctx.isExternallyCancelled = isCancelled
        val results = mutableListOf<RetrievedChunk>()
        val archiveLimit = maxArchives.coerceIn(1, 8)
        val chunksPerArchive = maxChunksPerArchive.coerceIn(1, 12)
        val maxResultChunks = archiveLimit * chunksPerArchive
        fun shouldStop(): Boolean {
            if (ctx.cancelled) return true
            if (ctx.isExternallyCancelled() || Thread.currentThread().isInterrupted) {
                ctx.cancelled = true
                ctx.recordFailure("cancelled")
                return true
            }
            return false
        }
        val candidates = mutableListOf<ArchiveCandidate>()
        for (account in 1..2) {
            if (shouldStop()) break
            val token = driveToken(account)
            if (token == null) {
                ctx.recordFailure("auth_unavailable")
                continue
            }
            ctx.authenticatedAccounts++
            val folders = runCatching { findSynaFolders(token, ctx) }.getOrElse { error ->
                ctx.recordException(error, "folder_discovery")
                emptyList()
            }
            ctx.foldersScanned += folders.size
            for (folderId in folders) {
                if (shouldStop()) break
                val manifest = runCatching {
                    loadManifestForFolder(token, folderId, account, repair = true, ctx = ctx)
                }.getOrElse { error ->
                    ctx.recordException(error, "manifest_load")
                    null
                }
                if (manifest == null) {
                    ctx.recordFailure("manifest_load")
                    continue
                }
                ctx.manifestsVerified++
                val discovered = DriveManifest.discoverableArchives(manifest, account)
                if (discovered.isNotEmpty()) {
                    runCatching { cache?.importDiscoveredArchives(account, discovered) }
                        .onFailure { ctx.recordException(it, "manifest_index_import") }
                }
                val ranked = runCatching { DriveManifest.rankedEntries(manifest, query, archiveLimit) }
                    .getOrElse { error ->
                        ctx.recordException(error, "manifest_rank")
                        emptyList()
                    }
                for ((score, entry) in ranked) {
                    if (DriveManifest.sourceReferenceFor(entry, account) != null) {
                        ctx.archiveCandidates++
                        candidates += ArchiveCandidate(account, folderId, score, entry)
                    }
                }
            }
        }
        candidates.sortWith(compareByDescending<ArchiveCandidate> { it.score }
            .thenByDescending { it.entry.optLong("archivedAt", 0L) }
            .thenBy { it.account }
            .thenBy { it.entry.optString("datasetId") })
        val seenRefs = mutableSetOf<String>()
        val seenDatasets = mutableSetOf<String>()
        var archiveAttempts = 0
        // Strictly bounded: at most maxArchives archive downloads are attempted and at
        // most maxArchives * maxChunksPerArchive chunks enter the prompt context.
        for (candidate in candidates) {
            if (shouldStop()) break
            if (results.size >= maxResultChunks || ctx.archivesRetrieved >= archiveLimit || archiveAttempts >= archiveLimit) break
            val remoteReference = DriveManifest.sourceReferenceFor(candidate.entry, candidate.account) ?: continue
            if (!seenRefs.add(remoteReference)) continue
            val datasetIdentity = candidate.entry.optString("datasetId") + ":" +
                candidate.entry.optString("sha256").lowercase()
            if (!seenDatasets.add(datasetIdentity)) continue
            archiveAttempts++
            val outcome = runCatching { retrieveDriveArchiveInternal(remoteReference, ctx) }
                .getOrElse { error ->
                    ctx.recordException(error, "archive_retrieve")
                    ArchiveRetrievalOutcome(failureCode = "archive_retrieve")
                }
            val retrieved = outcome.dataset ?: continue
            ctx.archivesRetrieved++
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
                }.getOrNull()
                if (text == null) {
                    ctx.recordFailure("text_decode_failed")
                    continue
                }
                if (MemoryStoragePolicy.appearsToContainSecret(text)) continue
                val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text))
                if (!ContentChunker.verify(chunks)) {
                    ctx.recordIntegrityFailure("text_chunk_integrity_failed")
                    continue
                }
                val selected = RelevantChunkSelector.select(chunks, query, chunksPerArchive)
                val contentSha = sha256(retrieved.content)
                for ((chunk, _) in selected) {
                    if (results.size >= maxResultChunks) break
                    if (!ContentChunker.verify(listOf(chunk))) {
                        ctx.recordIntegrityFailure("chunk_hash_verification_failed")
                        continue
                    }
                    results += RetrievedChunk(
                        datasetId = retrieved.datasetId,
                        name = retrieved.name,
                        mimeType = retrieved.mimeType,
                        sourceReference = retrieved.sourceReference,
                        chunkIndex = chunk.index,
                        text = chunk.text,
                        chunkSha256 = chunk.sha256,
                        contentSha256 = contentSha,
                        fromCache = retrieved.fromCache
                    )
                }
            } finally {
                retrieved.content.fill(0)
            }
        }
        return ctx.finalize(results)
    }

    /**
     * Re-discovers every SYNA manifest in connected accounts and rebuilds local
     * metadata-only archive index rows. Used after reconnect/startup and is idempotent.
     */
    fun syncDriveManifestIndex(): JSONObject {
        var accountsSynced = 0
        var foldersScanned = 0
        var discoveredTotal = 0
        var importedTotal = 0
        for (account in 1..2) {
            val token = driveToken(account) ?: continue
            val folders = runCatching { findSynaFolders(token) }.getOrNull().orEmpty()
            if (folders.isEmpty()) continue
            accountsSynced++
            for (folderId in folders) {
                foldersScanned++
                val manifest = runCatching { loadManifestForFolder(token, folderId, account, repair = true) }.getOrNull() ?: continue
                val discovered = DriveManifest.discoverableArchives(manifest, account)
                discoveredTotal += discovered.size
                importedTotal += runCatching { cache?.importDiscoveredArchives(account, discovered) ?: 0 }.getOrDefault(0)
            }
        }
        return JSONObject().put("accounts", accountsSynced).put("folders", foldersScanned)
            .put("discovered", discoveredTotal).put("imported", importedTotal)
    }

    /** Marker-scoped discovery first; legacy root folder is accepted only after verifying SYNA content. */
    private fun findSynaFolders(token: String, ctx: DriveSearchContext? = null): List<String> {
        val out = LinkedHashSet<String>()
        val direct = listDriveFileIds(token, DriveManifest.folderQuery(), ctx)
        if (direct == null) ctx?.recordFailure("folder_scan") else out.addAll(direct)
        val legacy = listDriveFileIds(token, DriveManifest.legacyFolderNameQuery(), ctx)
        if (legacy == null) {
            ctx?.recordFailure("legacy_folder_scan")
        } else {
            legacy.forEach { candidate ->
                if (candidate !in out && isVerifiedLegacySynaFolder(token, candidate, ctx)) out.add(candidate)
            }
        }
        return out.toList()
    }

    private fun isVerifiedLegacySynaFolder(token: String, folderId: String, ctx: DriveSearchContext? = null): Boolean {
        // A pre-marker folder named "SYNA" is accepted only when it actually contains
        // files carrying SYNA's private dataset identity properties. A folder that merely
        // has the same name (even with an unrelated syna-manifest.json name) is ignored.
        val files = listDriveMetadata(token, DriveManifest.datasetFilesQuery(folderId), ctx = ctx)
        if (files == null) ctx?.recordFailure("legacy_folder_verify")
        return files?.isNotEmpty() == true
    }

    private fun isSynaOwnedFolder(token: String, folderId: String, ctx: DriveSearchContext? = null): Boolean {
        val meta = getFileMetadata(token, folderId, ctx) ?: return false
        if (meta.optBoolean("trashed", false)) return false
        if (meta.optString("mimeType") != "application/vnd.google-apps.folder") return false
        if (meta.optJSONObject("appProperties")?.optString("synaRole") == DriveManifest.FOLDER_ROLE) return true
        if (meta.optString("name") != DriveManifest.FOLDER_NAME) return false
        return isVerifiedLegacySynaFolder(token, folderId, ctx)
    }

    private fun locateManifest(token: String, folderId: String, ctx: DriveSearchContext? = null): LocatedManifest? {
        val id = listDriveFileIds(token, DriveManifest.manifestInFolderQuery(folderId), ctx)?.firstOrNull()
            ?: listDriveFileIds(token, DriveManifest.manifestFileNameInFolderQuery(folderId), ctx)?.firstOrNull()
            ?: return null
        val json = downloadJson(token, id, ctx)
        if (json == null) {
            ctx?.recordFailure("manifest_download")
            return null
        }
        if (!DriveManifest.isValidManifest(json)) {
            ctx?.recordFailure("manifest_invalid")
            return null
        }
        return LocatedManifest(id, json)
    }

    private fun loadManifestForFolder(
        token: String,
        folderId: String,
        account: Int,
        repair: Boolean,
        ctx: DriveSearchContext? = null
    ): JSONObject? {
        val located = runCatching { locateManifest(token, folderId, ctx) }.getOrNull()
        val manifest = located?.json
        val recovered = runCatching { recoverEntriesFromFolder(token, folderId, account, ctx) }.getOrNull().orEmpty()
        val merged = if (recovered.isEmpty()) manifest else DriveManifest.mergeRecoveredEntries(manifest, recovered)
        val changed = merged != null && (manifest == null ||
            merged.optInt("manifestVersion", 0) > manifest.optInt("manifestVersion", 0))
        if (changed && repair) {
            // This folder was already verified as SYNA-owned. Create a discoverable
            // index if missing, or repair SYNA's own corrupt/interrupted manifest file;
            // unrelated Drive folders and files are never touched.
            runCatching { persistManifest(token, folderId, located?.id, merged!!) }
                .onFailure { ctx?.recordException(it, "manifest_repair") }
        }
        return merged
    }

    /** Recovers entries whose dataset file exists but whose manifest update was interrupted/missing. */
    private fun recoverEntriesFromFolder(
        token: String,
        folderId: String,
        account: Int,
        ctx: DriveSearchContext? = null
    ): List<JSONObject> {
        val files = listDriveMetadata(token, DriveManifest.datasetFilesQuery(folderId), ctx = ctx) ?: return emptyList()
        val byDatasetId = LinkedHashMap<String, JSONObject>()
        for (meta in files) {
            val parents = meta.optJSONArray("parents")
            if (parents != null && (0 until parents.length()).none { parents.optString(it) == folderId }) continue
            val entry = DriveManifest.recoveredEntryFromDriveMetadata(meta, account) ?: continue
            val datasetId = entry.optString("datasetId")
            val prior = byDatasetId[datasetId]
            if (prior == null || entry.optLong("archivedAt", 0L) >= prior.optLong("archivedAt", 0L)) {
                byDatasetId[datasetId] = entry
            }
        }
        return byDatasetId.values.toList()
    }

    /**
     * Executes one GET request. Only transient transport failures (IOException/timeouts)
     * and transient HTTP statuses (429/5xx) are retried with bounded backoff. Auth,
     * ownership and integrity failures are never retried. Context metadata contains
     * only fixed step names, class names and status codes — never URLs, tokens or data.
     */
    private fun <T> executeDriveCall(
        request: Request,
        ctx: DriveSearchContext?,
        step: String,
        retryTransient: Boolean = true,
        block: (okhttp3.Response) -> T?
    ): T? {
        if (ctx == null) {
            return client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else block(response)
            }
        }
        var attempt = 0
        while (true) {
            if (ctx.cancelled || ctx.isExternallyCancelled() || Thread.currentThread().isInterrupted) {
                ctx.cancelled = true
                ctx.recordFailure("cancelled")
                return null
            }
            var retry = false
            try {
                val value = client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code >= 400 || !response.isSuccessful) {
                        ctx.recordHttpFailure(code, step)
                        if (retryTransient && isTransientDriveHttp(code)) {
                            ctx.transientFailures++
                            if (attempt < MAX_DRIVE_RETRIES) {
                                retry = true
                                null
                            } else {
                                ctx.networkUnavailable = true
                                null
                            }
                        } else {
                            null
                        }
                    } else {
                        block(response)
                    }
                }
                if (!retry) return value
            } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted) {
                    ctx.cancelled = true
                    ctx.recordFailure("cancelled")
                    return null
                }
                ctx.recordException(e, step)
                ctx.transientFailures++
                if (attempt < MAX_DRIVE_RETRIES) {
                    retry = true
                } else {
                    ctx.networkUnavailable = true
                    return null
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                ctx.cancelled = true
                ctx.recordFailure("cancelled")
                return null
            } catch (e: Throwable) {
                ctx.recordException(e, step)
                return null
            }
            if (retry) {
                attempt++
                ctx.retries++
                if (!sleepBeforeDriveRetry(attempt, ctx)) return null
            } else {
                return null
            }
        }
    }

    private fun isTransientDriveHttp(code: Int): Boolean = code == 429 || code in 500..599

    private fun sleepBeforeDriveRetry(attempt: Int, ctx: DriveSearchContext): Boolean {
        val delayMs = minOf(1_000L, 150L * (1L shl (attempt - 1).coerceIn(0, 3)))
        return try {
            val deadline = System.nanoTime() + delayMs * 1_000_000L
            while (System.nanoTime() < deadline) {
                if (ctx.cancelled || ctx.isExternallyCancelled() || Thread.currentThread().isInterrupted) {
                    ctx.cancelled = true
                    ctx.recordFailure("cancelled")
                    return false
                }
                val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                Thread.sleep(minOf(remainingMs, 25L))
            }
            if (ctx.cancelled || ctx.isExternallyCancelled() || Thread.currentThread().isInterrupted) {
                ctx.cancelled = true
                ctx.recordFailure("cancelled")
                false
            } else true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ctx.cancelled = true
            ctx.recordFailure("cancelled")
            false
        }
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
        expectedChunks: List<ChunkIntegrity.ByteChunk>,
        ctx: DriveSearchContext? = null
    ): ByteArray? {
        val maxArchiveBytes = 32L * 1024 * 1024
        if (expectedChunks.isNotEmpty()) {
            val total = expectedChunks.maxOf { it.offset + it.length }
            if (total <= 0L || total > maxArchiveBytes) {
                ctx?.recordIntegrityFailure("manifest_chunk_layout_invalid")
                return null
            }
            val out = ByteArray(total.toInt())
            for (chunk in expectedChunks) {
                val end = chunk.offset + chunk.length - 1
                val request = Request.Builder()
                    .url("https://www.googleapis.com/drive/v3/files/${enc(fileId)}?alt=media")
                    .header("Authorization", "Bearer $token")
                    .header("Range", "bytes=${chunk.offset}-$end").get().build()
                val bytes = executeDriveCall(request, ctx, "chunk_download") { response ->
                    val body = response.body
                    if (body == null) {
                        ctx?.recordFailure("chunk_body_missing")
                        null
                    } else if (body.contentLength() > maxArchiveBytes) {
                        ctx?.recordIntegrityFailure("chunk_size_limit")
                        null
                    } else if (response.code == 200) {
                        val whole = body.bytes()
                        if (whole.size > maxArchiveBytes) {
                            whole.fill(0)
                            ctx?.recordIntegrityFailure("archive_size_limit")
                            null
                        } else if (!sha256(whole).equals(expectedHash, true)) {
                            whole.fill(0)
                            ctx?.recordIntegrityFailure("full_sha256_mismatch")
                            null
                        } else whole
                    } else if (response.code != 206) {
                        ctx?.recordFailure("chunk_unexpected_status")
                        null
                    } else {
                        val part = body.bytes()
                        if (!ChunkIntegrity.verifyByteChunk(part, chunk)) {
                            part.fill(0)
                            ctx?.recordIntegrityFailure("chunk_sha256_mismatch")
                            null
                        } else part
                    }
                } ?: return null
                if (bytes.size == out.size && chunk.offset == 0L && chunk.index == 0 && bytes.size != chunk.length) {
                    // 200 response already contains the full verified body.
                    return bytes
                }
                System.arraycopy(bytes, 0, out, chunk.offset.toInt(), bytes.size)
                bytes.fill(0)
            }
            if (!sha256(out).equals(expectedHash, true)) {
                out.fill(0)
                ctx?.recordIntegrityFailure("full_sha256_mismatch")
                return null
            }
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
            val downloaded = executeDriveCall(request, ctx, "chunk_download") { response ->
                val body = response.body
                if (body == null) {
                    ctx?.recordFailure("chunk_body_missing")
                    null
                } else if (body.contentLength() > maxArchiveBytes) {
                    ctx?.recordIntegrityFailure("chunk_size_limit")
                    null
                } else {
                    val bytes = body.bytes()
                    when {
                        bytes.size > maxArchiveBytes -> {
                            bytes.fill(0)
                            ctx?.recordIntegrityFailure("archive_size_limit")
                            null
                        }
                        response.code == 200 -> {
                            if (offset != 0L || !sha256(bytes).equals(expectedHash, true)) {
                                bytes.fill(0)
                                if (offset == 0L) ctx?.recordIntegrityFailure("full_sha256_mismatch")
                                null
                            } else bytes to -1L
                        }
                        response.code != 206 || bytes.isEmpty() -> {
                            bytes.fill(0)
                            ctx?.recordFailure("chunk_unexpected_status")
                            null
                        }
                        else -> {
                            val range = response.header("Content-Range").orEmpty()
                            val parsedTotal = range.substringAfter('/', "-").toLongOrNull()
                            if (parsedTotal == null || parsedTotal <= 0L || parsedTotal > maxArchiveBytes ||
                                offset + bytes.size > parsedTotal) {
                                bytes.fill(0)
                                ctx?.recordIntegrityFailure("content_range_invalid")
                                null
                            } else {
                                bytes to parsedTotal
                            }
                        }
                    }
                }
            } ?: return null
            val result = downloaded.first
            val totalSize = downloaded.second
            if (totalSize < 0L) return result
            if (totalSize > maxArchiveBytes) {
                result.fill(0)
                ctx?.recordIntegrityFailure("archive_size_limit")
                return null
            }
            out.write(result)
            result.fill(0)
            offset += result.size
            total = totalSize
        }
        val full = out.toByteArray()
        if (!sha256(full).equals(expectedHash, true)) {
            full.fill(0)
            ctx?.recordIntegrityFailure("full_sha256_mismatch")
            return null
        }
        return full
    }

    fun archivePrivate(record: PrivateModeManager.EncryptedPrivateRecord, accounts: CloudAccountManager): String? {
        val token = accounts.pcloudToken() ?: return null
        return archivePrivate(record, token, accounts.pcloudHost())
    }

    /**
     * Uploads encrypted ciphertext, then reads it back and verifies the SHA-256 digest
     * before reporting success. Transient 429/5xx and transport failures retry a bounded
     * number of times; the caller retains the local encrypted record whenever null is
     * returned so the reconciliation worker can retry later. Token/secret values are
     * never included in return values or diagnostics.
     */
    internal fun archivePrivate(record: PrivateModeManager.EncryptedPrivateRecord, token: String, host: String): String? {
        val base = host.trimEnd('/')
        val requestBody = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("nopartial", "1").addFormDataPart("filename", "syna-private-${record.id}.enc")
            .addFormDataPart("file", "syna-private-${record.id}.enc", record.ciphertext.toRequestBody("application/octet-stream".toMediaType())).build()
        val request = Request.Builder().url("$base/uploadfile?access_token=${enc(token)}").post(requestBody).build()
        val responseJson = executePcloudCall(request) { it.body?.string()?.let(::JSONObject) } ?: return null
        if (responseJson.optInt("result", -1) != 0) return null
        val metadata = responseJson.optJSONArray("metadata")?.optJSONObject(0) ?: return null
        val fileId = metadata.optLong("fileid", 0L)
        if (fileId <= 0L) return null
        val linkRequest = Request.Builder().url("$base/getfilelink?access_token=${enc(token)}&fileid=$fileId&forcedownload=1").get().build()
        val link = executePcloudCall(linkRequest) { it.body?.string()?.let(::JSONObject) } ?: return null
        if (link.optInt("result", -1) != 0) return null
        val fileHost = link.optJSONArray("hosts")?.optString(0).orEmpty()
        val path = link.optString("path")
        val downloadUrl = validatedPcloudFileUrl(fileHost, path) ?: return null
        val download = executePcloudCall(Request.Builder().url(downloadUrl).get().build()) { boundedBody(it) } ?: return null
        val hash = sha256(download); download.fill(0)
        return if (hash.equals(record.ciphertextSha256, true)) fileId.toString() else null
    }

    /** Downloads ciphertext only. Plaintext is decrypted by PrivateModeManager after device authentication. */
    fun downloadPrivate(remoteId: String, accounts: CloudAccountManager): ByteArray? {
        val token = accounts.pcloudToken() ?: return null
        return downloadPrivate(remoteId, token, accounts.pcloudHost())
    }

    internal fun downloadPrivate(remoteId: String, token: String, host: String): ByteArray? {
        val fileId = remoteId.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val base = host.trimEnd('/')
        val linkRequest = Request.Builder().url("$base/getfilelink?access_token=${enc(token)}&fileid=$fileId&forcedownload=1").get().build()
        val link = executePcloudCall(linkRequest) { it.body?.string()?.let(::JSONObject) } ?: return null
        if (link.optInt("result", -1) != 0) return null
        val fileHost = link.optJSONArray("hosts")?.optString(0).orEmpty()
        val path = link.optString("path")
        val downloadUrl = validatedPcloudFileUrl(fileHost, path) ?: return null
        return executePcloudCall(Request.Builder().url(downloadUrl).get().build()) { boundedBody(it) }
    }

    private fun boundedBody(response: okhttp3.Response): ByteArray? {
        val body = response.body ?: return null
        if (body.contentLength() > MAX_PCLOUD_ARCHIVE_BYTES) return null
        val bytes = response.peekBody(MAX_PCLOUD_ARCHIVE_BYTES + 1).bytes()
        return bytes.takeIf { it.size <= MAX_PCLOUD_ARCHIVE_BYTES }
    }

    /** Restricts file download URLs returned by pCloud to official pCloud HTTPS hosts. */
    private fun validatedPcloudFileUrl(fileHost: String, path: String): String? {
        val host = fileHost.trim().lowercase()
        if (host.isBlank() || host.contains(':') || host.contains('/') || host.contains('@')) return null
        if (host != "pcloud.com" && !host.endsWith(".pcloud.com")) return null
        if (!host.matches(Regex("[a-z0-9.-]+"))) return null
        if (!path.startsWith("/")) return null
        return "https://$host$path"
    }

    /**
     * Bounded retry for pCloud requests: only transient HTTP statuses (429/5xx) and
     * transport failures are retried. Auth/validation/integrity failures return null.
     */
    private fun <T> executePcloudCall(request: Request, block: (okhttp3.Response) -> T?): T? {
        var attempt = 0
        while (true) {
            var retry = false
            try {
                val outcome = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        if ((response.code == 429 || response.code in 500..599) && attempt < MAX_PCLOUD_RETRIES) {
                            retry = true
                            null
                        } else null
                    } else block(response)
                }
                if (!retry) return outcome
            } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted) return null
                if (attempt >= MAX_PCLOUD_RETRIES) return null
                retry = true
            }
            if (!retry) return null
            attempt++
            try {
                Thread.sleep(150L * attempt)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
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
        findSynaFolders(token).firstOrNull()?.let { return it }
        val metadata = JSONObject()
            .put("name", DriveManifest.FOLDER_NAME)
            .put("mimeType", "application/vnd.google-apps.folder")
            .put("appProperties", JSONObject().put("synaRole", DriveManifest.FOLDER_ROLE))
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
        val appProperties = JSONObject()
            .put("synaSha256", hash).put("synaDatasetId", data.id)
            .put("synaRole", DriveManifest.DATASET_ROLE)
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
        val located = locateManifest(token, folderId)
        if (located != null && located.json == null) return null
        val next = DriveManifest.nextManifest(located?.json, entry)
        if (located != null) next.put("manifestId", located.id)
        val version = next.optInt("manifestVersion", 0).takeIf { it > 0 } ?: return null
        return if (persistManifest(token, folderId, located?.id, next)) version else null
    }

    private fun persistManifest(token: String, folderId: String, existingId: String?, manifest: JSONObject): Boolean {
        val version = manifest.optInt("manifestVersion", 0)
        val bytes = manifest.toString().toByteArray(Charsets.UTF_8)
        return if (existingId != null) {
            val request = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files/${enc(existingId)}?uploadType=media&fields=id")
                .header("Authorization", "Bearer $token")
                .patch(bytes.toRequestBody(DriveManifest.MIME_TYPE.toMediaType())).build()
            client.newCall(request).execute().use { it.isSuccessful }
        } else {
            val metadata = JSONObject()
                .put("name", DriveManifest.FILE_NAME)
                .put("mimeType", DriveManifest.MIME_TYPE)
                .put("parents", JSONArray().put(folderId))
                .put("appProperties", JSONObject().put("synaRole", DriveManifest.MANIFEST_ROLE).put("synaManifestVersion", version.toString()))
            val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(metadata.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .addPart(bytes.toRequestBody(DriveManifest.MIME_TYPE.toMediaType())).build()
            val request = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
                .header("Authorization", "Bearer $token").post(body).build()
            client.newCall(request).execute().use { it.isSuccessful }
        }
    }

    private fun getFileMetadata(token: String, fileId: String, ctx: DriveSearchContext? = null): JSONObject? {
        val fields = enc("id,name,mimeType,appProperties,parents,trashed,createdTime,modifiedTime")
        val request = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/${enc(fileId)}?fields=$fields")
            .header("Authorization", "Bearer $token").get().build()
        val parsed = executeDriveCall(request, ctx, "file_metadata") { response ->
            runCatching { JSONObject(response.body?.string().orEmpty()) }
                .onFailure { ctx?.recordException(it, "file_metadata_parse") }
                .getOrNull()
        }
        if (parsed == null) ctx?.recordFailure("file_metadata_unavailable")
        return parsed
    }

    private fun downloadJson(token: String, fileId: String, ctx: DriveSearchContext? = null): JSONObject? {
        val request = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/${enc(fileId)}?alt=media")
            .header("Authorization", "Bearer $token").get().build()
        val parsed = executeDriveCall(request, ctx, "manifest_download") { response ->
            runCatching { JSONObject(response.body?.string().orEmpty()) }
                .onFailure { ctx?.recordException(it, "manifest_parse") }
                .getOrNull()
        }
        if (parsed == null) ctx?.recordFailure("manifest_download_failed")
        return parsed
    }

    private fun listDriveMetadata(
        token: String,
        query: String,
        pageSize: Int = 100,
        ctx: DriveSearchContext? = null
    ): List<JSONObject>? {
        val out = mutableListOf<JSONObject>()
        var pageToken: String? = null
        var pages = 0
        val fields = enc("nextPageToken,files(id,name,mimeType,appProperties,parents,trashed,createdTime,modifiedTime)")
        do {
            val url = buildString {
                append("https://www.googleapis.com/drive/v3/files?q=").append(enc(query))
                append("&pageSize=").append(pageSize.coerceIn(1, 1000))
                append("&fields=").append(fields)
                if (!pageToken.isNullOrBlank()) append("&pageToken=").append(enc(pageToken))
            }
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
            val page = executeDriveCall(request, ctx, "drive_list") { response ->
                runCatching { JSONObject(response.body?.string().orEmpty()) }
                    .onFailure { ctx?.recordException(it, "drive_list_parse") }
                    .getOrNull()
            }
            if (page == null) {
                ctx?.recordFailure("drive_list_failed")
                return null
            }
            val files = page.optJSONArray("files")
            if (files != null) {
                for (i in 0 until files.length()) files.optJSONObject(i)?.let(out::add)
            }
            pageToken = page.optString("nextPageToken").takeIf { it.isNotBlank() }
            pages++
        } while (!pageToken.isNullOrBlank() && pages < 20 && out.size < 5_000)
        return out
    }

    private fun listDriveFileIds(token: String, query: String, ctx: DriveSearchContext? = null): List<String>? =
        listDriveMetadata(token, query, ctx = ctx)?.mapNotNull { it.optString("id").takeIf(String::isNotBlank) }

    private fun jsonBody(value: JSONObject) =
        value.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

    private fun downloadDrive(token: String, id: String): ByteArray? {
        val request = Request.Builder().url("https://www.googleapis.com/drive/v3/files/${enc(id)}?alt=media").header("Authorization", "Bearer $token").get().build()
        return client.newCall(request).execute().use { if (!it.isSuccessful) null else it.body?.bytes()?.takeIf { bytes -> bytes.size <= 32 * 1024 * 1024 } }
    }
    private fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        private const val MAX_DRIVE_RETRIES = 2
        private const val MAX_PCLOUD_RETRIES = 2
        private const val MAX_PCLOUD_ARCHIVE_BYTES = 2L * 1024L * 1024L

        private fun accountTokenProvider(accounts: CloudAccountManager): (Int) -> String? =
            { account -> runCatching { accounts.driveAccessToken(account) }.getOrNull() }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
    }
}
