package com.syna.assistant.intelligence

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject

/**
 * Monitors device battery state and produces deduplicated local battery recommendations.
 */
class BatteryMonitor(private val context: Context) {

    data class BatteryState(
        val percent: Int,
        val isCharging: Boolean,
        val chargingSource: String,
        val temperatureCelsius: Float,
        val health: String
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("percent", percent)
            put("charging", isCharging)
            put("chargingSource", chargingSource)
            put("temperatureC", temperatureCelsius.toDouble())
            put("health", health)
        }
    }

    @Volatile
    private var lastAlertTag: String = ""

    fun getState(): BatteryState {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val source = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            else -> if (isCharging) "Connected" else "None"
        }

        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = tempTenths / 10f

        val healthCode = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val health = when (healthCode) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> "Unknown"
        }

        return BatteryState(pct, isCharging, source, tempC, health)
    }

    fun evaluateRecommendation(state: BatteryState, hourOfDay: Int): String? {
        if (state.percent < 0) return null
        if (state.isCharging) {
            lastAlertTag = ""
            return null
        }
        val tag: String
        val msg: String
        when {
            state.percent <= 5 -> {
                tag = "critical_5"
                msg = "Your battery is critically low (${state.percent}%). Consider enabling battery saver."
            }
            state.percent <= 15 && (hourOfDay >= 22 || hourOfDay < 6) -> {
                tag = "night_low_15"
                msg = "Your battery is at ${state.percent}%. If you are going to sleep, consider connecting your phone to a charger."
            }
            state.percent <= 15 -> {
                tag = "low_15"
                msg = "Your battery is running low (${state.percent}%). Consider charging your phone."
            }
            state.temperatureCelsius >= 43f -> {
                tag = "overheat"
                msg = "Battery temperature is elevated (${state.temperatureCelsius}°C). Consider closing heavy apps."
            }
            else -> {
                lastAlertTag = ""
                return null
            }
        }
        if (tag == lastAlertTag) return null
        lastAlertTag = tag
        return msg
    }
}
