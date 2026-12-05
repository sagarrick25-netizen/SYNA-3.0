package com.syna.assistant.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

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

    fun setExpectedPackage(pkg: String?) {
        expectedPackage = pkg
    }

    fun clearExpectedPackage() {
        expectedPackage = null
    }

    /** Package of the window currently in the foreground, or null. */
    fun getActivePackage(): String? = rootInActiveWindow?.packageName?.toString()

    /**
     * Verify the foreground window belongs to the expected automation target.
     * When no target is set, any window is accepted (manual use).
     * SYNA's own package is always accepted (approval UI, settings).
     */
    private fun checkTargetWindow(): JSONObject? {
        val expected = expectedPackage ?: return null
        val active = getActivePackage() ?: return JSONObject()
            .put("ok", false)
            .put("error", "No active window; cannot verify target app '$expected'.")
        val safe = active == expected || active == "com.syna.assistant"
        return if (safe) {
            null
        } else {
            JSONObject()
                .put("ok", false)
                .put("error", "Foreground app is '$active' but this task targets '$expected'. Action blocked to avoid acting on the wrong screen.")
        }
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
        val targetError = checkTargetWindow()
        if (targetError != null) return targetError.put("elements", JSONArray())
        val result = JSONArray()
        val root = rootInActiveWindow ?: return JSONObject().put("ok", false).put("error", "No active window").put("elements", result)
        traverse(root, result, maxItems)
        JSONObject().put("ok", true).put("package", root.packageName).put("elements", result)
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
        val targetError = checkTargetWindow()
        if (targetError != null) return targetError
        val root = rootInActiveWindow ?: return JSONObject().put("ok", false).put("error", "No active window")
        val target = findNodeByText(root, query.trim().lowercase()) ?: return JSONObject().put("ok", false).put("error", "Element not found: $query")
        
        // Try to find clickable ancestor
        var current: AccessibilityNodeInfo? = target
        while (current != null) {
            if (current.isClickable) {
                val success = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return JSONObject().put("ok", success).put("detail", if (success) "Clicked via ACTION_CLICK" else "ACTION_CLICK failed")
            }
            current = current.parent
        }
        
        // Fallback to coordinate tap
        val rect = Rect()
        target.getBoundsInScreen(rect)
        val tapResult = tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
        val success = tapResult.optBoolean("ok", false)
        return JSONObject().put("ok", success).put("detail", if (success) "Tapped coordinates" else "Coordinate tap failed")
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
        val targetError = checkTargetWindow()
        if (targetError != null) return targetError
        val root = rootInActiveWindow ?: return JSONObject().put("ok", false).put("error", "No active window")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return JSONObject().put("ok", false).put("error", "No editable field found")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val success = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return JSONObject().put("ok", success).put("detail", if (success) "Text entered" else "ACTION_SET_TEXT failed")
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

    fun tapCoordinates(x: Float, y: Float): JSONObject = synchronized(actionLock) {
        val targetError = checkTargetWindow()
        if (targetError != null) return targetError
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
        
        return JSONObject().put("ok", success).put("detail", detail)
    }

    fun swipe(direction: String): JSONObject = synchronized(actionLock) {
        val targetError = checkTargetWindow()
        if (targetError != null) return targetError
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
        
        return JSONObject().put("ok", success).put("detail", detail)
    }

    fun performSystemAction(action: String): JSONObject = synchronized(actionLock) {
        val code = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return JSONObject().put("ok", false).put("error", "Unknown action: $action")
        }
        val success = performGlobalAction(code)
        return JSONObject().put("ok", success).put("detail", if (success) "Performed $action" else "$action failed")
    }
}
