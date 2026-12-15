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
import java.util.Locale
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

    /**
     * Stop signal for the currently executing accessibility action.
     *
     * Accessibility work is blocking and serialized, so a single global flag is
     * sufficient. [beginAction] resets it for the next action; [interruptActiveAction]
     * is called by the central Stop path.
     */
    @Volatile private var cancelRequested = false

    fun beginAction() {
        cancelRequested = false
    }

    fun interruptActiveAction() {
        cancelRequested = true
    }

    private fun cancelledResult(): JSONObject = JSONObject()
        .put("ok", false)
        .put("accepted", false)
        .put("verified", false)
        .put("state", "cancelled")
        .put("error", "The request was stopped by the user.")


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
            if (cancelRequested) return RootResult(null, cancelledResult())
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
        if (cancelRequested) return cancelledResult()
        try { Thread.sleep(350L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        if (cancelRequested) return cancelledResult()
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
        playbackState(root, pkg)
    }

    /**
     * Wait for a directly opened YouTube watch page to expose active playback.
     *
     * A URL or video-id request already names the video, so the watch page must
     * not be searched for a "first result" (that would click a related video).
     * Only an accessible Pause control counts as confirmed playback.
     */
    fun waitForYouTubePlayback(timeoutMs: Long = 12_000L): JSONObject = synchronized(actionLock) {
        if (cancelRequested) return cancelledResult()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var last: JSONObject? = null
        while (true) {
            if (cancelRequested) return cancelledResult()
            val fresh = acquireFreshRoot()
            if (fresh.error == null && fresh.root != null) {
                val root = fresh.root
                val pkg = root.packageName.toString()
                if (pkg.contains("youtube", ignoreCase = true)) {
                    val state = playbackState(root, pkg)
                    last = state
                    if (state.optString("state") == "playback_active") return state
                }
            } else if (fresh.error != null && fresh.error.optString("state") == "wrong_target") {
                last = fresh.error
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            try { Thread.sleep(250L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return cancelledResult()
            }
        }
        last ?: JSONObject().put("ok", false).put("verified", false).put("state", "not_observable")
    }

    /** Observe only what YouTube's accessibility tree exposes about playback. */
    private fun playbackState(root: AccessibilityNodeInfo, pkg: String): JSONObject {
        val pause = findControlByLabel(root, listOf("pause", "pause video"))
        val play = findControlByLabel(root, listOf("play", "play video", "resume"))
        return when {
            pause != null -> JSONObject().put("ok", true).put("verified", true).put("state", "playback_active")
                .put("activePackage", pkg)
                .put("evidence", pause.contentDescription ?: pause.text ?: "Accessible Pause control")
            play != null -> JSONObject().put("ok", false).put("verified", true).put("state", "playback_paused")
                .put("activePackage", pkg)
                .put("evidence", play.contentDescription ?: play.text ?: "Accessible Play control")
                .put("error", "The video player is present but reports a Play control; playback is not confirmed active.")
            else -> JSONObject().put("ok", false).put("verified", false).put("state", "not_observable")
                .put("activePackage", pkg)
                .put("error", "YouTube does not expose accessible play/pause controls in the current window.")
        }
    }

    private fun findControlByLabel(root: AccessibilityNodeInfo?, labels: List<String>): AccessibilityNodeInfo? {
        if (root == null) return null
        val text = root.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val desc = root.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (labels.any { it == text || it == desc }) return root
        for (i in 0 until root.childCount) {
            val found = findControlByLabel(root.getChild(i), labels)
            if (found != null) return found
        }
        return null
    }

    /**
     * Select the first plausible video result on an already-open YouTube search
     * screen and report the observed playback state.
     *
     * The heuristic is deliberately conservative: a result must expose a text or
     * content description, must not be a known navigation label, and must sit
     * below the top navigation area. If no result or player control is
     * observable, the result says so instead of claiming playback.
     */
    fun playFirstYouTubeResult(query: String): JSONObject = synchronized(actionLock) {
        if (cancelRequested) return cancelledResult()
        val expected = "com.google.android.youtube"
        val candidatesDeadline = SystemClock.uptimeMillis() + 8_000L
        var candidates: List<AccessibilityNodeInfo> = emptyList()
        var activePackage: String? = null
        var sawYouTube = false
        while (SystemClock.uptimeMillis() < candidatesDeadline) {
            if (cancelRequested) return cancelledResult()
            val fresh = acquireFreshRoot()
            if (fresh.error != null) {
                // wrong_target is retried inside the deadline: the launch may
                // still be settling. It is reported only if YouTube never shows.
                if (fresh.error.optString("state") == "wrong_target" &&
                    SystemClock.uptimeMillis() >= candidatesDeadline
                ) return fresh.error
            } else {
                val root = fresh.root
                if (root != null) {
                    activePackage = root.packageName.toString()
                    if (activePackage.contains("youtube", ignoreCase = true)) {
                        sawYouTube = true
                        candidates = findVideoCandidates(root)
                        if (candidates.isNotEmpty()) break
                    }
                }
            }
            try { Thread.sleep(200L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return cancelledResult()
            }
        }
        if (candidates.isEmpty()) {
            if (!sawYouTube) {
                return JSONObject().put("ok", false).put("accepted", true).put("verified", false)
                    .put("state", "youtube_not_foreground").put("activePackage", activePackage ?: JSONObject.NULL)
                    .put("error", "The YouTube results URL opened, but no YouTube window appeared in the foreground.")
            }
            return JSONObject().put("ok", false).put("accepted", true).put("verified", false)
                .put("state", "results_not_observable").put("activePackage", activePackage ?: JSONObject.NULL)
                .put("error", "YouTube is open, but no accessible video result could be identified for '$query'.")
        }

        val result = candidates.first()
        val label = (result.text ?: result.contentDescription)?.toString()?.trim().orEmpty()
        var clickTarget: AccessibilityNodeInfo? = result
        while (clickTarget != null && !clickTarget.isClickable) clickTarget = clickTarget.parent
        var clicked = clickTarget?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        if (!clicked) clicked = tapNodeCenter(result)
        if (!clicked) {
            return JSONObject().put("ok", false).put("accepted", false).put("verified", false)
                .put("state", "result_click_rejected").put("candidate", label)
                .put("error", "The video result was found but YouTube rejected the click.")
        }

        val playbackDeadline = SystemClock.uptimeMillis() + 12_000L
        var lastState: JSONObject? = null
        var sawPlayer = false
        var foreignPackage: String? = null
        while (SystemClock.uptimeMillis() < playbackDeadline) {
            if (cancelRequested) return cancelledResult()
            val fresh = acquireFreshRoot()
            if (fresh.error == null && fresh.root != null) {
                val root = fresh.root
                val pkg = root.packageName.toString()
                if (!pkg.contains("youtube", ignoreCase = true)) {
                    // A brief window transition during video load is not proof
                    // that the user left YouTube; keep observing until the deadline.
                    foreignPackage = pkg
                    try { Thread.sleep(250L) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt(); return cancelledResult()
                    }
                    continue
                }
                foreignPackage = null
                sawPlayer = true
                val state = playbackState(root, pkg)
                lastState = state
                if (state.optBoolean("verified", false)) {
                    state.put("accepted", true).put("candidate", label).put("query", query)
                    return state
                }
            }
            try { Thread.sleep(250L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return cancelledResult()
            }
        }
        if (!sawPlayer && foreignPackage != null) {
            return JSONObject().put("ok", false).put("accepted", true).put("verified", false)
                .put("state", "left_youtube").put("activePackage", foreignPackage)
                .put("error", "YouTube left the foreground before playback could be observed.")
        }
        return (lastState ?: JSONObject().put("ok", false).put("verified", false).put("state", "not_observable"))
            .put("accepted", true).put("candidate", label).put("query", query)
            .put("error", "The video result was clicked, but playback could not be confirmed from accessible player controls.")
    }

    private fun findVideoCandidates(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(8)
        val excluded = setOf(
            "search", "home", "shorts", "subscriptions", "library", "create", "you",
            "trending", "music", "gaming", "news", "sports", "filters", "cancel",
            "back", "more", "share", "menu", "notifications", "explore", "history"
        )
        val screenHeight = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.size >= 8 || depth > 24) return
            val label = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val plausible = label.length in 6..140 &&
                label.lowercase(Locale.ROOT) !in excluded &&
                !bounds.isEmpty &&
                bounds.top > screenHeight / 12 &&
                bounds.height() in 40..(screenHeight / 2)
            if (plausible) {
                var clickable: AccessibilityNodeInfo? = node
                while (clickable != null && !clickable.isClickable) clickable = clickable.parent
                if (clickable != null) out.add(node)
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return out
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty) return false
        val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        val latch = java.util.concurrent.CountDownLatch(1)
        var accepted = false
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                accepted = true
                latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!dispatched) return false
        return try {
            latch.await(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS) && accepted
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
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
            if (cancelRequested) return cancelledResult()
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

    /**
     * Read the current Gmail screen and return structured information about
     * inbox, message list, or open email state. Only returns text actually
     * exposed through the accessibility tree.
     */
    fun readGmailScreen(): JSONObject = synchronized(actionLock) {
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
            .put("error", "No active window")
        val foregroundPackage = root.packageName.toString()
        val nodes = collectScreenNodes(root)
        val result = GmailScreenInterpreter.interpret(foregroundPackage, nodes)
        return JSONObject().apply {
            put("ok", result.hasReadableContent)
            put("state", result.state.name.lowercase())
            put("activePackage", foregroundPackage)
            put("reason", result.reason)
            if (!result.sender.isNullOrBlank()) put("sender", result.sender)
            if (!result.subject.isNullOrBlank()) put("subject", result.subject)
            if (!result.messageBody.isNullOrBlank()) put("messageBody", result.messageBody)
            if (result.messageItems.isNotEmpty()) {
                val items = JSONArray()
                result.messageItems.forEach { items.put(it) }
                put("messageItems", items)
            }
        }
    }

    /**
     * Search for a query on Instagram. Opens the search interface, enters the
     * query, submits it, and verifies results are shown.
     */
    fun instagramSearch(query: String): JSONObject = synchronized(actionLock) {
        val clean = query.trim()
        if (clean.isBlank()) return JSONObject().put("ok", false).put("state", "empty_query")
            .put("error", "Search query cannot be empty.")

        // Verify Instagram is in foreground
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
        val foregroundPackage = root.packageName.toString()
        if (!InstagramWorkflowInterpreter.isInstagramForeground(foregroundPackage)) {
            return JSONObject().put("ok", false).put("state", "not_instagram_foreground")
                .put("activePackage", foregroundPackage)
                .put("error", "Instagram is not the foreground app. Cannot search.")
        }

        // Ensure we're on a screen with a search tab/button or editable field
        val nodes = collectInstagramNodes(root)
        val searchTab = InstagramWorkflowInterpreter.findSearchTabOrButton(nodes)
        val searchField = InstagramWorkflowInterpreter.findSearchField(nodes)

        var searchOpened = false
        if (searchTab != null) {
            // Click the search tab to open search interface
            val clicked = tryClickInstagramNode(root, searchTab)
            if (clicked) {
                searchOpened = true
                Thread.sleep(500) // Wait for search UI to appear
            }
        }

        // Re-acquire root after potential navigation
        val fresh2 = acquireFreshRoot()
        if (fresh2.error != null) return fresh2.error
        val root2 = fresh2.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
        val nodes2 = collectInstagramNodes(root2)
        val searchField2 = InstagramWorkflowInterpreter.findSearchField(nodes2)

        if (searchField2 == null) {
            return JSONObject().put("ok", false).put("state", "search_field_not_found")
                .put("error", "Could not locate Instagram search field after opening search.")
        }

        // Find the actual accessibility node for the search field and type into it
        val searchFieldNode = findRecyclableNode(root2, searchField2)
        if (searchFieldNode == null) {
            return JSONObject().put("ok", false).put("state", "search_field_not_accessible")
                .put("error", "Search field was found but could not be accessed.")
        }

        val typeArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clean)
        }
        val typeSuccess = searchFieldNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, typeArgs)
        if (!typeSuccess) {
            return JSONObject().put("ok", false).put("state", "type_failed")
                .put("error", "Failed to type query into search field.")
        }
        Thread.sleep(500) // Allow suggestions to populate

        // Submit the search
        val fresh3 = acquireFreshRoot()
        if (fresh3.error != null) return fresh3.error
        val root3 = fresh3.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
        val editor = root3.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: searchFieldNode
        val hasImeAction = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            editor.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
        var submitted = false
        if (hasImeAction) {
            submitted = editor.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        if (!submitted) {
            val submitBtn = findClickableByLabels(root3, listOf("search", "submit", "go", "enter"))
            if (submitBtn != null) {
                submitted = submitBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        if (!submitted) {
            return JSONObject().put("ok", false).put("state", "submit_failed")
                .put("error", "Could not submit search query.")
        }

        // Wait for results to appear
        val deadline = SystemClock.uptimeMillis() + 5_000L
        var resultsVerified = false
        var resultsPackage: String? = null
        while (SystemClock.uptimeMillis() < deadline) {
            if (cancelRequested) return cancelledResult()
            val resultFresh = acquireFreshRoot()
            if (resultFresh.error == null && resultFresh.root != null) {
                val resultRoot = resultFresh.root
                val pkg = resultRoot.packageName.toString()
                resultsPackage = pkg
                val resultNodes = collectInstagramNodes(resultRoot)
                val bestMatch = InstagramWorkflowInterpreter.findBestSearchResult(resultNodes, clean)
                if (bestMatch != null) {
                    resultsVerified = true
                    break
                }
            }
            try { Thread.sleep(250L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return cancelledResult()
            }
        }

        return JSONObject().put("ok", resultsVerified)
            .put("verified", resultsVerified)
            .put("state", if (resultsVerified) "search_results_verified" else "search_results_not_verified")
            .put("query", clean)
            .put("activePackage", resultsPackage ?: JSONObject.NULL)
            .put("error", if (resultsVerified) JSONObject.NULL else "Search submitted but results could not be verified.")
    }

    /**
     * Like the currently visible Instagram post. Verifies the like state
     * before and after clicking, and only claims success if verified.
     */
    fun instagramLike(): JSONObject = synchronized(actionLock) {
        // Verify Instagram is in foreground
        val fresh = acquireFreshRoot()
        if (fresh.error != null) return fresh.error
        val root = fresh.root ?: return JSONObject().put("ok", false).put("state", "window_unavailable")
        val foregroundPackage = root.packageName.toString()
        if (!InstagramWorkflowInterpreter.isInstagramForeground(foregroundPackage)) {
            return JSONObject().put("ok", false).put("state", "not_instagram_foreground")
                .put("activePackage", foregroundPackage)
                .put("error", "Instagram is not the foreground app. Cannot like.")
        }

        val nodes = collectInstagramNodes(root)
        val likeButton = InstagramWorkflowInterpreter.findLikeButton(nodes)
        if (likeButton == null) {
            return JSONObject().put("ok", false).put("state", "like_button_not_found")
                .put("error", "Could not find a Like/Unlike button on the current screen.")
        }

        // Check current like state
        val beforeState = InstagramWorkflowInterpreter.likeStateOf(likeButton)
        if (beforeState == InstagramWorkflowInterpreter.LikeState.ALREADY_LIKED) {
            return JSONObject().put("ok", true).put("verified", true)
                .put("state", "already_liked")
                .put("activePackage", foregroundPackage)
        }

        val beforeSig = windowSignature(root)
        val clicked = tryClickInstagramNode(root, likeButton)
        if (!clicked) {
            return JSONObject().put("ok", false).put("accepted", false).put("verified", false)
                .put("state", "like_click_rejected")
                .put("error", "Like button was found but click was rejected.")
        }

        // Wait and verify the like state changed
        val deadline = SystemClock.uptimeMillis() + 4_000L
        var verified = false
        while (SystemClock.uptimeMillis() < deadline) {
            if (cancelRequested) return cancelledResult()
            val verifyFresh = acquireFreshRoot()
            if (verifyFresh.error == null && verifyFresh.root != null) {
                val verifyRoot = verifyFresh.root
                val pkg = verifyRoot.packageName.toString()
                if (!InstagramWorkflowInterpreter.isInstagramForeground(pkg)) continue
                val verifyNodes = collectInstagramNodes(verifyRoot)
                val verifyBtn = InstagramWorkflowInterpreter.findLikeButton(verifyNodes)
                val afterState = InstagramWorkflowInterpreter.likeStateOf(verifyBtn)
                if (afterState == InstagramWorkflowInterpreter.LikeState.ALREADY_LIKED) {
                    verified = true
                    break
                }
            }
            try { Thread.sleep(250L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return cancelledResult()
            }
        }

        return JSONObject().put("ok", verified)
            .put("verified", verified)
            .put("state", if (verified) "liked_verified" else "like_not_verified")
            .put("activePackage", foregroundPackage)
            .put("error", if (verified) JSONObject.NULL else "Like action was performed but could not be verified.")
    }

    /**
     * Collect screen nodes for interpreter consumption.
     */
    private fun collectScreenNodes(root: AccessibilityNodeInfo): List<GmailScreenInterpreter.ScreenNode> {
        val out = mutableListOf<GmailScreenInterpreter.ScreenNode>()
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.toString()?.orEmpty() ?: ""
            val className = node.className?.toString()?.orEmpty() ?: ""
            if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable) {
                out.add(GmailScreenInterpreter.ScreenNode(
                    text = text,
                    contentDescription = desc,
                    viewId = viewId,
                    className = className,
                    clickable = node.isClickable
                ))
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return out
    }

    /**
     * Try to click a node, traversing up to find a clickable ancestor.
     */
    private fun tryClickNode(node: GmailScreenInterpreter.ScreenNode): Boolean {
        // Find the actual AccessibilityNodeInfo by matching the collected properties
        val fresh = acquireFreshRoot()
        if (fresh.error != null || fresh.root == null) return false
        return findAndClickNode(fresh.root!!, node)
    }

    private fun findAndClickNode(root: AccessibilityNodeInfo, target: GmailScreenInterpreter.ScreenNode): Boolean {
        if (matchesNode(root, target) && root.isClickable) {
            return root.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i)
            if (child != null) {
                if (findAndClickNode(child, target)) return true
            }
        }
        return false
    }

    private fun matchesNode(node: AccessibilityNodeInfo, target: GmailScreenInterpreter.ScreenNode): Boolean {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.toString()?.orEmpty() ?: ""
        val clickable = node.isClickable
        return text == target.text &&
            desc == target.contentDescription &&
            viewId == target.viewId &&
            clickable == target.clickable
    }

    /**
     * Collect screen nodes for Instagram interpreter (reuses ScreenNode structure).
     */
    private fun collectInstagramNodes(root: AccessibilityNodeInfo): List<InstagramWorkflowInterpreter.UiNode> {
        val out = mutableListOf<InstagramWorkflowInterpreter.UiNode>()
        var idCounter = 0
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.toString()?.orEmpty() ?: ""
            val className = node.className?.toString()?.orEmpty() ?: ""
            if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable) {
                out.add(InstagramWorkflowInterpreter.UiNode(
                    id = idCounter++,
                    text = text,
                    contentDescription = desc,
                    viewId = viewId,
                    className = className,
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    selected = node.isSelected
                ))
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return out
    }

    /**
     * Try to click a node identified by an Instagram UiNode.
     */
    private fun tryClickInstagramNode(root: AccessibilityNodeInfo, target: InstagramWorkflowInterpreter.UiNode): Boolean {
        return findAndClickInstagramNode(root, target)
    }

    private fun findAndClickInstagramNode(root: AccessibilityNodeInfo, target: InstagramWorkflowInterpreter.UiNode): Boolean {
        if (matchesInstagramNode(root, target)) {
            // Try to find clickable ancestor
            var current: AccessibilityNodeInfo? = root
            while (current != null) {
                if (current.isClickable) {
                    return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                current = current.parent
            }
            // If no clickable ancestor, try tapping the node center
            return tapNodeCenter(root)
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            if (findAndClickInstagramNode(child, target)) return true
        }
        return false
    }

    private fun matchesInstagramNode(node: AccessibilityNodeInfo, target: InstagramWorkflowInterpreter.UiNode): Boolean {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.toString()?.orEmpty() ?: ""
        return text == target.text &&
            desc == target.contentDescription &&
            viewId == target.viewId
    }

    /**
     * Find the actual AccessibilityNodeInfo for a UiNode identified by the interpreter.
     */
    private fun findRecyclableNode(root: AccessibilityNodeInfo, target: InstagramWorkflowInterpreter.UiNode): AccessibilityNodeInfo? {
        if (matchesInstagramNode(root, target) && root.isEditable) {
            return root
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findRecyclableNode(child, target)
            if (found != null) return found
        }
        return null
    }
}
