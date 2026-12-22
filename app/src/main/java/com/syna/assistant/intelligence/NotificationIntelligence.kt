package com.syna.assistant.intelligence

import android.content.Context
import android.content.SharedPreferences
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.security.PrivacyController
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Local-first notification grouping, importance classification, duplicate filtering, and privacy-safe summaries.
 */
class NotificationIntelligence(
    context: Context,
    private val privacy: PrivacyController
) {
    private val appContext: Context = context.applicationContext
    data class NotificationEntry(
        val key: String,
        val packageName: String,
        val appName: String,
        val title: String,
        val contentSnippet: String,
        val postTime: Long,
        val important: Boolean,
        val removed: Boolean = false
    ) {
        fun toMetadataJson(includeContent: Boolean): JSONObject = JSONObject().apply {
            put("key", key)
            put("packageName", packageName)
            put("appName", appName)
            put("postTime", postTime)
            put("important", important)
            if (includeContent) {
                put("title", title)
                put("snippet", contentSnippet.take(140))
            } else {
                put("title", if (title.isNotEmpty()) "[Private title hidden]" else "")
                put("snippet", "")
            }
        }
    }

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("syna_notif_intel", Context.MODE_PRIVATE)

    private val entries = CopyOnWriteArrayList<NotificationEntry>()
    private val recentHashes = LinkedHashMap<String, Long>()

    fun recordNotification(
        key: String,
        packageName: String,
        appName: String,
        title: String,
        contentSnippet: String,
        postTime: Long
    ) {
        val dedupHash = "$packageName|$title|$contentSnippet"
        val now = System.currentTimeMillis()
        synchronized(recentHashes) {
            val prev = recentHashes[dedupHash]
            if (prev != null && now - prev < 15_000L) {
                return
            }
            recentHashes[dedupHash] = now
            if (recentHashes.size > 120) {
                val oldest = recentHashes.keys.firstOrNull()
                if (oldest != null) recentHashes.remove(oldest)
            }
        }

        val isImportant = classifyImportance(packageName, title, contentSnippet)
        entries.removeAll { it.key == key }
        entries.add(
            0,
            NotificationEntry(
                key = key,
                packageName = packageName,
                appName = appName,
                title = title,
                contentSnippet = contentSnippet,
                postTime = postTime,
                important = isImportant
            )
        )
        while (entries.size > 100) {
            entries.removeAt(entries.lastIndex)
        }
    }

    fun markRemoved(key: String) {
        val idx = entries.indexOfFirst { it.key == key }
        if (idx >= 0) {
            entries[idx] = entries[idx].copy(removed = true)
        }
    }

    fun getImportantApps(): Set<String> {
        return prefs.getStringSet("important_apps", setOf(
            "com.whatsapp",
            "com.google.android.apps.messaging",
            "com.android.phone",
            "com.google.android.dialer",
            "com.google.android.gm"
        )) ?: emptySet()
    }

    fun setImportantApps(packages: Set<String>) {
        prefs.edit().putStringSet("important_apps", packages).apply()
    }

    fun classifyImportance(packageName: String, title: String, content: String): Boolean {
        if (getImportantApps().contains(packageName)) return true
        val combined = "$title $content".lowercase()
        val urgentKeywords = listOf("otp", "urgent", "missed call", "bank", "payment", "delivery", "meeting", "alarm")
        return urgentKeywords.any { combined.contains(it) }
    }

    fun getSummaryJson(includeContentIfAllowed: Boolean = true): JSONObject {
        val active = entries.filter { !it.removed }
        val grouped = active.groupBy { it.appName }
        val allowContent = includeContentIfAllowed && privacy.allowNotificationContentToAi

        val groupsArr = JSONArray()
        grouped.entries.sortedByDescending { it.value.size }.forEach { (app, list) ->
            groupsArr.put(JSONObject().apply {
                put("appName", app)
                put("packageName", list.first().packageName)
                put("count", list.size)
                put("importantCount", list.count { it.important })
                put("latestTime", list.maxOf { it.postTime })
            })
        }

        val itemsArr = JSONArray()
        active.take(25).forEach { itemsArr.put(it.toMetadataJson(allowContent)) }

        return JSONObject().apply {
            put("permissionGranted", SynaNotificationListener.isPermissionGranted(appContext))
            put("listenerConnected", SynaNotificationListener.isConnected)
            put("totalActive", active.size)
            put("importantCount", active.count { it.important })
            put("contentSharedWithAi", privacy.allowNotificationContentToAi)
            put("groups", groupsArr)
            put("items", itemsArr)
        }
    }

    fun getLocalPromptSummary(): String {
        if (!SynaNotificationListener.isPermissionGranted(appContext)) {
            return "Notification access not granted."
        }
        val active = entries.filter { !it.removed }
        if (active.isEmpty()) return "No active notifications."
        val important = active.count { it.important }
        val topApps = active.groupBy { it.appName }
            .entries
            .sortedByDescending { it.value.size }
            .take(3)
            .joinToString(", ") { "${it.key} (${it.value.size})" }
        return "${active.size} active notifications ($important important). Top apps: $topApps."
    }

    fun clearHistory() {
        entries.clear()
        synchronized(recentHashes) { recentHashes.clear() }
    }
}
