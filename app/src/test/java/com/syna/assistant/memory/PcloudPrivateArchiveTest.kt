package com.syna.assistant.memory

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.MessageDigest

class PcloudPrivateArchiveTest {
    private val ciphertext = "opaque encrypted private bytes".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(ciphertext)
        .joinToString("") { "%02x".format(it) }
    private val record = PrivateModeManager.EncryptedPrivateRecord(
        id = "record-1",
        ciphertext = ciphertext,
        ciphertextSha256 = hash,
        createdAt = 1_700_000_000_000L
    )

    private class FakePcloud(var content: ByteArray = byteArrayOf()) {
        var uploadResponses = ArrayDeque<IntArray>()
        var fileHost = "c1.pcloud.com"
        var downloadStatusCode = 200
        var uploadCount = 0
        var linkCount = 0
        var downloadCount = 0

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain -> handle(chain.request()) }
            .build()

        private fun handle(request: Request): Response {
            val path = request.url.encodedPath
            if (path == "/uploadfile") {
                uploadCount++
                val injected = uploadResponses.removeFirstOrNull()
                if (injected != null) {
                    val code = injected[0]
                    if (code != 200) return text(request, "{\"result\":1}", code)
                }
                return text(
                    request,
                    JSONObject().put("result", 0)
                        .put("metadata", JSONArray().put(JSONObject().put("fileid", 42L)))
                        .toString()
                )
            }
            if (path == "/getfilelink") {
                linkCount++
                return text(
                    request,
                    JSONObject().put("result", 0)
                        .put("hosts", JSONArray().put(fileHost))
                        .put("path", "/f/42.enc")
                        .toString()
                )
            }
            if (path == "/f/42.enc") {
                downloadCount++
                if (downloadStatusCode != 200) return text(request, "unavailable", downloadStatusCode)
                return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(content.toResponseBody("application/octet-stream".toMediaType())).build()
            }
            return text(request, "{}", 404)
        }

        private fun text(request: Request, body: String, code: Int = 200): Response =
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message(if (code == 200) "OK" else "Error")
                .body(body.toResponseBody("application/json".toMediaType())).build()
    }

    private fun service(pcloud: FakePcloud) = CloudArchiveService(
        tokenProvider = { null },
        client = pcloud.client,
        cache = null
    )

    @Test fun `upload succeeds only after pcloud readback hash matches ciphertext`() {
        val pcloud = FakePcloud(content = ciphertext)
        val remoteId = service(pcloud).archivePrivate(record, "token-secret", "https://api.pcloud.com")
        assertEquals("42", remoteId)
        assertEquals(1, pcloud.uploadCount)
        assertEquals(1, pcloud.downloadCount)
    }

    @Test fun `hash mismatch fails closed so local ciphertext is retained`() {
        val pcloud = FakePcloud(content = "tampered".toByteArray())
        val remoteId = service(pcloud).archivePrivate(record, "token-secret", "https://api.pcloud.com")
        assertNull(remoteId)
        assertEquals(1, pcloud.uploadCount)
        assertEquals(1, pcloud.downloadCount)
    }

    @Test fun `transient upload failure retries bounded and then verifies`() {
        val pcloud = FakePcloud(content = ciphertext)
        pcloud.uploadResponses.add(intArrayOf(503))
        pcloud.uploadResponses.add(intArrayOf(500))
        val remoteId = service(pcloud).archivePrivate(record, "token-secret", "https://api.pcloud.com")
        assertEquals("42", remoteId)
        assertEquals(3, pcloud.uploadCount)
    }

    @Test fun `persistent transient failure stops after bounded retries`() {
        val pcloud = FakePcloud(content = ciphertext)
        repeat(5) { pcloud.uploadResponses.add(intArrayOf(503)) }
        val remoteId = service(pcloud).archivePrivate(record, "token-secret", "https://api.pcloud.com")
        assertNull(remoteId)
        assertEquals(3, pcloud.uploadCount)
    }

    @Test fun `auth failure does not retry`() {
        val pcloud = FakePcloud(content = ciphertext)
        pcloud.uploadResponses.add(intArrayOf(401))
        val remoteId = service(pcloud).archivePrivate(record, "token-secret", "https://api.pcloud.com")
        assertNull(remoteId)
        assertEquals(1, pcloud.uploadCount)
    }

    @Test fun `download rejects untrusted file hosts returned by provider`() {
        val pcloud = FakePcloud(content = ciphertext)
        pcloud.fileHost = "evil.example"
        val downloaded = service(pcloud).downloadPrivate("42", "token-secret", "https://api.pcloud.com")
        assertNull(downloaded)
        assertEquals(0, pcloud.downloadCount)
    }

    @Test fun `download verifies ciphertext from allowed pcloud host and rejects oversized body`() {
        val pcloud = FakePcloud(content = ciphertext)
        val downloaded = service(pcloud).downloadPrivate("42", "token-secret", "https://api.pcloud.com")
        assertArrayEquals(ciphertext, downloaded)
        assertEquals(1, pcloud.downloadCount)

        pcloud.content = ByteArray(2 * 1024 * 1024 + 1)
        assertNull(service(pcloud).downloadPrivate("42", "token-secret", "https://api.pcloud.com"))
    }
}
