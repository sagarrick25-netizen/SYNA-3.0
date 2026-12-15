package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole
import com.syna.assistant.config.ModelsCatalog

/**
 * Pure, testable explanation of why no configured route is currently usable.
 *
 * Every statement is derived from an explicit input signal: catalog state,
 * credential presence, or a remaining cooldown supplied by the caller. When a
 * candidate passed all known checks but was still not selected, it is reported
 * as "not selected" rather than given a guessed cause.
 */
internal object RouteDiagnosis {

    data class Input(
        val catalog: ModelsCatalog,
        val task: TaskSpec,
        val routerEnabled: Boolean,
        val credentialFor: (provider: String) -> ApiCredential?,
        val credentialCooldownMs: (credentialId: String) -> Long,
        val providerCooldownMs: (provider: String) -> Long,
        val modelCooling: (provider: String, model: String) -> Boolean,
        val quotaCooldownMs: (provider: String, model: String, credentialId: String) -> Long
    )

    fun explain(input: Input): String {
        if (!input.routerEnabled) {
            return "Model routing is disabled in models.json, so SYNA has no configured model to answer with."
        }
        val catalog = input.catalog
        val task = input.task
        val roleRefs = catalog.routing.roleCandidates[task.primaryRole].orEmpty()
        val refs = if (task.primaryRole == ModelRole.TASK) {
            catalog.routing.taskTierCandidates[task.taskTier.id] ?: roleRefs
        } else roleRefs
        if (refs.isEmpty()) {
            return "models.json declares no ${task.primaryRole.name} model pool, so no model can be selected for this request."
        }

        val capabilities = ModelCapabilityRegistry(catalog)
        val disabled = mutableListOf<String>()
        val missingConfiguration = mutableListOf<String>()
        val cooling = mutableListOf<String>()
        val excluded = mutableListOf<String>()
        val unexplained = mutableListOf<String>()

        for (ref in refs.distinct()) {
            val provider = ref.substringBefore("::").trim().lowercase()
            val modelId = ref.substringAfter("::", "").trim()
            if (provider.isEmpty() || modelId.isEmpty()) continue
            val definition = catalog.providers[provider]
            if (definition == null) {
                missingConfiguration += "$ref (provider not in models.json)"
                continue
            }
            if (!definition.enabled) {
                disabled += "$ref (provider disabled)"
                continue
            }
            val model = definition.models.firstOrNull { it.id == modelId }
            if (model == null) {
                missingConfiguration += "$ref (model not in models.json)"
                continue
            }
            if (!model.enabled) {
                disabled += ref
                continue
            }
            if (FreeModelPolicy.hasHardAvailabilityFailure(model) ||
                !FreeModelPolicy.isFreeEligible(provider, model, definition)
            ) {
                excluded += "$ref (not verified free or unavailable)"
                continue
            }
            val credential = input.credentialFor(provider)
            if (credential == null) {
                missingConfiguration += "$provider (no API key)"
                continue
            }
            val credentialRemaining = input.credentialCooldownMs(credential.id)
            if (credentialRemaining > 0) {
                cooling += "$ref (credential cooling for ${durationLabel(credentialRemaining)})"
                continue
            }
            val providerRemaining = input.providerCooldownMs(provider)
            if (providerRemaining > 0) {
                cooling += "$ref (provider cooling for ${durationLabel(providerRemaining)})"
                continue
            }
            if (input.modelCooling(provider, modelId)) {
                cooling += "$ref (model cooling)"
                continue
            }
            val quotaRemaining = input.quotaCooldownMs(provider, modelId, credential.id)
            if (quotaRemaining > 0) {
                cooling += "$ref (rate-limited for ${durationLabel(quotaRemaining)})"
                continue
            }
            val unsupported = task.requiredCapabilities.filter {
                capabilities.state(model, it) != ModelCapabilityRegistry.State.SUPPORTED
            }
            if (unsupported.isNotEmpty()) {
                excluded += "$ref (missing ${unsupported.sorted().joinToString(", ")})"
                continue
            }
            if (model.roles.isNotEmpty() && task.primaryRole !in model.roles) {
                excluded += "$ref (not assigned to ${task.primaryRole.name})"
                continue
            }
            // The catalogue currently resolves this ref but the selector still
            // excluded it (context window, cached availability or task tags).
            unexplained += ref
        }

        return buildString {
            append("No ${task.primaryRole.name} route is currently eligible.")
            if (cooling.isNotEmpty()) append(" Cooling down: ${cooling.joinToString("; ")}.")
            if (disabled.isNotEmpty()) {
                append(" Disabled in models.json: ${disabled.take(6).joinToString(", ")}")
                if (disabled.size > 6) append(" and ${disabled.size - 6} more")
                append(".")
            }
            if (missingConfiguration.isNotEmpty()) {
                append(" Missing configuration: ${missingConfiguration.joinToString("; ")}.")
            }
            if (excluded.isNotEmpty()) append(" Excluded: ${excluded.take(4).joinToString("; ")}.")
            if (unexplained.isNotEmpty()) append(" Not selected: ${unexplained.take(4).joinToString(", ")}.")
            append(" ")
            append(
                if (cooling.isNotEmpty()) {
                    "Wait for the cooldown to expire, or enable another free ${task.primaryRole.name} model in models.json."
                } else {
                    "Enable another free ${task.primaryRole.name} model or add the missing credential, then retry."
                }
            )
        }.take(600)
    }

    private fun durationLabel(remainingMs: Long): String {
        val seconds = ((remainingMs + 999L) / 1_000L).coerceAtLeast(1L)
        return if (seconds < 60L) "${seconds}s" else "${seconds / 60L}m ${seconds % 60L}s"
    }
}
