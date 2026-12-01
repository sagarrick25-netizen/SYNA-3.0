package com.syna.assistant.intelligence

import android.os.Handler
import android.os.Looper
import com.syna.assistant.security.PrivacyController
import org.json.JSONObject

/**
 * Schedules periodic local-rule proactive checks while respecting quiet hours and user opt-out.
 */
class ProactiveScheduler(
    private val privacy: PrivacyController,
    private val routines: RoutineEngine,
    private val recommendations: RecommendationEngine,
    private val onSuggestion: (JSONObject) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private val deliveredMessages = LinkedHashSet<String>()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            evaluateOnce()
            handler.postDelayed(this, 10 * 60_000L) // Every 10 minutes while active
        }
    }

    fun start() {
        if (running) return
        running = true
        handler.postDelayed(tickRunnable, 20_000L)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tickRunnable)
    }

    fun evaluateOnce() {
        if (!privacy.allowProactiveSuggestions || routines.isQuietHours()) return
        val recs = recommendations.generateRecommendations()
        for (i in 0 until recs.length()) {
            val rec = recs.optJSONObject(i) ?: continue
            val msg = rec.optString("message")
            if (msg.isNotBlank() && deliveredMessages.add(msg)) {
                if (deliveredMessages.size > 30) {
                    val first = deliveredMessages.firstOrNull()
                    if (first != null) deliveredMessages.remove(first)
                }
                onSuggestion(rec)
                break // One suggestion per cycle to avoid noise
            }
        }
    }
}
