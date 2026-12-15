package com.syna.assistant.brain

import com.syna.assistant.config.ModelDefinition
import com.syna.assistant.config.ProviderDefinition

/**
 * Final-boundary enforcement of the user's "zero-price models only" rule.
 *
 * The rule is evaluated against the packaged catalog, not the UI:
 *
 *  - a model with any provider-reported price field is accepted only when every
 *    field is exactly zero and the catalog marks that pricing as verified;
 *  - a `zero_price_only` provider (OpenRouter) must additionally pass the
 *    immutable allowlist, because a live catalog refresh may change a price;
 *  - a `free_tier` provider (a documented free plan with no paid billing path
 *    configured, e.g. Groq) may run a model with no per-token price, but never
 *    a model whose catalog status says it is paid or not entitled;
 *  - a `paid` provider may only run an explicitly verified zero-price model;
 *  - an unknown billing model rejects everything, because an unknown price is
 *    never assumed to be free.
 *
 * This runs again at the HTTP request boundary so a stale route list cannot
 * bypass it.
 */
internal object FreeModelPolicy {

    enum class Billing { FREE_TIER, ZERO_PRICE_ONLY, PAID, UNKNOWN }

    fun billingOf(definition: ProviderDefinition?): Billing = when (definition?.billingModel?.lowercase()) {
        "free_tier", "free" -> Billing.FREE_TIER
        "zero_price_only", "zero_price" -> Billing.ZERO_PRICE_ONLY
        "paid" -> Billing.PAID
        "unknown" -> Billing.UNKNOWN
        // Legacy catalogs predate `billing_model`. A provider that is not
        // explicitly free-only or paid is treated as its configured free plan;
        // any declared non-zero price is still rejected above.
        else -> when {
            definition == null -> Billing.UNKNOWN
            definition.freeOnly || definition.id.equals("openrouter", ignoreCase = true) -> Billing.ZERO_PRICE_ONLY
            definition.pricingType == "paid" -> Billing.PAID
            else -> Billing.FREE_TIER
        }
    }

    /** True only for an explicitly verified, all-zero provider price. */
    fun hasVerifiedZeroPrice(model: ModelDefinition): Boolean {
        if (model.pricing.isEmpty()) return false
        if (model.pricingVerification != "verified") return false
        if (!model.pricing.keys.containsAll(setOf("prompt", "completion"))) return false
        return model.pricing.values.all { raw -> raw.toBigDecimalOrNull()?.signum() == 0 }
    }

    private fun hasKnownCharge(model: ModelDefinition): Boolean =
        model.pricing.values.any { raw -> raw.toBigDecimalOrNull()?.signum() == 1 }

    private fun knownNegativeStatus(model: ModelDefinition): Boolean {
        val free = model.freeTierStatus.lowercase()
        return free == "paid" || free.contains("not_entitlement")
    }

    /**
     * Runtime availability evidence recorded in the packaged catalog. A model
     * that is still enabled but whose last recorded state was a hard rejection
     * (bad credential, missing model) is not selected again.
     */
    fun hasHardAvailabilityFailure(model: ModelDefinition): Boolean {
        val status = model.availabilityStatus.lowercase()
        return status.contains("authentication_rejected") ||
            status.contains("http_401") ||
            status.contains("http_403") ||
            status.contains("http_404") ||
            status.contains("http_410") ||
            status.contains("not_found") ||
            status.contains("not_listed") ||
            status.contains("not_in_requested_catalog")
    }

    fun isFreeEligible(
        provider: String,
        model: ModelDefinition?,
        definition: ProviderDefinition?
    ): Boolean {
        if (model == null) return false
        if (!model.enabled) return false
        if (!provider.equals(model.provider, ignoreCase = true)) return false
        if (hasKnownCharge(model)) return false
        if (knownNegativeStatus(model)) return false
        // Any declared price that is not a verified all-zero price is unknown
        // or chargeable, so it is rejected before billing can happen.
        if (model.pricing.isNotEmpty() && !hasVerifiedZeroPrice(model)) return false
        return when (billingOf(definition)) {
            Billing.ZERO_PRICE_ONLY -> OpenRouterFreeOnlyPolicy.isAllowed(provider, model.id, model)
            Billing.PAID -> hasVerifiedZeroPrice(model)
            Billing.FREE_TIER -> true
            Billing.UNKNOWN -> false
        }
    }

    fun isFreeEligible(provider: String, modelId: String, definition: ProviderDefinition?): Boolean {
        val candidate = definition?.models?.firstOrNull { it.id == modelId }
        return isFreeEligible(provider, candidate, definition)
    }
}
