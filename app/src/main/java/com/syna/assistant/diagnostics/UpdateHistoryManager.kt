package com.syna.assistant.diagnostics

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Stores only verified package-version changes observed at app startup. */
class UpdateHistoryManager(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("syna_update_history", Context.MODE_PRIVATE)

    data class DetectedUpdate(val previousVersion: String, val newVersion: String, val versionCode: Long, val detectedAt: Long)

    @Synchronized
    fun detectInstalledVersionChange(): DetectedUpdate? {
        val info = packageInfo()
        val newCode = versionCode(info)
        val newName = info.versionName ?: "unknown"
        val previousCode = prefs.getLong("installed_version_code", -1L)
        val previousName = prefs.getString("installed_version_name", null)
        var update: DetectedUpdate? = null
        val osInstallIndicatesUpdate = info.lastUpdateTime > info.firstInstallTime
        if ((previousCode >= 0L && previousCode != newCode) || (previousCode < 0L && osInstallIndicatesUpdate)) {
            val detectedAt = System.currentTimeMillis()
            val previous = previousName ?: "not recorded"
            update = DetectedUpdate(previous, newName, newCode, detectedAt)
            val history = readHistory()
            val verification = if (previousCode >= 0L) "VERSION_CODE_CHANGED" else "OS_INSTALL_TIMESTAMP_INDICATES_UPDATE"
            history.put(JSONObject().put("previousVersion", previous).put("version", newName)
                .put("versionCode", newCode).put("detectedAt", detectedAt).put("verification", verification))
            while (history.length() > 20) history.remove(0)
            prefs.edit().putString("previous_version_name", previous).putString("history", history.toString()).putString("pending_notice", JSONObject()
                .put("previousVersion", previous).put("version", newName).put("versionCode", newCode)
                .put("detectedAt", detectedAt).toString()).apply()
        }
        prefs.edit().putLong("installed_version_code", newCode).putString("installed_version_name", newName).apply()
        return update
    }

    fun consumePendingNotice(): JSONObject? {
        val raw = prefs.getString("pending_notice", null) ?: return null
        prefs.edit().remove("pending_notice").apply()
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    fun snapshot(): JSONObject {
        val info = packageInfo()
        val firstInstall = runCatching { info.firstInstallTime }.getOrDefault(0L)
        val history = readHistory()
        return JSONObject().apply {
            put("version", info.versionName ?: "unknown")
            put("versionCode", versionCode(info))
            val previous = prefs.getString("previous_version_name", null)
            put("previousVersion", if (previous == null) JSONObject.NULL as Any else previous)
            put("lastDetectedUpdate", history.optJSONObject(history.length() - 1)?.optLong("detectedAt", 0L) ?: 0L)
            put("installationTime", firstInstall)
            put("history", history)
            put("verification", "VERSION_CODE_CHANGE_DETECTION")
        }
    }

    private fun packageInfo(): PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
        app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        app.packageManager.getPackageInfo(app.packageName, 0)
    }

    private fun versionCode(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun readHistory(): JSONArray = runCatching { JSONArray(prefs.getString("history", "[]")) }.getOrDefault(JSONArray())
}
