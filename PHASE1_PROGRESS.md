# SYNA 3.1 Phase 1 — Progress & Status

> Project-local progress document. Created because no suitable progress
> document existed. Do **not** store secrets or private user data here.

---

## 1. Initial Project State (Batch 0 — Audit)

| Item | Value |
|---|---|
| Repository | `/data/user/0/ai.antigem/files/home/projects/SYNA-3.0` |
| Branch | `main` tracking `origin/main` |
| Commit | `fbf579c` "fix: secure and finalize Android release APK workflow" |
| Version | `versionName = 3.1.1`, `versionCode = 3` |
| applicationId | `com.syna.assistant` |
| Working tree | 1 modified file, 1 untracked plan file |

**Modified at audit time (pre-existing, from interrupted session):**
- `app/src/main/java/com/syna/assistant/voice/VoiceEngine.kt` (+345 / -27)

**Untracked at audit time:**
- `PHASE1_FIX_PLAN.md` (previous session's plan)

---

## 2. Interrupted-Session Recovery Findings

Treated current source as source of truth; previous claims re-verified.

| Claimed work | Actual verified state |
|---|---|
| Larger wake-word state machine introduced | **SAVED** — 10-state enum present |
| VERIFYING state bug identified | **SAVED + FIXED** — replaced with `WAKE_WORD_DETECTION`/`WAKE_DETECTED` gate |
| STT state transitions modified | **SAVED** — transcript + empty-transcript paths transition |
| TTS state transitions modified | **SAVED** — `TTS_PLAYBACK`, exception + not-ready recovery |
| Speech-language selection improved | **SAVED** — `resolveSpeechLocale()`, `resolveEnglishLocale()` |
| Pronunciation dictionary considered | **SAVED** — `PRONUNCIATION_DICTIONARY` + `applyPronunciationDictionary()` |
| Kotlin compilation checked | **RE-VERIFIED** — fresh `--rerun-tasks` compile: **BUILD SUCCESSFUL** (warnings only) |
| ActionApprovalManager task-level approval started | **NOT WRITTEN** — file is byte-identical to committed version |

### Root cause found (critical, previously reported)

`WakeWordState.VERIFYING` was **never assigned** anywhere, only read at the
wake-result check. Therefore `detected && state == VERIFYING` was always false
and the wake phrase could never be confirmed.

Observed symptoms this explains:
- microphone stays active with no activation
- user speaks a command, nothing is processed
- detector loops until the app is force-closed

**This is now fixed** by accepting the phrase while in `WAKE_WORD_DETECTION` /
`WAKE_DETECTED` and transitioning to `ACKNOWLEDGEMENT` → TTS → command capture.

### Consistency checks performed
- Only **one** `WakeWordState` enum in the whole project — no duplicate state machines. ✅
- No duplicate Manager/Engine/Service classes. ✅
- `ActionApprovalManager.kt` is clean/unmodified — no partial or corrupt rewrite. ✅

---

## 3. Newly Identified Gaps (this audit)

| # | Gap | Root cause | Impact |
|---|---|---|---|
| G1 | JS `onVoiceState` does not handle new emitted states `wake_word_listening`, `acknowledging`, `speaking` | Native emits them, UI only knows `listening`/`processing`/`wake_word_detected` | UI shows "Ready" while actually listening/acknowledging/speaking |
| G2 | Wake word is activity-scoped | `VoiceEngine` is owned by `MainActivity`; `onPause()` stops it; `SynaForegroundService` only posts a notification | Wake word cannot work with another app foreground |
| G3 | Per-action approval | `ActionApprovalManager.isSensitiveAction()` lists `tap_ui_text`, `tap_coordinates`, `type_text` | Every tap in a cross-app task re-prompts; target app is backgrounded; subsequent taps hit wrong screen |
| G4 | `CognitiveBrain` fixed `repeat(6)` | No task-complexity awareness | Accessibility tasks hit "Exceeded maximum reasoning steps"; simple queries over-think |
| G5 | No fresh-window verification before taps | `SynaAccessibilityService.clickByText()` etc. read `rootInActiveWindow` directly | Stale node/coordinate execution possible |

---

## 4. Batch Plan & Status

| Batch | Scope | Status |
|---|---|---|
| 0 | Audit + recovery + progress doc | **DONE** (this file) |
| 1 | VoiceEngine stabilization | **DONE** (saved by prior session, verified compiling) + JS state handling pending |
| 2 | TTS locale + pronunciation | **DONE** (saved, verified compiling) |
| 3 | Accessibility task authorization | PENDING |
| 4 | Accessibility execution reliability | PENDING |
| 5 | CognitiveBrain adaptive reasoning | PENDING |
| 6 | Diagnostics | PENDING |
| 7 | Memory persistence verification | PENDING |
| 8 | Chat/UI reliability | PENDING |
| 9 | Integration verification | PENDING |

### Batch 1 completion (wake-word lifecycle)
- `startWakeWordDetection()` now re-arms when `wakeWordActive` is true but the
  AudioRecord was released for verification (previous bug: detector silently died).
- `verificationInProgress` guard prevents overlapping SpeechRecognizer verifications.
- `wakeWordVerifier` is tracked and destroyed on stop; `verificationInProgress` reset.
- `startListening()` releases the wake AudioRecord first (single mic owner).
- `stopListening()` transitions to IDLE instead of posting a raw state string.

### Batch 2 completion (task authorization)
- `ActionApprovalManager` rewritten: task IDs, TTL (10 min), `canExecute`,
  `hasActiveTask`, `closeTask`, sensitive-action set (`make_call`, `send_sms`,
  `delete_data`, `purchase`, `payment`, `change_security`).
- `ToolRegistry.execute(name, args, taskId, taskSummary)` enforces it.
- `CognitiveBrain` creates a task ID per request, pre-authorizes COMPLEX
  (automation) requests **before** any app is launched, and revokes in `finally`.
- Approval modal now distinguishes task approval ("Allow Task") from action approval.

### Batch 3 completion (accessibility reliability)
- `SynaAccessibilityService` serializes actions with `actionLock`.
- `expectedPackage` is set after a successful `open_app` and checked before every
  accessibility action (`checkTargetWindow`).
- Target-window mismatch returns an explicit error instead of acting on the wrong screen.

### Batch 4 (background wake word) - PARTIAL
- `SynaApplication` now owns `VoiceEngine`; Activity recreation no longer destroys it.
- `MainActivity.onPause` no longer stops the wake session (microphone foreground
  service keeps the process alive); UI callbacks rebind on resume.
- **NOT TESTED on a real device.** Android background-mic rules still apply.

### Batch 5 completion (adaptive reasoning)
- `classifyComplexity()` now decides the loop bound (`SIMPLE 2 / NORMAL 4 / COMPLEX 8`).
- `RequestMetrics` records provider/tool latency, rounds, tool calls and outcome to Diagnostics.
- Reasoning-limit failure message now states the limit and suggests a simpler request.

### Batch 6 completion (diagnostics / memory)
- JS `error`/`unhandledrejection` are forwarded to native diagnostics via `logJsError`.
- Memory corruption: on `SQLiteDatabaseCorruptException` the database file is backed
  up (timestamped copy) before recreation; data is not silently deleted.

### Environment limitation (affects all build verification)
`processDebugResources` fails because the cached AAPT2 binary is x86-64 while
this device is ARM64. Verification therefore uses
`./gradlew :app:compileDebugKotlin --no-daemon -x :app:processDebugResources`,
which compiles all Kotlin but does **not** prove a full APK build.

---

## 5. Verification Log

| Date | Command | Result |
|---|---|---|
| 2026-12-05 | `./gradlew :app:compileDebugKotlin --no-daemon -x :app:processDebugResources --rerun-tasks` | **BUILD SUCCESSFUL** (deprecation warnings only) |

Full APK build (`assembleRelease`, `assembleDebug`) is **BLOCKED** by the
AAPT2 architecture mismatch. Real-device testing is **NOT PERFORMED** — no
emulator or device is available in this environment.

---

## 6. Next Action

Batch 3: task-level authorization in `ActionApprovalManager.kt`
(task IDs, scope, TTL, sensitive-action classification), wired through
`ToolRegistry` and `WebAppBridge`, followed by JS approval UI support.