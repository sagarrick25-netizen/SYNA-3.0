package com.syna.assistant.security

/** Pure target matching rules shared by authorization and accessibility checks. */
internal object TaskScopePolicy {
    fun allowsApp(targetHint: String, approvedSummary: String, requestedApp: String): Boolean {
        val requested = requestedApp.trim().lowercase()
        if (requested.isBlank()) return false
        val target = targetHint.trim().lowercase()
        return if (target.isNotBlank()) requested == target else approvedSummary.contains(requested, ignoreCase = true)
    }

    fun isCurrentWindow(expectedPackage: String?, activePackage: String?): Boolean =
        expectedPackage == null || (activePackage != null && expectedPackage == activePackage)
}
