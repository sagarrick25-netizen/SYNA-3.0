package com.syna.assistant.brain

import com.syna.assistant.config.ModelsCatalog
import com.syna.assistant.diagnostics.DiagnosticsManager
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Background catalog evidence refresh; discovery never rewrites roles or enables a model. */
class ProviderCatalogManager(
    private val catalog: ModelsCatalog,
    private val apiKeyForProvider: (String) -> String,
    private val readCache: () -> String,
    private val writeCache: (String) -> Unit,
    private val diagnostics: DiagnosticsManager? = null,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    data class Entry(val provider: String, val modelId: String, val displayName: String, val contextTokens: Long?, val endpoint: String?)
    data class RefreshResult(val entries: List<Entry>, val refreshedProviders: Set<String>, val failedProviders: Set<String>, val fromCache: Boolean)

    companion object {
        private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "syna-provider-catalog").apply { isDaemon = true } }
        private val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS).callTimeout(9, TimeUnit.SECONDS).build()
        private const val REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val MAX_PAGES = 8
    }

    fun refreshAsync(force: Boolean = false, callback: (RefreshResult) -> Unit = {}) {
        executor.execute { callback(refresh(force)) }
    }

    fun refresh(force: Boolean = false): RefreshResult {
        val cachedRoot = runCatching { JSONObject(readCache()) }.getOrDefault(JSONObject())
        val providerResults = cachedRoot.optJSONObject("providers") ?: JSONObject()
        val refreshed = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        catalog.providers.values.filter { it.enabled && it.catalogEndpoint.isNotBlank() }.forEach { provider ->
            val key = apiKeyForProvider(provider.id)
            if (key.isBlank()) return@forEach
            val lastRefresh = providerResults.optJSONObject(provider.id)?.optLong("refreshed_at", 0L) ?: 0L
            if (!force && lastRefresh > 0 && now() - lastRefresh < REFRESH_INTERVAL_MS) return@forEach
            val started = now()
            try {
                val discovered = fetchProvider(provider.id, provider.catalogEndpoint, key)
                providerResults.put(provider.id, JSONObject().put("refreshed_at", now()).put("models", discovered))
                refreshed.add(provider.id)
                diagnostics?.recordEvent("EVENT", "INFO", "ProviderCatalogManager", "CatalogRefreshCompleted",
                    "Provider model catalog refreshed", metadata = JSONObject().put("provider", provider.id)
                        .put("modelCount", discovered.length()).put("durationMs", now() - started).toString())
            } catch (e: Exception) {
                failed.add(provider.id)
                diagnostics?.recordEvent("EVENT", "WARNING", "ProviderCatalogManager", "CatalogRefreshFailed",
                    "Provider catalog refresh failed; cached data was retained", metadata = JSONObject().put("provider", provider.id)
                        .put("failureType", e.javaClass.simpleName).toString())
            }
        }
        if (refreshed.isNotEmpty()) runCatching {
            writeCache(JSONObject().put("refreshed_at", now()).put("providers", providerResults).toString())
        }
        val entries = readEntries(providerResults)
        return RefreshResult(entries, refreshed, failed, refreshed.isEmpty() && entries.isNotEmpty())
    }

    private fun fetchProvider(provider: String, endpoint: String, apiKey: String): JSONArray {
        val all = linkedMapOf<String, Entry>()
        var pageToken = ""
        repeat(MAX_PAGES) {
            val urlBuilder = endpoint.toHttpUrl().newBuilder()
            if (pageToken.isNotBlank()) urlBuilder.addQueryParameter("pageToken", pageToken)
            val url = urlBuilder.build().toString()
            val builder = Request.Builder().url(url).get().header("Accept", "application/json")
            when (provider.lowercase()) {
                "gemini" -> builder.header("x-goog-api-key", apiKey)
                else -> builder.header("Authorization", "Bearer $apiKey")
            }
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                val root = JSONObject(response.body?.string().orEmpty())
                val array = when (provider.lowercase()) {
                    "gemini" -> root.optJSONArray("models")
                    else -> root.optJSONArray("data") ?: root.optJSONArray("models")
                } ?: JSONArray()
                if (array.length() == 0 && all.isEmpty()) {
                    throw IllegalStateException("Provider catalog response contained no model entries")
                }
                for (i in 0 until array.length()) {
                    val model = array.optJSONObject(i) ?: continue
                    val rawId = when (provider.lowercase()) {
                        "gemini" -> model.optString("baseModelId").ifBlank { model.optString("name").removePrefix("models/") }
                        else -> model.optString("id").ifBlank { model.optString("name") }
                    }.trim()
                    if (rawId.isBlank()) continue
                    val id = if (provider == "gemini") rawId.removePrefix("models/") else rawId
                    val details = model.optJSONObject("top_provider")
                    val context = model.optLong("context_length", 0).takeIf { it > 0 }
                        ?: details?.optLong("context_length", 0)?.takeIf { it > 0 }
                        ?: model.optLong("inputTokenLimit", 0).takeIf { it > 0 }
                    all[id] = Entry(provider, id, model.optString("displayName").ifBlank { model.optString("name", id) }, context, null)
                }
                pageToken = root.optString("nextPageToken").trim()
                if (pageToken.isBlank()) return JSONArray().also { out ->
                    all.values.forEach { entry -> out.put(JSONObject().put("id", entry.modelId).put("name", entry.displayName)
                        .put("contextTokens", entry.contextTokens ?: JSONObject.NULL)) }
                }
            }
        }
        return JSONArray().also { out -> all.values.forEach { out.put(JSONObject().put("id", it.modelId).put("name", it.displayName).put("contextTokens", it.contextTokens ?: JSONObject.NULL)) } }
    }

    private fun readEntries(providers: JSONObject): List<Entry> {
        val entries = mutableListOf<Entry>()
        val keys = providers.keys()
        while (keys.hasNext()) {
            val provider = keys.next()
            val models = providers.optJSONObject(provider)?.optJSONArray("models") ?: continue
            for (i in 0 until models.length()) {
                val o = models.optJSONObject(i) ?: continue
                entries += Entry(provider, o.optString("id"), o.optString("name"),
                    if (o.isNull("contextTokens")) null else o.optLong("contextTokens"), null)
            }
        }
        return entries
    }
}
