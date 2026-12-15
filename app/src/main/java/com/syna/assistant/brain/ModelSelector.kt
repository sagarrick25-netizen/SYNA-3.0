package com.syna.assistant.brain

import com.syna.assistant.config.ModelDefinition
import com.syna.assistant.config.ModelsCatalog
import com.syna.assistant.config.ModelRole
import java.util.concurrent.ConcurrentHashMap

/**
 * Chooses which models to try for a provider and task, using the central
 * `models.json` catalog (priorities, capabilities, tasks, latency) instead of
 * hardcoded model IDs.
 *
 * Selection order for a task:
 *  1. Models that declare a required capability (from `routing.taskPreferences`).
 *  2. Models preferring reasoning when the task asks for it.
 *  3. Models matching the preferred latency label.
 *  4. Otherwise by ascending priority.
 *
 * Models that recently failed with a model-level error are temporarily skipped.
 */
class ModelSelector(
    private val catalog: ModelsCatalog,
    private val catalogAvailability: (provider: String, model: String) -> Boolean? = { _, _ -> null },
    private val catalogContextWindow: (provider: String, model: String) -> Int? = { _, _ -> null },
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    private val capabilityRegistry = ModelCapabilityRegistry(catalog)
    private val modelCooldowns = ConcurrentHashMap<String, Long>()

    private fun key(provider: String, modelId: String) = "${provider.lowercase()}/$modelId"

    fun isModelCooling(provider: String, modelId: String): Boolean {
        val until = modelCooldowns[key(provider, modelId)] ?: return false
        if (now() >= until) {
            modelCooldowns.remove(key(provider, modelId))
            return false
        }
        return true
    }

    /** Mark a model unavailable for a while after a model-level failure. */
    fun markModelFailed(provider: String, modelId: String, cooldownMs: Long = 2 * 60_000L) {
        if (modelId.isBlank()) return
        modelCooldowns[key(provider, modelId)] = now() + cooldownMs
    }

    /**
     * Ordered list of models to try for [provider] and [task].
     * Returns an empty list when the catalog has no usable model for it.
     */
    fun selectModels(provider: String, task: String): List<ModelDefinition> {
        val p = provider.lowercase()
        val definition = catalog.providers[p]
        val normalizedTask = task.trim().lowercase()
        val available = catalog.enabledModels(p)
            .filter { FreeModelPolicy.isFreeEligible(p, it, definition) }
            .filterNot { FreeModelPolicy.hasHardAvailabilityFailure(it) }
            .filterNot { isModelCooling(p, it.id) }
            .filter { catalogAvailability(p, it.id) != false }
            .filter { it.tasks.isEmpty() || normalizedTask in it.tasks }
        if (available.isEmpty()) return emptyList()

        val pref = catalog.routing.taskPreferences[task.lowercase()]
        val required = pref?.requireCapability.orEmpty()
        val capable = if (required.isNotBlank()) {
            available.filter {
                when (required) {
                    "vision" -> it.capabilities.vision
                    "tools" -> it.capabilities.tools
                    "streaming" -> it.capabilities.streaming
                    "json" -> it.capabilities.json
                    "reasoning" -> it.capabilities.reasoning
                    else -> true
                }
            }
        } else {
            available
        }
        // A declared requirement is strict. Selecting a model without that
        // capability would only produce a predictable request failure.
        if (required.isNotBlank() && capable.isEmpty()) return emptyList()
        val base = if (required.isNotBlank()) capable else available

        return base.sortedWith(
            compareBy<ModelDefinition> {
                if (pref?.preferReasoning == true && it.capabilities.reasoning) 0 else 1
            }
                .thenBy {
                    if (pref != null && pref.preferLatency.isNotBlank() && it.latency == pref.preferLatency) 0 else 1
                }
                .thenBy { it.priority }
                .thenBy { it.id }
        )
    }

    /** Strict role/capability selection for the task-aware route path. */
    fun selectModels(provider: String, task: TaskSpec): List<ModelDefinition> {
        val p = provider.lowercase()
        val definition = catalog.providers[p]
        val roleRefs = catalog.routing.roleCandidates[task.primaryRole].orEmpty()
        val configuredTierRefs = if (task.primaryRole == ModelRole.TASK) {
            catalog.routing.taskTierCandidates[task.taskTier.id]
        } else null
        // V2 catalogs had no tier pools. Keep their TASK role pool as an explicit
        // legacy compatibility path; V3 catalogs must configure each tier.
        val legacyTaskTierPool = task.primaryRole == ModelRole.TASK &&
            catalog.version < 3 && configuredTierRefs == null
        val tierRefs = configuredTierRefs?.toSet()
        val minimumContext = maxOf(
            task.estimatedContextTokens + task.minimumOutputTokens,
            catalog.routing.roleMinimumContext[task.primaryRole] ?: 0
        )
        return catalog.enabledModels(p)
            .filter { FreeModelPolicy.isFreeEligible(p, it, definition) }
            .filterNot { FreeModelPolicy.hasHardAvailabilityFailure(it) }
            .filterNot { isModelCooling(p, it.id) }
            .filter { catalogAvailability(p, it.id) != false }
            .filter { model ->
                if (model.roles.isEmpty()) return@filter catalog.version < 2 &&
                    (model.tasks.isEmpty() || legacyTasks(task.primaryRole).any { it in model.tasks })
                task.primaryRole in model.roles && task.additionalRoles.all { it in model.roles }
            }
            .filter { model ->
                if (roleRefs.isEmpty()) catalog.version < 2
                else "$p::${model.id}" in roleRefs
            }
            .filter { model ->
                if (task.primaryRole != ModelRole.TASK || legacyTaskTierPool) true
                else tierRefs?.contains("$p::${model.id}") == true
            }
            .filter { model ->
                val context = model.contextWindow ?: catalogContextWindow(p, model.id)
                context?.let { it >= minimumContext } ?: (task.primaryRole != ModelRole.LONG && task.estimatedContextTokens < 64_000)
            }
            .filter { model -> capabilityRegistry.satisfies(model, task.requiredCapabilities) }
            .sortedWith(compareBy<ModelDefinition> { it.priority }.thenBy { it.id })
    }

    fun clearAll() = modelCooldowns.clear()

    private fun legacyTasks(role: ModelRole): Set<String> = when (role) {
        ModelRole.CHAT -> setOf("simple", "normal", "chat")
        ModelRole.HEAVY -> setOf("complex", "coding", "reasoning", "heavy")
        ModelRole.TASK -> setOf("automation", "vision", "task")
        ModelRole.LONG -> emptySet()
    }
}
