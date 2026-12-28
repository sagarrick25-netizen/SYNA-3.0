package com.syna.assistant.memory

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class DriveArchiveDiscoveryTest {
    private class FakeCache(var now: Long = 1_700_000_000_000L) : CloudArchiveCacheStore {
        private data class Entry(
            val datasetId: String, val name: String, val mimeType: String,
            val sha256: String, val payload: ByteArray, val expiresAt: Long
        )

        private val entries = mutableMapOf<String, Entry>()
        val importedIds = mutableSetOf<String>()

        override fun get(remoteReference: String): CentralMemory.CachedCloudDataset? {
            val entry = entries[remoteReference] ?: return null
            if (entry.expiresAt <= now) {
                entries.remove(remoteReference)
                return null
            }
            return CentralMemory.CachedCloudDataset(
                remoteReference, entry.datasetId, entry.name, entry.mimeType,
                entry.sha256, entry.payload.copyOf(), entry.expiresAt - MemoryLifecyclePolicy.CACHE_TTL_MS,
                entry.expiresAt
            )
        }

        override fun put(
            remoteReference: String, datasetId: String, name: String, mimeType: String,
            sha256: String, payload: ByteArray
        ): Boolean {
            entries[remoteReference] = Entry(
                datasetId, name, mimeType, sha256, payload.copyOf(),
                MemoryLifecyclePolicy.cacheExpiry(now)
            )
            return true
        }

        override fun importDiscoveredArchives(account: Int, archives: List<DriveManifest.DiscoveredArchive>): Int {
            var added = 0
            for (archive in archives) {
                if (archive.sourceReference != "drive:$account:${archive.fileId}") continue
                if (importedIds.add(archive.datasetId)) added++
            }
            return added
        }

        fun contains(remoteReference: String): Boolean = entries.containsKey(remoteReference)
    }

    private data class DriveFile(
        val id: String,
        val name: String,
        val mimeType: String,
        val parents: List<String>,
        val appProperties: JSONObject = JSONObject(),
        val content: ByteArray = byteArrayOf(),
        val trashed: Boolean = false,
        val createdTime: String = "2023-11-14T22:13:20Z",
        val modifiedTime: String = "2023-11-15T22:13:20Z"
    ) {
        fun metadata(): JSONObject = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("mimeType", mimeType)
            .put("parents", JSONArray(parents))
            .put("appProperties", appProperties)
            .put("trashed", trashed)
            .put("createdTime", createdTime)
            .put("modifiedTime", modifiedTime)
    }

    private class FakeDrive {
        private val filesByToken = mutableMapOf<String, LinkedHashMap<String, DriveFile>>()
        private val downloads = mutableMapOf<String, Int>()
        private var nextId = 100
        var requestCount = 0
        var requestOverride: ((Request) -> Int?)? = null

        fun put(token: String, file: DriveFile) {
            filesByToken.getOrPut(token) { linkedMapOf() }[file.id] = file
        }

        fun replaceContent(token: String, fileId: String, content: ByteArray) {
            val table = filesByToken[token] ?: return
            val existing = table[fileId] ?: return
            table[fileId] = existing.copy(content = content)
        }

        fun downloadCount(fileId: String): Int = downloads[fileId] ?: 0
        fun contains(token: String, fileId: String): Boolean = filesByToken[token]?.containsKey(fileId) == true

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain -> handle(chain.request()) }
            .build()

        private fun filesFor(request: Request): LinkedHashMap<String, DriveFile> {
            val token = request.header("Authorization").orEmpty().removePrefix("Bearer ")
            return filesByToken.getOrPut(token) { linkedMapOf() }
        }

        private fun handle(request: Request): Response {
            requestCount++
            requestOverride?.invoke(request)?.let { code ->
                return json(request, JSONObject().put("error", "injected").toString(), code)
            }
            val token = request.header("Authorization").orEmpty().removePrefix("Bearer ")
            if (!filesByToken.containsKey(token) && token != "token-1" && token != "token-2") {
                return json(request, JSONObject().put("error", "unauthorized").toString(), 401)
            }
            val url = request.url
            val path = url.encodedPath
            if (path == "/drive/v3/files" && request.method == "GET") {
                return json(request, JSONObject().put("files", JSONArray(listFor(request, filesFor(request)))).toString())
            }
            if (path.startsWith("/drive/v3/files/")) {
                val fileId = path.substringAfterLast('/')
                val file = filesFor(request)[fileId] ?: return json(request, "{}", 404)
                if (request.method == "GET" && url.queryParameter("alt") == "media") {
                    downloads[fileId] = (downloads[fileId] ?: 0) + 1
                    return Response.Builder()
                        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(file.content.toResponseBody("application/octet-stream".toMediaType())).build()
                }
                if (request.method == "GET") return json(request, file.metadata().toString())
            }
            if (path == "/upload/drive/v3/files" && request.method == "POST") {
                // Minimal manifest repair support: extract the JSON metadata part and media part.
                val bodyText = request.body?.let { body ->
                    val buffer = okio.Buffer()
                    body.writeTo(buffer)
                    buffer.readByteArray().toString(Charsets.UTF_8)
                }.orEmpty()
                val metadataStart = bodyText.indexOf('{')
                val metadataEnd = bodyText.indexOf("\r\n", metadataStart).let { if (it < 0) bodyText.lastIndexOf('}') + 1 else it }
                val metadata = runCatching { JSONObject(bodyText.substring(metadataStart, metadataEnd)) }.getOrNull()
                if (metadata != null) {
                    val id = "created-${nextId++}"
                    val mediaMarker = "\r\n\r\n"
                    val jsonStart = bodyText.lastIndexOf("{\"")
                    val media = if (jsonStart > metadataEnd) {
                        bodyText.substring(jsonStart).substringBeforeLast("\r\n--").toByteArray()
                    } else byteArrayOf()
                    put(token, DriveFile(id, metadata.optString("name"), metadata.optString("mimeType"),
                        metadata.optJSONArray("parents")?.let { p -> (0 until p.length()).map { p.optString(it) } } ?: emptyList(),
                        metadata.optJSONObject("appProperties") ?: JSONObject(), media))
                    return json(request, JSONObject().put("id", id).toString())
                }
            }
            return json(request, JSONObject().put("error", "unsupported ${request.method} $path").toString(), 404)
        }

        private fun listFor(request: Request, files: Map<String, DriveFile>): List<JSONObject> {
            val q = request.url.queryParameter("q").orEmpty()
            val parent = Regex("'([^']+)' in parents").find(q)?.groupValues?.get(1)
            return files.values.filter { file ->
                if (file.trashed) return@filter false
                if (q.contains("mimeType='application/vnd.google-apps.folder'") &&
                    file.mimeType != "application/vnd.google-apps.folder") return@filter false
                if (q.contains("synaRole' and value='${DriveManifest.FOLDER_ROLE}'") &&
                    file.appProperties.optString("synaRole") != DriveManifest.FOLDER_ROLE) return@filter false
                if (q.contains("synaRole' and value='${DriveManifest.MANIFEST_ROLE}'") &&
                    file.appProperties.optString("synaRole") != DriveManifest.MANIFEST_ROLE) return@filter false
                if (q.contains("appProperties has { key='synaDatasetId' }") &&
                    !file.appProperties.has("synaDatasetId")) return@filter false
                if (q.contains("name='${DriveManifest.FILE_NAME}'") && file.name != DriveManifest.FILE_NAME) return@filter false
                if (q.contains("name='${DriveManifest.FOLDER_NAME}'") && file.name != DriveManifest.FOLDER_NAME) return@filter false
                if (q.contains("value='") && q.contains("key='synaDatasetId' and value='")) {
                    val expected = Regex("key='synaDatasetId' and value='([^']+)'").find(q)?.groupValues?.get(1)
                    if (expected != null && file.appProperties.optString("synaDatasetId") != expected) return@filter false
                }
                if (parent != null && parent !in file.parents) return@filter false
                if (q.contains("'root' in parents") && "root" !in file.parents) return@filter false
                true
            }.map { it.metadata() }
        }

        private fun json(request: Request, body: String, code: Int = 200): Response =
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message(if (code == 200) "OK" else "Error")
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType())).build()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fixtureDrive(): Triple<FakeDrive, JSONObject, String> {
        val token = "token-1"
        val drive = FakeDrive()
        val content = "Project Atlas launch checklist\nFinal launch is Friday after archive verification.".toByteArray()
        val hash = sha256(content)
        val manifest = JSONObject().put("version", 4).put("updatedAt", 1L)
            .put("datasets", JSONArray().put(JSONObject()
                .put("datasetId", "old-dataset-1")
                .put("name", "Project Atlas notes")
                .put("mimeType", "text/plain")
                .put("sha256", hash)
                .put("fileId", "file-old")
                .put("remoteId", "drive:1:file-old")
                .put("account", 1)
                .put("archivedAt", 1_700_000_000_000L)))
        drive.put(token, DriveFile("folder-syna", "SYNA", "application/vnd.google-apps.folder",
            listOf("root"), JSONObject().put("synaRole", DriveManifest.FOLDER_ROLE)))
        drive.put(token, DriveFile("manifest-1", DriveManifest.FILE_NAME, DriveManifest.MIME_TYPE,
            listOf("folder-syna"), JSONObject().put("synaRole", DriveManifest.MANIFEST_ROLE),
            manifest.toString().toByteArray()))
        drive.put(token, DriveFile("file-old", "Project Atlas notes.txt", "text/plain",
            listOf("folder-syna"), JSONObject()
                .put("synaDatasetId", "old-dataset-1")
                .put("synaSha256", hash)
                .put("synaRole", DriveManifest.DATASET_ROLE), content))
        // Unrelated user folder with the same display name must never be discovered or modified.
        drive.put(token, DriveFile("unrelated-folder", "SYNA", "application/vnd.google-apps.folder",
            listOf("root"), JSONObject(), byteArrayOf()))
        drive.put(token, DriveFile("unrelated-manifest", DriveManifest.FILE_NAME, DriveManifest.MIME_TYPE,
            listOf("unrelated-folder"), JSONObject(), manifest.toString().toByteArray()))
        drive.put(token, DriveFile("unrelated-file", "personal.txt", "text/plain",
            listOf("unrelated-folder"), JSONObject(), "unrelated".toByteArray()))
        return Triple(drive, manifest, hash)
    }

    @Test fun `cloud manifest rediscovery after local reset rebuilds index and retrieves old dataset`() {
        val (drive, _, _) = fixtureDrive()
        val cache = FakeCache()
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = cache
        )

        val sync = service.syncDriveManifestIndex()
        assertEquals(1, sync.getInt("accounts"))
        assertEquals(1, sync.getInt("folders"))
        assertEquals(1, sync.getInt("discovered"))
        assertEquals(1, sync.getInt("imported"))
        assertEquals(setOf("old-dataset-1"), cache.importedIds)

        val chunks = service.searchDriveArchives("atlas launch")
        assertTrue(chunks.isNotEmpty())
        val chunk = chunks.first()
        assertEquals("old-dataset-1", chunk.datasetId)
        assertEquals("drive:1:file-old", chunk.sourceReference)
        assertTrue(chunk.text.contains("Project Atlas launch checklist"))
        assertTrue(chunk.verified)
        assertFalse(chunk.fromCache)
        assertEquals(1, cache.importedIds.size)
        assertTrue(cache.contains("drive:1:file-old"))
    }

    @Test fun `expired three day cache triggers verified refetch without touching cloud archive`() {
        val (drive, _, hash) = fixtureDrive()
        val cache = FakeCache()
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = cache
        )
        val ref = "drive:1:file-old"

        val first = service.retrieveDriveArchive(ref)
        assertNotNull(first)
        assertFalse(first!!.fromCache)
        assertEquals(hash, sha256(first.content))
        assertEquals(1, drive.downloadCount("file-old"))

        val second = service.retrieveDriveArchive(ref)
        assertNotNull(second)
        assertTrue(second!!.fromCache)
        assertEquals(1, drive.downloadCount("file-old"))

        cache.now += MemoryLifecyclePolicy.CACHE_TTL_MS + 1
        val refetched = service.retrieveDriveArchive(ref)
        assertNotNull(refetched)
        assertFalse(refetched!!.fromCache)
        assertEquals(hash, sha256(refetched.content))
        assertEquals(2, drive.downloadCount("file-old"))
        assertTrue(drive.contains("token-1", "file-old"))
        assertTrue(drive.contains("token-1", "manifest-1"))
    }

    @Test fun `account isolation ignores stored account slot and never crosses drive accounts`() {
        val (drive, manifest, hash) = fixtureDrive()
        val entry = manifest.getJSONArray("datasets").getJSONObject(0)
        // Stored account slots are not trusted for source references.
        val account2Ref = DriveManifest.sourceReferenceFor(entry, 2)
        assertEquals("drive:2:file-old", account2Ref)
        val discoveredForAccount2 = DriveManifest.discoverableArchives(manifest, 2).single()
        assertEquals("drive:2:file-old", discoveredForAccount2.sourceReference)
        assertEquals(2, discoveredForAccount2.metadata.getInt("cloudAccount"))

        val cache = FakeCache()
        val bothAccounts = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else "token-2" },
            client = drive.client,
            cache = cache
        )
        val sync = bothAccounts.syncDriveManifestIndex()
        assertEquals(1, sync.getInt("accounts"))
        assertEquals(1, sync.getInt("folders"))
        assertNull(bothAccounts.retrieveDriveArchive("drive:2:file-old"))
        val account1 = bothAccounts.retrieveDriveArchive("drive:1:file-old")
        assertNotNull(account1)
        assertEquals(hash, sha256(account1!!.content))

        val onlyAccount2 = CloudArchiveService(
            tokenProvider = { if (it == 2) "token-2" else null },
            client = drive.client,
            cache = FakeCache()
        )
        assertNull(onlyAccount2.retrieveDriveArchive("drive:1:file-old"))
        assertTrue(onlyAccount2.searchDriveArchives("atlas launch").isEmpty())
    }

    @Test fun `transient folder failure retries with bound and then returns verified chunks`() {
        val (drive, _, _) = fixtureDrive()
        var transientRemaining = 2
        drive.requestOverride = { request ->
            if (request.url.encodedPath == "/drive/v3/files" && request.method == "GET" && transientRemaining > 0) {
                transientRemaining--
                503
            } else null
        }
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch")
        assertEquals("success", result.status)
        assertEquals(2, result.retries)
        assertEquals(2, result.transientFailures)
        assertTrue(result.chunks.isNotEmpty())
        assertEquals(1, result.authenticatedAccounts)
        assertEquals(1, result.foldersScanned)
        assertEquals(1, result.manifestsVerified)
        assertEquals(1, result.archivesRetrieved)
        assertEquals(1, result.chunksDownloaded)
        assertTrue(result.unavailableReason.isBlank())
    }

    @Test fun `persistent transient failure stays bounded and reports network unavailable`() {
        val (drive, _, _) = fixtureDrive()
        drive.requestOverride = { request ->
            if (request.url.encodedPath == "/drive/v3/files" && request.method == "GET") 503 else null
        }
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch")
        assertEquals("network_unavailable", result.status)
        assertTrue(result.networkUnavailable)
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.retries in 1..4)
        assertTrue(result.transientFailures >= 2)
        assertTrue(result.unavailableReason.contains("network"))
    }

    @Test fun `authentication failure does not retry and reports auth unavailable`() {
        val (drive, _, _) = fixtureDrive()
        drive.requestOverride = { request ->
            if (request.url.encodedPath == "/drive/v3/files" && request.method == "GET") 401 else null
        }
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch")
        assertEquals("auth_unavailable", result.status)
        assertTrue(result.authUnavailable)
        assertEquals(0, result.retries)
        assertTrue(result.httpFailureCodes.contains(401))
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.unavailableReason.contains("authentication"))
    }

    @Test fun `missing tokens report auth unavailable without network calls`() {
        val (drive, _, _) = fixtureDrive()
        val service = CloudArchiveService(
            tokenProvider = { null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch")
        assertEquals("auth_unavailable", result.status)
        assertTrue(result.authUnavailable)
        assertEquals(0, result.authenticatedAccounts)
        assertEquals(0, drive.requestCount)
        assertTrue(result.unavailableReason.isNotBlank())
    }

    @Test fun `cancellation during retry stops promptly without downloading archives`() {
        val (drive, _, _) = fixtureDrive()
        var cancelled = false
        var folderCalls = 0
        drive.requestOverride = { request ->
            if (request.url.encodedPath == "/drive/v3/files" && request.method == "GET" && folderCalls++ == 0) {
                cancelled = true
                503
            } else null
        }
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch", isCancelled = { cancelled })
        assertEquals("cancelled", result.status)
        assertTrue(result.cancelled)
        assertEquals(1, result.retries)
        assertEquals(1, drive.requestCount)
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.unavailableReason.contains("cancelled"))
        assertFalse(result.authUnavailable)
    }

    @Test fun `immediate external cancellation makes no requests`() {
        val (drive, _, _) = fixtureDrive()
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch", isCancelled = { true })
        assertEquals("cancelled", result.status)
        assertTrue(result.cancelled)
        assertTrue(result.chunks.isEmpty())
        assertEquals(0, drive.requestCount)
        assertFalse(result.authUnavailable)
    }

    @Test fun `tampered archive fails integrity verification and is excluded`() {
        val (drive, _, _) = fixtureDrive()
        drive.replaceContent("token-1", "file-old", "tampered archive bytes".toByteArray())
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("atlas launch")
        assertEquals("integrity_failure", result.status)
        assertTrue(result.integrityFailures >= 1)
        assertTrue(result.integrityReasons.any { it.contains("sha256") })
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.unavailableReason.contains("integrity"))
        assertEquals(0, result.archivesRetrieved)
    }

    @Test fun `clean manifest miss reports no matching archive with blank unavailable reason`() {
        val (drive, _, _) = fixtureDrive()
        val service = CloudArchiveService(
            tokenProvider = { if (it == 1) "token-1" else null },
            client = drive.client,
            cache = FakeCache()
        )
        val result = service.searchDriveArchivesDetailed("quantum astronomy spreadsheet")
        assertEquals("no_matching_archive", result.status)
        assertEquals(0, result.archiveCandidates)
        assertTrue(result.chunks.isEmpty())
        assertTrue(result.unavailableReason.isBlank())
        assertFalse(result.authUnavailable)
        assertFalse(result.networkUnavailable)
    }
}
