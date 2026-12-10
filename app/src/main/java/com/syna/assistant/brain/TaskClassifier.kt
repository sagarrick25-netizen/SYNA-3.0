package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole

/**
 * Three-level task complexity used for model-pool routing.
 *
 * Independent of [ModelRole]: CHAT, LONG and the VISION capability remain
 * separate. A task can be NORMAL + VISION, MEDIUM + VISION, etc.
 */
enum class TaskTier(val id: String, val maxRounds: Int) {
    /** Single, predictable operation (torch, open app, one tool call). */
    NORMAL("normal", 3),

    /** Moderate planning: navigation, 2+ actions, screen reading. */
    MEDIUM("medium", 5),

    /** Complex, conditional or long multi-step automation. */
    HEAVY("heavy", 9);

    /** Escalate only on a newly observed, unexecuted plan that exceeds this tier. */
    fun nextForPlannedActions(actionCount: Int): TaskTier? = when {
        this == NORMAL && actionCount >= 2 -> MEDIUM
        this == MEDIUM && actionCount >= 4 -> HEAVY
        else -> null
    }
}

/** Deterministic, local task description used before any provider request. */
data class TaskSpec(
    val primaryRole: ModelRole,
    val additionalRoles: Set<ModelRole> = emptySet(),
    val requiredCapabilities: Set<String> = emptySet(),
    val inputModalities: Set<String> = setOf("text"),
    val estimatedContextTokens: Int,
    val minimumOutputTokens: Int = 512,
    val complexity: String = "normal",
    val confidence: Double = 0.8,
    val hasImagePayload: Boolean = false,
    /** Three-level task tier for tier-specific model pools. */
    val taskTier: TaskTier = TaskTier.NORMAL,
    /** Short, non-sensitive reason for the chosen tier (diagnostics only). */
    val tierReason: String = ""
)

object TaskClassifier {
    private val greetings = Regex("^(hi|hello|hey|yo|namaste|namaskar|how are you|thanks|thank you|ok|okay|bye)[!. ,]*$", RegexOption.IGNORE_CASE)
    private val code = listOf("code", "coding", "debug", "crash", "exception", "architecture", "refactor", "implementation", "algorithm", "kotlin", "java", "python", "sql", "compile")
    private val actionVerb = Regex("(?i)\\b(?:open|launch|tap|click|press|turn\\s+on|turn\\s+off|enable|disable|search(?:\\s+for|\\s+in)?|type|scroll|swipe|set\\s+(?:an?\\s+)?alarm|send\\s+(?:a\\s+)?message|खोल(?:ो|िए)?|चालू\\s+करो|बंद\\s+करो|टैप|क्लिक)\\b")
    private val screenInspection = Regex("(?i)\\b(?:read this screen|read the screen|what is on my screen|what's on my screen|inspect my screen|look at my screen|current screen)\\b")
    private val imageIntent = Regex("(?i)\\b(?:analy[sz]e|describe|read|inspect|explain|what(?:'s| is) in|look at)\\b.{0,40}\\b(?:screenshot|screen shot|image|picture|photo)\\b")
    private val deviceStatusIntent = Regex("(?i)\\b(?:check|tell me|what(?:'s| is))\\b.{0,30}\\b(?:battery(?: level| status)?|device status|storage space|current time)\\b|\\b(?:current )?battery (?:level|status)\\b")
    private val longWork = listOf("large codebase", "whole codebase", "entire repository", "long document", "large document", "entire transcript", "long conversation", "all these files", "very large file")

    // --- Three-level task tier signals -----------------------------------
    private val conditionalWork = Regex("(?i)\\b(?:if|when|unless|otherwise|based on|compare|decide|depending on|agar|अगर)\\b")
    private val multiStepWork = listOf(
        " then ", " and then ", "after that", "next,", "finally", "step 1", "step 2",
        " phir ", "फिर", " uske baad", "उसके बाद"
    )

    /**
     * Resolve the three-level task tier from observable signals only.
     * Deterministic and cheap - never calls a model.
     */
    private fun resolveTier(
        lower: String,
        needsTools: Boolean,
        needsVision: Boolean,
        screenRead: Boolean,
        textLength: Int
    ): Pair<TaskTier, String> {
        val actionCount = actionVerb.findAll(lower).count()
        val hasMultiStep = multiStepWork.any(lower::contains)
        // A factual phrase such as "tell me if the battery is charging" is a
        // status lookup, not a decision workflow. Treat a conditional as HEAVY
        // only when it governs an action/sequence.
        val hasConditional = conditionalWork.containsMatchIn(lower) &&
            (actionCount > 0 || hasMultiStep)

        return when {
            hasConditional ->
                TaskTier.HEAVY to "conditional/decision workflow"
            actionCount >= 3 ->
                TaskTier.HEAVY to "$actionCount actions"
            needsTools && needsVision && textLength >= 120 ->
                TaskTier.HEAVY to "screen interpretation + multi-step control"
            hasMultiStep ->
                TaskTier.MEDIUM to "multi-step sequence"
            actionCount >= 2 ->
                TaskTier.MEDIUM to "$actionCount actions"
            screenRead ->
                TaskTier.MEDIUM to "screen reading required"
            needsTools || needsVision ->
                TaskTier.NORMAL to "single operation"
            else ->
                TaskTier.NORMAL to "no automation"
        }
    }

    fun classify(
        message: String,
        hasImage: Boolean = false,
        estimatedContextTokens: Int? = null,
        attachmentCount: Int = 0
    ): TaskSpec {
        val text = message.trim()
        val lower = text.lowercase()
        val estimated = (estimatedContextTokens ?: ((text.length / 3.7).toInt() + 1)).coerceAtLeast(1)
        val isLong = estimated >= 100_000 || attachmentCount > 0 && estimated >= 64_000 || longWork.any(lower::contains)
        val screenRead = screenInspection.containsMatchIn(lower)
        val informational = listOf("how to ", "how do i ", "how can i ", "explain how to ").any(lower::startsWith)
        val needsVision = hasImage || (!screenRead && imageIntent.containsMatchIn(lower))
        val needsTools = screenRead || deviceStatusIntent.containsMatchIn(lower) || (!informational && actionVerb.containsMatchIn(lower))
        val needsCode = code.any(lower::contains)

        if (isLong) {
            return TaskSpec(
                primaryRole = ModelRole.LONG,
                additionalRoles = if (needsCode || lower.contains("reason")) setOf(ModelRole.HEAVY) else emptySet(),
                requiredCapabilities = buildSet {
                    if (needsVision) add("vision")
                    if (needsTools) add("tool_calling")
                    if (needsCode) add("reasoning")
                },
                inputModalities = buildSet { add("text"); if (needsVision) add("image") },
                estimatedContextTokens = estimated,
                minimumOutputTokens = 2_048,
                complexity = "long",
                confidence = if (estimated >= 100_000 || attachmentCount > 0) 0.95 else 0.78,
                hasImagePayload = hasImage
            )
        }
        if (needsTools || needsVision) {
            val (tier, tierReason) = resolveTier(lower, needsTools, needsVision, screenRead, text.length)
            return TaskSpec(
                primaryRole = ModelRole.TASK,
                requiredCapabilities = buildSet { if (needsTools) add("tool_calling"); if (needsVision) add("vision") },
                inputModalities = buildSet { add("text"); if (needsVision) add("image") },
                estimatedContextTokens = estimated,
                minimumOutputTokens = 1_024,
                complexity = when (tier) {
                    TaskTier.NORMAL -> "normal"
                    TaskTier.MEDIUM -> "medium"
                    TaskTier.HEAVY -> "heavy"
                },
                confidence = 0.85,
                hasImagePayload = hasImage,
                taskTier = tier,
                tierReason = tierReason
            )
        }
        if (needsCode || lower.contains("design an architecture") || lower.contains("multi-step")) {
            return TaskSpec(
                ModelRole.HEAVY,
                estimatedContextTokens = estimated,
                minimumOutputTokens = 1_024,
                complexity = "complex",
                confidence = 0.82,
                taskTier = TaskTier.HEAVY,
                tierReason = "heavy reasoning/coding"
            )
        }
        if (greetings.matches(text) || (text.length < 80 && (text.endsWith("?") || text.length < 30))) {
            return TaskSpec(ModelRole.CHAT, estimatedContextTokens = estimated, minimumOutputTokens = 256, complexity = "simple", confidence = 0.94)
        }
        return TaskSpec(ModelRole.CHAT, estimatedContextTokens = estimated, minimumOutputTokens = 512, confidence = 0.68)
    }
}
