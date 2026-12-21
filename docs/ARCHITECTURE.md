# SYNA 3.2 Architecture

## Native Layers (`com.syna.assistant`)
- `MainActivity`: Configures `WindowCompat.setDecorFitsSystemWindows(window, false)`, `WebViewAssetLoader` (`https://appassets.androidplatform.net/assets/ui/`), and `WindowInsetsCompat` (`systemBars` + `ime`). Owns Private Mode device authentication (biometric prompt with device-credential fallback) and cloud-account authorization callbacks.
- `brain/`: `CognitiveBrain`, `AIProviderRouter`, `TokenManager`, `PromptBuilder`, `ContextEngine`, `ToolRegistry`.
- `intelligence/`: `DeviceIntelligence`, `BatteryMonitor`, `StorageMonitor`, `NetworkMonitor`, `NotificationIntelligence`, `RoutineEngine`, `RecommendationEngine`, `ProactiveScheduler`.
- `notifications/`: `SynaNotificationListener` (`NotificationListenerService`).
- `memory/`: `CentralMemory` (SQLite v3 with safe migrations, provenance and review queues), `MemoryManager`, `UnifiedLearningEngine`, `MemoryLifecyclePolicy`, `MemoryBackupManager` (`.syna` backup/restore), `CloudMemorySync`, `CloudAccountManager` + `CloudArchiveService` (Google Drive/pCloud), `DriveManifest`, `PrivateModeManager`, `PrivateCommandParser`, `MemoryReconciliationWorker`.
- `security/`: `SecureStorage` (Android Keystore AES-256-GCM), `PrivacyController`, `ActionApprovalManager`.
- `diagnostics/`: `DiagnosticsManager`, `ErrorRecord`, `UpdateHistoryManager`.
- `control/`: `PhoneController`, `SynaAccessibilityService`.
- `voice/`: `VoiceEngine`, `VoiceRequestGate`, `VoiceSessionGate`, `SynaQuickLaunchNotification` (ordinary notification; no microphone service).
- `bridge/`: `SettingsStore`, `WebAppBridge`, `RequestCancellationRegistry`, `ProviderConfigManager`.
- `scheduler/`: `RoutineScheduler`.

## Frontend Layers (`assets/ui/`)
- `index.html`, `styles.css`, `app.js`
- `modules/`: `chat.js`, `settings.js` (Memory & Learning, Cloud Connections, provider configuration, privacy, voice, diagnostics and related panels), `memory.js`, `diagnostics.js`, `device_dashboard.js`, `notification_center.js`, `animations.js`
- `shaders/`: `orb.vert`, `orb.frag`

The microphone is Activity-foreground gated. Explicit commands use Android `SpeechRecognizer`; wake-word listening is blocked until a genuine licensed keyword model is integrated. Private Mode is a separate encrypted vault with local `/private` commands, 12-hour session expiry, and verified optional pCloud ciphertext archive. Diagnostics, task authorization, update detection, Phase 3 cloud/backup behavior and current limitations are described in [`architecture/`](architecture/PROJECT_ARCHITECTURE.md) and [`phase3/IMPLEMENTATION_PROGRESS.md`](phase3/IMPLEMENTATION_PROGRESS.md).
