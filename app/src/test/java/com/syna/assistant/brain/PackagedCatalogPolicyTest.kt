package com.syna.assistant.brain

import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Guards the shipped `models.json` itself, not a synthetic fixture. No enabled
 * OpenRouter model may sit outside the immutable zero-price allowlist.
 */
class PackagedCatalogPolicyTest {

    private fun rootCatalogFile(): File? = listOf(
        File("models.json"),
        File("../models.json"),
        File("../../models.json")
    ).firstOrNull { it.isFile }

    private fun catalog(): ModelsCatalog? =
        rootCatalogFile()?.readText()?.let { ModelsCatalog.parse(it) }

    @Test
    fun `shipped catalog never enables a paid OpenRouter model`() {
        val catalog = catalog()
        assumeTrue("models.json not found from test working directory", catalog != null)
        val openrouter = catalog!!.providers["openrouter"] ?: return
        for (model in openrouter.models.filter { it.enabled }) {
            assertTrue(
                "Enabled OpenRouter model is outside the verified free allowlist: ${model.id}",
                OpenRouterFreeOnlyPolicy.isAllowed(model)
            )
        }
    }

    @Test
    fun `shipped catalog has no enabled model outside a verified provider`() {
        val catalog = catalog()
        assumeTrue("models.json not found from test working directory", catalog != null)
        for (provider in catalog!!.providers.values) {
            if (provider.enabled) continue
            assertFalse(
                "Disabled provider ${provider.id} exposes selectable models",
                catalog.enabledModels(provider.id).isNotEmpty()
            )
        }
    }
}
