# SYNA Component Flows

Updated 2026-12-06.

## Chat and provider request

1. `app/src/main/assets/ui/app.js` validates non-empty typed/voice text and calls `SynaBridge.sendMessage` or `sendVoiceMessage` with request identity.
2. `app/src/main/java/com/syna/assistant/bridge/WebAppBridge.kt` trims text, assigns a UUID to typed requests, tracks active jobs and releases duplicate-content protection in `finally`.
3. `app/src/main/java/com/syna/assistant/brain/CognitiveBrain.kt` resolves provider targets, stores the user message, builds context, assigns a request task ID and bounded reasoning rounds.
4. `app/src/main/java/com/syna/assistant/brain/AIProviderRouter.kt` validates provider/model and sends HTTPS JSON with bounded connect/read/write/call/request deadlines, one transient retry, call cancellation, typed network errors, and measured DNS/connect events where OkHttp exposes them.
5. Optional tool calls enter `ToolRegistry` with the same task ID. Successful final text is saved in SQLite; `WebAppBridge` renders the original response and gives a separate normalized copy to `VoiceEngine`.

Empty provider responses are converted to a user-facing failure. A non-empty transcript is required before AI submission. Display Markdown is not changed by speech normalization.

## Provider routing and error flow

`AIProviderRouter.resolveTargets()` chooses configured provider/model targets. The router validates each target, maps offline/DNS/connect/timeout/HTTP/key/model/quota errors, and retries only supported transient failures. `CognitiveBrain` records route/fallback events and request metrics; alternate providers are attempted only when enabled, configured, and keyed. Secrets are never part of diagnostic event fields. Provider health is only “configured” until a real request proves availability.

## Accessibility task flow

`CognitiveBrain` creates a bounded task ID and infers a display target hint. It requests task approval before launching a complex external-app task. `open_app` is itself task-authorized, so a model cannot launch an external app without an active task grant. `ToolRegistry` sets the actual package returned by `PhoneController` as the expected accessibility target.

Every inspect/action enters the serialized `SynaAccessibilityService`, waits up to four seconds for a usable root, validates the active package, and works from that fresh tree. Search submission prefers the focused editor IME action, uses an accessible button fallback, then verifies a changed target window and visible query. Click/type/swipe results distinguish API acceptance from state verification. `CognitiveBrain` releases the task in `finally`; `ToolRegistry` clears the expected package at task end.

## Diagnostics flow

Native exceptions, provider events, voice transitions, accessibility results, performance metrics, and JavaScript exceptions enter `DiagnosticsManager`. The manager sanitizes text, bounds retention at 250 records and persists locally. `Perf` is categorized as `PERFORMANCE` and does not appear in the error-only list. UI reads a health snapshot separately from event records; unavailable measurements remain `UNKNOWN` or `NOT_TESTED`.

## App lifecycle

The Activity is the sole microphone eligibility source. `onResume()` enables a voice session and `onPause()` invalidates it. `VoiceSessionGate` increments a generation when a session ends or a newer session starts. Callback handlers must match the generation and foreground state before changing the UI or submitting a transcript. The notification quick-launch affordance is a regular notification, not a microphone service.
