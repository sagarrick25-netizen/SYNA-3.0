package com.syna.assistant.brain

import com.syna.assistant.config.ModelDefinition

/**
 * Defense in depth for the user's OpenRouter free-only rule. The immutable
 * allowlist is derived from the provider's live catalog; catalog refreshes
 * cannot add a model to it. Dynamic routers are deliberately excluded because
 * the final billed model cannot be pinned before the request.
 */
internal object OpenRouterFreeOnlyPolicy {
    private val verifiedZeroPriceModels = setOf(
        "google/gemma-4-26b-a4b-it:free",
        "liquid/lfm-3-1.7b:free",
        "nvidia/nemotron-3-ultra-550b-a55b:free",
        "google/gemma-4-31b-it:free",
        "nvidia/nemotron-3.5-super-vl:free",
        "nvidia/nemotron-3.5-lightning:free"
    )

    fun isAllowed(model: ModelDefinition): Boolean {
        if (!model.provider.equals("openrouter", ignoreCase = true)) return true
        if (model.id !in verifiedZeroPriceModels) return false
        if (model.pricingVerification != "verified" || model.freeTierStatus != "verified") return false
        if (model.pricing.isEmpty()) return false
        // OpenRouter's current catalog reports per-token prompt/completion
        // prices for these models. Reject missing, malformed, negative, or
        // non-zero values, including any newly introduced charge field.
        val required = setOf("prompt", "completion")
        if (!model.pricing.keys.containsAll(required)) return false
        return model.pricing.values.all { raw ->
            raw.toBigDecimalOrNull()?.let { it.signum() == 0 } == true
        }
    }

    fun isAllowed(provider: String, modelId: String, model: ModelDefinition?): Boolean =
        !provider.equals("openrouter", ignoreCase = true) ||
            (model != null && model.id == modelId && isAllowed(model))

    fun verifiedAllowlist(): Set<String> = verifiedZeroPriceModels
}
