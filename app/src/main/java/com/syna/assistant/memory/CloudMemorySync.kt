package com.syna.assistant.memory

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.security.PrivacyController
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Optional Cloud Memory adapter supporting Google Drive API (single-file update) or a custom Cloud JSON endpoint.
 */
class CloudMemorySync(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val privacy: PrivacyController? = null,
    private val diagnostics: DiagnosticsManager? = null
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun syncUp(): Result<String> {
        val provider = settings.memoryProvider
        val apiKey = settings.memoryApiKey
        if (provider == "local" || apiKey.isBlank()) {
            return Result.success("Local central memory active")
        }
        if (privacy != null && !privacy.allowCloudMemorySync) {
            return Result.failure(
                IllegalStateException("Cloud memory sync is disabled in Privacy Controls. Enable it in Settings to sync.")
            )
        }

        // Export through the scoped/sanitized snapshot boundary: credentials,
        // Private Mode content and secret-shaped fields never leave the device.
        val snapshot = memory.exportCompleteSnapshot(includeWorkingDatasetContent = false, scope = DataExportPolicy.PERSONAL).toString()
        diagnostics?.recordEvent(
            "EVENT", "INFO", "CloudMemorySync", "CloudUploadPrepared",
            "Sanitized personal memory snapshot prepared for cloud transport",
            metadata = JSONObject().put("payloadChars", snapshot.length).put("scope", "personal")
                .put("privateModeIncluded", false).put("credentialsIncluded", false).toString()
        )
        return try {
            when (provider) {
                "google_drive" -> uploadToGoogleDrive(apiKey, snapshot)
                "custom_rest" -> uploadToCustomEndpoint(settings.memoryEndpoint, apiKey, snapshot)
                else -> Result.success("Local central memory active")
            }
        } catch (e: Exception) {
            diagnostics?.recordThrowable("CloudMemorySync", e, "CloudMemorySync.syncUp")
            Result.failure(IllegalStateException(PrivacyController.sanitizeForLogs(e.message ?: "Sync failed")))
        }
    }

    private fun findExistingDriveFileId(bearerToken: String): String? {
        val searchReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?q=name%3D%27syna3_central_memory.json%27%20and%20trashed%3Dfalse&fields=files(id,modifiedTime)&pageSize=1")
            .addHeader("Authorization", "Bearer $bearerToken")
            .get()
            .build()
        return client.newCall(searchReq).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty()
            val files = JSONObject(body).optJSONArray("files") ?: return@use null
            if (files.length() > 0) files.getJSONObject(0).optString("id") else null
        }
    }

    private fun uploadToGoogleDrive(bearerToken: String, jsonContent: String): Result<String> {
        val existingId = runCatching { findExistingDriveFileId(bearerToken) }.getOrNull()
        val metadata = JSONObject().apply {
            put("name", "syna3_central_memory.json")
            put("mimeType", "application/json")
        }.toString()

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addPart(metadata.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addPart(jsonContent.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val requestBuilder = Request.Builder()
            .addHeader("Authorization", "Bearer $bearerToken")

        val request = if (!existingId.isNullOrBlank()) {
            requestBuilder
                .url("https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=multipart")
                .patch(body)
                .build()
        } else {
            requestBuilder
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
                .post(body)
                .build()
        }

        client.newCall(request).execute().use { response ->
            return if (response.isSuccessful) {
                Result.success(if (existingId != null) "Updated backup in Google Drive" else "Synced to Google Drive")
            } else {
                val msg = "Drive sync failed (${response.code})"
                diagnostics?.recordError("CloudMemorySync", msg, "uploadToGoogleDrive")
                Result.failure(IllegalStateException(msg))
            }
        }
    }

    private fun uploadToCustomEndpoint(endpoint: String, apiKey: String, jsonContent: String): Result<String> {
        if (endpoint.isBlank() || !endpoint.startsWith("https://")) {
            return Result.failure(IllegalArgumentException("Cloud memory endpoint must be a valid HTTPS URL"))
        }
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("X-API-Key", apiKey)
            .post(jsonContent.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            return if (response.isSuccessful) {
                Result.success("Synced to Cloud Memory endpoint")
            } else {
                val msg = "Cloud sync failed (${response.code})"
                diagnostics?.recordError("CloudMemorySync", msg, "uploadToCustomEndpoint")
                Result.failure(IllegalStateException(msg))
            }
        }
    }
}
