# SYNA Android Project Architecture

Updated: 2026-12-05. Application ID: `com.syna.assistant`. Phase 1 only.

## Runtime shape

SYNA is an Android Kotlin application with a local HTML/CSS/JavaScript UI inside a WebView. Android native code owns permissions, microphone recognizer/TTS, app actions, SQLite, secure settings, accessibility, notifications, and provider HTTP requests. JavaScript owns chat rendering, settings screens, and user interaction; `WebAppBridge` is the narrow native boundary.

## Ownership and communication

- `MainActivity` owns the WebView and foreground-session lifecycle. It sets `VoiceEngine` foreground eligibility on resume and invalidates audio on pause.
- `SynaApplication` owns shared process objects (`VoiceEngine`, update-history manager, and the transient UI callback). Application ownership does not authorize microphone capture.
- `WebAppBridge` serves synchronous settings/diagnostics reads and dispatches chat requests into `CognitiveBrain`; it sends replies and voice transcripts back to JavaScript.
- `CognitiveBrain` owns one bounded request/task ID, routes to a provider, invokes tools, and revokes task authorization in `finally`.
- `ToolRegistry` is the tool authorization boundary. Accessibility calls are serialized by `SynaAccessibilityService`, which owns expected target package and reads a fresh root per action.
- `CentralMemory` owns the SQLite v2 database. `SettingsStore` owns preferences; `SecureStorage` owns encrypted provider secrets.
- `DiagnosticsManager` owns bounded persisted diagnostic records. It does not read data from components; components emit events.

## Main flows

Chat: UI → `SynaBridge.sendMessage` → `WebAppBridge` → `CognitiveBrain` → `AIProviderRouter` / `ToolRegistry` → SQLite → `onBrainReply` → WebView rendering and optional TTS.

Manual voice: microphone button → `VoiceEngine` checks foreground + permission → Android `SpeechRecognizer` → session-guarded non-empty transcript → WebView `onVoiceTranscript` → ordinary chat flow. Wake-word detection is currently unavailable because there is no genuine licensed keyword model. No `AudioRecord` energy loop is used as a substitute.

Cross-app automation: `CognitiveBrain` creates task ID and target-app hint → task approval → `ToolRegistry.open_app` → expected package bound → fresh accessibility root and package validation per inspect/action → API action plus UI outcome verification → structured result → task authorization and target scope cleared.

## Important limitations

- Real wake detection, acknowledgement, and wake-to-command handoff are blocked pending an approved on-device keyword model.
- `SpeechRecognizer` depends on an installed recognition service and may use a remote service according to Android/provider behavior; it is only used for explicit foreground commands.
- Accessibility result verification is best-effort from node-tree state. YouTube and other apps require device validation.
- Diagnostics use bounded local preferences, currently retaining up to 250 records. CPU, build timestamp, actual provider health without a request, and some storage operations are explicitly unknown/not tested.
- Update detection records startup-observed package version changes. If no earlier version was recorded locally, the previous version remains “not recorded”; OS install timestamps only indicate that an update occurred.

See [FILE_INDEX.md](FILE_INDEX.md), [COMPONENT_FLOWS.md](COMPONENT_FLOWS.md), [VOICE_LIFECYCLE.md](VOICE_LIFECYCLE.md), [ACCESSIBILITY_FLOW.md](ACCESSIBILITY_FLOW.md), [DIAGNOSTICS_ARCHITECTURE.md](DIAGNOSTICS_ARCHITECTURE.md), [MEMORY_AND_DATA.md](MEMORY_AND_DATA.md), [UPDATE_SYSTEM.md](UPDATE_SYSTEM.md), and [PHASE1_FEATURE_STATUS.md](PHASE1_FEATURE_STATUS.md).
