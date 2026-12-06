# SYNA Source File Index

## Android entry and integration

| File | Module / responsibility | Inputs and outputs | State / dependencies / failure modes |
|---|---|---|---|
| `app/src/main/java/com/syna/assistant/MainActivity.kt` | `MainActivity`; creates UI, WebView bridge, lifecycle and permissions | Android lifecycle → WebView events; JS callbacks | Owns Activity/WebView; depends on brain, memory, voice, settings. WebView asset load or permission denial must surface safely. |
| `app/src/main/java/com/syna/assistant/SynaApplication.kt` | Process-level composition | Process start → shared objects | Owns VoiceEngine reference and update tracker; microphone eligibility remains Activity-gated. |
| `app/src/main/java/com/syna/assistant/bridge/WebAppBridge.kt` | `WebAppBridge`; JS/native API | JS requests → JSON/results/events | Holds service dependencies and request dedupe map. Must not expose secret keys. |
| `app/src/main/java/com/syna/assistant/bridge/SettingsStore.kt` | Preferences and settings JSON | Native/UI settings → persisted values | Owns non-secret settings; API keys use `SecureStorage`. |

## AI and tools

| File | Responsibility | Inputs / outputs | State / failure modes |
|---|---|---|---|
| `app/src/main/java/com/syna/assistant/brain/CognitiveBrain.kt` | Bounded provider/tool loop, task ID, request metrics | User text → assistant text or failure | Owns request-local task/metrics; always releases task scope. Handles provider fallback and duplicate tool signatures. |
| `app/src/main/java/com/syna/assistant/brain/AIProviderRouter.kt` | Provider/model validation, HTTP, retry, error mapping | Provider target + JSON/request ID → response/error | Owns bounded OkHttp client, cancellation IDs, cooldown/quota state, DNS/connect events. |
| `app/src/main/java/com/syna/assistant/brain/ToolRegistry.kt` | Tool declarations, authorization, execution | Tool name/args/task ID → structured JSON | Enforces per-task authorization; accessibility action result has `verified` and latency fields. |
| `app/src/main/java/com/syna/assistant/security/ActionApprovalManager.kt` | Sensitive and task authorization | Scope/approval response → task grant/denial | Owns task IDs, target hint, TTL/expiry. Sensitive actions need separate confirmation. |
| `app/src/main/java/com/syna/assistant/control/PhoneController.kt` | OS intents and device actions | Tool arguments → Android action/result | Depends on Android package/intent state; app launch can fail if app is absent. |
| `app/src/main/java/com/syna/assistant/control/SynaAccessibilityService.kt` | Screen inspection and serialized UI actions | Current active window → nodes/action result | Owns expected package; reacquires root for each operation and blocks wrong target. |

## Voice, data, diagnostics

| File | Responsibility | Inputs / outputs | State / failure modes |
|---|---|---|---|
| `app/src/main/java/com/syna/assistant/voice/VoiceEngine.kt` | Explicit STT, TTS, voice state and lifecycle | Foreground + mic permission → transcript/speech/state | Application-scoped object, Activity-gated capture; `VoiceSessionGate` rejects stale callbacks. No wake model is installed. |
| `app/src/main/java/com/syna/assistant/voice/VoiceRequestGate.kt` | Single active voice request identity | Request ID → begin/current/finish | Atomic request ownership from STT transcript through TTS, cancellation and recovery. |
| `app/src/main/java/com/syna/assistant/voice/SpeechTextNormalizer.kt` | Speech-only Markdown/emoji/URL/code cleanup | Visible assistant text → TTS copy | Stateless; never modifies the UI or stored response. |
| `app/src/main/java/com/syna/assistant/voice/VoiceSessionGate.kt` | Monotonic session generation | Begin/cancel/foreground → current-session test | Pure concurrency gate; invalidates old callbacks on stop/background/new session. |
| `app/src/main/java/com/syna/assistant/voice/SynaQuickLaunchNotification.kt` | Existing quick-launch notification without service lifetime | Foreground Activity + notification permission → posted notification | No foreground service, wake behavior, or microphone capture. |
| `app/src/main/java/com/syna/assistant/memory/CentralMemory.kt` | SQLite v2 messages/facts and schema migration | Chat/fact reads/writes → local rows | Owns local user memory. Diagnostics health probe returns counts/integrity only. |
| `app/src/main/java/com/syna/assistant/memory/MemoryManager.kt` | Memory API coordinator | Search/export/import/sync → JSON/result | Delegates persistence to `CentralMemory` and cloud sync to `CloudMemorySync`. |
| `app/src/main/java/com/syna/assistant/security/SecureStorage.kt` | Android Keystore secret storage | Secret → encrypted private storage | Owns crypto alias/material; credentials must never appear in diagnostics/docs. |
| `app/src/main/java/com/syna/assistant/diagnostics/DiagnosticsManager.kt` | Bounded structured diagnostic/event store | Component events/errors → persisted JSON | Sanitizes, deduplicates, retains at most 250; performance separated and classified. Logger failures are swallowed. |
| `app/src/main/java/com/syna/assistant/diagnostics/ErrorRecord.kt` | Diagnostic record schema | JSON ↔ record | Contains category, severity, source, metadata, task/session IDs and outcome. No voice content by default. |
| `app/src/main/java/com/syna/assistant/diagnostics/UpdateHistoryManager.kt` | Installed-version change detection | PackageInfo → update snapshot/history | Stores only verified version changes; first install is baseline, unknown prior version stays unknown. |

## Web UI

| File | Responsibility |
|---|---|
| `app/src/main/assets/ui/app.js` | UI bootstrap, chat routing, voice state/transcript, JS error capture, update notice. |
| `app/src/main/assets/ui/modules/chat.js` | Chat rendering, markdown/copy behavior, speech text kept separate. |
| `app/src/main/assets/ui/modules/settings.js` | Settings section router and voice/diagnostics/about panels. |
| `app/src/main/assets/ui/modules/diagnostics.js` | Overview, correlated incident cards/detail, category/severity/component/date filters, copy/export/selection UI. |
| `app/src/main/assets/ui/styles.css` | Dark theme, cyan accents, responsive layout, diagnostics wrapping/scrolling. |

The remaining `brain/`, `control/`, `intelligence/`, `notifications/`, `scheduler/`, `security/`, and `assets/ui/modules/` files are documented at package level in [PROJECT_ARCHITECTURE.md](PROJECT_ARCHITECTURE.md); their source is authoritative for detailed method contracts.
