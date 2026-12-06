package com.syna.assistant.voice

import java.util.concurrent.atomic.AtomicReference

/** Tracks one voice-originated AI request from transcript handoff through TTS or cleanup. */
internal class VoiceRequestGate {
    private val active = AtomicReference<String?>(null)

    fun begin(requestId: String): Boolean = requestId.isNotBlank() && active.compareAndSet(null, requestId)
    fun isCurrent(requestId: String): Boolean = active.get() == requestId
    fun activeId(): String? = active.get()
    fun finish(requestId: String): Boolean = active.compareAndSet(requestId, null)
    fun clear(): String? = active.getAndSet(null)
}
