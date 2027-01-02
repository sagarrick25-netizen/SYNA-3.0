package com.syna.assistant.config

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Role buckets are independent: no role is an implicit fallback for another. */
enum class ModelRole { CHAT, HEAVY, TASK, LONG }

/** Central provider/model catalog parsed from the versioned `models.json` asset. */
data class ModelCapabilities(
    val streaming: Boolean = false,
    val streamingTools: Boolean = false,
    val tools: Boolean = false,
    val vision: Boolean = false,
    val json: Boolean = false,
    val reasoning: Boolean = false
)

data class ModelDefinition(
    val provider: String,
    val id: String,
    val name: String,
    val enabled: Boolean,
    val priority: Int,
    val contextWindow: Int?,
    val maxOutputTokens: Int?,
    val capabilities: ModelCapabilities,
    val tasks: List<String>,
    val latency: String,
    val roles: Set<ModelRole> = emptySet(),
    val verificationStatus: String = "unknown",
    val availabilityStatus: String = "unknown",
    val inputModalities: Set<String> = setOf("text"),
    val outputModalities: Set<String> = setOf("text"),
    val capabilityVerification: Map<String, String> = emptyMap(),
    val freeTierStatus: String = "unknown",
    /** Provider-reported price fields, preserved as strings to avoid rounding. */
    val pricing: Map<String, String> = emptyMap(),
    val pricingVerification: String = "unknown",
    val apiFamily: String = "unknown"
)

data class ProviderDefinition(
    val id: String,
    val enabled: Boolean,
    val displayName: String,
    val baseUrl: String,
    val apiKeyEnvPrefix: String,
    val models: List<ModelDefinition>,
    /** "free", "paid", "trial" or "verify" (default; unverified). */
    val pricingType: String = "verify",
    val adapter: String = id,
    val catalogEndpoint: String = "",
    val primaryCredentialRef: String = "${id.uppercase()}_API_KEY",
    val emergencyCredentialRef: String = "${id.uppercase()}_EMERGENCY_API_KEY",
    /**
     * Provider-level billing declaration from `models.json`:
     * `free_tier` (documented free plan, no paid billing path configured),
     * `zero_price_only` (only explicitly verified zero-price models may run),
     * `paid`, or `unknown`.
     */
    val billingModel: String = "unknown",
    /** Legacy/defensive flag: this provider may only ever run verified free models. */
    val freeOnly: Boolean = false
)


data class TaskPreference(
    val preferLatency: String = "",
    val preferReasoning: Boolean = false,
    val requireCapability: String = ""
)

data class RoutingPreferences(
    val primaryProvider: String = "",
    val fallbackOrder: List<String> = emptyList(),
    val taskPreferences: Map<String, TaskPreference> = emptyMap(),
    /** When true, paid providers are skipped for fallback (never for an explicit primary). */
    val preferFreeProviders: Boolean = false,
    val providerPriority: List<String> = emptyList(),
    val roleCandidates: Map<ModelRole, List<String>> = emptyMap(),
    val roleMinimumContext: Map<ModelRole, Int> = emptyMap(),
    /** Exact provider::model pools for NORMAL/MEDIUM/HEAVY device tasks. */
    val taskTierCandidates: Map<String, List<String>> = emptyMap(),
    val allowEmergencyCredentials: Boolean = true
)

class ModelsCatalog(
    val providers: Map<String, ProviderDefinition>,
    val routing: RoutingPreferences,
    val version: Int = 1
) {
    /** Enabled models with a non-blank id, ordered by priority (lowest first). */
    fun enabledModels(provider: String): List<ModelDefinition> {
        // A disabled provider contributes no selectable models, even if its
        // catalog entries are marked enabled.
        if (providers[provider.lowercase()]?.enabled != true) return emptyList()
        return providers[provider.lowercase()]?.models
            ?.filter { it.enabled && it.id.isNotBlank() }
            ?.sortedBy { it.priority }
            ?: emptyList()
    }

    /** Highest-priority enabled model id for a provider, or null. */
    fun firstModelId(provider: String): String? =
        enabledModels(provider).firstOrNull()?.id

    /** All enabled model ids for a provider (for UI suggestions). */
    fun modelIds(provider: String): List<String> =
        enabledModels(provider).map { it.id }

    /** Enabled provider ids in catalog order. */
    fun enabledProviderIds(): List<String> =
        providers.values.filter { it.enabled }.map { it.id }

    /** Model ids that support the requested capability. */
    fun modelsWithCapability(provider: String, capability: String): List<ModelDefinition> =
        enabledModels(provider).filter {
            when (capability) {
                "vision" -> it.capabilities.vision
                "tools" -> it.capabilities.tools
                "streaming" -> it.capabilities.streaming
                "json" -> it.capabilities.json
                "reasoning" -> it.capabilities.reasoning
                else -> true
            }
        }

    companion object {
        val EMPTY = ModelsCatalog(emptyMap(), RoutingPreferences())

        /**
         * Parse `models.json`. Unknown keys are ignored, malformed entries are
         * skipped, and an invalid document yields an empty catalog instead of
         * throwing - the app must still start with a bad catalog.
         */
        fun parse(jsonText: String): ModelsCatalog {
            if (jsonText.isBlank()) return EMPTY
            return try {
                val root = JSONObject(jsonText)
                val providersObj = root.optJSONObject("providers") ?: JSONObject()
                val modelCatalog = root.optJSONObject("model_catalog") ?: JSONObject()
                val providers = mutableMapOf<String, ProviderDefinition>()
                val keys = providersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = providersObj.optJSONObject(key) ?: continue
                    providers[key.lowercase()] = parseProvider(key.lowercase(), obj, modelCatalog)
                }

                val routingObj = root.optJSONObject("routing") ?: JSONObject()
                val fallback = mutableListOf<String>()
                routingObj.optJSONArray("fallbackOrder")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i).trim().lowercase()
                        if (id.isNotEmpty()) fallback.add(id)
                    }
                }
                val taskPrefs = mutableMapOf<String, TaskPreference>()
                routingObj.optJSONObject("taskPreferences")?.let { prefs ->
                    val taskKeys = prefs.keys()
                    while (taskKeys.hasNext()) {
                        val task = taskKeys.next()
                        val p = prefs.optJSONObject(task) ?: continue
                        taskPrefs[task.lowercase()] = TaskPreference(
                            preferLatency = p.optString("preferLatency"),
                            preferReasoning = p.optBoolean("preferReasoning", false),
                            requireCapability = p.optString("requireCapability")
                        )
                    }
                }

                val roleCandidates = linkedMapOf<ModelRole, List<String>>()
                val roleMinimumContext = linkedMapOf<ModelRole, Int>()
                routingObj.optJSONObject("roles")?.let { rolesObj ->
                    val roleKeys = rolesObj.keys()
                    while (roleKeys.hasNext()) {
                        val role = runCatching { ModelRole.valueOf(roleKeys.next().uppercase()) }.getOrNull() ?: continue
                        val roleObject = rolesObj.optJSONObject(role.name) ?: rolesObj.optJSONObject(role.name.lowercase()) ?: continue
                        val refs = mutableListOf<String>()
                        roleObject.optJSONArray("models")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val ref = arr.optString(i).trim()
                                if (ref.isNotEmpty() && ref.contains("::")) refs.add(canonicalModelRef(ref))
                            }
                        }
                        roleCandidates[role] = refs
                        roleMinimumContext[role] = roleObject.optInt("minimum_context_tokens", 0).coerceAtLeast(0)
                    }
                }
                val providerPriority = mutableListOf<String>()
                routingObj.optJSONArray("provider_priority")?.let { arr ->
                    for (i in 0 until arr.length()) arr.optString(i).trim().lowercase().takeIf(String::isNotEmpty)?.let(providerPriority::add)
                }

                ModelsCatalog(
                    providers = providers,
                    routing = RoutingPreferences(
                        primaryProvider = routingObj.optString("primaryProvider").trim().lowercase(),
                        fallbackOrder = fallback,
                        taskPreferences = taskPrefs,
                        preferFreeProviders = routingObj.optBoolean("preferFreeProviders", false),
                        providerPriority = providerPriority,
                        roleCandidates = roleCandidates,
                        roleMinimumContext = roleMinimumContext,
                        taskTierCandidates = parseTaskTierCandidates(routingObj.optJSONObject("task_tiers")),
                        allowEmergencyCredentials = routingObj.optBoolean("allow_emergency_credentials", true)
                    ),
                    version = root.optInt("version", 1)
                )
            } catch (_: Exception) {
                EMPTY
            }
        }

        private fun parseTaskTierCandidates(obj: JSONObject?): Map<String, List<String>> {
            if (obj == null) return emptyMap()
            val result = linkedMapOf<String, List<String>>()
            for (tier in listOf("normal", "medium", "heavy")) {
                if (!obj.has(tier)) continue
                val refs = obj.optJSONArray(tier) ?: JSONArray()
                result[tier] = (0 until refs.length()).mapNotNull { index ->
                    refs.optString(index).trim().takeIf { it.contains("::") }?.let(::canonicalModelRef)
                }.distinct()
            }
            return result
        }

        /** Provider IDs are case-insensitive; model IDs remain exact catalog identities. */
        private fun canonicalModelRef(ref: String): String =
            ref.substringBefore("::").trim().lowercase() + "::" + ref.substringAfter("::").trim()

        private fun parseProvider(id: String, obj: JSONObject, modelCatalog: JSONObject): ProviderDefinition {
            val models = mutableListOf<ModelDefinition>()
            val modelKeys = modelCatalog.keys()
            val configured = mutableListOf<Pair<Int, JSONObject>>()
            while (modelKeys.hasNext()) {
                val key = modelKeys.next()
                if (!key.substringBefore("::").equals(id, ignoreCase = true)) continue
                val model = modelCatalog.optJSONObject(key) ?: continue
                configured.add(model.optInt("priority", 100) to model)
            }
            if (configured.isNotEmpty()) {
                configured.sortedBy { it.first }.forEach { (_, model) -> models.add(parseModel(id, model)) }
            } else {
                obj.optJSONArray("models")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        models.add(parseModel(id, m))
                    }
                }
            }
            return ProviderDefinition(
                id = id,
                enabled = obj.optBoolean("enabled", true),
                displayName = obj.optString("displayName").ifBlank { obj.optString("display_name", id) },
                baseUrl = obj.optString("baseUrl"),
                apiKeyEnvPrefix = obj.optString("apiKeyEnvPrefix").trim()
                    .ifEmpty { "${id.uppercase()}_API_KEY" },
                models = models,
                pricingType = obj.optString("pricingType", "verify").trim().lowercase(),
                adapter = obj.optString("adapter", id).trim().ifEmpty { id },
                catalogEndpoint = obj.optString("catalog_endpoint").trim(),
                primaryCredentialRef = obj.optJSONObject("credentials")?.optString("primary")
                    ?.trim()?.takeIf(String::isNotEmpty) ?: "${id.uppercase()}_API_KEY",
                emergencyCredentialRef = obj.optJSONObject("credentials")?.optString("emergency")
                    ?.trim()?.takeIf(String::isNotEmpty) ?: "${id.uppercase()}_EMERGENCY_API_KEY",
                billingModel = obj.optString("billing_model", "").trim().lowercase(),
                freeOnly = obj.optBoolean("free_only", false)
            )
        }

        private fun parseModel(provider: String, obj: JSONObject): ModelDefinition {
            val caps = obj.optJSONObject("capabilities") ?: JSONObject()
            val tasks = mutableListOf<String>()
            obj.optJSONArray("tasks")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim().lowercase()
                    if (t.isNotEmpty()) tasks.add(t)
                }
            }
            val roles = mutableSetOf<ModelRole>()
            obj.optJSONArray("roles")?.let { arr ->
                for (i in 0 until arr.length()) runCatching { ModelRole.valueOf(arr.optString(i).uppercase()) }
                    .getOrNull()?.let(roles::add)
            }
            val statuses = mutableMapOf<String, String>()
            obj.optJSONObject("capability_verification")?.let { v ->
                val iterator = v.keys()
                while (iterator.hasNext()) { val key = iterator.next(); statuses[key] = v.optString(key, "unknown").lowercase() }
            }
            fun stringSet(key: String, default: Set<String>) = obj.optJSONArray(key)?.let { arr ->
                (0 until arr.length()).map { arr.optString(it).trim().lowercase() }.filter(String::isNotEmpty).toSet()
            } ?: default
            val priceFields = linkedMapOf<String, String>()
            obj.optJSONObject("pricing")?.let { prices ->
                val iterator = prices.keys()
                while (iterator.hasNext()) {
                    val key = iterator.next()
                    val value = prices.opt(key)
                    if (value != null && value != JSONObject.NULL) priceFields[key] = value.toString()
                }
            }
            return ModelDefinition(
                provider = provider,
                id = obj.optString("id").trim(),
                name = obj.optString("name", obj.optString("id")),
                enabled = obj.optBoolean("enabled", true),
                priority = obj.optInt("priority", 100),
                contextWindow = if (obj.isNull("contextWindow")) null else obj.optInt("contextWindow").takeIf { it > 0 },
                maxOutputTokens = if (obj.isNull("maxOutputTokens")) null else obj.optInt("maxOutputTokens").takeIf { it > 0 },
                capabilities = ModelCapabilities(
                    streaming = caps.optBoolean("streaming", false),
                    streamingTools = caps.optBoolean("streamingTools", false),
                    tools = caps.optBoolean("tools", false),
                    vision = caps.optBoolean("vision", false),
                    json = caps.optBoolean("json", false),
                    reasoning = caps.optBoolean("reasoning", false)
                ),
                tasks = tasks,
                latency = obj.optString("latency").trim().lowercase(),
                roles = roles,
                verificationStatus = obj.optString("verification_status", if (roles.isEmpty()) "legacy-configured" else "needs_test").lowercase(),
                availabilityStatus = obj.optString("availability_status", "unknown").lowercase(),
                inputModalities = stringSet("input_modalities", setOf("text")),
                outputModalities = stringSet("output_modalities", setOf("text")),
                capabilityVerification = statuses,
                freeTierStatus = obj.optString("free_tier_status", "unknown").lowercase(),
                pricing = priceFields,
                pricingVerification = obj.optString("pricing_verification", "unknown").lowercase(),
                apiFamily = obj.optString("api_family", "unknown").lowercase()
            )
        }
    }
}

/**
 * Root configuration: non-secret catalog from APK assets and optional test/development environment values.
 *
 * Only `models.json` is packaged into the APK. Production credentials are
 * imported into Android Keystore storage and never bundled as APK assets.
 */
class RootConfig(
    val env: Map<String, String>,
    val catalog: ModelsCatalog
) {
    /** Env prefix for a provider, from the catalog or derived from its id. */
    fun apiKeyPrefixFor(provider: String): String {
        val id = provider.lowercase()
        return catalog.providers[id]?.apiKeyEnvPrefix ?: "${id.uppercase()}_API_KEY"
    }

    /**
     * All configured credentials for a provider, ordered by suffix
     * (`PREFIX_1`, `PREFIX_2`, ...). The unsuffixed `PREFIX` is also accepted.
     */
    fun credentialsFor(provider: String): List<String> {
        if (catalog.version >= 2) return listOfNotNull(
            env[catalog.providers[provider.lowercase()]?.primaryCredentialRef.orEmpty()]
                ?.trim()?.takeIf(String::isNotEmpty)
        )
        val prefix = apiKeyPrefixFor(provider)
        val found = mutableListOf<Pair<Int, String>>()
        env.forEach { (key, value) ->
            if (value.isBlank()) return@forEach
            if (key == prefix) found.add(0 to value)
            else if (key.startsWith("${prefix}_")) {
                val suffix = key.removePrefix("${prefix}_").toIntOrNull() ?: return@forEach
                found.add(suffix to value)
            }
        }
        return found.sortedBy { it.first }.map { it.second }
    }

    /** First configured credential for a provider, or "" when none is set. */
    fun firstCredential(provider: String): String = credentialsFor(provider).firstOrNull().orEmpty()

    /**
     * Resolve a `.env` text into provider secret slots:
     * `"provider_<id>_primary"` / `"provider_<id>_emergency"` -> value.
     *
     * Pure function: performs no storage. Unknown keys and blank values are
     * ignored. Used by SettingsStore.importProviderEnvironment().
     */
    fun recognizedCredentialSlots(envText: String): Map<String, String> {
        val env = parseEnv(envText)
        val out = LinkedHashMap<String, String>()
        catalog.providers.values.forEach { provider ->
            env[provider.primaryCredentialRef]?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out["provider_${provider.id}_primary"] = it }
            env[provider.emergencyCredentialRef]?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out["provider_${provider.id}_emergency"] = it }
        }
        env["PCLOUD_CLIENT_ID"]?.trim()?.takeIf(String::isNotEmpty)
            ?.let { out["cloud_pcloud_client_id"] = it }
        // Public Google OAuth configuration only. GOOGLE_GMAIL_WEB_CLIENT_SECRET is
        // deliberately never imported or stored on device; it belongs only in the
        // HTTPS OAuth broker environment.
        val googleConfig = com.syna.assistant.google.GoogleOAuthConfig.fromEnv(env)
        if (com.syna.assistant.google.GoogleOAuthConfig.isValidWebClientId(googleConfig.androidClientId)) {
            out[com.syna.assistant.google.GoogleOAuthConfig.SECRET_ANDROID_CLIENT_ID] = googleConfig.androidClientId
        }
        if (com.syna.assistant.google.GoogleOAuthConfig.isValidWebClientId(googleConfig.gmailWebClientId)) {
            out[com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_WEB_CLIENT_ID] = googleConfig.gmailWebClientId
        }
        if (googleConfig.gmailRedirectUri.isNotBlank() &&
            com.syna.assistant.google.GoogleOAuthConfig.isValidHttpsRedirect(googleConfig.gmailRedirectUri)) {
            out[com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_REDIRECT_URI] = googleConfig.gmailRedirectUri
        }
        val broker = env[com.syna.assistant.google.GoogleOAuthConfig.ENV_GMAIL_OAUTH_BROKER_URL]?.trim().orEmpty()
        if (com.syna.assistant.google.GoogleOAuthConfig.isValidHttpsOrigin(broker)) {
            out[com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_BROKER_URL] = broker.trimEnd('/')
        } else if (googleConfig.gmailRedirectUri.isNotBlank() &&
            com.syna.assistant.google.GoogleOAuthConfig.isValidHttpsRedirect(googleConfig.gmailRedirectUri)) {
            val derived = com.syna.assistant.google.GoogleOAuthConfig.originOf(googleConfig.gmailRedirectUri)
            if (com.syna.assistant.google.GoogleOAuthConfig.isValidHttpsOrigin(derived)) {
                out[com.syna.assistant.google.GoogleOAuthConfig.SECRET_GMAIL_BROKER_URL] = derived
            }
        }
        return out
    }

    fun primaryCredentialRef(provider: String): String = catalog.providers[provider.lowercase()]?.primaryCredentialRef
        ?: "${provider.uppercase()}_API_KEY"

    fun emergencyCredentialRef(provider: String): String = catalog.providers[provider.lowercase()]?.emergencyCredentialRef
        ?: "${provider.uppercase()}_EMERGENCY_API_KEY"

    fun importedPrimaryCredential(provider: String): String = env[primaryCredentialRef(provider)].orEmpty().trim()

    fun importedEmergencyCredential(provider: String): String = env[emergencyCredentialRef(provider)].orEmpty().trim()

    /** Configured primary provider: .env value, catalog value, then fallback. */
    fun primaryProvider(fallback: String = "gemini"): String {
        val envValue = env["SYNA_PRIMARY_PROVIDER"].orEmpty().trim().lowercase()
        if (envValue.isNotEmpty()) return envValue
        val catalogValue = catalog.routing.primaryProvider
        if (catalogValue.isNotEmpty()) return catalogValue
        return fallback
    }

    fun routerEnabled(): Boolean = env["SYNA_ROUTER_ENABLED"]?.trim()?.lowercase() != "false"

    companion object {
        const val MODELS_ASSET = "models.json"

        @Volatile
        private var instance: RootConfig? = null

        /** Load the non-secret catalog asset once. Never reads a credential asset. */
        fun get(context: Context): RootConfig {
            instance?.let { return it }
            val loaded = load(context)
            instance = loaded
            return loaded
        }

        private fun load(context: Context): RootConfig {
            val modelsText = runCatching {
                context.assets.open(MODELS_ASSET).bufferedReader().use { it.readText() }
            }.getOrDefault("")
            return create("", modelsText)
        }

        /** Pure factory for tests and non-Android callers. */
        fun create(envText: String, modelsJsonText: String): RootConfig =
            RootConfig(parseEnv(envText), ModelsCatalog.parse(modelsJsonText))

        /**
         * Parse a `.env` file: `KEY=value` lines, `#` comments, blank lines,
         * optional single/double quotes around the value. Keys are uppercased.
         */
        fun parseEnv(text: String): Map<String, String> {
            val result = mutableMapOf<String, String>()
            if (text.isBlank()) return result
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim().uppercase()
                if (key.isEmpty()) continue
                var value = line.substring(eq + 1).trim()
                if (value.length >= 2 &&
                    ((value.startsWith("\"") && value.endsWith("\"")) ||
                        (value.startsWith("'") && value.endsWith("'")))
                ) {
                    value = value.substring(1, value.length - 1)
                }
                result[key] = value
            }
            return result
        }
    }
}
