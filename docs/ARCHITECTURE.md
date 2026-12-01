# SYNA 3.1 Architecture

## Native Layers (`com.syna.assistant`)
- `MainActivity`: Configures `WindowCompat.setDecorFitsSystemWindows(window, false)`, `WebViewAssetLoader` (`https://appassets.androidplatform.net/assets/ui/`), and `WindowInsetsCompat` (`systemBars` + `ime`).
- `brain/`: `CognitiveBrain`, `AIProviderRouter`, `TokenManager`, `PromptBuilder`, `ContextEngine`, `ToolRegistry`.
- `intelligence/`: `DeviceIntelligence`, `BatteryMonitor`, `StorageMonitor`, `NetworkMonitor`, `NotificationIntelligence`, `RoutineEngine`, `RecommendationEngine`, `ProactiveScheduler`.
- `notifications/`: `SynaNotificationListener` (`NotificationListenerService`).
- `memory/`: `CentralMemory` (SQLite v2 with safe migrations), `CloudMemorySync` (single-file Drive update / custom HTTPS), `MemoryManager`.
- `security/`: `SecureStorage` (Android Keystore AES-256-GCM), `PrivacyController`, `ActionApprovalManager`.
- `diagnostics/`: `DiagnosticsManager`, `ErrorRecord`.
- `control/`: `PhoneController`, `SynaAccessibilityService`.
- `voice/`: `VoiceEngine`, `SynaForegroundService`.
- `bridge/`: `SettingsStore`, `WebAppBridge`.
- `scheduler/`: `RoutineScheduler`.

## Frontend Layers (`assets/ui/`)
- `index.html`, `styles.css`, `app.js`
- `modules/`: `chat.js`, `settings.js`, `memory.js`, `diagnostics.js`, `device_dashboard.js`, `notification_center.js`, `animations.js`
- `shaders/`: `orb.vert`, `orb.frag`
