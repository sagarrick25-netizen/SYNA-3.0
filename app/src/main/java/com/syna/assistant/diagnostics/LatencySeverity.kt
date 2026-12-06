package com.syna.assistant.diagnostics

/** Explicit end-to-end operation duration bands used by diagnostics. */
internal object LatencySeverity {
    fun classify(totalMs: Long?): String = when {
        totalMs == null || totalMs < 0L -> "UNKNOWN"
        totalMs <= 2_000L -> "NORMAL"
        totalMs <= 10_000L -> "SLOW"
        totalMs <= 30_000L -> "VERY_SLOW"
        else -> "CRITICAL"
    }

    fun fromMessage(message: String): String {
        val duration = Regex("(?:^|\\s)totalMs=(\\d+)").find(message)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return classify(duration)
    }
}
