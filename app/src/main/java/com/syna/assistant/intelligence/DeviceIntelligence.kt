package com.syna.assistant.intelligence

import android.content.Context
import android.os.Build
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.notifications.SynaNotificationListener
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Aggregates live device telemetry (Battery, Storage, Network, Notifications, Accessibility).
 */
class DeviceIntelligence(
    private val context: Context,
    val battery: BatteryMonitor,
    val storage: StorageMonitor,
    val network: NetworkMonitor,
    val notifications: NotificationIntelligence
) {
    fun getSnapshot(): JSONObject {
        val bat = battery.getState()
        val sto = storage.getState()
        val net = network.getState()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

        return JSONObject().apply {
            put("time", now)
            put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("androidVersion", Build.VERSION.RELEASE)
            put("battery", bat.toJson())
            put("storage", sto.toJson())
            put("network", net.toJson())
            put("accessibilityEnabled", SynaAccessibilityService.isEnabled())
            put("notificationAccessGranted", SynaNotificationListener.isPermissionGranted(context))
            put("notificationsSummary", notifications.getLocalPromptSummary())
        }
    }
}
