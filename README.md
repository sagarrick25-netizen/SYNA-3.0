# SYNA 3.0

A modular, Jarvis-class Android AI Assistant built with Kotlin, WebView (HTML/CSS/JS), SQLite Central Memory, Cloud Memory Sync, and Android Accessibility Device Control—designed to build directly into an APK via GitHub Actions without needing a PC.

## Architecture
- **Cognitive Brain (`brain/`)**: Multi-step ReAct agentic loop supporting Google Gemini, OpenAI, Groq, and OpenRouter with native function/tool calling.
- **Central Memory (`memory/`)**: Persistent local SQLite episodic & semantic memory (`CentralMemory`) with optional Cloud Sync (`CloudMemorySync` for Google Drive API or custom REST endpoints).
- **Phone Control (`control/`)**: `PhoneController` (app launcher, alarms, calls, SMS, flashlight, system settings) + `SynaAccessibilityService` (screen inspection, UI element tapping, typing, swiping, global navigation).
- **Voice & Background (`voice/`)**: Android `SpeechRecognizer` (Hindi/Hinglish/English) + `TextToSpeech` + `SynaForegroundService`.
- **Modern UI (`assets/ui/`)**: Onboarding (Name → Start), Dual/Multi-API Key Settings, Central Memory viewer, and live voice/chat interface.

## Building the APK on GitHub Actions
1. Open the **Actions** tab in this GitHub repository.
2. Select **Build SYNA 3.0 APK** (runs automatically on every push to `main`).
3. Download the `SYNA-3.0-debug-apk` artifact and install `app-debug.apk` on your Android phone.
