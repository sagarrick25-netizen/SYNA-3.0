package com.syna.assistant.brain

import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.RoutineEngine
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Combines approved device, notification, and routine signals using deterministic local rules.
 */
class ContextEngine(
    private val settings: SettingsStore,
    private val device: DeviceIntelligence,
    private val routines: RoutineEngine
) {
    fun evaluateLocalSignals(): JSONObject {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val bat = device.battery.getState()
        val sto = device.storage.getState()
        val net = device.network.getState()
        val quiet = routines.isQuietHours(hour)

        val insights = JSONArray()
        device.battery.evaluateRecommendation(bat, hour)?.let { insights.put(it) }
        device.storage.evaluateWarning(sto)?.let { insights.put(it) }
        if (!net.connected) {
            insights.put("Phone is offline. Cloud AI requests require an internet connection.")
        } else if (!net.internetValidated) {
            insights.put("Connected to ${net.connectionType}, but internet reachability is unvalidated.")
        }

        val notifSummary = device.notifications.getSummaryJson(includeContentIfAllowed = false)
        val totalNotifs = notifSummary.optInt("totalActive", 0)
        val importantNotifs = notifSummary.optInt("importantCount", 0)
        if (totalNotifs >= 5 || importantNotifs > 0) {
            insights.put("You have $totalNotifs notifications ($importantNotifs potentially important).")
        }

        return JSONObject().apply {
            put("hour", hour)
            put("quietHours", quiet)
            put("behaviorMode", settings.behaviorMode)
            put("insights", insights)
            put("snapshot", device.getSnapshot())
        }
    }
}
