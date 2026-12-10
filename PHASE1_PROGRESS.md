# SYNA Phase 1 Stabilization — Progress

Updated: 2026-12-06. Repository: `projects/SYNA-3.0`. Phase 1 only.

## Baseline and preservation

- Branch: `main`; baseline commit: `2642d76...` (tracking `origin/main`). No tracked edits existed before this task.
- User data/untracked inputs preserved unchanged: `.gemini/` (four attachments) and `PHASE1_FIX_PLAN.md`.
- At this task's start, app identity was `com.syna.assistant`, version `3.1.2`, code `4`; source now targets `3.1.3`, code `5`.
- No signing credentials, keys, API tokens, or private memory were changed or added to docs.
- No commits or pushes have been made.

## Confirmed root causes

1. **Wake detection was not keyword recognition.** `VoiceEngine` sampled `AudioRecord` RMS energy, then opened a new SpeechRecognizer after speech had already begun. This could miss “Hey”, repeatedly release/reacquire the mic, provoke recognizer sounds, and did not provide a real wake detector. No keyword model/assets were in the repository.
2. **Background capture was possible.** `SynaApplication` owned VoiceEngine while `MainActivity.onPause()` did not stop it; a sticky microphone-type foreground service was started. This violated the new foreground-only policy and could fail Android 14+ mic-service prerequisites.
3. **Command recognition service discovery was incomplete.** Android manifest lacked the package visibility query for `android.speech.RecognitionService`.
4. **Voice callbacks were not session-scoped.** Old recognizer callbacks could affect a newer/cancelled session; repeated starts could replace audio state without an authoritative single-session gate.
5. **Accessibility could act on the wrong window.** It checked one immediate root, accepted SYNA’s own package even when an external target was expected, lacked a bounded launch-window wait, and treated API acceptance as action success. `open_app` was not task-authorized in every execution route.
6. **Diagnostics conflated performance and errors.** CognitiveBrain wrote successful `Perf` records through `recordError`; UI showed these as errors and did not classify severe latency.
7. **Update history did not exist.** The app did not persist observed package version changes or a real detection time.

## Changes implemented in source

### Voice and lifecycle

- Removed the RMS-energy wake loop and recognizer-based pseudo-verification. Wake remains **BLOCKED** until a genuine licensed keyword model is selected and integrated; no “Yes Sir” can occur without such detection.
- Explicit command STT now requires foreground eligibility and mic permission, rejects duplicate sessions, invalidates stale callbacks by generation, distinguishes timeout/no-match/permission/start/empty-result errors, and never submits blank transcript text.
- TTS uses utterance progress callbacks and unique IDs; counts/latencies are collected, and stale callbacks are ignored.
- `MainActivity.onPause()` stops recognizer/TTS and invalidates the session. Manifest no longer declares a microphone foreground service or mic FGS permission. Android speech-recognition service query was added.
- Preserved quick-launch notification behavior as a normal notification (no background service/microphone).
- UI says wake detection needs a licensed model; transcript callback guards blank values.

### Accessibility

- `open_app` is task-authorized before launch and target app hint/task ID are included in approval. App launch is checked against approved target scope.
- Accessibility waits boundedly for a usable root, allows only the target package, serializes operations, and reads a fresh root for each action.
- Click/type/swipe report accepted vs verified outcome; unverified actions are not returned as success. Coordinate taps require a recent `inspect_screen` snapshot ID and fail if the screen/package/tree changed.
- Tool results and action latency/task ID are recorded. Task authorization and target package are cleared in task cleanup.

### Diagnostics

- Added categories `ERROR`, `WARNING`, `PERFORMANCE`, and `EVENT`; historical `Perf` entries are retained but separated from errors; historical `VoiceState` entries migrate to events.
- End-to-end latency bands: normal ≤2s, slow >2–10s, very slow >10–30s, critical >30s. Thus 132.5s success is **CRITICAL**.
- Added performance metadata and actual timeout/retry instrumentation, voice counters, provider routing/fallback events, accessibility action records, DB integrity/read health, Android/runtime/network/WebView/provider/update overview.
- Records are sanitized and bounded to 250. Dashboard has health details, error/warning/performance/timeline tabs, search, severity filter, pagination, copy, JSON export, clear-selected and confirmed clear-all.
- Unknown/unmeasured values remain `UNKNOWN`/`NOT_TESTED`; no audio/transcript/private memory content is included.

### Version and docs

- Incremented `versionName` to `3.1.2` and `versionCode` to `4`; package ID/signing config unchanged.
- Added update history manager. First install establishes baseline; later verified version changes are stored and announced once. Previous version is “not recorded” when unavailable. Detection timestamp is explicitly startup detection time.
- Added architecture, component, voice, accessibility, diagnostics, memory/data, update, source-index, plan, and feature-status docs under `docs/architecture/`; corrected stale `docs/ARCHITECTURE.md`, build-guide claims, and this progress file.

## Verification log

| Check | Result |
|---|---|
| `./gradlew :app:compileDebugKotlin --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` | PASS. |
| `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` | PASS; final report below gives test count. |
| Node syntax checks for updated `app.js` and `diagnostics.js` | PASS. |
| XML parse for main manifest/accessibility config | PASS. |
| `git diff --check` | PASS. |
| `./gradlew :app:assembleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` | PASS; debug APK generated and verified. |
| `./gradlew :app:assembleRelease --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` | BLOCKED at release signing because no release keystore path is configured. |
| Real-device acceptance | NOT TESTED — REAL DEVICE REQUIRED. |

## Feature status

- Wake-word detection and “Yes Sir”: **BLOCKED** pending licensed model selection; no model bundled.
- Foreground-only microphone, manual STT session guard, command bridge: **PARTIALLY COMPLETE**, physical-device verification required.
- TTS and transcript pipeline: **PARTIALLY COMPLETE**, provider/network/device integration required.
- Accessibility task permission/window checks: **PARTIALLY COMPLETE**, YouTube acceptance flow not run on device.
- Diagnostics architecture/dashboard: **PARTIALLY COMPLETE**, automated runtime/UI tests blocked by AAPT2.
- Update tracking: **PARTIALLY COMPLETE**, signed in-place upgrade and data retention not verified.
- Technical architecture docs: **COMPLETE IN SOURCE**, subject to final review.
- Phase 2: **NOT STARTED**.

## Remaining gates

1. Choose/provide a genuine wake detector model with clear license and required artifact/credentials.
2. Run JVM tests on an x86_64 Android build host (AAPT2-compatible); run a full debug/release build.
3. On a physical Android device validate manual STT/TTS, wake when model is integrated, no mic after backgrounding, no app-generated restart tones, YouTube approval/search/type/result verification, diagnostics, and in-place update without data loss.
4. Verify release package/version/signature continuity using the existing signing certificate. A debug APK is generated, but no release-signed APK can be built without the configured keystore.

## 2026-12-06 update: 3.1.3 stabilization work

- Reconfirmed the prior `aapt2` failure on ARM64; it came from the cached x86-64 binary. Installed the Termux aapt2 package (`2.20-android-16.0.0_r4`, AArch64) after mirror selection. AGP's documented experimental `android.aapt2FromMavenOverride` successfully ran resource processing; this is a build-time override only and does not change project configuration.
- Gemini requests now use bounded connect/read/write/call limits, one bounded retry with jitter, a total complexity-tier deadline, DNS/connect event timing, and distinct offline/DNS/auth/model/HTTP/timeout categories. Fallback remains restricted to configured, keyed providers. No DNS timing is fabricated when no event is available.
- Voice request IDs now pass from STT through bridge and provider call. The bridge releases duplicate-content guards in `finally`, cancels active provider calls on voice interruption/lifecycle end, and ignores stale JS callbacks. Existing single-session protection remains. TTS adds focus acquisition/release, utterance identity checks, a missing-callback watchdog, and a separate speech-only normalizer that omits emoji, raw URLs, and code blocks while retaining the visible reply.
- Accessibility `typeText` now compares against a pre-edit screen signature. Added an editor IME submit action with accessible Search-button fallback, bounded result verification, and playback verification only when a YouTube accessibility control exposes playback state. This remains unverified on a physical device.
- Diagnostics now separates compact incident cards from a scrollable detail panel, groups records by request correlation ID without deleting source records, and adds component/category/date filters plus message/trace/report clipboard actions. Performance remains in a separate view and uses the documented latency bands.
- Header branding is `SYNA`; package and signing configuration are unchanged. Version advanced from code 4 / `3.1.2` to code 5 / `3.1.3`.
- Full acceptance is not complete. The build using AAPT2 override reached Kotlin compilation and reported deprecated `HttpUrl.get` errors; switched to OkHttp's `toHttpUrl()` extension and rerunning compilation/build now. APK, test, signing continuity, and physical-device results are pending.

### Final verification update (2026-12-06)

- `node --check app/src/main/assets/ui/app.js`: PASS.
- `node --check app/src/main/assets/ui/modules/diagnostics.js`: PASS.
- Android manifest and accessibility XML parsed with Python `xml.etree.ElementTree`: PASS.
- `git diff --check`: PASS.
- `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS; 25 tests, 8 suites, 0 failures/errors/skips.
- `./gradlew :app:assembleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS after final source changes. APK: `app/build/outputs/apk/debug/app-debug.apk`.
- `aapt2 dump badging` confirms package `com.syna.assistant`, version `3.1.3`, code `5`, min SDK 26, target SDK 35. `apksigner verify --print-certs` passes; this is Android's debug signing certificate, not the release key.
- `./gradlew :app:assembleRelease --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: BLOCKED at `:app:packageReleaseResources`; no `SYNA_RELEASE_STORE_FILE`/release keystore is configured. No signing credentials were changed. Release certificate continuity cannot be verified.
- Physical-device scenarios, UI overlap inspection, YouTube search/playback, provider/network recovery, update-on-existing-install, and stored-data continuity remain **NOT TESTED — REAL DEVICE REQUIRED**.

## 2026-12-08 focused architecture and memory work (current worktree; not committed)

- Kept all pre-existing worktree changes and `.gemini/` material intact. Added a config-only route planner: catalog models/providers are traversed before provider-specific credential rounds, and stale model/key cooldowns are checked again before attempts.
- Removed built-in model ID defaults and non-catalog provider fallbacks. Exact enabled IDs from `models.json` are required. Gemini uses its configured native endpoint; the other listed providers use their configured OpenAI-compatible base URL. OpenAI stays disabled unless explicitly enabled in the catalog.
- `.env` credentials are ordered ahead of old SecureStorage values. The old unscoped key is only eligible for its previously stored provider, so it cannot be reused across providers. The build still packages `.env` into the APK asset; the Settings security copy and docs now state that those APK credentials are extractable.
- Removed provider/model/API-key Settings sections and their JS bridge suggestions callback and onboarding redirects. The other Settings sections remain. A configuration warning points to `.env` and `models.json`.
- SQLite schema advanced in place to v3 with stable IDs, source/confidence/access metadata, indexes, optional FTS4 triggers, memory revision history, a configurable default 100 MiB storage budget, disk usage reporting, bounded retrieval, and refusal of over-budget/credential-like writes. Existing rows are migrated as `legacy_unknown` rather than being represented as explicit user facts.
- Unit coverage was added for route ordering, no guessed routes, provider-specific keys, storage policy, and required-capability selection. Physical database migration, provider API behavior and Android UI remain unverified in this environment.
- Genuine provider-to-UI streaming is **NOT IMPLEMENTED** (audit found only buffered JSON calls); no simulated streaming was added. Existing Diagnostics code was preserved because it already has bounded, structured error/event/performance capture.
- Release remains `versionName 3.1.3`, `versionCode 5`; target 3.1.4/code 6 was not applied because streaming, migration/device tests and real-device acceptance are incomplete. No commit or push was made.

### 2026-12-08 universal streaming and memory follow-up

- Added a bounded SSE reader and normalized streaming event contract, with separate Gemini GenerateContent parsing and Chat Completions SSE adapters for NVIDIA NIM, Groq, SambaNova, OpenRouter, and Hugging Face. `AIProviderRouter` enables the stream path only for exact catalog entries that declare streaming capability; tool requests require the model's explicit `streamingTools` capability. Provider/model selection still uses configured routes and credentials.
- Integrated deltas through `CognitiveBrain` and `WebAppBridge` to the existing assistant bubble, batched at 40 ms. Tool calls are assembled before execution; visible text is reset before tool-result continuation. A failed stream after visible text is not silently retried or mixed with another model. Foreground request cancellation is wired through the bridge; approved background automation remains exempt.
- Added memory source-precedence rules, duplicate/conflict handling, explicit-correction provenance, stronger prompt instructions, relevance-bounded retrieval and a 3,600-character/14-fact prompt budget. Existing SQLite schema v3, FTS and 100 MiB disk budget remain unchanged.
- Official per-provider protocol references and limitations are recorded in `docs/architecture/STREAMING_PROTOCOLS.md`. Live provider calls were not possible because the catalog has no configured model IDs; no model IDs were guessed.
- This does **not** complete the requested intelligent memory consolidation: there is no background conversation summarizer, contradiction review UI, or safe retention cleanup yet. Existing chat records remain intact. Do not describe this memory work as complete.
- Verification after the current changes: Gradle unit tests are being rerun; frontend syntax, JSON/XML parsing and `git diff --check` passed. No APK was built and no real device/provider test was performed. Version remains `3.1.3` / code `5`. No commit or push was made.

### 2026-12-08 final completion follow-up

- Re-audited the current source, six adapters, router, CBrain, bridge, chat UI, SQLite schema v3, memory policy, tests, and full Git status before editing.
- Fixed the Gemini request contract: native `streamGenerateContent?alt=sse` uses the GenerateContent body without the Chat Completions `stream` field. Extracted the production streaming request builder/reader and added local HTTP server coverage for all six provider identities, their configured endpoint shape, auth header, body flag, SSE deltas, usage and termination. Added tests for in-band errors, malformed/unterminated streams, partial failure, parser cancellation, timeout, and connection failure.
- Corrected routing to exhaust configured model priority and provider-specific credential rounds for the current provider before moving to the next configured provider. Updated deterministic sequence tests and architecture docs. Model catalog remains the source of truth and empty; no model IDs were added.
- Added conservative automatic post-response extraction of explicit user facts only, running asynchronously after the chat response. It avoids assistant text, secrets, ambiguous chat, and content logging; it writes provenance/confidence/sourceRef through schema v3. This is deterministic extraction, not abstractive LLM summarization, and intentionally has limited phrase coverage.
- Added a bounded IO-thread retention pass at ≥90% usage. It archives removed evidence in existing revisions and only considers old, unpinned, low-importance/low-confidence, non-explicit and unreferenced records. Matching duplicates are coalesced only when provenance matches. Cleanup transaction rollback and on-device database migration were not executable in local JVM tests.
- Full `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS, 77 tests across 16 suites, 0 failures/errors/skips. The local HTTP tests are protocol-shape tests using a loopback server and placeholder request IDs/model strings; they do not establish real provider model availability.
- JavaScript syntax checks, chat streaming single-bubble/reset behavior via Node DOM shim, JSON/manifest parsing, `.env` ignore check, no hardcoded model ID audit, removed settings-control audit, and `git diff --check`: PASS.
- `:app:assembleDebug` PASS; APK verification details recorded in final report. The existing build task packages root `.env` into the APK asset, so the debug APK is private and must not be redistributed if `.env` has live credentials. No release signing change was made.
- Live provider requests and physical-device flows remain NOT TESTED. Version remains `3.1.3` / code `5`. No commit, push, reset, or cleanup was performed.

### 2026-12-08 resumed final verification

- Resumed from the in-progress `:app:assembleDebug` Gradle session; it completed successfully without source edits during resume.
- Latest test-result XML files are timestamped 2026-12-08 13:55 local time and contain 16 suites / 78 tests / 0 failures / 0 errors / 0 skipped.
- APK at `app/build/outputs/apk/debug/app-debug.apk` was generated at 2026-12-08 13:58 local time. `aapt2 dump badging` reports package `com.syna.assistant`, `versionName=3.1.3`, `versionCode=5`, compile/target SDK 35. Output metadata matches those values.
- Cached Android `apksig` 8.7.3 verifier reports the APK signature valid with v2 signing; certificate SHA-256 is `50:E4:BD:03:11:DB:36:54:6A:9B:D0:C7:AF:C1:32:C0:B0:D7:07:3C:AB:44:14:35:CA:0D:DE:46:90:81:31:AE`. This is the debug certificate and does not establish release-signing continuity.
- Root `.env` is ignored by Git and copied by the existing build task into APK asset `syna.env`; the generated debug APK is private and must not be distributed. Credential values were not inspected or printed.
- JavaScript syntax, `models.json` parsing (7 providers, 0 enabled model entries), manifest XML parsing, settings-control absence check and `git diff --check` passed. No source change was required during resume.
- Live provider requests, provider failover, Android SQLite migration/rollback on device, WebView streaming/cancellation on device, installation/update, and user-data preservation remain NOT TESTED. Worktree remains uncommitted; no Git history operation was performed.

### 2026-12-10 router upgrade validation checkpoint

- Resumed from the existing worktree without reset/cleanup. Branch `main`, HEAD `ac0588ab3870523640aaaf4529ce10205c651475`; existing modifications and untracked files were preserved.
- Fixed one dangling LONG role reference by adding the exact user-supplied OpenRouter Nemotron Lightning candidate as disabled, `needs_test`, unknown context/capabilities. No candidate was enabled or substituted. Removed whitespace-only diff residue in `CognitiveBrain.kt`.
- Fresh `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS, 98 tests / 20 suites / 0 failures / 0 errors / 0 skipped (reports timestamped 2026-12-10 11:08 local).
- Fresh `./gradlew :app:assembleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS. APK generated 2026-12-10 11:09 local at `app/build/outputs/apk/debug/app-debug.apk`; AAPT2 reports package `com.syna.assistant`, version `3.1.3`, code `5`, min SDK 26, target SDK 35. APK `assets/models.json` is byte-identical to root `models.json`; archive has no `assets/syna.env`.
- Cached apksig 8.7.3 verification: PASS, v2 signature valid. Certificate SHA-256: `50:E4:BD:03:11:DB:36:54:6A:9B:D0:C7:AF:C1:32:C0:B0:D7:07:3C:AB:44:14:35:CA:0D:DE:46:90:81:31:AE` (debug certificate only; release signing continuity remains unverified).
- Frontend `node --check` for app, settings, chat, diagnostics modules: PASS. `models.json` syntax and all 45 role references: PASS (8 providers, 36 catalog entries; enabled candidates have verified overall status). Main manifest XML: PASS. `.env` remains Git-ignored. `git diff --check`: PASS.
- Live API calls, account quota behavior, physical-device routing/streaming/cancellation, image attachment and combined vision/tool orchestration, Android SQLite migration/persistence, install/update and existing user-data preservation remain NOT TESTED. Version remains `3.1.3` / code `5`. No commit or push performed.

### 2026-12-10 final catalog metadata revalidation

- Official OpenRouter model pages confirm the exact supplied `nvidia/nemotron-3.5-lightning:free` candidate, 1M context, 65,536 output limit, function calling and zero per-token price. The candidate remains disabled pending authenticated account access; `models.json` records the documented fields while keeping streaming and account availability unverified.
- Rebuilt the debug APK after the metadata update: `./gradlew :app:assembleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` PASS at 11:13 IST. Embedded catalog matches root `models.json` byte-for-byte.
- Forced test execution after that catalog edit: `./gradlew testDebugUnitTest --rerun-tasks --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` PASS, 98 tests / 20 suites / 0 failures / 0 errors / 0 skipped (reports timestamped 11:17 IST). The AAPT2 resource pass emitted transient “No package ID 7f” diagnostics under `--rerun-tasks`; Gradle completed all tasks successfully.
- Remaining live provider/account and physical-device limitations are unchanged. No commit or push performed.

### 2026-12-10 three-level task-routing integration and release validation

- Audited the existing task classifier/tier fields, `models.json`, parser, model selector, route planner, `CognitiveBrain`, `ToolRegistry`, quota routing and tests. Before this work, TaskTier was classified and catalog placeholders existed, but the selector ignored tier pools and the live request loop did not consume tier-specific rounds or plan escalation.
- Integrated strict `routing.task_tiers` selection for schema v3. TASK candidates must match the selected tier, the TASK role list, enabled provider/model, context budget and verified requested capabilities. Explicitly empty pools yield no candidate; CHAT and LONG retain their independent role pools. Legacy v2 catalogs without tier lists keep the documented TASK-role compatibility path. Catalog ref parsing now normalizes provider IDs while preserving exact model ID case.
- Added conservative local matching before classification for exact torch on/off and single app-launch commands. Actions still pass through ToolRegistry and task authorization; torch was added to ordinary task-authorized actions. Unsupported/ambiguous/compound utterances continue to normal classification. Android runtime torch permission/hardware behavior was not physically tested; tool failures remain failures.
- Task classification now distinguishes a factual battery status question from a decision workflow, counts repeated action verbs rather than unique terms, recognizes short conditional action plans, and exposes bounded upward planned-action transitions. `CognitiveBrain` passes TaskTier to model resolution, bounds task rounds per tier, logs role/tier/capability metadata, and only escalates a concrete unexecuted tool plan. It never escalates on provider, quota, timeout, network or permission failure. Partial output is explicitly reset before a tier restart; executed tool actions cannot trigger escalation/replay.
- `models.json` is schema v3 and has explicit NORMAL/MEDIUM/HEAVY candidate pools using only exact existing catalog IDs. Existing unverified candidates remain disabled. No candidate/model IDs were guessed. Vision/tool capabilities are gated separately by the existing capability registry. Actual image attachment delivery is not available through the current text-only bridge, so screenshot-image routing remains unavailable; active-screen accessibility tools remain a separate path.
- Tests: focused routing/classifier/local-intent suite PASS after a failing factual-conditional case was corrected. Full `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` PASS: 116 tests, 22 suites, 0 failures/errors. Kotlin compile PASS. JSON validation and tier-reference integrity PASS; all frontend JavaScript files pass `node --check`; Gradle manifest/resource processing and `git diff --check` PASS.
- Version advanced only after implementation and test checks: `versionName=3.1.4`, `versionCode=6`. `./gradlew :app:assembleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2` PASS. APK: `app/build/outputs/apk/debug/app-debug.apk`; AAPT2 reports package `com.syna.assistant`, version 3.1.4/code 6, min SDK 26/target SDK 35. Embedded `assets/models.json` is byte-identical to root catalog, and `assets/syna.env` is absent. apksig 8.7.3 verified the debug APK using v2; certificate SHA-256 `50:E4:BD:03:11:DB:36:54:6A:9B:D0:C7:AF:C1:32:C0:B0:D7:07:3C:AB:44:14:35:CA:0D:DE:46:90:81:31:AE`. The build emitted AAPT2 `No package ID 7f` diagnostics during manifest processing but completed successfully; this is a Termux AAPT2 warning, not a build failure.
- Not tested: real provider APIs/failover and live quotas; physical phone torch/app-launch behavior, Android permission prompts, tool-result verification, WebView streaming/tier restart, and app installation/data preservation. No commit, push, reset, cleanup, or signing configuration change was performed.

### 2026-12-10 final tier-isolation regression and release artifact

- Tightened schema-v3 selection so both the role allowlist and the exact task-tier allowlist must include a model. Added a regression test proving a model present only in `task_tiers` is not activated. Added an exact-case model identity parser test and task-approval coverage for the local flashlight path.
- Final full `./gradlew testDebugUnitTest --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS, 117 tests / 22 suites / 0 failures / 0 errors / 0 skipped. JSON and tier-reference consistency, all UI JavaScript syntax checks, and `git diff --check`: PASS.
- Final `./gradlew :app:assembleDebug --no-daemon -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`: PASS. AAPT2 metadata confirms `com.syna.assistant`, `3.1.4` / code `6`, SDK 26–35. APK size 4,664,983 bytes; SHA-256 `01af0b6e05109cebcfceb8f69c975d463e52c6b2eb531799c9f1fab07d51bec8`. Cached apksig 8.7.3 reports `verified=true`, v2 signature, zero signature errors; debug certificate SHA-256 remains `50:E4:BD:03:11:DB:36:54:6A:9B:D0:C7:AF:C1:32:C0:B0:D7:07:3C:AB:44:14:35:CA:0D:DE:46:90:81:31:AE`. Embedded catalog matches source byte-for-byte; `assets/syna.env` is absent.
- No commit or push. Physical device behavior and live provider access remain untested.
