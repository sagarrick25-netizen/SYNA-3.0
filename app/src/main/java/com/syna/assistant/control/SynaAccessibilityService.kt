package com.syna.assistant.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Accessibility Service enabling SYNA 3.0 to inspect screen UI and perform taps, typing, and navigation.
 */
class SynaAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SynaAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    // Serializes accessibility operations so two tool calls cannot act on the
    // same window concurrently (which causes stale-node and wrong-screen taps).
    private val actionLock = Any()

    // Package the current automation task expects to be in the foreground.
    // Set when an app is launched for a task; cleared when the task ends.
    @Volatile
    private var expectedPackage: String? = null
    @Volatile
    private var expectedPackageSetAtMs: Long = 0L
    private data class ScreenSnapshot(val id: String, val packageName: String, val capturedAtMs: Long, val signature: String)
    @Volatile private var lastScreenSnapshot: ScreenSnapshot? = null

    fun setExpectedPackage(pkg: String?) {
        synchronized(actionLock) {
            expectedPackage = pkg
            expectedPackageSetAtMs = SystemClock.uptimeMillis()
            lastScreenSnapshot = null
        }
    }

    fun clearExpectedPackage() {
        synchronized(actionLock) {
            expectedPackage = null
            expectedPackageSetAtMs = 0L
            lastScreenSnapshot = null
        }
    }

    /** Package of the window currently in the foreground, or null. */
    fun getActivePackage(): String? = rootInActiveWindow?.packageName?.toString()
    fun getExpectedPackage(): String? = expectedPackage

    fun verifyExpectedTarget(): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("verified", false).put("state", "window_unavailable")
        JSONObject().put("ok", true).put("verified", true).put("state", "verified")
            .put("expectedPackage", expectedPackage ?: JSONObject.NULL).put("activePackage", root.packageName)
    }

    private data class RootResult(val root: AccessibilityNodeInfo?, val error: JSONObject?)

    /** Always acquire a fresh root; tolerate brief window transitions for at most 1.2s. */
    private fun acquireFreshRoot(): RootResult {
        val deadline = SystemClock.uptimeMillis() + 4_000L
        var observedPackage: String? = null
        do {
            val root = rootInActiveWindow
            val active = root?.packageName?.toString()
            if (active != null) observedPackage = active
            val expected = expectedPackage
            val launchGrace = SystemClock.uptimeMillis() - expectedPackageSetAtMs < 2_500L
            if (root != null && expected != null && !com.syna.assistant.security.TaskScopePolicy.isCurrentWindow(expected, active) &&
                (active == "com.syna.assistant" || launchGrace) && SystemClock.uptimeMillis() < deadline) {
                try { Thread.sleep(50L) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                continue
            }
            if (root != null && !com.syna.assistant.security.TaskScopePolicy.isCurrentWindow(expected, active)) {
                return RootResult(null, JSONObject().put("ok", false).put("state", "wrong_target")
                    .put("expectedPackage", expected).put("activePackage", active)
                    .put("error", "Foreground app changed; expected '$expected' but found '$active'."))
            }
            if (root != null) return RootResult(root, null)
            if (SystemClock.uptimeMillis() >= deadline) break
            try { Thread.sleep(50L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        } while (true)
        val expected = expectedPackage
        return RootResult(null, JSONObject().put("ok", false).put("state", "window_unavailable")
            .put("expectedPackage", expected ?: JSONObject.NULL).put("activePackage", observedPackage ?: JSONObject.NULL)
            .put("error", if (expected != null) "No active window for target '$expected' after waiting." else "No active accessibility window after waiting."))
    }

    private fun windowSignature(root: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>(32)
        parts.add("window=${root.windowId};package=${root.packageName}")
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || parts.size >= 80 || depth > 12) return
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            parts.add(listOf(node.className, node.text, node.contentDescription, node.isClickable, node.isEditable, node.isFocused, bounds.toShortString()).joinToString("|"))
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return parts.joinToString("\n")
    }

    private fun verificationResult(accepted: Boolean, before: String, expectedText: String? = null): JSONObject {
        if (!accepted) return JSONObject().put("ok", false).put("accepted", false).put("verified", false)
            .put("state", "action_rejected").put("error", "Accessibility API rejected the action.")
        try { Thread.sleep(350L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error.put("accepted", true).put("verified", false)
        val after = fresh.root ?: return JSONObject().put("ok", false).put("accepted", true).put("verified", false).put("state", "unverified")
        val changed = windowSignature(after) != before
        val textFound = expectedText?.let { findNodeByText(after, it.lowercase()) != null } ?: false
        val verified = changed || textFound
        return JSONObject().put("ok", verified).put("accepted", true).put("verified", verified)
            .put("state", if (verified) "verified" else "unverified")
            .put("package", after.packageName).put("detail", if (verified) "Resulting UI state changed or expected text appeared." else "Action API accepted the request, but the resulting UI could not be verified.")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events are observed on-demand when the Brain inspects the screen.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun dumpScreenElements(maxItems: Int = 40): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error.put("elements", JSONArray())
        val result = JSONArray()
        val root = fresh.root ?: return JSONObject().put("ok", false).put("error", "No active window").put("elements", result)
        val snapshot = ScreenSnapshot(UUID.randomUUID().toString(), root.packageName.toString(), SystemClock.uptimeMillis(), windowSignature(root))
        traverse(root, result, maxItems)
        lastScreenSnapshot = snapshot
        JSONObject().put("ok", true).put("package", root.packageName).put("snapshotId", snapshot.id)
            .put("capturedAt", System.currentTimeMillis()).put("elements", result)
    }

    private fun traverse(node: AccessibilityNodeInfo?, out: JSONArray, maxItems: Int) {
        if (node == null || out.length() >= maxItems) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.put(
                JSONObject().apply {
                    if (text.isNotEmpty()) put("text", text)
                    if (desc.isNotEmpty()) put("desc", desc)
                    put("clickable", node.isClickable)
                    put("editable", node.isEditable)
                    put("cx", rect.centerX())
                    put("cy", rect.centerY())
                }
            )
        }
        for (i in 0 until node.childCount) {
            traverse(node.getChild(i), out, maxItems)
        }
    }

    fun clickByText(query: String): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable").put("error", "No active window")
        val before = windowSignature(root)
        val target = findNodeByText(root, query.trim().lowercase()) ?: return JSONObject().put("ok", false).put("error", "Element not found: $query")
        
        // Try to find clickable ancestor
        var current: AccessibilityNodeInfo? = target
        while (current != null) {
            if (current.isClickable) {
                val success = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return verificationResult(success, before).put("action", "ACTION_CLICK")
            }
            current = current.parent
        }
        
        return JSONObject().put("ok", false).put("accepted", false).put("verified", false)
            .put("state", "not_clickable").put("error", "Element was found but no clickable node or ancestor exists: $query")
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, query: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        if (text.contains(query) || desc.contains(query)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findNodeByText(node.getChild(i), query)
            if (found != null) return found
        }
        return null
    }

    fun typeText(text: String): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable").put("error", "No active window")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return JSONObject().put("ok", false).put("error", "No editable field found")
        val before = windowSignature(root)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val success = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return verificationResult(success, before, text).put("action", "ACTION_SET_TEXT")
    }

    fun verifyMediaPlayback(): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("verified", false).put("state", "window_unavailable")
        val pkg = root.packageName.toString()
        if (!pkg.contains("youtube", ignoreCase = true)) return JSONObject().put("ok", false).put("verified", false)
            .put("state", "wrong_target").put("activePackage", pkg).put("error", "Playback verification is supported only for a YouTube window.")
        val pause = findNodeByText(root, "pause") ?: findNodeByText(root, "pause video")
        val play = findNodeByText(root, "play") ?: findNodeByText(root, "play video")
        when {
            pause != null -> JSONObject().put("ok", true).put("verified", true).put("state", "playback_active")
                .put("evidence", pause.contentDescription ?: pause.text ?: "Accessible Pause control")
            play != null -> JSONObject().put("ok", false).put("verified", true).put("state", "playback_paused")
                .put("evidence", play.contentDescription ?: play.text ?: "Accessible Play control")
                .put("error", "The video player is present but reports a Play control; playback is not confirmed active.")
            else -> JSONObject().put("ok", false).put("verified", false).put("state", "not_observable")
                .put("error", "YouTube does not expose accessible play/pause controls in the current window.")
        }
    }

    /** Submits the focused editor through its IME action, then verifies a new result state. */
    fun submitSearch(query: String): JSONObject = synchronized(actionLock) {
        val clean = query.trim()
        if (clean.isBlank()) return JSONObject().put("ok", false).put("state", "empty_query").put("error", "Search text is empty.")
        val first = acquireFreshRoot()
        if (first.error != null) return first.error
        val root = first.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
        val packageBefore = root.packageName.toString()
        val before = windowSignature(root)
        val editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
            ?: return JSONObject().put("ok", false).put("state", "editor_missing").put("error", "No focused search field is available.")
        val hasImeAction = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            editor.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
        val accepted = if (hasImeAction) {
            editor.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else false
        var action = if (hasImeAction) "ACTION_IME_ENTER" else "IME_ACTION_UNAVAILABLE"
        var actionAccepted = accepted
        if (!accepted) {
            val fresh = acquireFreshRoot()
            if (fresh.error != null) return fresh.error
            val currentRoot = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
            val button = findClickableByLabels(currentRoot, listOf("search", "submit", "go"))
            if (button != null) {
                action = "ACCESSIBLE_SEARCH_BUTTON"
                actionAccepted = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        if (!actionAccepted) return JSONObject().put("ok", false).put("accepted", false).put("verified", false)
            .put("state", "submit_action_unavailable").put("error", "Neither the editor IME action nor an accessible submit button was available.")

        val deadline = SystemClock.uptimeMillis() + 5_000L
        var active: AccessibilityNodeInfo? = null
        var resultVerified = false
        while (SystemClock.uptimeMillis() < deadline) {
            val result = acquireFreshRoot()
            if (result.error == null && result.root != null) {
                active = result.root
                val pkg = active.packageName.toString()
                if (expectedPackage != null && pkg != expectedPackage) {
                    return JSONObject().put("ok", false).put("accepted", true).put("verified", false)
                        .put("state", "wrong_target").put("expectedPackage", expectedPackage).put("activePackage", pkg)
                        .put("error", "Target application changed while submitting search.")
                }
                val hasQuery = findNodeByText(active, clean.lowercase()) != null
                val editorStillFocused = active.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isFocused == true
                resultVerified = pkg == packageBefore && hasQuery && !editorStillFocused && windowSignature(active) != before
                if (resultVerified) break
            }
            try { Thread.sleep(180L) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        JSONObject().put("ok", resultVerified).put("accepted", true).put("verified", resultVerified)
            .put("action", action).put("activePackage", active?.packageName ?: JSONObject.NULL)
            .put("state", if (resultVerified) "search_submitted" else "submission_unverified")
            .put("error", if (resultVerified) JSONObject.NULL else "Submit action was accepted, but the search results state could not be verified.")
    }

    private fun findClickableByLabels(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (label in labels) {
            val node = findNodeByText(root, label) ?: continue
            var current: AccessibilityNodeInfo? = node
            while (current != null) {
                if (current.isClickable) return current
                current = current.parent
            }
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun tapCoordinates(x: Float, y: Float, snapshotId: String): JSONObject = synchronized(actionLock) {
        val snapshot = lastScreenSnapshot
            ?: return JSONObject().put("ok", false).put("state", "stale_snapshot").put("error", "Inspect the current screen before requesting a coordinate tap.")
        if (snapshot.id != snapshotId || SystemClock.uptimeMillis() - snapshot.capturedAtMs > 15_000L) {
            return JSONObject().put("ok", false).put("state", "stale_snapshot").put("error", "Screen snapshot is missing, stale, or belongs to a previous inspection. Inspect again.")
        }
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable").put("error", "No active window")
        if (root.packageName.toString() != snapshot.packageName || windowSignature(root) != snapshot.signature) {
            lastScreenSnapshot = null
            return JSONObject().put("ok", false).put("state", "stale_snapshot").put("error", "The screen changed after inspection. Inspect again before using coordinates.")
        }
        lastScreenSnapshot = null
        val before = windowSignature(root)
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        
        val latch = java.util.concurrent.CountDownLatch(1)
        var success = false
        var detail = ""
        
        val dispatched = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                success = true
                detail = "Tap at ($x, $y) completed"
                latch.countDown()
            }
            
            override fun onCancelled(gestureDescription: GestureDescription) {
                success = false
                detail = "Tap at ($x, $y) cancelled"
                latch.countDown()
            }
        }, Handler(Looper.getMainLooper()))
        
        if (!dispatched) {
            return JSONObject().put("ok", false).put("error", "Failed to dispatch tap gesture")
        }
        
        try {
            latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        
        return verificationResult(success, before).put("action", "coordinate_tap").put("gestureDetail", detail)
    }

    fun swipe(direction: String): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable").put("error", "No active window")
        val before = windowSignature(root)
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        val path = Path()
        when (direction.lowercase()) {
            "up" -> {
                path.moveTo(cx, dm.heightPixels * 0.72f)
                path.lineTo(cx, dm.heightPixels * 0.28f)
            }
            "down" -> {
                path.moveTo(cx, dm.heightPixels * 0.28f)
                path.lineTo(cx, dm.heightPixels * 0.72f)
            }
            "left" -> {
                path.moveTo(dm.widthPixels * 0.8f, cy)
                path.lineTo(dm.widthPixels * 0.2f, cy)
            }
            "right" -> {
                path.moveTo(dm.widthPixels * 0.2f, cy)
                path.lineTo(dm.widthPixels * 0.8f, cy)
            }
            else -> return JSONObject().put("ok", false).put("error", "Invalid direction: $direction")
        }
        
        // Use a latch to verify gesture completion
        val latch = java.util.concurrent.CountDownLatch(1)
        var success = false
        var detail = ""
        
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 280L))
            .build()
        
        val dispatched = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                success = true
                detail = "Swipe $direction completed"
                latch.countDown()
            }
            
            override fun onCancelled(gestureDescription: GestureDescription) {
                success = false
                detail = "Swipe $direction cancelled"
                latch.countDown()
            }
        }, Handler(Looper.getMainLooper()))
        
        if (!dispatched) {
            return JSONObject().put("ok", false).put("error", "Failed to dispatch gesture")
        }
        
        // Wait briefly for result
        try {
            latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        
        return verificationResult(success, before).put("action", "swipe").put("gestureDetail", detail)
    }

    fun performSystemAction(action: String): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val code = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return JSONObject().put("ok", false).put("error", "Unknown action: $action")
        }
        val success = performGlobalAction(code)
        return JSONObject().put("ok", false).put("accepted", success).put("verified", false)
            .put("state", if (success) "unverified" else "action_rejected")
            .put("detail", if (success) "Global action was accepted but resulting screen was not verified." else "$action failed")
    }
}
