package com.syna.assistant.bridge

/**
 * Pure safety policy for Reset Application. The UI renders the corresponding
 * warning -> Continue -> final typed-confirmation steps; the native bridge
 * enforces the same exact confirmation and a single execution gate.
 */
internal object SafeResetPolicy {
    const val CONFIRMATION_TEXT = "RESET"
    const val STEP_WARNING = 1
    const val STEP_CONTINUE = 2
    const val STEP_FINAL = 3
    val orderedSteps = listOf(STEP_WARNING, STEP_CONTINUE, STEP_FINAL)

    fun nextStep(currentStep: Int): Int? = when (currentStep) {
        STEP_WARNING -> STEP_CONTINUE
        STEP_CONTINUE -> STEP_FINAL
        else -> null
    }

    /** Exact, case-sensitive match; whitespace or partial text must never pass. */
    fun isExactConfirmation(value: String?): Boolean = value == CONFIRMATION_TEXT

    fun canExecute(value: String?, inProgress: Boolean, completed: Boolean): Boolean =
        !inProgress && !completed && isExactConfirmation(value)
}

/** Prevents accidental double execution and repeated reset calls after completion. */
internal class SafeResetGate {
    enum class BeginResult { STARTED, IN_PROGRESS, ALREADY_COMPLETED, INVALID_CONFIRMATION }

    private var inProgress = false
    private var completed = false

    @Synchronized
    fun begin(confirmation: String?): BeginResult {
        if (completed) return BeginResult.ALREADY_COMPLETED
        if (inProgress) return BeginResult.IN_PROGRESS
        if (!SafeResetPolicy.canExecute(confirmation, inProgress, completed)) {
            return BeginResult.INVALID_CONFIRMATION
        }
        inProgress = true
        return BeginResult.STARTED
    }

    @Synchronized
    fun finish(success: Boolean) {
        inProgress = false
        if (success) completed = true
    }

    @Synchronized
    fun isInProgress(): Boolean = inProgress

    @Synchronized
    fun isCompleted(): Boolean = completed
}
