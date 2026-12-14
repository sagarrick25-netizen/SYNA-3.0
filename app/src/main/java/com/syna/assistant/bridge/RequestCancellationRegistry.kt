package com.syna.assistant.bridge

import java.util.ArrayDeque
import java.util.LinkedHashMap

/**
 * Idempotent lifecycle for one user request.
 *
 * Cancellation is intentionally terminal for a request id: once an id has been
 * cancelled it can never be re-registered, so a late provider reply, tool
 * result or WebView callback cannot revive it. New user requests use a new id.
 *
 * Completed/cancelled ids are retained as bounded tombstones. The bound keeps
 * memory stable while still covering every request that can plausibly deliver
 * a late callback.
 */
class RequestCancellationRegistry(private val maxRemembered: Int = 512) {

    enum class State { ACTIVE, CANCELLED, COMPLETED }

    private val lock = Any()
    private val states = LinkedHashMap<String, State>()
    private val order = ArrayDeque<String>()

    /** Register a new request. Returns false when this id was already cancelled. */
    fun register(requestId: String): Boolean {
        if (requestId.isBlank()) return false
        synchronized(lock) {
            when (states[requestId]) {
                State.CANCELLED -> return false
                State.ACTIVE -> return true
                State.COMPLETED -> return false
                null -> Unit
            }
            states[requestId] = State.ACTIVE
            touch(requestId)
            return true
        }
    }

    /**
     * Mark [requestId] cancelled.
     *
     * @return true only for the first cancellation. Repeated Stop presses are
     *   therefore side-effect free.
     */
    fun cancel(requestId: String): Boolean {
        if (requestId.isBlank()) return false
        synchronized(lock) {
            val previous = states[requestId]
            states[requestId] = State.CANCELLED
            touch(requestId)
            return previous != State.CANCELLED
        }
    }

    fun isCancelled(requestId: String): Boolean =
        requestId.isNotBlank() && synchronized(lock) { states[requestId] == State.CANCELLED }

    /**
     * Mark a request finished. A cancelled request stays cancelled so late
     * callbacks are still suppressed.
     */
    fun finish(requestId: String) {
        if (requestId.isBlank()) return
        synchronized(lock) {
            if (states[requestId] == State.ACTIVE) {
                states[requestId] = State.COMPLETED
                touch(requestId)
            }
        }
    }

    fun activeIds(): List<String> = synchronized(lock) {
        states.entries.filter { it.value == State.ACTIVE }.map { it.key }
    }

    private fun touch(requestId: String) {
        order.remove(requestId)
        order.addLast(requestId)
        var scans = order.size
        while (order.size > maxRemembered.coerceAtLeast(1) && scans-- > 0) {
            val oldest = order.removeFirst()
            if (states[oldest] == State.ACTIVE) {
                // Never evict an in-flight request; move it to the back instead.
                order.addLast(oldest)
            } else {
                states.remove(oldest)
            }
        }
    }
}
