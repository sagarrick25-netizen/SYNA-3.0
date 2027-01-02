package com.syna.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.accounts.Account
import android.accounts.AccountManager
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
import androidx.activity.result.IntentSenderRequest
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
import com.syna.assistant.intelligence.ProactiveScheduler
import com.syna.assistant.intelligence.RecommendationEngine
import com.syna.assistant.intelligence.RoutineEngine
import com.syna.assistant.intelligence.StorageMonitor
import com.syna.assistant.intelligence.WeatherService
import com.syna.assistant.memory.CentralMemory
import com.syna.assistant.memory.CloudMemorySync
import com.syna.assistant.memory.MemoryManager
import com.syna.assistant.memory.MemoryBackupManager
import com.syna.assistant.memory.PrivateModeManager
import com.syna.assistant.memory.CloudAccountManager
import com.syna.assistant.google.GoogleScopePolicy
import com.syna.assistant.google.GoogleServices
import com.syna.assistant.notifications.SynaNotificationListener
import com.syna.assistant.scheduler.RoutineScheduler
import com.syna.assistant.security.ActionApprovalManager
import com.syna.assistant.security.PrivacyController
import com.syna.assistant.voice.VoiceEngine
import com.syna.assistant.voice.SynaQuickLaunchNotification
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val ENTRY_URL = "https://$ASSET_HOST/assets/ui/index.html"
        private const val CLOUD_AUTH_TIMEOUT_MS = 2L * 60L * 1000L
    }

    private lateinit var webView: WebView
    private lateinit var voiceEngine: VoiceEngine
    private lateinit var bridge: WebAppBridge
    private lateinit var routineScheduler: RoutineScheduler
    private lateinit var diagnostics: DiagnosticsManager
    private lateinit var settingsStore: SettingsStore
    private lateinit var providerCatalogManager: ProviderCatalogManager
    private lateinit var centralMemory: CentralMemory
    private lateinit var privateModeManager: PrivateModeManager
    private lateinit var cloudAccountManager: CloudAccountManager
    private lateinit var googleServices: GoogleServices
    private var pendingBackupPassphrase: CharArray? = null
    private var pendingRestorePassphrase: CharArray? = null
    private var pendingBackupScope: String = "personal"
    private var pendingRestoreScope: String = "personal"
    private val driveRefreshInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private var pendingDriveAccount = 1
    private var pendingDriveAccountName = ""
    private var cloudAuthTimeoutJob: Job? = null
    private var cloudAuthProvider = ""
    private var cloudAuthAccount = 1
    private var cloudAuthInteractive = false
    private var cloudAuthLoadingMessage = ""
    private var cloudAuthCallbackReceived = false
    private var pcloudBrowserAwaitingResume = false
    private var googleBrowserAwaitingResume = false
    private var pendingCloudAuthEvent: String? = null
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
            try {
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
            } finally { bytes.fill(0) }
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

    private val datasetPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || !::bridge.isInitialized) return@registerForActivityResult
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val name = displayName(uri)
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                val bytes = readBounded(uri, 32 * 1024 * 1024)
                try { bridge.importWorkingDataset(name, mime, bytes) } finally { bytes.fill(0) }
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Dataset could not be imported") }
            emitToJs("onDatasetImported", result.toString())
        }
    }

    private val backupExportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.syna.memory-backup")) { uri: Uri? ->
        val passphrase = pendingBackupPassphrase; pendingBackupPassphrase = null
        val backupScope = pendingBackupScope; pendingBackupScope = "personal"
        if (uri == null || !::bridge.isInitialized) { passphrase?.fill(0.toChar()); return@registerForActivityResult }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val output = contentResolver.openOutputStream(uri) ?: error("Backup file destination could not be opened")
                val report = output.use { bridge.exportMemoryBackup(it, passphrase, backupScope) }
                val size = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
                } ?: -1L
                if (size >= 0L) report.put("fileSizeBytes", size)
                report
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup export failed") }
            passphrase?.fill(0.toChar())
            emitToJs("onMemoryBackupExport", result.toString())
        }
    }

    private val backupImportPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val passphrase = pendingRestorePassphrase; pendingRestorePassphrase = null
        val restoreScope = pendingRestoreScope; pendingRestoreScope = "personal"
        if (uri == null || !::bridge.isInitialized) { passphrase?.fill(0.toChar()); return@registerForActivityResult }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val bytes = readBounded(uri, 192 * 1024 * 1024)
                try { bridge.prepareMemoryBackup(bytes, passphrase, restoreScope).also { if (it.optBoolean("ok")) it.put("fileSizeBytes", bytes.size) } } finally { bytes.fill(0) }
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Backup validation failed") }
            passphrase?.fill(0.toChar())
            emitToJs("onMemoryBackupPreview", result.toString())
        }
    }

    private val privateAuthInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var privateAuthCancellation: android.os.CancellationSignal? = null
    private val privateAuthentication = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        privateAuthInFlight.set(false)
        if (::bridge.isInitialized && result.resultCode == RESULT_OK) bridge.setPrivateMode(true, authenticated = true)
        else emitToJs("onPrivateModeChanged", JSONObject().put("active", false).put("error", "Device authentication was cancelled.").toString())
    }

    private val driveAuthorizationResult = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val slot = pendingDriveAccount.coerceIn(1, 2)
        driveRefreshInFlight.remove(slot)
        val data = result.data
        if (result.resultCode == RESULT_CANCELED) {
            finishInteractiveCloudAuth(false, "google_drive", slot, "cancelled", "warning", "Google Drive authorization was cancelled.")
            return@registerForActivityResult
        }
        if (result.resultCode != RESULT_OK || data == null) {
            finishInteractiveCloudAuth(false, "google_drive", slot, "error", "error", "Google Drive authorization failed or returned no result.")
            return@registerForActivityResult
        }
        runCatching { Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data) }
            .onSuccess { saveDriveAuthorization(it, slot, pendingDriveAccountName) }
            .onFailure { finishInteractiveCloudAuth(false, "google_drive", slot, "error", "error", "Google Drive authorization could not be verified.") }
    }

    private val driveAccountPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val slot = pendingDriveAccount.coerceIn(1, 2)
        val data = result.data
        val name = data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty()
        val type = data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE).orEmpty()
        if (result.resultCode == RESULT_CANCELED) {
            finishInteractiveCloudAuth(false, "google_drive", slot, "cancelled", "warning", "Google account selection was cancelled.")
        } else if (result.resultCode != RESULT_OK || name.isBlank() || type != "com.google") {
            finishInteractiveCloudAuth(false, "google_drive", slot, "error", "error", "Google account selection failed. Choose a Google account to continue.")
        } else authorizeDrive(slot, name, interactive = true)
    }

    private fun displayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "Imported dataset" }

    private fun readBounded(uri: Uri, maximumBytes: Int): ByteArray {
        val input = contentResolver.openInputStream(uri) ?: error("Selected file could not be opened")
        return input.use { stream ->
            val out = ByteArrayOutputStream(); val buffer = ByteArray(8192); var total = 0
            while (true) { val count = stream.read(buffer); if (count < 0) break; total += count; require(total <= maximumBytes) { "Selected file exceeds the supported size" }; out.write(buffer, 0, count) }
            out.toByteArray()
        }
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
        centralMemory = memory
        privateModeManager = PrivateModeManager(this)
        cloudAccountManager = CloudAccountManager(this, settings.secureStorage)
        googleServices = GoogleServices(this, settings, diagnostics)
        val cloudSync = CloudMemorySync(settings, memory, privacy, diagnostics)
        val memoryManager = MemoryManager(memory, cloudSync)

        val phone = PhoneController(this)
        val batteryMonitor = BatteryMonitor(this)
        val storageMonitor = StorageMonitor()
        val networkMonitor = NetworkMonitor(this)
        val notificationIntelligence = (application as SynaApplication).notificationIntelligence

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
            diagnostics = diagnostics,
            google = googleServices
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
                    pendingCloudAuthEvent?.let { pending ->
                        pendingCloudAuthEvent = null
                        emitToJs("onCloudAuthorization", pending)
                    }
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
            onRefreshProviderCatalog = { providerCatalogManager.refreshAsync(force = true) },
            privateMode = privateModeManager,
            onRequestPrivateMode = { runOnUiThread { requestPrivateModeAuthentication() } },
            onRequestWorkingDatasetImport = { runOnUiThread { datasetPicker.launch(arrayOf("*/*")) } },
            onRequestBackupExport = { phrase, scope -> runOnUiThread { pendingBackupPassphrase = phrase; pendingBackupScope = scope; backupExportPicker.launch(if (scope == "public") "SYNA_Public_Memory_Export.syna" else "SYNA_Memory_Backup.syna") } },
            onRequestBackupImport = { phrase, scope -> runOnUiThread { pendingRestorePassphrase = phrase; pendingRestoreScope = scope; backupImportPicker.launch(arrayOf("application/vnd.syna.memory-backup", "application/octet-stream", "*/*")) } },
            onRequestCloudAuthorization = { provider, account -> runOnUiThread { startCloudAuthorization(provider, account) } },
            onRequestGoogleAuthorization = { service, account, capability -> runOnUiThread { startGoogleAuthorization(service, account, capability) } },
            googleServices = googleServices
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
        // A cold-start OAuth redirect must still complete even when the process was
        // recreated while the user was in the browser.
        handleCloudOAuthIntent(intent)
    }

    private fun emitToJs(fnName: String, jsonArg: String) {
        runOnUiThread {
            if (fnName == "onCloudAuthorization" && (!::webView.isInitialized || !webPageReady)) {
                pendingCloudAuthEvent = jsonArg
                return@runOnUiThread
            }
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

    private fun requestPrivateModeAuthentication() {
        if (!::bridge.isInitialized || !::privateModeManager.isInitialized) return
        // Reuse an authenticated session for its full 12-hour window instead of
        // prompting again on every toggle or command.
        if (privateModeManager.isActive()) {
            emitToJs("onPrivateModeChanged", privateModeManager.privateStatus().toString())
            return
        }
        if (!privateAuthInFlight.compareAndSet(false, true)) return
        val keyguard = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        if (!keyguard.isDeviceSecure) {
            privateAuthInFlight.set(false)
            bridge.setPrivateMode(true, authenticated = false)
            emitToJs("onPrivateModeChanged", JSONObject().put("active", privateModeManager.isActive()).put("deviceAuthentication", "not_configured").toString())
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            showBiometricPrompt()
        } else {
            launchDeviceCredential(keyguard)
        }
    }

    private fun launchDeviceCredential(keyguard: android.app.KeyguardManager = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager) {
        val intent = keyguard.createConfirmDeviceCredentialIntent("Unlock Private Mode", "Authenticate to open the encrypted private vault")
        if (intent == null) {
            privateAuthInFlight.set(false)
            emitToJs("onPrivateModeChanged", JSONObject().put("active", false).put("error", "Device authentication is unavailable.").toString())
            return
        }
        runCatching { privateAuthentication.launch(intent) }.onFailure {
            privateAuthInFlight.set(false)
            emitToJs("onPrivateModeChanged", JSONObject().put("active", false).put("error", "Device authentication could not start.").toString())
        }
    }

    @android.annotation.SuppressLint("NewApi")
    private fun showBiometricPrompt() {
        val executor = androidx.core.content.ContextCompat.getMainExecutor(this)
        val builder = android.hardware.biometrics.BiometricPrompt.Builder(this)
            .setTitle("Unlock Private Mode")
            .setSubtitle("Biometrics or device PIN, pattern or password")
            .setDescription("Authenticate to open the encrypted private vault")
            .setConfirmationRequired(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        val cancellation = android.os.CancellationSignal()
        privateAuthCancellation = cancellation
        val done: () -> Unit = {
            privateAuthCancellation = null
            privateAuthInFlight.set(false)
        }
        runCatching {
            builder.build().authenticate(cancellation, executor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) {
                    done()
                    if (::bridge.isInitialized) bridge.setPrivateMode(true, authenticated = true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    done()
                    val userCancelled = errorCode == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    if (userCancelled) {
                        emitToJs("onPrivateModeChanged", JSONObject().put("active", false).put("error", "Device authentication was cancelled.").toString())
                    } else {
                        // Biometrics may be unavailable or unenrolled; fall back to the
                        // system device-credential confirmation screen.
                        privateAuthInFlight.set(true)
                        launchDeviceCredential()
                    }
                }

                override fun onAuthenticationFailed() {
                    // A single non-matching biometric attempt; the prompt remains open.
                }
            })
        }.onFailure {
            privateAuthCancellation = null
            privateAuthInFlight.set(true)
            launchDeviceCredential()
        }
    }

    private fun emitCloudAuthLoading(provider: String, account: Int, message: String) {
        emitToJs("onCloudAuthorization", JSONObject()
            .put("ok", false)
            .put("loading", true)
            .put("provider", provider)
            .put("account", account)
            .put("state", "loading")
            .put("severity", "info")
            .put("message", message)
            .toString())
    }

    private fun clearCloudAuthFlow() {
        cloudAuthTimeoutJob?.cancel()
        cloudAuthTimeoutJob = null
        cloudAuthProvider = ""
        cloudAuthAccount = 1
        cloudAuthInteractive = false
        cloudAuthLoadingMessage = ""
        cloudAuthCallbackReceived = false
        pcloudBrowserAwaitingResume = false
        googleBrowserAwaitingResume = false
    }

    private fun finishInteractiveCloudAuth(
        ok: Boolean,
        provider: String,
        account: Int,
        state: String,
        severity: String,
        message: String,
        status: JSONObject? = null
    ) {
        if (provider == "pcloud" && !ok) {
            // Clear any in-progress OAuth state when the user cancels, times out or fails.
            runCatching { cloudAccountManager.cancelAuthorization() }
        }
        if ((provider == "gmail" || provider == "youtube") && !ok) {
            runCatching { googleServices.cancelAuthorization() }
        }
        clearCloudAuthFlow()
        val payload = JSONObject()
            .put("ok", ok)
            .put("loading", false)
            .put("provider", provider)
            .put("account", account)
            .put("state", state)
            .put("severity", severity)
            .put("message", message)
        if (!ok) payload.put("error", message)
        if (status != null) payload.put("status", status)
        emitToJs("onCloudAuthorization", payload.toString())
    }

    private fun armCloudAuthTimeout(provider: String, account: Int) {
        cloudAuthTimeoutJob?.cancel()
        cloudAuthTimeoutJob = scope.launch {
            delay(CLOUD_AUTH_TIMEOUT_MS)
            if (cloudAuthProvider == provider && cloudAuthAccount == account && cloudAuthInteractive) {
                finishInteractiveCloudAuth(
                    false, provider, account, "timeout", "warning",
                    "Authorization timed out before a verified token was received. Please try again."
                )
            }
        }
    }

    private fun startInteractiveCloudAuth(provider: String, account: Int, message: String) {
        cloudAuthProvider = provider
        cloudAuthAccount = account
        cloudAuthInteractive = true
        cloudAuthLoadingMessage = message
        cloudAuthCallbackReceived = false
        pcloudBrowserAwaitingResume = false
        googleBrowserAwaitingResume = false
        emitCloudAuthLoading(provider, account, message)
        armCloudAuthTimeout(provider, account)
    }

    private fun updateCloudAuthLoading(message: String) {
        if (!cloudAuthInteractive || cloudAuthProvider.isBlank()) return
        cloudAuthLoadingMessage = message
        emitCloudAuthLoading(cloudAuthProvider, cloudAuthAccount, message)
        armCloudAuthTimeout(cloudAuthProvider, cloudAuthAccount)
    }

    private fun isInteractiveCloudAuth(provider: String, account: Int): Boolean =
        cloudAuthInteractive && cloudAuthProvider == provider && cloudAuthAccount == account

    private fun startCloudAuthorization(provider: String, account: Int) {
        val normalizedProvider = provider.trim().lowercase()
        val requestedAccount = if (normalizedProvider == "google_drive") account.coerceIn(1, 2) else 1
        if (cloudAuthTimeoutJob?.isActive == true) {
            // A flow is already waiting for the user; re-emit its loading state instead of
            // starting a second overlapping request or claiming success.
            emitCloudAuthLoading(cloudAuthProvider, cloudAuthAccount, cloudAuthLoadingMessage.ifBlank { "Authorization already in progress." })
            return
        }
        val network = NetworkMonitor(this).getState()
        if (!network.connected) {
            diagnostics.recordEvent(
                "EVENT", "WARNING", "CloudAuth", "AuthorizationOffline",
                "Cloud authorization was not started because the device has no network connection",
                metadata = JSONObject().put("provider", normalizedProvider).toString()
            )
            finishInteractiveCloudAuth(
                false, normalizedProvider, requestedAccount, "error", "error",
                "No internet connection. Connect to the internet and try again."
            )
            return
        }
        if (normalizedProvider == "google_drive") {
            pendingDriveAccount = requestedAccount
            startInteractiveCloudAuth("google_drive", requestedAccount, "Waiting for Google account selection…")
            runCatching {
                val chooser = AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), "Choose Google Drive archive account", null, null, null)
                driveAccountPicker.launch(chooser)
            }.onFailure {
                driveRefreshInFlight.remove(requestedAccount)
                finishInteractiveCloudAuth(false, "google_drive", requestedAccount, "error", "error", "Google account picker could not open.")
            }
            return
        }
        startInteractiveCloudAuth(normalizedProvider, requestedAccount, "Waiting for pCloud authorization in browser…")
        runCatching {
            val url = cloudAccountManager.authorizationUrl(normalizedProvider, requestedAccount)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            pcloudBrowserAwaitingResume = true
        }.onFailure { error ->
            finishInteractiveCloudAuth(false, normalizedProvider, requestedAccount, "error", "error", error.message ?: "Cloud authorization could not start")
        }
    }

    private fun startGoogleAuthorization(service: String, slot: Int, capability: String) {
        val normalizedService = service.trim().lowercase()
        if (normalizedService != "gmail" && normalizedService != "youtube") {
            finishInteractiveCloudAuth(false, normalizedService, slot.coerceIn(1, 2), "error", "error", "Unsupported Google service.")
            return
        }
        val requestedAccount = slot.coerceIn(1, 2)
        if (cloudAuthTimeoutJob?.isActive == true) {
            emitCloudAuthLoading(cloudAuthProvider, cloudAuthAccount, cloudAuthLoadingMessage.ifBlank { "Authorization already in progress." })
            return
        }
        val network = NetworkMonitor(this).getState()
        if (!network.connected) {
            finishInteractiveCloudAuth(
                false, normalizedService, requestedAccount, "error", "error",
                "No internet connection. Connect to the internet and try again."
            )
            return
        }
        val capabilities = when (normalizedService) {
            "gmail" -> when (capability.trim().lowercase()) {
                "compose" -> setOf("read", "compose")
                "send" -> setOf("read", "compose", "send")
                "organize" -> setOf("read", "organize")
                else -> setOf("read")
            }
            else -> when (capability.trim().lowercase()) {
                "analytics", "reporting" -> setOf("read", "analytics")
                else -> setOf("read")
            }
        }
        startInteractiveCloudAuth(normalizedService, requestedAccount, "Waiting for Google authorization in browser…")
        val prepared = runCatching {
            googleServices.beginAuthorization(normalizedService, requestedAccount, capabilities)
        }.getOrElse { error ->
            finishInteractiveCloudAuth(false, normalizedService, requestedAccount, "error", "error",
                error.message ?: "Google authorization could not start.")
            return
        }
        if (!prepared.optBoolean("ok", false)) {
            finishInteractiveCloudAuth(false, normalizedService, requestedAccount, "error", "error",
                prepared.optString("error", "Google authorization could not start."))
            return
        }
        val url = prepared.optString("authorizationUrl")
        if (url.isBlank() || !url.startsWith("https://")) {
            googleServices.cancelAuthorization()
            finishInteractiveCloudAuth(false, normalizedService, requestedAccount, "error", "error",
                "Google authorization URL was invalid.")
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            googleBrowserAwaitingResume = true
        }.onFailure { error ->
            googleServices.cancelAuthorization()
            finishInteractiveCloudAuth(false, normalizedService, requestedAccount, "error", "error",
                error.message ?: "Browser could not open Google authorization.")
        }
    }

    private fun authorizeDrive(slot: Int, accountName: String, interactive: Boolean = false) {
        val accountSlot = slot.coerceIn(1, 2)
        if (!driveRefreshInFlight.add(accountSlot)) {
            if (interactive) updateCloudAuthLoading("Waiting for Google authorization…")
            return
        }
        val network = NetworkMonitor(this).getState()
        if (!network.connected) {
            driveRefreshInFlight.remove(accountSlot)
            if (interactive || isInteractiveCloudAuth("google_drive", accountSlot)) {
                finishInteractiveCloudAuth(
                    false, "google_drive", accountSlot, "error", "error",
                    "No internet connection. Connect to the internet and try again."
                )
            }
            return
        }
        val request = AuthorizationRequest.builder().setRequestedScopes(listOf(
            Scope("https://www.googleapis.com/auth/drive.file"),
            Scope("https://www.googleapis.com/auth/drive.metadata.readonly")
        )).setAccount(Account(accountName, "com.google")).build()
        runCatching { Identity.getAuthorizationClient(this).authorize(request) }
            .onSuccess { task ->
                task.addOnSuccessListener { authorization ->
                    val keepInteractive = isInteractiveCloudAuth("google_drive", accountSlot)
                    if (authorization.hasResolution()) {
                        val pending = authorization.pendingIntent
                        if (pending == null) {
                            driveRefreshInFlight.remove(accountSlot)
                            if (keepInteractive) finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google authorization screen could not be opened.")
                            return@addOnSuccessListener
                        }
                        if (!keepInteractive) {
                            // Silent resume refresh never opens a consent screen unexpectedly.
                            driveRefreshInFlight.remove(accountSlot)
                            diagnostics.recordEvent(
                                "EVENT", "INFO", "CloudAuth", "DriveSilentRefreshNeedsConsent",
                                "Google Drive token refresh requires user consent; reconnect from Cloud Connections",
                                metadata = JSONObject().put("account", accountSlot).toString()
                            )
                            return@addOnSuccessListener
                        }
                        pendingDriveAccount = accountSlot
                        pendingDriveAccountName = accountName
                        updateCloudAuthLoading("Waiting for Google authorization…")
                        runCatching { driveAuthorizationResult.launch(IntentSenderRequest.Builder(pending.intentSender).build()) }
                            .onFailure {
                                driveRefreshInFlight.remove(accountSlot)
                                finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google authorization screen could not be opened.")
                            }
                    } else {
                        driveRefreshInFlight.remove(accountSlot)
                        saveDriveAuthorization(authorization, accountSlot, accountName)
                    }
                }.addOnFailureListener { error ->
                    driveRefreshInFlight.remove(accountSlot)
                    if (isInteractiveCloudAuth("google_drive", accountSlot)) {
                        finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google Drive authorization failed. Check Google Play services and account consent.")
                    } else {
                        diagnostics.recordEvent("EVENT", "WARNING", "CloudAuth", "DriveSilentRefreshFailed", "Google Drive token refresh failed", metadata = JSONObject().put("account", accountSlot).put("failureType", error.javaClass.simpleName).toString())
                    }
                }
            }
            .onFailure { error ->
                driveRefreshInFlight.remove(accountSlot)
                if (isInteractiveCloudAuth("google_drive", accountSlot)) {
                    finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google Identity Services are unavailable on this device.")
                } else {
                    diagnostics.recordEvent("EVENT", "WARNING", "CloudAuth", "DriveSilentRefreshUnavailable", "Google Identity Services are unavailable for silent refresh", metadata = JSONObject().put("account", accountSlot).put("failureType", error.javaClass.simpleName).toString())
                }
            }
    }

    private fun saveDriveAuthorization(result: AuthorizationResult, slot: Int, selectedAccount: String) {
        val accountSlot = slot.coerceIn(1, 2)
        val interactive = isInteractiveCloudAuth("google_drive", accountSlot)
        val token = result.accessToken.orEmpty()
        @Suppress("DEPRECATION")
        val accountName = result.toGoogleSignInAccount()?.email ?: selectedAccount
        if (token.isBlank() || accountName.isBlank()) {
            if (interactive) finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google did not return an authorized account token.")
            return
        }
        runCatching {
            cloudAccountManager.storeDriveAccess(accountSlot, token, accountName)
            // Validate the secure-storage readback before ever reporting connected.
            cloudAccountManager.isDriveConnected(accountSlot) && cloudAccountManager.driveAccountName(accountSlot) == accountName
        }.onSuccess { verified ->
            if (!verified) {
                // Never leave a corrupt/unreadable token in place that could later be
                // reported as connected.
                runCatching { cloudAccountManager.disconnect("google_drive", accountSlot) }
                if (interactive) finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google access token could not be verified after secure storage.")
                return@onSuccess
            }
            val status = runCatching { cloudAccountManager.status() }.getOrElse { JSONObject() }
            com.syna.assistant.memory.MemoryReconciliationWorker.enqueueNow(this)
            if (interactive) {
                finishInteractiveCloudAuth(
                    true, "google_drive", accountSlot, "success", "success",
                    "Google Drive Account $accountSlot connected as $accountName.", status
                )
            }
        }.onFailure { error ->
            if (interactive) {
                finishInteractiveCloudAuth(false, "google_drive", accountSlot, "error", "error", "Google access token could not be stored securely.")
            } else {
                diagnostics.recordEvent("EVENT", "WARNING", "CloudAuth", "DriveTokenStorageFailed", "Google Drive access token could not be stored", metadata = JSONObject().put("account", accountSlot).put("failureType", error.javaClass.simpleName).toString())
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCloudOAuthIntent(intent)
    }

    private fun handleCloudOAuthIntent(intent: Intent?) {
        val callback = intent?.data ?: return
        if (callback.scheme != "syna" || callback.host != "cloud-oauth") return
        if (!::cloudAccountManager.isInitialized) return
        // Google Gmail/YouTube broker callbacks are state- and PKCE-bound. The
        // pending handshake is consumed on the first callback attempt.
        if (::googleServices.isInitialized && googleServices.hasPendingAuthorization()) {
            cloudAuthCallbackReceived = true
            googleBrowserAwaitingResume = false
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) { googleServices.completeAuthorization(callback.toString()) }
                }.getOrElse { error -> JSONObject().put("ok", false).put("state", "error")
                    .put("error", error.message ?: "Google authorization could not be completed.") }
                val driveStatus = runCatching { cloudAccountManager.status() }.getOrElse { JSONObject() }
                val status = runCatching { driveStatus.put("google", googleServices.statusJson(driveStatus)) }.getOrElse { driveStatus }
                val service = result.optString("service").ifBlank {
                    if (callback.getQueryParameter("provider") == "youtube") "youtube" else "gmail"
                }
                val slot = result.optInt("slot", 1).coerceIn(1, 2)
                if (result.optBoolean("ok", false)) {
                    val email = result.optString("email")
                    val label = if (service == "youtube") "YouTube Google account" else "Gmail"
                    finishInteractiveCloudAuth(
                        true, service, slot, "success", "success",
                        "$label Account $slot connected as $email.", status
                    )
                } else {
                    val state = result.optString("state", "error")
                    val cancelled = state == "cancelled"
                    finishInteractiveCloudAuth(
                        false, service, slot, if (cancelled) "cancelled" else state,
                        if (cancelled) "warning" else "error",
                        result.optString("error", "Google authorization could not be verified."), status
                    )
                }
            }
            return
        }
        // Ignore unsolicited or replayed redirects (for example the same launch intent
        // being redelivered after an Activity recreation); only a live, state-bearing
        // handshake may produce a success or error status.
        if (!cloudAccountManager.hasPendingAuthorization()) return
        cloudAuthCallbackReceived = true
        pcloudBrowserAwaitingResume = false
        val provider = cloudAuthProvider.ifBlank { "pcloud" }
        val account = if (cloudAuthAccount > 0) cloudAuthAccount else 1
        val response = if (callback.fragment.isNullOrBlank()) callback else Uri.parse("https://syna.invalid/?${callback.fragment}")
        val errorParam = response.getQueryParameter("error").orEmpty()
        val cancelled = errorParam.equals("access_denied", true) || errorParam.contains("cancel", true)
        scope.launch {
            val complete = runCatching {
                withContext(Dispatchers.IO) { cloudAccountManager.completeAuthorization(callback) }
            }.getOrDefault(false)
            val status = runCatching { cloudAccountManager.status() }.getOrElse { JSONObject() }
            if (complete) {
                com.syna.assistant.memory.MemoryReconciliationWorker.enqueueNow(this@MainActivity)
                finishInteractiveCloudAuth(
                    true, provider, account, "success", "success",
                    "pCloud authorization completed and token validated.", status
                )
            } else if (cancelled) {
                finishInteractiveCloudAuth(false, provider, account, "cancelled", "warning", "Cloud authorization was cancelled.", status)
            } else {
                finishInteractiveCloudAuth(
                    false, provider, account, "error", "error",
                    "Cloud authorization could not be verified. Check the redirect state and try again.", status
                )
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
        if (::privateModeManager.isInitialized && !privateModeManager.isActive() && privateModeManager.consumeExpiredSession()) {
            val payload = privateModeManager.privateStatus().put("error", "Private Mode session expired after 12 hours and its chat context was cleared.")
            emitToJs("onPrivateModeChanged", payload.toString())
        }
        com.syna.assistant.memory.MemoryReconciliationWorker.enqueueNow(this)
        if (pcloudBrowserAwaitingResume) {
            pcloudBrowserAwaitingResume = false
            if (cloudAuthInteractive && cloudAuthProvider == "pcloud" && !cloudAuthCallbackReceived) {
                // The user returned from the browser without a redirect (back/cancel).
                finishInteractiveCloudAuth(
                    false, "pcloud", cloudAuthAccount, "cancelled", "warning",
                    "pCloud authorization was cancelled before a verified token was received."
                )
            }
        }
        if (googleBrowserAwaitingResume) {
            googleBrowserAwaitingResume = false
            if (cloudAuthInteractive && (cloudAuthProvider == "gmail" || cloudAuthProvider == "youtube") && !cloudAuthCallbackReceived) {
                finishInteractiveCloudAuth(
                    false, cloudAuthProvider, cloudAuthAccount, "cancelled", "warning",
                    "Google authorization was cancelled before a verified token was received."
                )
            }
        }
        if (::cloudAccountManager.isInitialized) {
            (1..2).mapNotNull { slot ->
                val accountName = cloudAccountManager.driveAccountName(slot) ?: return@mapNotNull null
                if (cloudAccountManager.driveAccessToken(slot) != null) null else slot to accountName
            }.forEach { (slot, accountName) -> authorizeDrive(slot, accountName, interactive = false) }
        }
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
        runCatching { privateAuthCancellation?.cancel() }
        if (::routineScheduler.isInitialized) routineScheduler.stop()
        // Detach UI delivery. The foreground session was already stopped in onPause.
        (application as? SynaApplication)?.voiceUiCallback = null
        clearCloudAuthFlow()
        scope.cancel()
        super.onDestroy()
    }
}
