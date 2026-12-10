# SYNA Focused Architecture, Memory, Settings & Routing Upgrade Plan

> **For agentic workers:** implement this plan directly in the current checkout. Preserve every pre-existing worktree change and user file.

**Goal:** Correct configured-provider routing, remove obsolete AI credential/model/provider controls from Settings, and upgrade the existing SQLite memory without replacing the Android/WebView architecture.

**Architecture:** Keep `RootConfig`/`models.json` as the provider and model source, `CredentialManager` as provider-scoped credential source, and `AIProviderRouter` as the route executor. Keep `CentralMemory`/`SQLiteOpenHelper` and migrate its existing database in place. Preserve current diagnostics unless audit finds a concrete defect.

**Tech Stack:** Kotlin, Android SQLite, OkHttp 4.12, Android WebView JavaScript, JUnit 4.

**Spec:** User request in the conversation; audited checkout at `main` / `ac0588a` with pre-existing uncommitted files and diffs.

## Global Constraints

- Never discard or overwrite pre-existing worktree changes, `.gemini/`, `.env`, signing files, or local configuration.
- `models.json` is authoritative; do not invent model IDs or default models.
- Routing order is configured models, configured providers, provider-specific credential rotation last; bound and cancel all attempts.
- Remove Settings UI only; preserve config loading, adapters, `.env` support, and `models.json`.
- Preserve existing SQLite records and migrations; disk budget is approximately 100 MB, not RAM.
- Leave ONNX TTS, Edge TTS, Hey Saina detection, microphone flow, signing, package ID, and version untouched unless the release-candidate gate is fully met.
- Do not commit, push, reset, or delete user files.

## Review Focus

- Empty model catalogs and legacy stored settings must produce a clear configuration failure, never an invented model.
- Provider failure must not retry the same credential/model indefinitely or cross credentials between providers.
- Database migration must preserve existing facts/messages, including when optional FTS is unavailable.
- Settings navigation and onboarding must not open removed sections or submit removed controls.
- A network/provider that lacks a compatible streaming implementation must not be falsely marked as streaming-capable.

## Audited File Map

- `RootConfig.kt`, `CredentialManager.kt`, `ModelSelector.kt`, `AIProviderRouter.kt`, `CognitiveBrain.kt`, `SettingsStore.kt`: config parsing, provider keys, catalog selection, target generation, and request execution.
- `settings.js`, `app.js`, `WebAppBridge.kt`: Settings navigation, onboarding redirects, and native bridge APIs.
- `CentralMemory.kt`, `MemoryManager.kt`, `PromptBuilder.kt`: SQLite facts/messages, retrieval, and prompt use.
- `DiagnosticsManager.kt`, `ErrorRecord.kt`, `diagnostics.js`: bounded structured diagnostic capture and presentation; retain existing behavior unless a defect is demonstrated.
- `models.json`, `.env.example`, `app/build.gradle.kts`: root config and build-time asset packaging. Do not inspect or print `.env` values.

## Implementation Tasks

### Task 1: Route planner and exact catalog behavior

**Files:** Modify `SettingsStore.kt`, `AIProviderRouter.kt`, `CognitiveBrain.kt`, `WebAppBridge.kt`; add focused tests under `app/src/test/java/com/syna/assistant/` only as needed.

- [ ] Test empty catalog, no built-in model fallback, model priority, configured provider order, per-provider credential isolation, model/provider attempts before the next credential round, and bounded attempts.
- [ ] Run focused tests and confirm the relevant failures.
- [ ] Remove hardcoded model IDs and provider fallback lists; derive primary provider, enabled providers, models, and credential prefixes only from current config plus supported legacy settings where they do not override explicit config.
- [ ] Route Gemini through its native adapter and configured OpenAI-compatible providers through the compatible adapter; reject providers without a configured endpoint/protocol.
- [ ] Re-check model/credential cooldown state before attempts, skip disabled/empty providers, preserve cancellation, and make exhausted routing return a clear configuration/provider failure.
- [ ] Run router and full unit tests.

### Task 2: Settings AI controls cleanup

**Files:** Modify `settings.js`, `app.js`; inspect bridge settings methods and change only dead UI-specific methods if no other callers exist.

- [ ] Add a test or static assertion that no provider/model/API-key form controls, obsolete section IDs, or redirects remain.
- [ ] Remove those Settings sections, their save callbacks, and hardcoded JavaScript model catalog.
- [ ] Replace onboarding/API-key redirects with the ordinary Settings landing view and explain project-file configuration without exposing credential values.
- [ ] Preserve all other Settings sections and native root config/provider integrations; run JavaScript syntax and navigation checks.

### Task 3: In-place SQLite memory upgrade

**Files:** Modify `CentralMemory.kt`, `MemoryManager.kt`, and architecture docs; add migration/quality tests using the existing test stack or a minimal Android database test seam.

- [ ] Test schema upgrade preservation, memory metadata/update/deduplication, bounded retrieval, and disk-budget behavior.
- [ ] Add backward-compatible metadata/search indexes and FTS when supported, while keeping legacy records queryable if FTS creation fails.
- [ ] Add explicit source/confidence/last-accessed metadata without treating assumptions as facts; preserve old APIs.
- [ ] Measure the database plus WAL/SHM and associated files; prevent unsafe growth past the configurable disk budget without silently removing pinned/important records.
- [ ] Bound new conversation persistence and add a safe summary/retention policy only where it does not destroy existing content.
- [ ] Run migration and memory tests, update memory architecture docs.

### Task 4: Streaming, diagnostics, and release gate

**Files:** Inspect all provider request and UI paths; modify only if an end-to-end genuine stream can be safely supported for the configured protocol.

- [ ] Add tests for real protocol chunk parsing/cancellation before any streaming changes.
- [ ] If no provider-to-UI streaming path exists, implement a shared delta/done/error/cancel contract with actual protocol parsing for supported adapters; otherwise report exact unsupported providers/models rather than simulate streaming.
- [ ] Preserve existing bounded diagnostics and add only a proven necessary correction.
- [ ] Run Kotlin compilation, unit tests, JS syntax, catalog validation, no-hardcoded-model audit, and `git diff --check`.
- [ ] Keep version at 3.1.3/code 5 unless every in-scope release-candidate requirement is implemented and verified; real-device behavior remains unverified absent a device.

## Verification

- `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`
- `./gradlew :app:compileDebugKotlin --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`
- `node --check app/src/main/assets/ui/modules/settings.js`
- `node --check app/src/main/assets/ui/app.js`
- JSON parse/catalog checks for `models.json` and `.env.example` template shape (never print `.env`).
- `git diff --check`; inspect final full diff and report untested real-device scenarios honestly.
