# Diagnostics Architecture

Updated 2026-12-06.

## Central record pipeline

`app/src/main/java/com/syna/assistant/diagnostics/DiagnosticsManager.kt` is the bounded local store. `ErrorRecord` preserves legacy fields and adds `category`, `severity`, `component`, `eventType`, metadata JSON, task/session IDs, and outcome. Producers include `VoiceEngine`, `AIProviderRouter`, `CognitiveBrain`, `ToolRegistry`, `WebAppBridge` JavaScript handlers, and the uncaught-exception handler.

Records are sanitized with `PrivacyController.sanitizeForLogs`; `recordEvent` and error persistence are guarded so diagnostics failures do not throw into the application. Records are deduplicated by type/message/source, with request correlation included when supplied, and retention is capped at 250. Audio bytes, transcript content, memory contents, API keys and authorization headers are not recorded. Correlated records remain individually retained and are grouped only for display.

## Categories and latency bands

- `ERROR` / `WARNING`: actual failures and warnings, with source/stack where available.
- `PERFORMANCE`: request metrics; excluded from error-only API/UI.
- `EVENT`: lifecycle transitions, provider routing/fallback and accessibility outcomes.

End-to-end `totalMs`: **NORMAL ≤ 2,000 ms; SLOW > 2,000–10,000 ms; VERY_SLOW > 10,000–30,000 ms; CRITICAL > 30,000 ms**. Unknown total duration yields `UNKNOWN`. A successful 132-second task is therefore `CRITICAL`, not healthy. The bands are explicit defaults in `DiagnosticsManager`; currently there is no settings UI for changing them.

Performance metadata includes reasoning rounds, tool count, provider/tool/total duration, actual provider-attempt count, slowest provider operation, provider attempt durations, measured DNS/connect durations when OkHttp events expose them, fallback duration, retry and timeout counts, selected provider/model and outcome. DNS/connect durations are null when not measured. Token usage remains provider-reported only; unavailable values are not guessed.

## Dashboard

`app/src/main/assets/ui/modules/diagnostics.js` presents summary counts, health sections (app/runtime, voice, accessibility, providers, memory/database, WebView/bridge, network and update history), category tabs, search, severity/component/category/date filters, compact incident cards, a dedicated detail panel, separate message/stack/full-report copy actions, export JSON, selected-record clearing and confirmed clear-all. Long metadata and stack traces wrap and scroll. Related errors group only on the shared correlation ID; original evidence is retained. Health probes are called separately and do not label missing metrics as healthy.

## Current measurements

- Process memory and heap: Android Runtime values.
- Network: Android connectivity capabilities.
- SQLite: database version, read health, integrity and row counts without exposing content; write health is `NOT_TESTED`.
- Accessibility: service state, active/expected package, retained action counts and task scopes (no user command text).
- Voice: permission, session owner, model availability, STT counters and latency; model state is explicitly unavailable.
- Provider: configured provider/model and key-presence boolean, but health is `CONFIGURED_NOT_PROBED` until an actual request.
- CPU, main-thread responsiveness, build timestamp, some recovery information: `UNKNOWN` / `NOT_MEASURED`.

## Limitations

Retention is a single preferences-backed 250-record bounded set, not a separate database. Deduplication means repeated identical events may be represented as occurrence counts. JavaScript line/stack data are included only when WebView provides them. UI and persistence acceptance checks still need execution on the Android build/device.
