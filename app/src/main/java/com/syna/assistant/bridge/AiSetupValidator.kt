package com.syna.assistant.bridge

import com.syna.assistant.brain.FreeModelPolicy
import com.syna.assistant.config.ModelRole
import com.syna.assistant.config.ModelsCatalog

/**
 * Non-secret, evidence-based validation of whether SYNA has at least one
 * genuinely usable chat route. The setup warning must disappear only when a
 * route passes the same catalog, credential, provider and free-only checks the
 * request router performs. Secret values are never read into the result.
 */
internal object AiSetupValidator {
    data class Result(
        val valid: Boolean,
        val code: String,
        val message: String,
        val provider: String,
        val model: String,
        val readyRoutes: Int,
        val missingCredentialProviders: List<String>,
        val disabledOrIneligibleModels: Int
    )

    fun evaluate(
        catalog: ModelsCatalog,
        routerEnabled: Boolean,
        hasCredential: (String) -> Boolean
    ): Result {
        if (!routerEnabled) {
            return Result(
                valid = false,
                code = "routing_disabled",
                message = "Model routing is disabled (SYNA_ROUTER_ENABLED=false), so SYNA cannot select a model. Enable routing and import provider credentials.",
                provider = "",
                model = "",
                readyRoutes = 0,
                missingCredentialProviders = emptyList(),
                disabledOrIneligibleModels = 0
            )
        }
        val chatRefs = catalog.routing.roleCandidates[ModelRole.CHAT].orEmpty()
        val candidates = mutableListOf<Pair<String, String>>()
        if (chatRefs.isNotEmpty()) {
            chatRefs.forEach { ref ->
                val provider = ref.substringBefore("::").trim().lowercase()
                val modelId = ref.substringAfter("::", "").trim()
                if (provider.isNotEmpty() && modelId.isNotEmpty()) candidates += provider to modelId
            }
        } else {
            catalog.enabledProviderIds().forEach { provider ->
                catalog.enabledModels(provider).forEach { model -> candidates += provider.lowercase() to model.id }
            }
        }
        if (candidates.isEmpty()) {
            return Result(
                valid = false,
                code = "no_enabled_models",
                message = "models.json declares no enabled CHAT model. Enable a verified free model in models.json and rebuild the app.",
                provider = "",
                model = "",
                readyRoutes = 0,
                missingCredentialProviders = emptyList(),
                disabledOrIneligibleModels = 0
            )
        }

        val ready = mutableListOf<Pair<String, String>>()
        val missingCredentials = linkedSetOf<String>()
        var ineligible = 0
        val seen = mutableSetOf<String>()
        for ((provider, modelId) in candidates) {
            if (!seen.add("$provider::$modelId")) continue
            val definition = catalog.providers[provider]
            if (definition == null || !definition.enabled) { ineligible++; continue }
            if (provider == "huggingface" || definition.adapter == "unverified" || definition.adapter == "local_model_extension") {
                ineligible++; continue
            }
            val model = definition.models.firstOrNull { it.id == modelId }
            val roleMatches = model == null || model.roles.isEmpty() && catalog.version < 2 ||
                ModelRole.CHAT in model.roles
            if (model == null || !model.enabled || !roleMatches ||
                FreeModelPolicy.hasHardAvailabilityFailure(model) ||
                !FreeModelPolicy.isFreeEligible(provider, model, definition)
            ) {
                ineligible++
                continue
            }
            if (!hasCredential(provider)) {
                missingCredentials += provider
                continue
            }
            ready += provider to modelId
        }

        if (ready.isNotEmpty()) {
            val provider = ready.first().first
            val model = ready.first().second
            return Result(
                valid = true,
                code = "ready",
                message = "A configured route is ready: $provider/$model. Live connectivity is verified only when a request is sent.",
                provider = provider,
                model = model,
                readyRoutes = ready.size,
                missingCredentialProviders = missingCredentials.toList(),
                disabledOrIneligibleModels = ineligible
            )
        }
        if (missingCredentials.isNotEmpty()) {
            val names = missingCredentials.joinToString(", ")
            return Result(
                valid = false,
                code = "missing_credentials",
                message = "No provider credential is available for an enabled CHAT model. Import a project .env file in Settings with the required key for: $names, then retry. Credential values are never shown.",
                provider = missingCredentials.first(),
                model = "",
                readyRoutes = 0,
                missingCredentialProviders = missingCredentials.toList(),
                disabledOrIneligibleModels = ineligible
            )
        }
        return Result(
            valid = false,
            code = "no_eligible_chat_model",
            message = "No configured CHAT model in models.json is enabled and eligible under the free-only policy. Enable a verified free CHAT model in models.json, rebuild the app, then import its provider credential.",
            provider = "",
            model = "",
            readyRoutes = 0,
            missingCredentialProviders = missingCredentials.toList(),
            disabledOrIneligibleModels = ineligible
        )
    }
}
