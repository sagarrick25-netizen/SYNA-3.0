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
