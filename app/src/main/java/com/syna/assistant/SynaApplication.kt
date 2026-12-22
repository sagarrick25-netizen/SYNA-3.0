package com.syna.assistant

import android.app.Application
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.diagnostics.UpdateHistoryManager
import com.syna.assistant.intelligence.NotificationIntelligence
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.voice.VoiceEngine
import com.syna.assistant.memory.MemoryReconciliationWorker
import org.json.JSONObject

/**
 * Application-scoped bridge owner. Microphone capture is explicitly gated by
 * MainActivity foreground lifecycle and stops when that Activity pauses.
 */
class SynaApplication : Application() {

    val processStartedAtMs: Long = System.currentTimeMillis()

    lateinit var updateHistory: UpdateHistoryManager
        private set

    lateinit var voiceEngine: VoiceEngine
        private set

    /**
     * Application-scoped so the notification listener keeps capturing metadata even
     * when no Activity is alive; it holds only the application context, not an Activity.
     */
    lateinit var notificationIntelligence: NotificationIntelligence
        private set

    /** Rebound by MainActivity; null when no UI is attached. */
    @Volatile
    var voiceUiCallback: ((String, String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        MemoryReconciliationWorker.schedule(this)
        updateHistory = UpdateHistoryManager(this)
        updateHistory.detectInstalledVersionChange()
        val settings = SettingsStore(this)
        notificationIntelligence = NotificationIntelligence(this, PrivacyController(this))
        SynaNotificationListener.intelligence = notificationIntelligence
        voiceEngine = VoiceEngine(
            context = this,
            settings = settings,
            onTranscript = { text, requestId ->
                voiceUiCallback?.invoke("onVoiceTranscript", JSONObject().put("text", text).put("requestId", requestId).toString())
            },
            onVoiceState = { state ->
                voiceUiCallback?.invoke("onVoiceState", JSONObject.quote(state))
            },
            diagnostics = DiagnosticsManager(this)
        )
    }
}
