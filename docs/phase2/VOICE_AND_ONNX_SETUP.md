# SYNA Voice & ONNX Setup

> Last updated: 2026-12-08. Status of voice work in this implementation.

## Current status

| Item | Status |
|---|---|
| Android native TTS fallback | Existing (VoiceEngine) |
| English/Hindi locale selection for speech | Implemented (speech copy only) |
| Pronunciation dictionary (speech copy only) | Implemented |
| Wake phrase | Existing detector verifies "hey syna" / "hi syna" |
| Exact "Hey Saina" wake model | **NOT IMPLEMENTED** - needs a dedicated keyword model |
| Pluggable `TtsProvider` interface | **NOT IMPLEMENTED** |
| ONNX Runtime TTS | **NOT IMPLEMENTED** |
| Edge TTS | **NOT IMPLEMENTED** (Python `edge-tts` is not acceptable in this Kotlin project) |

## Wake phrase note

The requested phrase is **"Hey Saina"**. The current detector verifies the phrases
`hey syna` / `hi syna` using Android `SpeechRecognizer` after an energy gate. Speech recognition
spelling may vary, so exact recognition of "Saina" is **NOT GUARANTEED** and must be validated on a
real device. A dedicated wake-word model is required for exact phrase detection.

### What a dedicated wake-word model needs (for later)

- Format: ONNX or Android keyword-spotting model
- Sample rate: 16 kHz mono
- Input tensor: raw audio window (exact shape depends on the model)
- Output: score per keyword label
- Label: `hey saina`
- Import location: app-private storage (e.g. `files/wake-models/`)
- Configuration: JSON describing tensor shapes and threshold
- Validation: record positive/negative samples on device

## ONNX TTS (research summary)

- ONNX Runtime for Android exists and supports CPU execution (XNNPACK) and NNAPI on supported builds.
- Practical TTS architectures (e.g. VITS-family models) vary in size, RAM use and licensing.
- No specific model was selected here because compatibility, licensing and tensor contracts must be
  verified before integration. A pluggable interface plus an import path is the correct foundation.

### Custom voice model import (planned interface)

You would provide:

- `.onnx` model file(s)
- Tokenizer/vocabulary files
- A configuration JSON (sample rate, tensor shapes, speakers)
- Speaker metadata, if multi-speaker

The app should validate presence, tensor compatibility and runtime initialization, and fall back to
Android TTS when the model is missing or invalid.

## Edge TTS

The common `edge-tts` implementation is Python and uses an undocumented WebSocket endpoint. This
project is Kotlin-only, so Edge TTS is **not integrated**. Documented status: unsupported/experimental;
do not assume it works.

## Real-device verification

Wake word, STT, TTS pronunciation, background microphone behavior and ONNX inference are
**NOT TESTED** in this environment (no Android device available).
