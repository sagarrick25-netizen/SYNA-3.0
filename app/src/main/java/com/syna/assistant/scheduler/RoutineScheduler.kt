package com.syna.assistant.scheduler

import com.syna.assistant.intelligence.ProactiveScheduler
import com.syna.assistant.intelligence.RoutineEngine
import org.json.JSONObject

/**
 * Coordinates scheduled routines and proactive intelligence lifecycle.
 */
class RoutineScheduler(
    val routines: RoutineEngine,
    val proactive: ProactiveScheduler
) {
    fun start() = proactive.start()
    fun stop() = proactive.stop()

    fun getStatusJson(): JSONObject = routines.getRoutineContextSummary()
}
