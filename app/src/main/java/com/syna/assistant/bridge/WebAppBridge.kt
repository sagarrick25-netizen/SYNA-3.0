package com.syna.assistant.bridge

import android.webkit.JavascriptInterface
import com.syna.assistant.brain.CognitiveBrain
import com.syna.assistant.control.PhoneController
import com.syna.assistant.control.SynaAccessibilityService
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.CloudMemorySync
import com.syna.assistant.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exposes safe native Android, Brain, Memory, and Voice APIs to the WebView UI.
 */
class WebAppBridge(
    private val settings: SettingsStore,
    private val memory: CentralMemory,
    private val cloudSync: CloudMemorySync,
    private val brain: CognitiveBrain,
    private val phone: PhoneController,
    private val voice: VoiceEngine,
    private val scope: CoroutineScope,
    private val emitEvent: (String, String) -> Unit
) {

    @JavascriptInterface
    fun getSettings(): String = settings.toJson().toString()

    @JavascriptInterface
    fun saveSettings(jsonStr: String): String {
        return try {
            val obj = JSONObject(jsonStr)
            settings.updateFromJson(obj)
            JSONObject().put("ok", true).put("settings", settings.toJson()).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Invalid JSON").toString()
        }
    }

    @JavascriptInterface
    fun completeOnboarding(name: String): String {
        val clean = name.trim()
        if (clean.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "Please enter your name").toString()
        }
        settings.userName = clean
        settings.isOnboarded = true
        memory.saveFact("profile", "user_name", clean, 10)
        return JSONObject().put("ok", true).put("userName", clean).toString()
    }

    @JavascriptInterface
    fun sendMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val res = brain.processUserMessage(clean) { status ->
                emitEvent("onBrainStatus", JSONObject.quote(status))
            }
            res.onSuccess { reply ->
                emitEvent("onBrainReply", JSONObject.quote(reply))
                voice.speak(reply)
            }.onFailure { err ->
                val msg = err.message ?: "Brain error"
                emitEvent("onBrainError", JSONObject.quote(msg))
            }
        }
    }

    @JavascriptInterface
    fun getChatHistory(): String {
        val arr = JSONArray()
        for ((role, content) in memory.getRecentMessages(40)) {
            arr.put(JSONObject().put("role", role).put("content", content))
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun clearChat() {
        memory.clearMessages()
    }

    @JavascriptInterface
    fun getMemories(): String = memory.searchFacts("", 50).toString()

    @JavascriptInterface
    fun syncCloudMemory() {
        scope.launch(Dispatchers.IO) {
            val res = cloudSync.syncUp()
            val payload = if (res.isSuccess) {
                JSONObject().put("ok", true).put("message", res.getOrNull())
            } else {
                JSONObject().put("ok", false).put("error", res.exceptionOrNull()?.message ?: "Sync failed")
            }
            emitEvent("onMemorySync", payload.toString())
        }
    }

    @JavascriptInterface
    fun startVoice() = voice.startListening()

    @JavascriptInterface
    fun stopVoice() = voice.stopListening()

    @JavascriptInterface
    fun stopSpeaking() = voice.stopSpeaking()

    @JavascriptInterface
    fun getSystemStatus(): String {
        return phone.getDeviceStatus()
            .put("accessibilityEnabled", SynaAccessibilityService.isEnabled())
            .toString()
    }

    @JavascriptInterface
    fun openAccessibilitySettings() {
        phone.openSettingsPanel("accessibility")
    }
}
