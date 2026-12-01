package com.syna.assistant.memory

import com.syna.assistant.bridge.SettingsStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Optional Cloud Memory adapter supporting Google Drive API or a custom Cloud JSON endpoint.
 */
class CloudMemorySync(
    private val settings: SettingsStore,
    private val memory: CentralMemory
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

        val snapshot = memory.exportSnapshot().toString()
        return try {
            when (provider) {
                "google_drive" -> uploadToGoogleDrive(apiKey, snapshot)
                "custom_rest" -> uploadToCustomEndpoint(settings.memoryEndpoint, apiKey, snapshot)
                else -> Result.success("Local central memory active")
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun uploadToGoogleDrive(bearerToken: String, jsonContent: String): Result<String> {
        val metadata = JSONObject().apply {
            put("name", "syna3_central_memory.json")
            put("mimeType", "application/json")
        }.toString()

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addPart(
                metadata.toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            .addPart(
                jsonContent.toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            .build()

        val request = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
            .addHeader("Authorization", "Bearer $bearerToken")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            return if (response.isSuccessful) {
                Result.success("Synced to Google Drive")
            } else {
                Result.failure(IllegalStateException("Drive sync failed (${response.code})"))
            }
        }
    }

    private fun uploadToCustomEndpoint(endpoint: String, apiKey: String, jsonContent: String): Result<String> {
        if (endpoint.isBlank()) {
            return Result.failure(IllegalArgumentException("Cloud memory endpoint URL is empty"))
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
                Result.failure(IllegalStateException("Cloud sync failed (${response.code})"))
            }
        }
    }
}
