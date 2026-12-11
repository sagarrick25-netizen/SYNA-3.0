# SYNA 3.0 — Personal Android AI Assistant

SYNA 3.0 is a modular, privacy-first, Jarvis-class Android AI assistant built with **Kotlin**, **Android WebView (`WebViewAssetLoader`)**, **WebGL GLSL Shaders**, **SQLite Central Memory**, and **On-Device Intelligence**.

## Key Upgrades in 3.1
- **Status Bar & Keyboard Fix**: Single `WindowInsetsCompat` (`systemBars` + `ime`) inset strategy keeps the SYNA header pinned below the status bar while only the chat viewport and composer adapt to the keyboard.
- **Premium Modular Frontend**: Dark navy/cyan glassmorphism, WebGL GLSL orb (`orb.vert` / `orb.frag`) with CSS reduced-motion fallback, safe Markdown rendering, copy actions, and 16-section Settings.
- **AI Provider Router & Token Manager**: Model validation, provider-specific token budgets, HTTP 429 daily quota vs rate-limit classification, exponential backoff, and automatic fallback.
- **Advanced Personal Intelligence**: Battery, Storage, Network, Notification Listener (`SynaNotificationListener`), Routine Engine, Context Engine, Recommendation Engine, and Proactive Scheduler.
- **Security & Privacy**: Android Keystore AES-256-GCM secret storage (`SecureStorage`), masked API keys in UI, cleartext HTTP disabled, backup exclusions, log redaction, and explicit approval gates for sensitive actions.
- **Diagnostics**: Centralized `DiagnosticsManager` with uncaught exception capture and structured error viewer.

## Documentation
- [Architecture](docs/ARCHITECTURE.md)
- [Permissions](docs/PERMISSIONS.md)
- [Security](docs/SECURITY.md)
- [Build Guide](docs/BUILD_GUIDE.md)
