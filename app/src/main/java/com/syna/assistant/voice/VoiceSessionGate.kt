package com.syna.assistant.voice

import java.util.concurrent.atomic.AtomicLong

/** Invalidates asynchronous voice callbacks when a newer session starts or foreground ends. */
internal class VoiceSessionGate {
    private val generation = AtomicLong(0)
    @Volatile private var foreground = false
    @Volatile private var activeSession: Long? = null

    fun setForeground(value: Boolean) {
        foreground = value
        if (!value) {
            activeSession = null
            generation.incrementAndGet()
        }
    }

    @Synchronized fun begin(): Long? {
        if (!foreground || activeSession != null) return null
        return generation.incrementAndGet().also { activeSession = it }
    }

    fun isCurrent(session: Long): Boolean = foreground && activeSession == session

    @Synchronized fun cancel() {
        activeSession = null
        generation.incrementAndGet()
    }
}
