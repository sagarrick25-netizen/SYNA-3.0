# SYNA Phase 2 Audit (Batch 0)

- **Project**: SYNA 3.0 (`com.syna.assistant`), Android Kotlin + Gradle + WebView UI
- **Current version**: `versionName = 3.1.3`, `versionCode = 5`
- **Target version**: `3.1.4` (`versionCode = 6`)
- **Audit date**: 2026-12-07
- **Scope**: audit only. No implementation changes in this batch.

Legend: **CONFIRMED** = proven from source code. **RUNTIME** = needs a real device to prove.
**ASSUMPTION** = likely, but not proven from code.

---

## 1. Actual project architecture

Single-module Android app, `:app`.

```
WebView (assets/ui/index.html, app.js, modules/*.js, styles.css)
        │  SynaBridge (WebAppBridge, @JavascriptInterface)
        ▼
MainActivity ─► CognitiveBrain ─► AIProviderRouter ─► provider HTTP APIs (OkHttp)
     │               │                    │
     │               ▼                    ▼
     │          ToolRegistry         TokenManager
     │               │
     │               ▼
     │      AccessibilityService · PhoneController · Memory · Routines
     ▼
VoiceEngine (STT / TTS / wake word)  +  SynaForegroundService (mic FGS)
Memory: CentralMemory (SQLite, syna_central_memory.db v2) ← MemoryManager ← CloudMemorySync
Diagnostics: DiagnosticsManager (SharedPreferences, MD5 fingerprint dedupe, max 80)
Secrets: SecureStorage (Android Keystore AES-GCM) via SettingsStore
```

Native → JS callbacks: `onBrainReply`, `onBrainError`, `onBrainStatus`, `onVoiceState`,
`onVoiceTranscript`, `onActionApprovalRequest`, `onKeyboardState`, `onMemorySync`,
`onProactiveSuggestion`.

## 2. Existing implementation

| Area | Status |
|---|---|
| Multi-provider routing (gemini/openai/groq/openrouter) | Implemented, single key per provider |
| Tool-calling agent loop | Implemented (bounded rounds, duplicate tool-call guard) |
| Accessibility automation | Implemented (screen dump, click, tap, type, swipe, nav) |
| Voice STT/TTS | Implemented (`SpeechRecognizer` + `TextToSpeech`) |
| Wake word | Implemented as energy VAD → `SpeechRecognizer` verification |
| SQLite memory + facts | Implemented, schema v2 with `pinned` |
| Secure key storage | Implemented (Keystore AES-GCM) |
| Diagnostics | Implemented (fingerprint dedupe, JSON to UI) |
| Chat UI (Markdown, timestamps, copy) | Implemented |
| Settings UI (16 sections) | Implemented |
| Unit tests | 3 files (`TokenManagerTest`, `AIProviderRouterTest`, `DeviceIntelligenceTest`) |
| GitHub Actions | Release APK build + signing + fingerprint verification |

## 3. Confirmed bugs and defects

### P-1 Microphone foreground service started before RECORD_AUDIO is granted (HIGH)
- **CONFIRMED** (`MainActivity.onCreate` → `startAssistantService()` runs before the permission result;
  manifest declares `foregroundServiceType="microphone"`, targetSdk 35).
- **Root cause**: On Android 14+, `startForeground()` for a microphone-type FGS without an
  already-granted `RECORD_AUDIO` throws `SecurityException` → process crash.
- **Why it matters**: explains unexpected closings at startup on a fresh install / after permission reset.
- **Solution**: request the permission first; start the mic FGS only after it is granted
  (`onRequestPermissionsResult`), or use a non-mic service type until voice is actually needed.

### P-2 Wake-word verification uses cloud `SpeechRecognizer` (HIGH)
- **CONFIRMED** (`VoiceEngine.verifyWakeWordWithRecognizer`).
- **Root cause**: wake detection = energy VAD + full STT round-trip. STT may need network,
  costs battery, leaks audio to the recognizer service, and has multi-second latency.
- **Solution**: on-device keyword spotting (ONNX) as designed in Phase 2; until then keep
  the current flow but document the limitation.

### P-3 Fixed energy threshold causes false wake triggers (MEDIUM)
- **CONFIRMED** (`ENERGY_THRESHOLD = 400.0`, fixed).
- Loud environments / speaker audio cross the threshold, then each burst starts an STT verification.

### P-4 Invalid API key on the primary provider blocks fallback (MEDIUM)
- **CONFIRMED** (`AIProviderRouter.postJsonWithRetry` sets a 30 s cooldown for `INVALID_API_KEY`,
  but `CognitiveBrain.canFallback` excludes `INVALID_API_KEY` → loop `break`).
- **Root cause**: permanent key error is treated as "stop", not "try next provider".

### P-5 HTTP 429 misclassification (MEDIUM)
- **CONFIRMED** (`classifyHttpError`: any 429 whose message contains "quota" is treated as
  `DAILY_QUOTA_EXHAUSTED`, even when Gemini/Groq report per-minute limits).
- **Root cause**: provider message text is used as the only signal.

### P-6 Duplicate default model IDs in Kotlin and JavaScript (MEDIUM)
- **CONFIRMED**: `SettingsStore.defaultModelForProvider()`, `SettingsStore.getModelSuggestions()`,
  `settings.js PROVIDER_DEFAULT_MODELS`.
- **Root cause**: no central catalog → adding a model requires edits in several files.

### P-7 Identical messages dropped within 3 seconds (MEDIUM)
- **CONFIRMED** (`WebAppBridge.sendMessage`: `msgId = content.hashCode()`, entry removed after 3 s).
- Legitimate repeats (e.g. "yes" twice) are discarded, contrary to the "no aggressive debounce" rule.

### P-8 Duplicate memory retrieval per message (LOW)
- **CONFIRMED** (`PromptBuilder.buildSystemPrompt` calls `memory.searchFacts()` twice:
  relevant + core facts).

### P-9 Unindexed memory sorting (LOW now, grows over time)
- **CONFIRMED** schema: `ORDER BY pinned DESC, importance DESC, updated_at DESC` has no matching
  composite index; `LIKE '%query%'` cannot use an index.

### P-10 User message persisted without reply on total failure (LOW)
- **CONFIRMED** (`CognitiveBrain` appends the user message before provider calls; on failure no
  assistant message is stored, leaving a dangling turn).

### P-11 Blocking approval latch can deadlock UX in cross-app automation (MEDIUM)
- **CONFIRMED** (`ActionApprovalManager.requestApprovalBlocking` waits up to 90 s while the
  WebView modal lives in SYNA; if SYNA is backgrounded the user cannot see it).

### P-12 Release build requires external signing properties (INFO)
- **CONFIRMED** (`app/build.gradle.kts` reads `SYNA_RELEASE_*`; `syna-release.jks` is present
  locally but git-ignored). Not a bug, but builds fail without them.

## 4. Likely risks requiring runtime verification

| ID | Risk | Status |
|---|---|---|
| R-1 | Wake word while another app is foreground (background mic restrictions) | RUNTIME |
| R-2 | TTS pronunciation of English inside Hindi voice ("authorize" → "atarize") | RUNTIME |
| R-3 | Hindi/Hinglish STT quality | RUNTIME |
| R-4 | Accessibility actions against stale nodes in third-party apps | RUNTIME |
| R-5 | Approval modal visibility timing during automation | RUNTIME |
| R-6 | Battery impact of continuous AudioRecord capture | RUNTIME |
| R-7 | Device-specific FGS restrictions (OEM battery managers) | RUNTIME |

## 5. Root causes of each confirmed bug

See "Root cause" under each `P-*` entry above. The dominant themes:
1. Android lifecycle/permission ordering (P-1).
2. Provider error classification is text-based and incomplete (P-4, P-5).
3. Configuration is scattered across Kotlin and JS (P-6).
4. Wake detection depends on cloud STT (P-2, P-3).
5. Blocking UI approval from a background thread (P-11).

## 6. Recommended solutions

- **P-1**: gate FGS start on permission grant; declare/choose service type correctly.
- **P-2/P-3**: modular `WakeWordEngine` with on-device keyword spotting; adaptive noise floor
  until then.
- **P-4/P-5**: expanded `ErrorKind` (see §7 of the master prompt), per-kind retry/fallback policy.
- **P-6**: `models.json` in the project root, loaded at build time into an asset/`BuildConfig`,
  consumed by a Kotlin `ModelRegistry`.
- **P-7**: stable per-request IDs generated in JS instead of content hashing.
- **P-8/P-9**: composite SQLite index, single retrieval per prompt, bounded cache.
- **P-10**: persist the user turn only after a final outcome (or store a failure marker).
- **P-11**: show approval in a floating overlay / notification action so SYNA need not come
  to the foreground (subject to "display over other apps" permission).

## 7. Files that need modification

| File | Reason |
|---|---|
| `MainActivity.kt` | Permission-gated service start; voice engine lifecycle |
| `AIProviderRouter.kt` | Error taxonomy, credential rotation, catalog-driven endpoints |
| `CognitiveBrain.kt` | Task classification, fallback policy, metrics |
| `TokenManager.kt` | Per-model limits from catalog |
| `SettingsStore.kt` | Remove hardcoded model defaults; read catalog |
| `WebAppBridge.kt` | Request IDs, settings cleanup |
| `VoiceEngine.kt` | Wake/session state machine, on-device wake research |
| `SynaForegroundService.kt` | FGS lifecycle, notification actions |
| `CentralMemory.kt` | Indexes, bounded retrieval, cache |
| `PromptBuilder.kt` | Single retrieval, skip for simple tasks |
| `ActionApprovalManager.kt` | Non-blocking approval path |
| `app/build.gradle.kts` | Version 3.1.4/6, `.env` + `models.json` loading |
| `assets/ui/modules/settings.js` | Settings cleanup, remove API-key UI |
| `AndroidManifest.xml` | Service declarations if changed |

## 8. New files that should be created

| File | Purpose |
|---|---|
| `.env` (root) | API keys and environment configuration (git-ignored) |
| `.env.example` (root) | Documented template |
| `models.json` (root) | Central provider/model registry |
| `config/generated/provider_models.json` | Validated catalog copied into app assets |
| `ProviderRegistry.kt` / `ModelRegistry.kt` / `CredentialManager.kt` / `ModelSelector.kt` / `QuotaTracker.kt` | Modular router components (may be consolidated if the existing router can absorb them) |
| `docs/phase2/*` | Architecture, model configuration, voice research, test report |

## 9. Existing functionality that must remain untouched

- Package identity `com.syna.assistant`, app name, signing configuration and keystore.
- Existing SQLite data (no reset; migrations must be additive).
- Chat UI: Markdown rendering, timestamps, copy.
- SecureStorage / PrivacyController behaviour.
- Accessibility service and notification listener.
- Existing provider integrations (extended, not replaced).
- Existing tests must keep passing.

## 10. Tests required to verify the fixes

| Area | Test |
|---|---|
| Provider | invalid key, invalid model, 429 (minute vs daily), timeout, 5xx, multi-credential, fallback order (mock HTTP) |
| Router | provider/model/task selection, cooldown, quota, permanent vs temporary error, recovery |
| Config | `models.json` schema validation, `.env` parsing, generated asset is reproducible |
| Memory | index usage (`EXPLAIN QUERY PLAN`), duplicate prevention, migration from v2, corruption backup |
| Bridge | identical repeated messages are NOT dropped |
| Voice | wake word, false wake, acknowledgment, command capture, recovery (REAL DEVICE) |
| Build | Gradle assemble + APK metadata (versionName 3.1.4, versionCode 6, applicationId unchanged) |

---

## Notes on the Phase 2 scope

1. **No Python**: the final instruction supersedes the earlier master prompt. The catalog will be
   `models.json` (root), parsed by Kotlin. No `models.py`, no Python build steps.
2. **Version check**: the repository currently declares `3.1.3` / code `5`, matching the stated
   current version. Phase 2 will set `3.1.4` / code `6`.
3. **Environment limitation**: this Termux environment cannot run AAPT2 (x86-64 binary on an
   ARM64 device), so full Gradle builds and unit-test tasks are blocked locally; GitHub Actions
   (x86-64) is the only available full-build path. Kotlin compilation and JS syntax checks do work.
