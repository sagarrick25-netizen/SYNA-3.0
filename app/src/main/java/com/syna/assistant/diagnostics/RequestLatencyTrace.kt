package com.syna.assistant.diagnostics

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight monotonic per-request timing collector.
 *
 * Only fixed stage names, non-negative millisecond durations and safe flags are
 * emitted. User text, memory values, prompts, URLs and credentials are never
 * accepted by this API, so diagnostics cannot leak conversation content.
 */
class RequestLatencyTrace(
    private val requestId: String,
    private val diagnostics: DiagnosticsManager? = null
) {
    companion object {
        val STAGES = setOf(
            "intentClassificationMs",
            "localRetrievalMs",
            "cacheLookupMs",
            "driveFallbackMs",
            "promptConstructionMs",
            "providerSelectionMs",
            "firstTokenMs",
            "firstVisibleTextMs",
            "firstAudioMs",
            "fullGenerationMs",
            "ttsInitMs",
            "ttsFirstAudibleMs",
            "voiceRequestMs",
            "voiceTokenMs",
            "voiceTtsMs",
            "voicePlaybackMs",
            "voiceReleaseMs"
        )
        val FLAGS = setOf(
            "greetingFastPath",
            "driveFallbackAttempted",
            "streamingSpeech",
            "voiceRequest"
        )
    }

    private val startNanos = System.nanoTime()
    private val durationsMs = ConcurrentHashMap<String, Long>()
    private val marksMs = ConcurrentHashMap<String, Long>()
    private val flags = ConcurrentHashMap<String, Boolean>()
    private val finished = AtomicBoolean(false)

    fun addDuration(stage: String, durationNanos: Long) {
        if (stage !in STAGES || durationNanos < 0L) return
        val ms = (durationNanos / 1_000_000L).coerceAtLeast(0L)
        durationsMs.merge(stage, ms, Long::plus)
    }

    fun recordDuration(stage: String, durationNanos: Long) = addDuration(stage, durationNanos)

    /** Records elapsed time since trace start the first time the stage is observed. */
    fun markOnce(stage: String) {
        if (stage !in STAGES) return
        val elapsed = ((System.nanoTime() - startNanos).coerceAtLeast(0L)) / 1_000_000L
        marksMs.putIfAbsent(stage, elapsed)
    }

    fun recordMark(stage: String, elapsedMs: Long) {
        if (stage !in STAGES || elapsedMs < 0L) return
        marksMs.putIfAbsent(stage, elapsedMs.coerceAtLeast(0L))
    }

    fun recordFlag(name: String, value: Boolean) {
        if (name !in FLAGS) return
        flags[name] = value
    }

    fun snapshot(): JSONObject = JSONObject().apply {
        put("totalMs", ((System.nanoTime() - startNanos).coerceAtLeast(0L)) / 1_000_000L)
        STAGES.forEach { stage ->
            durationsMs[stage]?.let { put(stage, it) }
            marksMs[stage]?.let { put(stage, it) }
        }
        FLAGS.forEach { flag ->
            flags[flag]?.let { put(flag, it) }
        }
    }

    fun finish(outcome: String) {
        if (!finished.compareAndSet(false, true)) return
        val safeOutcome = outcome.take(48)
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            .ifBlank { "unknown" }
        val metadata = snapshot().put("outcome", safeOutcome)
        diagnostics?.recordEvent(
            category = "PERFORMANCE",
            severity = "INFO",
            component = "RequestLatency",
            eventType = "RequestLatencyCompleted",
            message = "Monotonic request latency stages recorded without content",
            metadata = metadata.toString(),
            sessionId = requestId,
            correlationId = requestId,
            outcome = safeOutcome
        )
    }
}
