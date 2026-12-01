package com.syna.assistant.intelligence

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.bridge.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID

/**
 * Manages user-approved personal routines, active/quiet hours, and daily summaries.
 */
class RoutineEngine(
    context: Context,
    private val settings: SettingsStore
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("syna_routines_prefs", Context.MODE_PRIVATE)

    fun isQuietHours(hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean {
        val start = settings.quietHoursStart
        val end = settings.quietHoursEnd
        return if (start == end) {
            false
        } else if (start < end) {
            hourOfDay in start until end
        } else {
            hourOfDay >= start || hourOfDay < end
        }
    }

    fun getRoutines(): JSONArray {
        val raw = prefs.getString("routines_json", null) ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
    }

    fun addRoutine(title: String, timeLabel: String, actionHint: String): JSONObject {
        val arr = getRoutines()
        val item = JSONObject().apply {
            put("id", UUID.randomUUID().toString().take(8))
            put("title", title.trim())
            put("time", timeLabel.trim())
            put("actionHint", actionHint.trim())
            put("enabled", true)
        }
        arr.put(item)
        prefs.edit().putString("routines_json", arr.toString()).apply()
        return item
    }

    fun removeRoutine(id: String): Boolean {
        val arr = getRoutines()
        val next = JSONArray()
        var removed = false
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == id) {
                removed = true
            } else {
                next.put(obj)
            }
        }
        if (removed) prefs.edit().putString("routines_json", next.toString()).apply()
        return removed
    }

    fun getRoutineContextSummary(): JSONObject = JSONObject().apply {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        put("currentHour", hour)
        put("quietHoursActive", isQuietHours(hour))
        put("quietHoursRange", "${settings.quietHoursStart}:00 - ${settings.quietHoursEnd}:00")
        put("routines", getRoutines())
    }
}
