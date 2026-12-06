# SYNA 3.1.1 Phase 1 Stabilization Plan

Date: 2026-12-05

This plan follows the requested Phase 1 scope. It is based on repository inspection; no implementation edits were made before the initial audit completed.

## Confirmed repository baseline

- Android application ID: `com.syna.assistant`; Gradle reports version `3.1.1` / code `3`.
- Branch `main` at the inspected baseline; tracked files were clean. Existing untracked `.gemini/` attachments and `PHASE1_FIX_PLAN.md` are preserved.
- Current wake path uses `AudioRecord` RMS energy (not keyword recognition), then starts a new `SpeechRecognizer` after speech has already begun. It releases and re-arms capture around recognition, which produces repeated session starts and can miss the beginning of “Hey SYNA”.
- `VoiceEngine` is application-scoped; Activity pause does not stop it. The notification service is sticky and declared as a microphone foreground service even though it only posts a notification.
- `SpeechRecognizer` package visibility query is absent from the manifest.
- Diagnostics currently store all `recordError` calls in one list; CognitiveBrain writes performance metrics as type `Perf`, so the UI presents them as errors. No severity latency classification exists.
- `PHASE1_PROGRESS.md` contains claims contradicted by the current source (including continuous background wake support and already-completed task approval work); it must be corrected.

## Execution order

1. Voice containment: remove energy-triggered pseudo-wake verification; make microphone ownership foreground-session-scoped with generation guards; remove microphone FGS responsibilities; make command STT discoverable and report no-speech, timeout, permission, and empty transcript distinctly. Until a genuine licensed keyword model is available, do not claim wake detection and do not play acknowledgement.
2. Pipeline checks: trace transcript through native callback, WebView bridge, AI response, and TTS; add session-safe diagnostics and UI state handling without changing displayed Markdown.
3. Accessibility: ensure task authorization precedes app launch, bind scope to intended package, fetch current root for every action, serialize actions, safely retry missing windows, and return verified structured results.
4. Diagnostics: separate performance from error records; enrich structured records, classify real latencies, show bounded modular health/error/event sections, and export/copy/filter safely.
5. Update tracking and technical architecture docs: record only verified version transitions and detection times; document current ownership/flows and tested limitations.
6. Add focused automated coverage, run available validation/build checks, review all diffs. Real-device acceptance remains required for wake, mic lifecycle, YouTube automation, diagnostics, and in-place update.

## Wake backend decision and constraint

The audited implementation has no model or real keyword detector. A real detector needs an approved model and license. Do not bundle an unverified model or introduce an unverified binary dependency. Until a licensing decision or user-provided model is available, the safe behavior is to disable wake activation while preserving manual speech input and foreground-only microphone rules.

## Latency classification proposal

Initial configurable bands for end-to-end operation duration: normal up to 2 seconds; slow above 2 seconds; very slow above 10 seconds; critical above 30 seconds. These are operational warnings, not fabricated CPU or health measurements. A recorded 132-second operation is critical regardless of its successful outcome.

## Verification policy

Record exact command results. The known local environment has an ARM64 host and cached x86-64 AAPT2; resource processing/full APK builds may be blocked. A Kotlin-only compile with resource processing excluded is not a full build. No real-device result is inferred from compilation.
