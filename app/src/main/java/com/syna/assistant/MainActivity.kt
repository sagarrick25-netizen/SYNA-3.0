package com.syna.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import com.syna.assistant.brain.AIProviderRouter
import com.syna.assistant.brain.CognitiveBrain
import com.syna.assistant.brain.ContextEngine
import com.syna.assistant.brain.PromptBuilder
import com.syna.assistant.brain.TokenManager
import com.syna.assistant.brain.ToolRegistry
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.bridge.WebAppBridge
import com.syna.assistant.control.PhoneController
import com.syna.assistant.diagnostics.DiagnosticsManager
import com.syna.assistant.intelligence.BatteryMonitor
import com.syna.assistant.intelligence.DeviceIntelligence
import com.syna.assistant.intelligence.NetworkMonitor
import com.syna.assistant.intelligence.NotificationIntelligence
import com.syna.assistant.intelligence.ProactiveScheduler
import com.syna.assistant.intelligence.RecommendationEngine
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.intelligence.StorageMonitor
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.CloudMemorySync
import com.syna.assistant.memory.MemoryManager
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.scheduler.RoutineScheduler
import com.syna.assistant.security.ActionApprovalManager
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.voice.SynaForegroundService
import com.syna.assistant.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val ENTRY_URL = "https://$ASSET_HOST/assets/ui/index.html"
    }

    private lateinit var webView: WebView
    private lateinit var voiceEngine: VoiceEngine
    private lateinit var bridge: WebAppBridge
    private lateinit var routineScheduler: RoutineScheduler
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Single consistent edge-to-edge + system bar + IME inset strategy
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        val diagnostics = DiagnosticsManager(this)
        diagnostics.installUncaughtExceptionHandler()

        val settings = SettingsStore(this)
        val privacy = PrivacyController(this)
        val memory = CentralMemory(this)
        val cloudSync = CloudMemorySync(settings, memory, privacy, diagnostics)
        val memoryManager = MemoryManager(memory, cloudSync)

        val phone = PhoneController(this)
        val batteryMonitor = BatteryMonitor(this)
        val storageMonitor = StorageMonitor()
        val networkMonitor = NetworkMonitor(this)
        val notificationIntelligence = NotificationIntelligence(this, privacy)
        SynaNotificationListener.intelligence = notificationIntelligence

        val deviceIntelligence = DeviceIntelligence(
            context = this,
            battery = batteryMonitor,
            storage = storageMonitor,
            network = networkMonitor,
            notifications = notificationIntelligence
        )
        val routineEngine = RoutineEngine(this, settings)
        val contextEngine = ContextEngine(settings, deviceIntelligence, routineEngine)
        val recommendationEngine = RecommendationEngine(settings, contextEngine)
        val tokenManager = TokenManager()
        val router = AIProviderRouter(settings, tokenManager, diagnostics)

        val approvalManager = ActionApprovalManager(privacy) { payload ->
            emitToJs("onActionApprovalRequest", payload.toString())
        }

        val promptBuilder = PromptBuilder(settings, memory, deviceIntelligence, routineEngine)
        val toolRegistry = ToolRegistry(
            phone = phone,
            memory = memory,
            cloudSync = cloudSync,
            deviceIntelligence = deviceIntelligence,
            routineEngine = routineEngine,
            approvalManager = approvalManager,
            diagnostics = diagnostics
        )
        val brain = CognitiveBrain(
            settings = settings,
            memory = memory,
            promptBuilder = promptBuilder,
            tools = toolRegistry,
            router = router,
            tokenManager = tokenManager,
            diagnostics = diagnostics
        )

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#060913"))
            this.settings.javaScriptEnabled = true
            this.settings.domStorageEnabled = true
            this.settings.allowFileAccess = false
            this.settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    // Keep privileged WebView locked to local app assets only
                    return request.url.host != ASSET_HOST
                }
            }
            webChromeClient = WebChromeClient()
        }

        // Voice engine is application-scoped so the wake-word session survives
        // Activity recreation. Rebind UI delivery to this activity's WebView.
        val synaApp = application as SynaApplication
        voiceEngine = synaApp.voiceEngine
        synaApp.voiceUiCallback = { fn, json -> emitToJs(fn, json) }

        val proactiveScheduler = ProactiveScheduler(privacy, routineEngine, recommendationEngine) { rec ->
            emitToJs("onProactiveSuggestion", rec.toString())
        }
        routineScheduler = RoutineScheduler(routineEngine, proactiveScheduler)

        bridge = WebAppBridge(
            context = this,
            settings = settings,
            privacy = privacy,
            memoryManager = memoryManager,
            brain = brain,
            router = router,
            phone = phone,
            voice = voiceEngine,
            deviceIntelligence = deviceIntelligence,
            routineEngine = routineEngine,
            recommendationEngine = recommendationEngine,
            approvalManager = approvalManager,
            diagnostics = diagnostics,
            scope = scope,
            emitEvent = ::emitToJs
        )

        webView.addJavascriptInterface(bridge, "SynaBridge")

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#060913"))
            addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(sysBars.bottom, ime.bottom)
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, bottom)
            emitToJs("onKeyboardState", JSONObject().put("open", ime.bottom > 0).put("height", ime.bottom).toString())
            WindowInsetsCompat.CONSUMED
        }

        setContentView(rootContainer)
        webView.loadUrl(ENTRY_URL)

        requestRuntimePermissions()
        startAssistantService()
        routineScheduler.start()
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

    override fun onResume() {
        super.onResume()
        // (Re)bind voice UI delivery and ensure the wake session is running.
        (application as? SynaApplication)?.voiceUiCallback = { fn, json -> emitToJs(fn, json) }
        if (::bridge.isInitialized && bridge.isWakeWordEnabled() && !voiceEngine.isWakeWordActive()) {
            bridge.startWakeWord()
        }
    }

    override fun onPause() {
        super.onPause()
        // Wake-word detection intentionally keeps running while the microphone
        // foreground service is alive, so it can work when another app is in
        // the foreground. Android requires that service for background mic use.
    }

    override fun onDestroy() {
        if (::routineScheduler.isInitialized) routineScheduler.stop()
        // Detach this activity's UI callback, but do NOT destroy the shared
        // voice engine: the Application owns it and the wake session may continue.
        (application as? SynaApplication)?.voiceUiCallback = null
        scope.cancel()
        super.onDestroy()
    }
}
