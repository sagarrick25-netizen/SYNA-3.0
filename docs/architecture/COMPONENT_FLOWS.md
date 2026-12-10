# SYNA Component Flows

Updated 2026-12-06.

## Chat and provider request

1. `app/src/main/assets/ui/app.js` validates non-empty typed/voice text and calls `SynaBridge.sendMessage` or `sendVoiceMessage` with request identity.
2. `app/src/main/java/com/syna/assistant/bridge/WebAppBridge.kt` trims text, assigns a UUID to typed requests, tracks active jobs and releases duplicate-content protection in `finally`.
3. `app/src/main/java/com/syna/assistant/brain/CognitiveBrain.kt` resolves provider targets, stores the user message, builds context, assigns a request task ID and bounded reasoning rounds.
4. `AIProviderRouter` uses the shared OkHttp client and selects streaming only when the exact `models.json` model has `capabilities.streaming=true`; otherwise it preserves the buffered JSON path.
5. Streaming responses pass through `UniversalStreaming.kt`: Gemini uses native `streamGenerateContent?alt=sse` candidate/parts events; NVIDIA NIM, Groq, SambaNova, OpenRouter Chat Completions, and Hugging Face Chat Completions use provider-identified adapters for their documented data-only SSE `choices[].delta` dialect. The bounded UTF-8 SSE reader handles split reads, comments, multiline data, and provider terminal events.
6. `CognitiveBrain` receives deltas with the existing request ID and aggregates tool-call fragments for its normal tool loop. `WebAppBridge` batches deltas before forwarding them, and the chat module appends them to one assistant bubble before replacing it with canonical final Markdown. If output has reached the UI or a tool has executed, a later failure cannot switch models/providers and mix answers or repeat actions.
7. WebView page hiding and Activity destruction cancel the existing request and HTTP call. Provider request IDs isolate each stream.

Empty provider responses are converted to a user-facing failure. A non-empty transcript is required before AI submission. Display Markdown is not changed by speech normalization.

## Provider routing and error flow

`AIProviderRouter.resolveTargets()` chooses configured provider/model targets in configured provider priority. Within each provider it tries configured models in model priority for each provider-specific credential, exhausts that provider's credential rounds, then proceeds to the next provider. Credentials are never shared across providers. The router validates each target, maps offline/DNS/connect/timeout/HTTP/key/model/quota errors, and retries only supported transient failures. A stream failure before visible text can retry within the bounded route; after text or tool execution it terminates without cross-route fallback. `CognitiveBrain` records route/fallback events and request metrics; alternate providers are attempted only when enabled, configured, and keyed. Secrets are never part of diagnostic event fields. Provider health is only “configured” until a real request proves availability.

Streaming is opted in per exact catalog model, not per provider. The currently checked-in `models.json` has no model IDs, so it does not issue any requests until manually configured. Tool-call streaming needs both `capabilities.tools=true` and `capabilities.streamingTools=true`; ordinary `streaming` alone does not imply streaming tool support. The router only includes tool definitions when the catalog marks the model as tool-capable.

## Accessibility task flow

`CognitiveBrain` creates a bounded task ID and infers a display target hint. It requests task approval before launching a complex external-app task. `open_app` is itself task-authorized, so a model cannot launch an external app without an active task grant. `ToolRegistry` sets the actual package returned by `PhoneController` as the expected accessibility target.

Every inspect/action enters the serialized `SynaAccessibilityService`, waits up to four seconds for a usable root, validates the active package, and works from that fresh tree. Search submission prefers the focused editor IME action, uses an accessible button fallback, then verifies a changed target window and visible query. Click/type/swipe results distinguish API acceptance from state verification. `CognitiveBrain` releases the task in `finally`; `ToolRegistry` clears the expected package at task end.

## Diagnostics flow

Native exceptions, provider events, voice transitions, accessibility results, performance metrics, and JavaScript exceptions enter `DiagnosticsManager`. The manager sanitizes text, bounds retention at 250 records and persists locally. `Perf` is categorized as `PERFORMANCE` and does not appear in the error-only list. UI reads a health snapshot separately from event records; unavailable measurements remain `UNKNOWN` or `NOT_TESTED`.

## App lifecycle

The Activity is the sole microphone eligibility source. `onResume()` enables a voice session and `onPause()` invalidates it. `VoiceSessionGate` increments a generation when a session ends or a newer session starts. Callback handlers must match the generation and foreground state before changing the UI or submitting a transcript. The notification quick-launch affordance is a regular notification, not a microphone service.

## Task tier selection (2026-12-10)

For non-local user requests, `TaskClassifier` determines the existing `ModelRole` independently from the device-task `TaskTier`. `CHAT` and `LONG` continue to use their role candidate lists. `TASK` requests carry `NORMAL`, `MEDIUM`, or `HEAVY` plus verified capability requirements. `ModelSelector` intersects the role candidate list with exactly that tier's `routing.task_tiers` references; schema v3 empty/missing pools do not borrow candidates from another tier. The router preserves provider priority and credential isolation over only those candidates.

Before classification, `LocalIntentMatcher` recognizes only complete, single-action torch and app-launch commands. The brain executes a recognized action through `ToolRegistry` under its bounded task authorization and reports only the result returned by the Android action layer. Unmatched or compound commands continue through classification and model planning. A concrete multi-call plan may raise a task from NORMAL to MEDIUM or MEDIUM to HEAVY before any side effect; provider, quota, permission, and network failures never trigger a tier change. A partial streamed answer is reset explicitly before a tier restart.
