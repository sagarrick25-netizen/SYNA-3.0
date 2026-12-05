package com.syna.assistant

import android.app.Application
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.voice.VoiceEngine
import org.json.JSONObject

/**
 * Application-scoped owner of [VoiceEngine].
 *
 * Why this exists: the wake-word session must survive Activity pause, resume,
 * recreation and navigation while the microphone foreground service runs.
 * Previously VoiceEngine was owned by MainActivity, so leaving the activity
 * (or rotating it) destroyed the listening session.
 *
 * The engine holds no Activity reference. UI events are delivered through
 * [voiceUiCallback], which MainActivity rebinds on every onCreate and clears
 * when the activity is destroyed. If no activity is attached, the engine keeps
 * running silently (wake word still works, UI simply is not updated).
 */
class SynaApplication : Application() {

    lateinit var voiceEngine: VoiceEngine
        private set

    /** Rebound by MainActivity; null when no UI is attached. */
    @Volatile
    var voiceUiCallback: ((String, String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        val settings = SettingsStore(this)
        voiceEngine = VoiceEngine(
            context = this,
            settings = settings,
            onTranscript = { text ->
                voiceUiCallback?.invoke("onVoiceTranscript", JSONObject.quote(text))
            },
            onVoiceState = { state ->
                voiceUiCallback?.invoke("onVoiceState", JSONObject.quote(state))
            },
            diagnostics = null
        )
    }
}