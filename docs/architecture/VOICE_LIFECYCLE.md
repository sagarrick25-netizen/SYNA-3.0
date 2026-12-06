# Voice Lifecycle and Known Limits

Updated 2026-12-06.

## Ownership

- `app/src/main/java/com/syna/assistant/SynaApplication.kt` constructs one shared `VoiceEngine` for the native bridge.
- `app/src/main/java/com/syna/assistant/MainActivity.kt` is the sole lifecycle authority and calls `setHostForeground(true/false)` from resume/pause.
- `app/src/main/java/com/syna/assistant/voice/VoiceSessionGate.kt` tracks a monotonically increasing generation. Backgrounding, stop, and new sessions invalidate old callbacks.
- `app/src/main/java/com/syna/assistant/voice/VoiceEngine.kt` owns `SpeechRecognizer`, `TextToSpeech`, audio focus, and the `VoiceRequestGate`; no `AudioRecord` loop exists.
- `app/src/main/java/com/syna/assistant/voice/SpeechTextNormalizer.kt` creates a separate speech copy by stripping decorative emoji, URLs, and code blocks while retaining the displayed Markdown response.

## Explicit command pipeline

Microphone button → foreground check → `RECORD_AUDIO` check → recognition-service availability check → Android `SpeechRecognizer` → matching session callback → non-empty transcript → `onVoiceTranscript` → `WebAppBridge.sendMessage` → provider pipeline. No-speech timeout, no-match, missing permission, recognition-service failure, and empty transcript have distinct error paths; blank text is never submitted.

Transcript receives a UUID and travels through `SynaApplication`, `WebAppBridge`, `CognitiveBrain`, and `AIProviderRouter`. WebView callbacks are request-scoped. The gate stays held through TTS completion; failure, cancellation, app pause, audio-focus loss, and a TTS watchdog release it. Provider calls have a request deadline and can be cancelled by ID. Provider reply is first emitted as the original Markdown to chat, then a separate speech-normalized copy is sent to the existing TTS engine. Utterance IDs are monotonic; late completion/error callbacks are ignored. TTS acquires transient accessibility speech focus and abandons it on all terminal paths.

## Wake state machine

States are represented in `VoiceEngine`: `DISABLED`, `WAKE_LISTENING`, `WAKE_VERIFYING`, `WAKE_DETECTED`, `ACKNOWLEDGEMENT`, `COMMAND_LISTENING`, `COMMAND_PROCESSING`, `SPEAKING`, `RETURNING_TO_WAKE`, `ERROR_RECOVERY`, and `STOPPED`.

The only current valid operational path is explicit foreground command STT → provider → TTS. Wake states beyond `DISABLED` are reserved but unreachable. The previous code used RMS energy to launch a fresh SpeechRecognizer after speech began; that was not keyword detection and repeatedly released/reacquired the microphone. It has been removed. No genuine wake-word model is bundled. Therefore `Hey SYNA`, “Yes Sir”, and automatic wake-to-command transitions are **BLOCKED** pending an approved on-device keyword model and license.

## Foreground and permission rules

- No microphone capture after Activity pause, app switching, home, or session cancellation.
- No microphone-type foreground service is declared or started.
- Manual STT is only created when the host Activity is foreground and mic permission is granted.
- Speech recognition service visibility is declared through the Android manifest `<queries>` entry.
- There is no app-generated recurring activation tone. Android privacy indicators remain OS-controlled.

## Diagnostics

The voice snapshot reports permission, recognizer availability, current owner/session, model unavailable state, STT/TTS counts and latency, last error and transition timestamp. Transcript text and audio samples are not included.

## Real-device acceptance still required

Test physical microphone permission, manual STT, response TTS, background stop/resume, and silent transitions. Wake acceptance remains blocked until a suitable licensed model is selected and integrated. A wake detector should not be replaced with a continuously restarted Android SpeechRecognizer.
