# SYNA Phase 2 - Implementation Progress

> Persistent progress record. No secrets or user data belong in this file.
> Last updated: 2026-12-08

## 1. Repository state at recovery

| Item | Value |
|---|---|
| Path | `/data/user/0/ai.antigem/files/home/projects/SYNA-3.0` |
| Branch | `main` (tracking `origin/main`) |
| HEAD | `ac0588a` "Stabilize SYNA 3.1.3 Phase 1" |
| Version | `versionName 3.1.3`, `versionCode 5` (target 3.1.4 / 6 NOT applied yet) |
| applicationId | `com.syna.assistant` (unchanged) |

### Uncommitted working-tree changes
- Modified: `.gitignore`, `app/src/main/java/com/syna/assistant/brain/AIProviderRouter.kt`
- Untracked: `.env.example`, `app/src/main/java/com/syna/assistant/brain/CredentialManager.kt`,
  `app/src/main/java/com/syna/assistant/brain/ModelSelector.kt`,
  `app/src/main/java/com/syna/assistant/config/RootConfig.kt`,
  `app/src/test/java/com/syna/assistant/RootConfigTest.kt`,
  `app/src/test/java/com/syna/assistant/RouterSelectionTest.kt`,
  `models.json`, `docs/phase2/`, `PHASE1_FIX_PLAN.md`, `.gemini/`

## 2. Interrupted Batch 4 recovery actions

- Inspected `git status`, `git diff` and the full source of `AIProviderRouter.kt`.
- Found the `ErrorKind` enum structurally corrupted by repeated edits (duplicate members).
- Reconstructed the enum from the committed source plus every name referenced in the
  working tree (no duplicates remain). No destructive Git operation was used.
- Confirmed `CognitiveBrain.kt` was left in the committed state (Batch 4 streaming
  edits were not usable and were not preserved).
- Re-applied the Batch 2 integration in `SettingsStore.kt` (`rootConfig` accessor,
  `.env` credential fallback, catalog-driven model defaults).
- Re-applied the `generateSynaConfig` Gradle task in `app/build.gradle.kts`
  (root `.env` -> `syna.env`, `models.json` -> assets). Verified with
  `:app:mergeDebugAssets` (both files present in merged assets).
- Re-applied the Batch 3 core in `AIProviderRouter.kt` (`CredentialManager` /
  `ModelSelector` wiring, `resolveTargets(task)`, `onTargetResult`, `MAX_TARGETS`,
  `isFallbackEligible`, `ProviderTarget.credentialId`).

## 2b. Latest integration pass (2026-12-08)

- `CognitiveBrain` now calls `router.resolveTargets(taskType)`, `router.onTargetResult(...)` and
  `AIProviderRouter.isFallbackEligible(...)` (helpers are no longer unused).
- `AIProviderRouter.endpointFor()` resolves OpenAI-compatible providers from `models.json`
  `baseUrl` (Hugging Face `router.huggingface.co/v1`, SambaNova `api.sambanova.ai/v1`), with
  built-in defaults only when no catalog entry exists.
- Gemini API key moved out of the URL into the `x-goog-api-key` header.
- `models.json` reorganized for NVIDIA, Gemini, Groq, OpenRouter, Hugging Face, SambaNova and
  optional OpenAI. No model IDs are invented; model arrays are empty until filled in.
- `.env` / `.env.example` reorganized with numbered keys for every provider.
- `pricingType` and `preferFreeProviders` are parsed and the free-provider preference is enforced
  for fallback targets.
- Docs added: `CONFIGURATION_GUIDE.md`, `PROVIDER_MODEL_CATALOG.md`, `VOICE_AND_ONNX_SETUP.md`.

## 2c. Three-level task tier (2026-12-10)

- `TaskClassifier` now emits a `TaskTier` (`NORMAL` / `MEDIUM` / `HEAVY`) with a
  non-sensitive `tierReason`, based only on observable text signals:
  - HEAVY: conditional/decision wording, 3+ action verbs, or vision + tools + long text.
  - MEDIUM: explicit multi-step wording ("then", "phir"), 2 actions, or screen reading.
  - NORMAL: a single operation.
- `TaskTier` is independent of `ModelRole`: CHAT, LONG and the VISION capability are unchanged.
- `models.json` `routing.task_tiers` added with empty per-tier overrides; an empty list
  means the existing TASK role pool is used (backward compatible).
- New test file: `app/src/test/java/com/syna/assistant/brain/TaskTierTest.kt`.

Not yet wired: tier-specific pool selection at request time (the planner still
consumes `ModelRole`), and local-intent fast execution. Both require changes to the
execution path and are deferred to a dedicated pass.

## 3. Stage checklist

| # | Stage | Status |
|---|---|---|
| 1 | Repository / Batch 4 recovery | DONE |
| 2 | Batch 1 provider error handling | PARTIAL - taxonomy present; 429 heuristic and header auth not in current tree |
| 3 | Batch 2 root config (`.env`, `models.json`, loader, Gradle copy) | DONE |
| 4 | Batch 3 credentials + model selection | DONE (core) |
| 5 | Batch 4 universal streaming | NOT IMPLEMENTED |
| 6 | Provider ecosystem adapters (NVIDIA, xAI, HF, SambaNova) | NOT IMPLEMENTED |
| 7 | Performance improvements | NOT IMPLEMENTED |
| 8 | Memory optimization | NOT IMPLEMENTED |
| 9 | Voice research / modular TTS / ONNX | NOT IMPLEMENTED |
| 10 | Diagnostics integration | PARTIAL (existing) |
| 11 | Settings integration | NOT IMPLEMENTED |
| 12 | Version 3.1.4 / code 6 | NOT APPLIED (per instruction: only after integration) |

## 4. Verification

| Check | Result |
|---|---|
| `./gradlew :app:compileDebugKotlin -x :app:processDebugResources` | PASS |
| `git diff --check` | PASS |
| Unit tests | NOT RUN - unit-test task blocked by ARM64/AAPT2 mismatch |
| Full Gradle build | BLOCKED - AAPT2 is x86-64, device is ARM64 |
| Real-device tests | NOT TESTED - no device available |

## 5. Known issues / next steps

1. Batch 1 refinements to re-apply: Gemini `x-goog-api-key` header auth, 429
   per-minute vs daily heuristic, token-limit and model-availability classification.
2. Batch 4 universal streaming (needs a common streaming contract + JS chunk handling).
3. Provider adapters for NVIDIA, xAI, Hugging Face, SambaNova in `RootConfig`/router.
4. Memory indexes and bounded retrieval.
5. Voice research document (Edge TTS, ONNX) before any voice changes.
6. Version bump to 3.1.4 / code 6 only after the above.

Resume by reading this file, then `git status` and `git diff --stat`. Do not reset the tree.
