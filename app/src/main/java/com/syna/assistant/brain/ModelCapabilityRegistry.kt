package com.syna.assistant.brain

import com.syna.assistant.config.ModelDefinition
import com.syna.assistant.config.ModelsCatalog

/** Capability gate: a boolean claim is usable only when its evidence is verified. */
class ModelCapabilityRegistry(private val catalog: ModelsCatalog) {
    enum class State { SUPPORTED, UNSUPPORTED, UNKNOWN }

    fun state(model: ModelDefinition, capability: String): State {
        val supported = when (capability.lowercase()) {
            "tool_calling", "tools" -> model.capabilities.tools
            "vision" -> model.capabilities.vision
            "streaming" -> model.capabilities.streaming
            "streaming_tools" -> model.capabilities.streamingTools
            "structured_output", "json" -> model.capabilities.json
            "reasoning" -> model.capabilities.reasoning
            else -> return State.UNKNOWN
        }
        val key = when (capability.lowercase()) {
            "tool_calling" -> "tools"
            "structured_output" -> "json"
            "streaming_tools" -> "streamingTools"
            else -> capability.lowercase()
        }
        val evidence = model.capabilityVerification[key]
            ?: if (model.verificationStatus == "verified" && catalog.version >= 2) "unknown" else "legacy"
        if (evidence != "verified") {
            return if (catalog.version < 2 && supported) State.SUPPORTED else State.UNKNOWN
        }
        return if (supported) State.SUPPORTED else State.UNSUPPORTED
    }

    fun satisfies(model: ModelDefinition, required: Set<String>): Boolean = required.all {
        state(model, it) == State.SUPPORTED
    }
}
