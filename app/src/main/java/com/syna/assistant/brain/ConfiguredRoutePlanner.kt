package com.syna.assistant.brain

import com.syna.assistant.config.ModelDefinition
import com.syna.assistant.config.ModelsCatalog

/** Finite, configuration-only ordering. V2 uses role provider priority and one primary key. */
internal object ConfiguredRoutePlanner {
    data class Candidate(
        val provider: String,
        val model: String,
        val credential: ApiCredential
    )

    fun plan(
        catalog: ModelsCatalog,
        primaryProvider: String,
        credentialsByProvider: Map<String, List<ApiCredential>>,
        modelsForProvider: (String) -> List<ModelDefinition>
    ): List<Candidate> {
        val configuredIds = catalog.providers.keys.map { it.lowercase() }.toSet()
        val providerOrder = linkedSetOf<String>()
        val primary = primaryProvider.trim().lowercase()
        if (catalog.routing.providerPriority.isNotEmpty()) {
            catalog.routing.providerPriority.forEach { id -> if (id in configuredIds) providerOrder.add(id) }
        } else if (primary in configuredIds) providerOrder.add(primary)
        catalog.routing.fallbackOrder.forEach { provider ->
            val id = provider.trim().lowercase()
            if (id in configuredIds) providerOrder.add(id)
        }
        catalog.enabledProviderIds().forEach { providerOrder.add(it.lowercase()) }

        val eligible = providerOrder.mapNotNull { provider ->
            val definition = catalog.providers[provider] ?: return@mapNotNull null
            if (!definition.enabled) return@mapNotNull null
            // Hugging Face is reserved for a future local-model integration in this phase.
            if (provider == "huggingface" || definition.adapter == "unverified" || definition.adapter == "local_model_extension") {
                return@mapNotNull null
            }
            if (provider != primary && catalog.routing.preferFreeProviders && definition.pricingType == "paid") {
                return@mapNotNull null
            }
            val models = modelsForProvider(provider).filter { it.enabled && it.id.isNotBlank() }
            val keys = credentialsByProvider[provider].orEmpty()
                .filter { it.provider.equals(provider, ignoreCase = true) && it.apiKey.isNotBlank() }
            if (models.isEmpty() || keys.isEmpty()) null else Triple(provider, models, keys)
        }

        val result = mutableListOf<Candidate>()
        for ((provider, models, keys) in eligible) {
            val credential = keys.firstOrNull() ?: continue
            models.forEach { model -> result.add(Candidate(provider, model.id, credential)) }
        }
        return result
    }
}
