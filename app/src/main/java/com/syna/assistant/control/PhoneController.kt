package com.syna.assistant.control

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Executes Android device actions such as launching apps, system panels, alarms, calls, and torch.
 */
class PhoneController(private val context: Context) {

    fun openApp(appName: String): JSONObject {
        val query = appName.trim().lowercase()
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)

        var bestPkg: String? = null
        var bestLabel = ""
        for (info in apps) {
            val label = info.loadLabel(pm).toString()
            val lower = label.lowercase()
            if (lower == query) {
                bestPkg = info.activityInfo.packageName
                bestLabel = label
                break
            }
            if (bestPkg == null && lower.contains(query)) {
                bestPkg = info.activityInfo.packageName
                bestLabel = label
            }
        }

        if (bestPkg == null) {
            return JSONObject().put("ok", false).put("error", "App '$appName' not found")
        }

        val launchIntent = pm.getLaunchIntentForPackage(bestPkg)
            ?: return JSONObject().put("ok", false).put("error", "Cannot launch '$bestLabel'")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return JSONObject().put("ok", true).put("opened", bestLabel).put("package", bestPkg)
    }

    fun listInstalledApps(limit: Int = 50): JSONArray {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { it.loadLabel(pm).toString() }
            .distinct()
            .sorted()
            .take(limit)
        return JSONArray(apps)
    }

    fun toggleFlashlight(enable: Boolean): JSONObject {
        return try {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = camManager.cameraIdList.firstOrNull()
                ?: return JSONObject().put("ok", false).put("error", "No camera flash found")
            camManager.setTorchMode(cameraId, enable)
            JSONObject().put("ok", true).put("flashlight", if (enable) "on" else "off")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Flashlight error")
        }
    }

    fun setAlarm(hour: Int, minute: Int, message: String = "SYNA 3.0 Alarm"): JSONObject {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            JSONObject().put("ok", true).put("alarm", String.format(Locale.US, "%02d:%02d", hour, minute))
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Alarm failed")
        }
    }

    fun makeCall(phoneNumber: String): JSONObject {
        val clean = phoneNumber.trim()
        if (clean.isEmpty()) return JSONObject().put("ok", false).put("error", "Phone number empty")
        val hasCallPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$clean")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return JSONObject().put("ok", true).put("action", if (hasCallPerm) "calling" else "dialer_opened").put("number", clean)
    }

    fun sendSms(phoneNumber: String, body: String): JSONObject {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${phoneNumber.trim()}")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return JSONObject().put("ok", true).put("status", "SMS composer opened")
    }

    fun openUrl(url: String): JSONObject {
        val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return JSONObject().put("ok", true).put("url", normalized)
    }

    /**
     * Open a YouTube search, watch URL, or bare video id.
     *
     * The YouTube package is preferred when installed so the accessibility
     * flow (and playback verification) acts on the native player rather than a
     * browser tab. The return value reports only that the intent was accepted;
     * playback is verified separately.
     */
    fun openYouTubeSearch(query: String): JSONObject {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return JSONObject().put("ok", false).put("state", "empty_query")
                .put("error", "A search query or YouTube URL is required.")
        }
        val normalized = when {
            clean.startsWith("http://") || clean.startsWith("https://") -> clean
            clean.matches(Regex("^[A-Za-z0-9_-]{11}$")) -> "https://www.youtube.com/watch?v=$clean"
            else -> "https://www.youtube.com/results?search_query=${Uri.encode(clean)}"
        }
        var intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val packageManager = context.packageManager
        if (normalized.contains("youtube.com") || normalized.contains("youtu.be")) {
            val youtubeIntent = Intent(intent).setPackage("com.google.android.youtube")
            if (youtubeIntent.resolveActivity(packageManager) != null) {
                intent = youtubeIntent
            }
        }
        return try {
            context.startActivity(intent)
            JSONObject().put("ok", true).put("accepted", true).put("verified", false)
                .put("state", "youtube_opened").put("query", clean).put("url", normalized)
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("state", "launch_failed")
                .put("error", error.message ?: "No app could open the YouTube URL.")
        }
    }

    fun openSettingsPanel(panel: String): JSONObject {
        val action = when (panel.lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "notifications" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(intent)
        return JSONObject().put("ok", true).put("openedSettings", panel)
    }

    fun getDeviceStatus(): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        return JSONObject().apply {
            put("time", now)
            put("batteryPercent", pct)
            put("charging", charging)
            put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("androidVersion", Build.VERSION.RELEASE)
            put("accessibilityEnabled", SynaAccessibilityService.isEnabled())
        }
    }
}
