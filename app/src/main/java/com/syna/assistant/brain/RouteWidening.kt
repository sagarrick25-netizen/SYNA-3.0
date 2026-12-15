package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole

/**
 * Capability-preserving widening of a role pool when the requested pool has no
 * usable route.
 *
 * A model that is allowed to handle a harder role (HEAVY) can always answer an
 * easier conversational one (CHAT). The reverse is never allowed: a chat-only
 * model must not be asked to run multi-step automation, and a long-context
 * request must not be widened to a model whose context window is unknown.
 *
 * TASK is deliberately excluded: device task tiers are explicit allowlists and
 * must never silently fall back to another tier or role.
 */
internal object RouteWidening {

    fun widerRole(role: ModelRole): ModelRole? = when (role) {
        ModelRole.CHAT -> ModelRole.HEAVY
        else -> null
    }

    fun widen(task: TaskSpec): TaskSpec? {
        val role = widerRole(task.primaryRole) ?: return null
        return task.copy(
            primaryRole = role,
            tierReason = "${task.tierReason}${if (task.tierReason.isBlank()) "" else "; "}widened from ${task.primaryRole.name} because that pool had no eligible route"
        )
    }
}
