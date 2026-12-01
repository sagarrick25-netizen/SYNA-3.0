package com.syna.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.syna.assistant.brain.CognitiveBrain
import com.syna.assistant.brain.PromptBuilder
import com.syna.assistant.brain.ToolRegistry
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.bridge.WebAppBridge
import com.syna.assistant.control.PhoneController
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.CloudMemorySync
import com.syna.assistant.voice.SynaForegroundService
import com.syna.assistant.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var voiceEngine: VoiceEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val settings = SettingsStore(this)
        val memory = CentralMemory(this)
        val cloudSync = CloudMemorySync(settings, memory)
        val phone = PhoneController(this)
        val promptBuilder = PromptBuilder(settings, memory, phone)
        val toolRegistry = ToolRegistry(phone, memory, cloudSync)
        val brain = CognitiveBrain(settings, memory, promptBuilder, toolRegistry)

        webView = WebView(this).apply {
            this.settings.javaScriptEnabled = true
            this.settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }

        voiceEngine = VoiceEngine(
            context = this,
            settings = settings,
            onTranscript = { text ->
                emitToJs("onVoiceTranscript", JSONObject.quote(text))
            },
            onVoiceState = { state ->
                emitToJs("onVoiceState", JSONObject.quote(state))
            }
        )

        val bridge = WebAppBridge(
            settings = settings,
            memory = memory,
            cloudSync = cloudSync,
            brain = brain,
            phone = phone,
            voice = voiceEngine,
            scope = scope,
            emitEvent = ::emitToJs
        )

        webView.addJavascriptInterface(bridge, "SynaBridge")
        setContentView(webView)
        webView.loadUrl("file:///android_asset/ui/index.html")

        requestRuntimePermissions()
        startAssistantService()
    }

    private fun emitToJs(fnName: String, jsonArg: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.$fnName && window.$fnName($jsonArg);", null)
            }
        }
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
    }

    private fun startAssistantService() {
        val svcIntent = Intent(this, SynaForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
    }

    override fun onDestroy() {
        voiceEngine.destroy()
        scope.cancel()
        super.onDestroy()
    }
}
