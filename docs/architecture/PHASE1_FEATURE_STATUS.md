# Phase 1 Feature Status

Updated 2026-12-06; source inspection plus validation recorded in `PHASE1_PROGRESS.md`.

| Area | Status | Evidence / remaining gate |
|---|---|---|
| Foreground-only explicit STT | PARTIALLY COMPLETE | Session generation and voice request gates, stale callback protection, cancellation, cleanup and TTS watchdog added; physical mic behavior still requires device testing. |
| Genuine Hey SYNA wake detector | BLOCKED | No licensed keyword model exists in repository. Energy-triggered SpeechRecognizer loop removed. No ack until genuine detection. |
| SpeechRecognizer discovery | COMPLETE IN SOURCE | Android manifest declares recognition service query; device recognition service still varies. |
| STT → LLM → visible Markdown → TTS | PARTIALLY COMPLETE | Unique request IDs; bounded provider requests/retry; configured-only fallback; speech-only normalization and audio focus; integration/device checks remain. |
| Silent wake transitions | PARTIALLY COMPLETE | App-generated RMS/restart loop removed; Android OS privacy UX is untouched. Physical audio check remains. |
| Task-level pre-launch authorization | PARTIALLY COMPLETE | `open_app` task-gated, task scope includes app hint and ID; real approval/UI flow needs device test. |
| Fresh accessibility target validation | PARTIALLY COMPLETE | Bounded root wait, strict package check, serialization, editor submit action and result verification implemented; YouTube acceptance not run. |
| Diagnostics categories and performance severity | PARTIALLY COMPLETE | Correlated incident detail UI, filters, separate performance list and copy/export actions; physical layout still needs device inspection. |
| Update history | PARTIALLY COMPLETE | Source version `3.1.3`/code `5`; startup version-change detection and bounded history implemented; signed upgrade/data retention not verified. |
| Architecture docs | COMPLETE IN SOURCE | This document set plus updated `docs/ARCHITECTURE.md`; implementation status remains explicit. |
| Phase 2 | NOT STARTED | Out of scope. |

No feature requiring physical-device evidence is marked fully complete based only on compilation.
