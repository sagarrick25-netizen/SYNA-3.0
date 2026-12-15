package com.syna.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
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
import com.syna.assistant.brain.ProviderCatalogManager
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
import com.syna.assistant.intelligence.WeatherService
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.CloudMemorySync
import com.syna.assistant.memory.MemoryManager
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.scheduler.RoutineScheduler
import com.syna.assistant.security.ActionApprovalManager
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.voice.VoiceEngine
import com.syna.assistant.voice.SynaQuickLaunchNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val ENTRY_URL = "https://$ASSET_HOST/assets/ui/index.html"
    }

    private lateinit var webView: WebView
    private lateinit var voiceEngine: VoiceEngine
    private lateinit var bridge: WebAppBridge
    private lateinit var routineScheduler: RoutineScheduler
    private lateinit var diagnostics: DiagnosticsManager
    private lateinit var settingsStore: SettingsStore
    private lateinit var providerCatalogManager: ProviderCatalogManager
    @Volatile private var webPageReady = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val providerEnvPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || !::settingsStore.isInitialized) return@registerForActivityResult
        val result = runCatching {
            val input = contentResolver.openInputStream(uri) ?: error("Selected file could not be opened.")
            val bytes = input.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 128 * 1024) { "Configuration file is larger than 128 KiB." }
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            val text = String(bytes, Charsets.UTF_8)
            require(text.contains('=')) { "Selected file does not look like a .env configuration file." }
            // Resolve a human-readable filename for the status panel.
            val fileName = runCatching {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
            }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
            settingsStore.importProviderEnvironment(text, fileName).also { importedSlots ->
                if (importedSlots > 0 && ::providerCatalogManager.isInitialized) {
                    providerCatalogManager.refreshAsync(force = true)
                }
            }
        }
        val payload = result.fold(
            { JSONObject().put("ok", true).put("credentialSlots", it) },
            { JSONObject().put("ok", false).put("error", it.message ?: "Import failed.") }
        )
        // Always include the current (non-secret) configuration status. On a
        // failed import this is the preserved previous configuration.
        runCatching { payload.put("status", settingsStore.providerConfigurationStatus()) }
        if (!payload.optBoolean("ok")) diagnostics.recordEvent("EVENT", "WARNING", "ProviderConfigImport", "ImportFailed", "Provider configuration import failed", metadata = JSONObject().put("failureType", "invalid_or_unreadable_file").toString())
        else diagnostics.recordEvent("EVENT", "INFO", "ProviderConfigImport", "ImportCompleted", "Provider credential slots imported into encrypted device storage", metadata = JSONObject().put("credentialSlots", payload.optInt("credentialSlots")).toString())
        emitToJs("onProviderConfigImported", payload.toString())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Single consistent edge-to-edge + system bar + IME inset strategy
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        diagnostics = DiagnosticsManager(this)
        diagnostics.installUncaughtExceptionHandler()
        val updateHistory = (application as SynaApplication).updateHistory

        val settings = SettingsStore(this)
        settingsStore = settings
        val privacy = PrivacyController(this)
        val memory = CentralMemory(this, diagnostics)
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
        val router = AIProviderRouter(settings, tokenManager, diagnostics) {
            networkMonitor.getState().connected
        }
        providerCatalogManager = ProviderCatalogManager(
            catalog = settings.rootConfig.catalog,
            apiKeyForProvider = router::catalogApiKey,
            readCache = settings::readProviderCatalogCache,
            writeCache = settings::writeProviderCatalogCache,
            diagnostics = diagnostics
        )
        providerCatalogManager.refreshAsync()
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(24L * 60L * 60L * 1_000L)
                if (isActive) providerCatalogManager.refresh(force = false)
            }
        }

        val approvalManager = ActionApprovalManager(privacy) { payload ->
            emitToJs("onActionApprovalRequest", payload.toString())
        }

        val promptBuilder = PromptBuilder(settings, memory, deviceIntelligence, routineEngine)
        val weatherService = WeatherService(this)
        val toolRegistry = ToolRegistry(
            phone = phone,
            memory = memory,
            cloudSync = cloudSync,
            deviceIntelligence = deviceIntelligence,
            routineEngine = routineEngine,
            approvalManager = approvalManager,
            weather = weatherService,
            diagnostics = diagnostics
        )
        val brain = CognitiveBrain(
            settings = settings,
            memory = memory,
            promptBuilder = promptBuilder,
            tools = toolRegistry,
            router = router,
            tokenManager = tokenManager,
            diagnostics = diagnostics,
            weather = weatherService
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
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    webPageReady = false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    webPageReady = true
                    if (::bridge.isInitialized && bridge.isWakeWordEnabled()) bridge.startWakeWord()
                    val update = updateHistory.consumePendingNotice() ?: return
                    emitToJs("onUpdateDetected", update.toString())
                }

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
            updateHistory = updateHistory,
            scope = scope,
            emitEvent = ::emitToJs,
            onImportProviderConfig = { runOnUiThread { providerEnvPicker.launch(arrayOf("text/plain", "application/octet-stream", "*/*")) } },
            onRefreshProviderCatalog = { providerCatalogManager.refreshAsync(force = true) }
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
        postQuickLaunchNotificationIfAllowed()
        routineScheduler.start()
    }

    private fun emitToJs(fnName: String, jsonArg: String) {
        runOnUiThread {
            if (::webView.isInitialized && webPageReady) {
                val safeFunction = JSONObject.quote(fnName)
                val script = "(function(){try{var f=window[$safeFunction];if(typeof f!=='function')return 'missing';f($jsonArg);return 'ok';}catch(e){return {message:e&&e.message||'callback error',stack:e&&e.stack||''};}})()"
                webView.evaluateJavascript(script) { raw ->
                    if (raw == "\"missing\"") {
                        diagnostics.recordEvent("WARNING", "WARNING", "WebViewBridge", "CallbackMissing", "JavaScript callback was not registered", metadata = "{\"function\":$safeFunction}")
                    } else if (raw != null && raw.startsWith("{\"message\"")) {
                        runCatching {
                            val error = JSONObject(raw)
                            diagnostics.recordError("NativeToJavaScript", error.optString("message", "Callback failed"), fnName, stackTrace = error.optString("stack", ""))
                        }
                    }
                }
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
    }

    private fun postQuickLaunchNotificationIfAllowed() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        SynaQuickLaunchNotification.post(this)
    }

    @Deprecated("Deprecated in Android API")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            postQuickLaunchNotificationIfAllowed()
        }
    }

    override fun onResume() {
        super.onResume()
        // The Activity is the only foreground-session authority. VoiceEngine is
        // Application-scoped for bridge continuity, but cannot capture in background.
        (application as? SynaApplication)?.voiceUiCallback = { fn, json -> emitToJs(fn, json) }
        voiceEngine.setHostForeground(true)
        if (webPageReady && ::bridge.isInitialized && bridge.isWakeWordEnabled() && !voiceEngine.isWakeWordActive()) {
            bridge.startWakeWord()
        }
    }

    override fun onPause() {
        super.onPause()
        // Background, home-screen and app-switch transitions all invalidate the
        // active recognizer session and release audio resources.
        if (::bridge.isInitialized) {
            bridge.cancelForegroundOnlyRequests()
            bridge.cancelVoiceRequests()
        }
        if (::voiceEngine.isInitialized) voiceEngine.setHostForeground(false)
    }

    override fun onDestroy() {
        webPageReady = false
        if (::bridge.isInitialized) bridge.cancelInFlightRequests()
        if (::voiceEngine.isInitialized) voiceEngine.setHostForeground(false)
        if (::routineScheduler.isInitialized) routineScheduler.stop()
        // Detach UI delivery. The foreground session was already stopped in onPause.
        (application as? SynaApplication)?.voiceUiCallback = null
        scope.cancel()
        super.onDestroy()
    }
}
