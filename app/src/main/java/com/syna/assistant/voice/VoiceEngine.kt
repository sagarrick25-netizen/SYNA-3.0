package com.syna.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Handles Android Speech-to-Text (STT) and Text-to-Speech (TTS) with permission checks and lifecycle cleanup.
 * Microphone use is allowed only during an active foreground Activity session.
 * A genuine wake-word backend is not bundled; energy-triggered SpeechRecognizer
 * retries are intentionally disabled because they are not keyword detection.
 * Continuous SpeechRecognizer is NOT used for wake word detection.
 */
class VoiceEngine(
    private val context: Context,
    private val settings: SettingsStore,
    private val onTranscript: (String, String) -> Unit,
    private val onVoiceState: (String) -> Unit,
    private val diagnostics: DiagnosticsManager? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /** Invoked with the request ID and elapsed nanos from request start to first audible start. */
    @Volatile var onFirstAudio: ((String, Long) -> Unit)? = null
    private val ttsInitStartedNanos = System.nanoTime()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            mainHandler.post {
                if (activeTtsUtteranceId != null || activeSpeechStream != null) {
                    val interruptedRequestId = activeSpeechStream?.requestId?.takeIf { it.isNotBlank() }
                        ?: activeSpeechRequestId
                    clearActiveSpeechState()
                    runCatching { tts?.stop() }
                    ttsFailureCount.incrementAndGet()
                    lastVoiceError = "Speech interrupted by audio focus loss"
                    diagnostics?.recordError("TTS", lastVoiceError, "VoiceEngine.audioFocus")
                    if (interruptedRequestId.isNotBlank()) finishVoiceGate(interruptedRequestId, "audio_focus_loss")
                    commandSessionActive.set(false)
                    abandonAudioFocus()
                    transitionTo(WakeWordState.ERROR_RECOVERY, lastVoiceError)
                }
            }
        }
    }
    
    private val sessionGate = VoiceSessionGate()
    private val requestGate = VoiceRequestGate()
    private val voiceRequestStartedNanos = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val voiceTokenAllocatedNanos = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var activeSingleFirstAudibleAtMs: Long = 0L
    @Volatile private var hostForeground = false

    /**
     * Pronunciation dictionary for the SPEECH copy of assistant responses.
     * Maps frequently mispronounced technical/English vocabulary to syllable
     * respellings that Android TTS pronounces correctly.
     *
     * IMPORTANT: this is applied only to the text passed to TextToSpeech.
     * The message stored in chat/memory and rendered in the UI is never modified.
     */
    private val PRONUNCIATION_DICTIONARY = mapOf(
        "authorize" to "aw thor ize",
        "authorised" to "aw thor ized",
        "authorized" to "aw thor ized",
        "unauthorized" to "un aw thor ized",
        "authorization" to "aw thor i zay shun",
        "accessibility" to "ak ses i bil i tee",
        "accessible" to "ak ses i bul",
        "authentication" to "aw then ti kay shun",
        "authenticate" to "aw then ti kayt",
        "permission" to "per mish un",
        "permissions" to "per mish unz",
        "diagnostics" to "dy ag nos tiks",
        "diagnostic" to "dy ag nos tik",
        "application" to "ap li kay shun",
        "applications" to "ap li kay shunz",
        "configuration" to "kon fig yur ay shun",
        "configure" to "kon fig yur",
        "synchronization" to "sin kro ni zay shun",
        "synchronize" to "sin kro nyze",
        "notification" to "no ti fi kay shun",
        "notifications" to "no ti fi kay shunz",
        "microphone" to "my kro fone",
        "encryption" to "en krip shun",
        "encrypted" to "en krip tid",
        "keystore" to "key store",
        "repository" to "ri poz i tor ee",
        "dependency" to "de pen den see",
        "dependencies" to "de pen den seez",
        "implementation" to "im ple men tay shun",
        "integrate" to "in ti grayt",
        "integration" to "in ti gray shun",
        "instrumentation" to "in stru men tay shun",
        "accessibility" to "ak ses i bil i tee",
        "broadcast" to "brod kast",
        "receiver" to "ri see ver",
        "service" to "ser vis",
        "services" to "ser vi size",
        "activity" to "ak tiv i tee",
        "fragment" to "frag ment",
        "gradle" to "gray dil",
        "kotlin" to "kot lin",
        "okhttp" to "ok aych t t p",
        "coroutine" to "ko roo teen",
        "coroutines" to "ko roo teenz",
        "runtime" to "run tym",
        "compile" to "kom pyle",
        "compiler" to "kom pyle er",
        "debugging" to "dee bug ing",
        "debug" to "dee bug",
        "release" to "ri lees",
        "build" to "bild",
        "signature" to "sig na chur",
        "certificate" to "ser tif i kit",
        "fingerprint" to "fing ger print",
        "workflow" to "werk flo",
        "artifact" to "ar ti fakt",
        "apksigner" to "ap kay sy ner",
        "aapt" to "ay ay pee tee",
        "manifest" to "man i fest",
        "lifecycle" to "lyfe sy kul",
        "foreground" to "for ground",
        "background" to "bak ground",
        "overlay" to "o ver lay",
        "widget" to "wij it",
        "screenshot" to "skreen shot",
        "clipboard" to "klip bord",
        "navigation" to "nav i gay shun",
        "navigate" to "nav i gayt"
    )
    
    /** Wake states stay unreachable until a genuine keyword model is integrated. */
    private enum class WakeWordState {
        DISABLED,
        WAKE_LISTENING,
        WAKE_VERIFYING,
        WAKE_DETECTED,
        ACKNOWLEDGEMENT,
        COMMAND_LISTENING,
        COMMAND_PROCESSING,
        SPEAKING,
        RETURNING_TO_WAKE,
        ERROR_RECOVERY,
        STOPPED
    }

    /**
     * Atomically transition the voice state machine and emit a UI status event.
     * Guarantees every stage is visible for diagnostics and UI feedback.
     */
    private fun transitionTo(newState: WakeWordState, detail: String = "") {
        val previous = wakeWordState.getAndSet(newState)
        if (previous == newState) return
        lastTransitionAtMs = System.currentTimeMillis()
        diagnostics?.recordEvent(
            category = "EVENT",
            severity = "INFO",
            component = "VoiceEngine",
            eventType = "VoiceStateTransition",
            message = "$previous -> $newState${if (detail.isNotBlank()) " ($detail)" else ""}",
            outcome = newState.name
        )
        val uiState = when (newState) {
            WakeWordState.DISABLED, WakeWordState.STOPPED -> "idle"
            WakeWordState.WAKE_LISTENING, WakeWordState.WAKE_VERIFYING -> "wake_word_listening"
            WakeWordState.WAKE_DETECTED -> "wake_word_detected"
            WakeWordState.ACKNOWLEDGEMENT -> "acknowledging"
            WakeWordState.COMMAND_LISTENING -> "listening"
            WakeWordState.COMMAND_PROCESSING -> "processing"
            WakeWordState.SPEAKING -> "speaking"
            WakeWordState.RETURNING_TO_WAKE -> "idle"
            WakeWordState.ERROR_RECOVERY -> {
                val detail = lastVoiceError.trim().ifEmpty { "Voice error" }
                "error:$detail"
            }
        }
        onVoiceState(uiState)
    }

    private val wakeWordState = AtomicReference(WakeWordState.DISABLED)

    // Track if we're in a command session (after wake word confirmed)
    private val commandSessionActive = AtomicBoolean(false)
    private val ttsGeneration = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var activeTtsUtteranceId: String? = null
    // Streaming TTS state. All mutable collections are only touched on the main Handler.
    private data class SpeechStreamState(
        val token: Long,
        val requestId: String,
        val utteranceIds: LinkedHashSet<String> = linkedSetOf(),
        var finalized: Boolean = false,
        var enqueuedCount: Int = 0,
        var firstUtteranceId: String? = null,
        val startedAtMs: Long = System.currentTimeMillis(),
        var dispatchedAtMs: Long = startedAtMs,
        var firstAudibleAtMs: Long = 0L
    )
    private val speechStreamCounter = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var activeSpeechStreamToken: Long = 0L
    @Volatile private var activeSpeechRequestId: String = ""
    private var activeSpeechStream: SpeechStreamState? = null
    private val pendingUtteranceIds = linkedSetOf<String>()
    private val utteranceStartNanos = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var firstUtteranceOfSession: String? = null
    private var streamWatchdog: Runnable? = null
    private val wakeUnavailableNoticeShown = AtomicBoolean(false)

    @Volatile private var activeCommandSession: Long? = null
    @Volatile private var recognizerReady = false
    @Volatile private var sttStartedAtMs: Long = 0L
    @Volatile private var lastSttLatencyMs: Long = 0L
    @Volatile private var lastVoiceError: String = ""
    @Volatile private var lastTransitionAtMs: Long = System.currentTimeMillis()
    private val sttSuccessCount = java.util.concurrent.atomic.AtomicLong(0)
    private val sttFailureCount = java.util.concurrent.atomic.AtomicLong(0)
    private val emptyTranscriptCount = java.util.concurrent.atomic.AtomicLong(0)
    private val ttsSuccessCount = java.util.concurrent.atomic.AtomicLong(0)
    private val ttsFailureCount = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var ttsStartedAtMs: Long = 0L
    @Volatile private var lastTtsLatencyMs: Long = 0L

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                val initMs = ((System.nanoTime() - ttsInitStartedNanos).coerceAtLeast(0L)) / 1_000_000L
                diagnostics?.recordEvent(
                    category = "PERFORMANCE",
                    severity = "INFO",
                    component = "VoiceEngine",
                    eventType = "TTSInitialized",
                    message = "Text-to-speech engine initialized",
                    metadata = org.json.JSONObject().put("ttsInitMs", initMs).toString(),
                    outcome = "success"
                )
                tts?.language = Locale.forLanguageTag(settings.voiceLanguage)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId == null) return
                        mainHandler.post { reportFirstUtteranceStartOnMain(utteranceId) }
                    }
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == null) return
                        mainHandler.post { handleUtteranceDoneOnMain(utteranceId) }
                    }
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == null) return
                        mainHandler.post { handleUtteranceErrorOnMain(utteranceId) }
                    }
                })
            } else {
                ttsFailureCount.incrementAndGet()
                diagnostics?.recordError(
                    type = "TTS",
                    message = "TextToSpeech initialization failed (status=$status)",
                    source = "VoiceEngine.init"
                )
            }
        }
    }

    fun hasActiveSpeechStream(): Boolean = activeSpeechStream != null

    fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isHostForeground(): Boolean = hostForeground

    fun getDiagnosticsSnapshot(): org.json.JSONObject = org.json.JSONObject().apply {
        put("microphonePermission", if (hasMicPermission()) "PASS" else "FAIL")
        put("microphoneSessionState", when {
            activeCommandSession == null -> "STOPPED"
            recognizerReady -> "ACTIVE"
            else -> "STARTING"
        })
        put("audioSessionOwner", if (activeCommandSession != null) "SpeechRecognizer" else "NONE")
        put("audioRecordInitialization", "NOT_USED")
        put("audioRecordRecordingState", "NOT_USED")
        put("wakeWordModelLoaded", false)
        put("wakeWordDetectorState", "UNAVAILABLE_NO_MODEL")
        put("wakeDetectionCount", 0)
        put("lastSuccessfulWakeEvent", org.json.JSONObject.NULL)
        put("wakeVerificationFailures", "NOT_APPLICABLE_NO_MODEL")
        put("duplicateDetectionPreventionCount", "NOT_APPLICABLE_NO_MODEL")
        put("sttInitialization", if (SpeechRecognizer.isRecognitionAvailable(context)) "AVAILABLE" else "UNAVAILABLE")
        put("sttSuccessCount", sttSuccessCount.get())
        put("sttFailureCount", sttFailureCount.get())
        put("emptyTranscriptCount", emptyTranscriptCount.get())
        put("sttLatencyMs", lastSttLatencyMs)
        put("ttsInitialization", if (ttsReady) "READY" else "NOT_READY")
        put("ttsSuccessCount", ttsSuccessCount.get())
        put("ttsFailureCount", ttsFailureCount.get())
        put("ttsLatencyMs", lastTtsLatencyMs)
        put("lastVoiceError", lastVoiceError)
        put("lastState", wakeWordState.get().name)
        put("lastTransitionAt", lastTransitionAtMs)
        put("foreground", hostForeground)
    }

    fun startListening() {
        mainHandler.post {
            if (commandSessionActive.get()) {
                val gateOwner = requestGate.activeId()
                val speechActive = activeSpeechStream != null || activeTtsUtteranceId != null
                if (gateOwner == null && !speechActive && activeCommandSession == null) {
                    commandSessionActive.set(false)
                    diagnostics?.recordEvent(
                        "EVENT", "WARNING", "VoiceEngine", "VoiceStaleProcessingRecovered",
                        "Cleared a stale voice processing flag with no active request", outcome = "recovered"
                    )
                } else {
                    onVoiceState("error:Your previous voice request is still processing")
                    return@post
                }
            }
            val lingeringGate = requestGate.activeId()
            if (lingeringGate != null && activeSpeechStream == null && activeTtsUtteranceId == null &&
                activeCommandSession == null) {
                finishVoiceGate(lingeringGate, "stale_gate_recovered")
                commandSessionActive.set(false)
                diagnostics?.recordEvent(
                    "EVENT", "WARNING", "VoiceEngine", "VoiceStaleGateRecovered",
                    "Released an orphaned voice request gate before starting a new turn", outcome = "recovered"
                )
            }
            if (!hostForeground) {
                diagnostics?.recordError("VoiceRecognition", "Command listening refused while SYNA is not foreground", "VoiceEngine.startListening")
                return@post
            }
            if (!hasMicPermission()) {
                lastVoiceError = "Microphone permission denied"
                diagnostics?.recordError("MicrophonePermission", lastVoiceError, "VoiceEngine.startListening")
                onVoiceState("error:Microphone permission denied. Please allow RECORD_AUDIO in Android Settings.")
                return@post
            }
            val sessionId = sessionGate.begin() ?: return@post
            activeCommandSession = sessionId
            recognizerReady = false
            commandSessionActive.set(true)
            sttStartedAtMs = System.currentTimeMillis()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                sessionGate.cancel()
                activeCommandSession = null
                commandSessionActive.set(false)
                lastVoiceError = "Speech recognition service unavailable"
                sttFailureCount.incrementAndGet()
                diagnostics?.recordError("VoiceRecognition", lastVoiceError, "VoiceEngine.startListening")
                onVoiceState("error:Speech recognition unavailable on this device")
                return@post
            }
            tts?.stop()
            clearActiveSpeechState()
            runCatching { recognizer?.cancel() }
            recognizer?.destroy()
            val createdRecognizer = try {
                SpeechRecognizer.createSpeechRecognizer(context)
            } catch (e: Exception) {
                sessionGate.cancel()
                activeCommandSession = null
                commandSessionActive.set(false)
                sttFailureCount.incrementAndGet()
                lastVoiceError = e.message ?: e.javaClass.simpleName
                diagnostics?.recordThrowable("VoiceRecognition", e, "VoiceEngine.createSpeechRecognizer")
                onVoiceState("error:Speech recognition service could not initialize")
                return@post
            }
            recognizer = createdRecognizer.apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (sessionGate.isCurrent(sessionId)) {
                            recognizerReady = true
                            transitionTo(WakeWordState.COMMAND_LISTENING, "SpeechRecognizer ready")
                        }
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        if (sessionGate.isCurrent(sessionId)) {
                            recognizerReady = false
                            transitionTo(WakeWordState.COMMAND_PROCESSING, "SpeechRecognizer ended capture")
                        }
                    }
                    override fun onError(error: Int) {
                        if (!sessionGate.isCurrent(sessionId)) return
                        val msg = mapError(error)
                        val kind = when (error) {
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech recognition timed out without speech"
                            SpeechRecognizer.ERROR_NO_MATCH -> "Speech was heard but no transcript matched"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Speech recognition permission denied"
                            else -> msg
                        }
                        diagnostics?.recordError("VoiceRecognition", kind, "VoiceEngine.onError", details = "errorCode=$error")
                        lastVoiceError = kind
                        lastSttLatencyMs = System.currentTimeMillis() - sttStartedAtMs
                        sttFailureCount.incrementAndGet()
                        sessionGate.cancel()
                        releaseRecognizer(sessionId)
                        activeCommandSession = null
                        recognizerReady = false
                        transitionTo(WakeWordState.ERROR_RECOVERY, "STT error: $msg")
                        transitionTo(WakeWordState.DISABLED, "STT session ended")
                        commandSessionActive.set(false)
                        onVoiceState("error:${if (msg.isNotEmpty()) msg else kind}")
                    }
                    override fun onResults(results: Bundle?) {
                        if (!sessionGate.isCurrent(sessionId)) return
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull().orEmpty().trim()
                        sessionGate.cancel()
                        releaseRecognizer(sessionId)
                        activeCommandSession = null
                        recognizerReady = false
                        if (text.isNotEmpty()) {
                            lastSttLatencyMs = System.currentTimeMillis() - sttStartedAtMs
                            sttSuccessCount.incrementAndGet()
                            diagnostics?.recordEvent("EVENT", "INFO", "VoiceEngine", "STTCompleted", "Speech transcript received",
                                metadata = "{\"latencyMs\":${System.currentTimeMillis() - sttStartedAtMs}}", outcome = "success")
                            transitionTo(WakeWordState.COMMAND_PROCESSING, "STT transcript received")
                            val requestId = java.util.UUID.randomUUID().toString()
                            if (!requestGate.begin(requestId)) {
                                commandSessionActive.set(false)
                                diagnostics?.recordEvent(
                                    "ERROR", "WARNING", "VoiceEngine", "VoiceRequestGateRejected",
                                    "New transcript was rejected because another voice request owns the gate",
                                    outcome = "rejected"
                                )
                                onVoiceState("error:Another voice request is already processing")
                                return
                            }
                            beginVoiceRequestTiming(requestId)
                            onTranscript(text, requestId)
                        } else {
                            emptyTranscriptCount.incrementAndGet()
                            sttFailureCount.incrementAndGet()
                            lastVoiceError = "Empty speech-to-text transcription"
                            // Empty transcription — surface it instead of silently dropping
                            diagnostics?.recordError(
                                type = "VoiceRecognition",
                                message = "Empty speech-to-text transcription",
                                source = "VoiceEngine.onResults"
                            )
                            commandSessionActive.set(false)
                            transitionTo(WakeWordState.ERROR_RECOVERY, "empty transcript")
                            transitionTo(WakeWordState.DISABLED)
                            onVoiceState("error:Speech recognition returned an empty transcript")
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLanguage)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, settings.voiceLanguage)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            try {
                recognizer?.startListening(intent)
            } catch (e: Exception) {
                sessionGate.cancel()
                activeCommandSession = null
                commandSessionActive.set(false)
                sttFailureCount.incrementAndGet()
                lastVoiceError = e.message ?: e.javaClass.simpleName
                diagnostics?.recordThrowable("VoiceRecognition", e, "VoiceEngine.startListening")
                runCatching { recognizer?.destroy() }
                recognizer = null
                onVoiceState("error:Speech recognition could not start: ${e.message ?: "unknown error"}")
            }
        }
    }

    fun stopListening() {
        sessionGate.cancel()
        activeCommandSession = null
        recognizerReady = false
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            commandSessionActive.set(false)
            transitionTo(WakeWordState.STOPPED, "manual stop")
        }
    }

    fun onCommandPipelineFailure(reason: String, requestId: String = "") {
        if (requestId.isNotBlank() && !requestGate.isCurrent(requestId)) return
        val target = requestId.ifBlank { requestGate.activeId().orEmpty() }
        if (target.isNotBlank()) finishVoiceGate(target, "command_pipeline_failed")
        commandSessionActive.set(false)
        activeCommandSession = null
        recognizerReady = false
        lastVoiceError = reason
        diagnostics?.recordEvent(
            "ERROR", "ERROR", "VoiceEngine", "CommandPipelineFailed",
            "Voice command pipeline failed", outcome = "failed"
        )
        mainHandler.post {
            if (requestGate.activeId() != null) return@post
            if (target.isBlank() || activeSpeechRequestId == target) {
                clearActiveSpeechState()
                runCatching { tts?.stop() }
                abandonAudioFocus()
            }
            if (activeSpeechStream != null || activeTtsUtteranceId != null || activeSpeechRequestId.isNotBlank()) return@post
            // The pipeline failure is already shown as one onBrainError bubble by the
            // bridge; emit only the idle state here so the user never sees a duplicate error.
            transitionTo(WakeWordState.DISABLED, "command pipeline failed")
        }
    }

    /**
     * Releases a voice request that completed without starting TTS (for example
     * Private Mode, which never speaks vault content aloud). The guard stays in place
     * for requests that really are still processing.
     */
    fun releaseVoiceRequest(requestId: String) {
        if (requestId.isBlank() || !finishVoiceGate(requestId, "completed_without_speech")) return
        commandSessionActive.set(false)
        mainHandler.post {
            if (requestGate.activeId() != null) return@post
            if (activeSpeechStream != null || activeTtsUtteranceId != null) return@post
            transitionTo(WakeWordState.DISABLED, "request completed without speech")
        }
    }

    fun cancelRequest(requestId: String) {
        if (requestId.isBlank()) return
        val gateCurrent = requestGate.isCurrent(requestId)
        val streamCancelled = activeSpeechRequestId == requestId ||
            activeSpeechStream?.requestId == requestId
        if (!gateCurrent && !streamCancelled) return
        if (gateCurrent) finishVoiceGate(requestId, "cancelled")
        val newerRequestOwnsGate = requestGate.activeId()?.let { it != requestId } == true
        if (!newerRequestOwnsGate) commandSessionActive.set(false)
        lastVoiceError = if (streamCancelled) "Streaming speech cancelled" else "Voice request cancelled"
        diagnostics?.recordEvent("EVENT", "WARNING", "VoiceEngine",
            if (streamCancelled) "TTSStreamCancelled" else "VoiceRequestCancelled", lastVoiceError,
            sessionId = requestId, correlationId = requestId, outcome = "cancelled")
        mainHandler.post {
            val streamMatches = activeSpeechRequestId == requestId ||
                activeSpeechStream?.requestId == requestId
            if (streamMatches) {
                clearActiveSpeechState()
                runCatching { tts?.stop() }
                abandonAudioFocus()
            }
            if (newerRequestOwnsGate || requestGate.activeId() != null) return@post
            // Cancellation is not an error: return to idle without adding an error bubble.
            transitionTo(WakeWordState.DISABLED, "request cancelled")
        }
    }

    fun onRequestPipelineFinished(requestId: String) {
        if (requestGate.isCurrent(requestId) && !settings.autoSpeak) {
            finishVoiceGate(requestId, "speech_output_disabled")
            commandSessionActive.set(false)
            mainHandler.post {
                if (requestGate.activeId() == null && activeSpeechStream == null && activeTtsUtteranceId == null) {
                    transitionTo(WakeWordState.DISABLED, "speech output disabled")
                }
            }
        }
    }

    private fun releaseRecognizer(sessionId: Long) {
        if (activeCommandSession != sessionId) return
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    /** Sole Activity owner sets this on resume/pause; pause invalidates callbacks immediately. */
    fun setHostForeground(foreground: Boolean) {
        hostForeground = foreground
        sessionGate.setForeground(foreground)
        if (!foreground) {
            activeCommandSession = null
                recognizerReady = false
            mainHandler.post {
                runCatching { recognizer?.cancel() }
                runCatching { recognizer?.destroy() }
                recognizer = null
                commandSessionActive.set(false)
                clearActiveSpeechState()
                finishVoiceGate("", "foreground_lost")
                runCatching { tts?.stop() }
                abandonAudioFocus()
                transitionTo(WakeWordState.STOPPED, "Activity left foreground")
            }
        }
    }

    fun speak(text: String, requestId: String = "") {
        if (requestId.isNotBlank() && !requestGate.isCurrent(requestId)) return
        if (!hostForeground) {
            if (requestId.isNotBlank()) finishVoiceGate(requestId, "foreground_lost")
            return
        }
        if (!settings.autoSpeak || text.isBlank()) {
            // Voice output disabled — response is already in chat; ensure the request
            // gate is released even if commandSessionActive was already false.
            if (requestId.isNotBlank()) finishVoiceGate(requestId, "speech_disabled_or_empty")
            if (commandSessionActive.getAndSet(false)) {
                mainHandler.postDelayed({
                    transitionTo(WakeWordState.DISABLED, "autoSpeak disabled")
                }, 500)
            }
            return
        }
        mainHandler.post {
            if (!hostForeground || (requestId.isNotBlank() && !requestGate.isCurrent(requestId))) return@post
            if (ttsReady) {
                try {
                    val previousRequestId = activeSpeechStream?.requestId ?: activeSpeechRequestId
                    val replacingActiveSpeech = activeTtsUtteranceId != null || activeSpeechStream != null
                    clearActiveSpeechState()
                    if (previousRequestId.isNotBlank() && previousRequestId != requestId) {
                        finishVoiceGate(previousRequestId, "speech_replaced")
                    }
                    activeSpeechRequestId = requestId
                    if (replacingActiveSpeech) runCatching { tts?.stop() }
                    if (!requestAudioFocus()) {
                        ttsFailureCount.incrementAndGet()
                        lastVoiceError = "Audio focus unavailable for speech"
                        diagnostics?.recordError("TTS", lastVoiceError, "VoiceEngine.audioFocus")
                        finishVoiceGate(requestId, "audio_focus_unavailable")
                        activeSpeechRequestId = ""
                        commandSessionActive.set(false)
                        transitionTo(WakeWordState.ERROR_RECOVERY, lastVoiceError)
                        return@post
                    }
                    transitionTo(WakeWordState.SPEAKING, "speaking AI response")
                    val speechLocale = resolveSpeechLocale(text)
                    tts?.language = speechLocale
                    val speechText = prepareSpeechText(text)
                    if (speechText.isNotBlank()) {
                        commandSessionActive.set(true)
                        val utteranceId = "syna_tts_${ttsGeneration.incrementAndGet()}"
                        activeTtsUtteranceId = utteranceId
                        pendingUtteranceIds.add(utteranceId)
                        utteranceStartNanos[utteranceId] = System.nanoTime()
                        firstUtteranceOfSession = utteranceId
                        ttsStartedAtMs = System.currentTimeMillis()
                        recordTtsDispatchedOnMain(requestId)
                        mainHandler.postDelayed({
                            if (activeTtsUtteranceId == utteranceId) {
                                clearActiveSpeechState()
                                runCatching { tts?.stop() }
                                ttsFailureCount.incrementAndGet()
                                lastVoiceError = "Text-to-speech playback timed out"
                                diagnostics?.recordError("TTS", lastVoiceError, "VoiceEngine.watchdog",
                                    sessionId = requestId, correlationId = requestId)
                                commandSessionActive.set(false)
                                finishVoiceGate(requestId, "playback_timeout")
                                abandonAudioFocus()
                                transitionTo(WakeWordState.ERROR_RECOVERY, lastVoiceError)
                            }
                        }, 180_000L)
                        val result = tts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                        if (result != TextToSpeech.SUCCESS) {
                            activeTtsUtteranceId = null
                            pendingUtteranceIds.remove(utteranceId)
                            utteranceStartNanos.remove(utteranceId)
                            if (firstUtteranceOfSession == utteranceId) firstUtteranceOfSession = null
                            activeSpeechRequestId = ""
                            activeSingleFirstAudibleAtMs = 0L
                            ttsFailureCount.incrementAndGet()
                            lastTtsLatencyMs = System.currentTimeMillis() - ttsStartedAtMs
                            lastVoiceError = "Text-to-speech request rejected"
                            diagnostics?.recordError("TTS", lastVoiceError, "VoiceEngine.speak")
                            commandSessionActive.set(false)
                            finishVoiceGate(requestId, "tts_rejected")
                            abandonAudioFocus()
                            transitionTo(WakeWordState.ERROR_RECOVERY, lastVoiceError)
                        }
                    } else {
                        diagnostics?.recordError(
                            type = "TTS",
                            message = "Normalized speech text was empty; original preserved in chat",
                            source = "VoiceEngine.speak"
                        )
                        finishVoiceGate(requestId, "empty_tts_text")
                        activeSpeechRequestId = ""
                        commandSessionActive.set(false)
                        transitionTo(WakeWordState.DISABLED, "empty TTS text")
                    }
                } catch (e: Exception) {
                    diagnostics?.recordThrowable("TTS", e, "VoiceEngine.speak")
                    clearActiveSpeechState()
                    // TTS failure must never crash the app — response is already shown in chat
                    commandSessionActive.set(false)
                    finishVoiceGate(requestId, "tts_exception")
                    abandonAudioFocus()
                    transitionTo(WakeWordState.ERROR_RECOVERY, "TTS exception")
                }
            } else {
                // TTS not ready — chat still shows the response, do not crash
                ttsFailureCount.incrementAndGet()
                diagnostics?.recordError(
                    type = "TTS",
                    message = "TextToSpeech not ready; response shown in chat without speech",
                    source = "VoiceEngine.speak"
                )
                commandSessionActive.set(false)
                finishVoiceGate(requestId, "tts_not_ready")
                abandonAudioFocus()
                transitionTo(WakeWordState.ERROR_RECOVERY, "TTS not ready")
            }
        }
    }

    /** Allocates a stream identity for incremental sentence/chunk speech. */
    fun newSpeechStreamToken(requestId: String = ""): Long {
        val token = speechStreamCounter.incrementAndGet()
        val started = if (requestId.isNotBlank()) voiceRequestStartedNanos[requestId] else null
        if (started != null) {
            val now = System.nanoTime()
            voiceTokenAllocatedNanos[requestId] = now
            diagnostics?.recordEvent(
                category = "PERFORMANCE", severity = "INFO", component = "VoiceEngine",
                eventType = "VoiceSpeechTokenAllocated",
                message = "Streaming speech token allocated",
                metadata = org.json.JSONObject()
                    .put("tokenLatencyMs", ((now - started).coerceAtLeast(0L)) / 1_000_000L)
                    .toString(),
                sessionId = requestId, correlationId = requestId, outcome = "allocated"
            )
        }
        return token
    }

    /**
     * Starts speaking the first chunk of a streamed response using QUEUE_FLUSH.
     * Returns false when speech output is disabled, not foreground, or another
     * voice request owns the active gate. Subsequent chunks use [appendSpeechStreamChunk].
     */
    fun beginSpeechStream(token: Long, requestId: String, firstChunk: String): Boolean {
        if (token <= 0L || firstChunk.isBlank()) return false
        if (!canStreamFor(requestId)) return false
        if (!hostForeground) {
            if (requestId.isNotBlank() && requestGate.isCurrent(requestId)) {
                finishVoiceGate(requestId, "foreground_lost")
            }
            return false
        }
        if (!settings.autoSpeak) {
            if (requestId.isNotBlank() && requestGate.isCurrent(requestId)) {
                finishVoiceGate(requestId, "speech_disabled")
            }
            if (commandSessionActive.getAndSet(false)) {
                mainHandler.postDelayed({
                    transitionTo(WakeWordState.DISABLED, "autoSpeak disabled")
                }, 500)
            }
            return false
        }
        mainHandler.post {
            if (!hostForeground) {
                finishVoiceGate(requestId, "foreground_lost")
                return@post
            }
            // A stale main-thread callback must never start playback after its
            // request was cancelled, completed, failed, or superseded.
            if (requestId.isNotBlank() && !requestGate.isCurrent(requestId)) return@post
            val previousRequestId = activeSpeechStream?.requestId ?: activeSpeechRequestId
            val replacingActiveSpeech = activeTtsUtteranceId != null || activeSpeechStream != null
            clearActiveSpeechState()
            if (previousRequestId.isNotBlank() && previousRequestId != requestId) {
                finishVoiceGate(previousRequestId, "speech_replaced")
            }
            if (replacingActiveSpeech) runCatching { tts?.stop() }
            val stream = SpeechStreamState(token = token, requestId = requestId)
            activeSpeechStream = stream
            activeSpeechStreamToken = token
            activeSpeechRequestId = requestId
            recordTtsDispatchedOnMain(requestId)
            enqueueStreamChunkOnMain(stream, firstChunk, isFinal = false)
        }
        return true
    }

    /** Appends a complete, ordered speech chunk using QUEUE_ADD. */
    fun appendSpeechStreamChunk(token: Long, chunk: String) {
        if (token <= 0L || chunk.isBlank()) return
        mainHandler.post {
            val stream = activeSpeechStream ?: return@post
            if (stream.token != token) return@post
            enqueueStreamChunkOnMain(stream, chunk, isFinal = false)
        }
    }

    /** Marks the stream complete, optionally enqueuing the remaining tail as the final chunk. */
    fun finishSpeechStream(token: Long, finalTail: String = "") {
        mainHandler.post {
            val stream = activeSpeechStream ?: return@post
            if (stream.token != token) return@post
            if (finalTail.isNotBlank()) {
                enqueueStreamChunkOnMain(stream, finalTail, isFinal = true)
            } else {
                stream.finalized = true
                maybeCompleteStreamOnMain(stream)
            }
        }
    }

    /** Drops queued speech for a replaced/reset stream without finishing its request gate. */
    fun resetSpeechStream(token: Long) {
        mainHandler.post {
            val stream = activeSpeechStream ?: return@post
            if (stream.token != token) return@post
            clearActiveSpeechState()
            runCatching { tts?.stop() }
            abandonAudioFocus()
            if (commandSessionActive.get()) {
                transitionTo(WakeWordState.COMMAND_PROCESSING, "speech reset for replacement response")
            }
        }
    }

    /** Stops an active speech stream after a failed/cancelled response without raising an error bubble. */
    fun abortSpeechStream(token: Long) {
        mainHandler.post {
            val stream = activeSpeechStream ?: return@post
            if (stream.token != token) return@post
            clearActiveSpeechState()
            runCatching { tts?.stop() }
            abandonAudioFocus()
            if (stream.requestId.isNotBlank()) {
                finishVoiceGate(stream.requestId, "speech_aborted")
            }
            finishStaleOrIdleState()
        }
    }

    /**
     * Returns to idle after terminal cleanup only when no newer request owns the
     * gate or speech engine. Prevents stale callbacks from clobbering a newer turn.
     */
    private fun finishStaleOrIdleState() {
        if (requestGate.activeId() != null) return
        if (activeSpeechStream != null || activeTtsUtteranceId != null || activeSpeechRequestId.isNotBlank()) return
        if (commandSessionActive.getAndSet(false)) {
            transitionTo(WakeWordState.DISABLED, "speech aborted")
        }
    }

    private fun canStreamFor(requestId: String): Boolean {
        if (requestId.isBlank()) return true
        val activeGate = requestGate.activeId() ?: return true
        return activeGate == requestId && requestGate.isCurrent(requestId)
    }

    private fun enqueueStreamChunkOnMain(stream: SpeechStreamState, chunk: String, isFinal: Boolean) {
        if (activeSpeechStream !== stream) return
        if (stream.requestId.isNotBlank() && !requestGate.isCurrent(stream.requestId)) {
            failSpeechStreamOnMain(stream, "Streaming speech invalidated by a newer request", "VoiceEngine.streamGate", "Speech request superseded")
            return
        }
        if (!hostForeground) {
            failSpeechStreamOnMain(stream, "Text-to-speech playback interrupted", "VoiceEngine.streamForeground", "Speech interrupted by leaving foreground")
            return
        }
        if (!ttsReady) {
            failSpeechStreamOnMain(stream, "TextToSpeech not ready; response shown in chat without speech", "VoiceEngine.stream", "TTS not ready")
            return
        }
        try {
            if (!ensureAudioFocusForStream(stream)) return
            val speechText = prepareSpeechText(chunk)
            if (speechText.isBlank()) {
                if (isFinal) {
                    stream.finalized = true
                    maybeCompleteStreamOnMain(stream)
                }
                return
            }
            if (stream.enqueuedCount == 0) {
                transitionTo(WakeWordState.SPEAKING, "speaking streamed AI response")
                tts?.language = resolveSpeechLocale(chunk)
            }
            commandSessionActive.set(true)
            val utteranceId = "syna_tts_${ttsGeneration.incrementAndGet()}"
            if (stream.firstUtteranceId == null) {
                stream.firstUtteranceId = utteranceId
                firstUtteranceOfSession = utteranceId
            }
            stream.utteranceIds.add(utteranceId)
            pendingUtteranceIds.add(utteranceId)
            activeTtsUtteranceId = utteranceId
            utteranceStartNanos[utteranceId] = System.nanoTime()
            ttsStartedAtMs = System.currentTimeMillis()
            val mode = if (stream.enqueuedCount == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = tts?.speak(speechText, mode, null, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                stream.utteranceIds.remove(utteranceId)
                pendingUtteranceIds.remove(utteranceId)
                utteranceStartNanos.remove(utteranceId)
                if (stream.utteranceIds.isEmpty()) activeTtsUtteranceId = null
                failSpeechStreamOnMain(stream, "Text-to-speech request rejected", "VoiceEngine.speakChunk", "TTS rejected")
                return
            }
            stream.enqueuedCount += 1
            if (isFinal) stream.finalized = true
            scheduleStreamWatchdog(stream)
            if (isFinal) maybeCompleteStreamOnMain(stream)
        } catch (e: Exception) {
            diagnostics?.recordThrowable("TTS", e, "VoiceEngine.speakChunk")
            failSpeechStreamOnMain(stream, "Text-to-speech failed", "VoiceEngine.speakChunk", "TTS exception")
        }
    }

    private fun ensureAudioFocusForStream(stream: SpeechStreamState): Boolean {
        if (audioFocusRequest != null) return true
        if (requestAudioFocus()) return true
        ttsFailureCount.incrementAndGet()
        failSpeechStreamOnMain(stream, "Audio focus unavailable for speech", "VoiceEngine.audioFocus", "Audio focus unavailable")
        return false
    }

    private fun failSpeechStreamOnMain(stream: SpeechStreamState, message: String, source: String, stateDetail: String) {
        if (activeSpeechStream !== stream) return
        clearActiveSpeechState()
        runCatching { tts?.stop() }
        ttsFailureCount.incrementAndGet()
        lastTtsLatencyMs = System.currentTimeMillis() - stream.startedAtMs
        lastVoiceError = message
        diagnostics?.recordError("TTS", message, source,
            sessionId = stream.requestId, correlationId = stream.requestId)
        commandSessionActive.set(false)
        if (stream.requestId.isNotBlank()) finishVoiceGate(stream.requestId, "stream_playback_failed")
        abandonAudioFocus()
        transitionTo(WakeWordState.ERROR_RECOVERY, stateDetail)
    }

    private fun scheduleStreamWatchdog(stream: SpeechStreamState) {
        streamWatchdog?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            if (activeSpeechStream?.token != stream.token) return@Runnable
            failSpeechStreamOnMain(stream, "Text-to-speech playback timed out", "VoiceEngine.watchdog", "Speech playback timed out")
        }
        streamWatchdog = runnable
        mainHandler.postDelayed(runnable, 180_000L)
    }

    private fun maybeCompleteStreamOnMain(stream: SpeechStreamState) {
        if (activeSpeechStream !== stream) return
        if (!stream.finalized || stream.utteranceIds.isNotEmpty()) return
        val completedAtMs = System.currentTimeMillis()
        val playbackMs = if (stream.firstAudibleAtMs > 0L) {
            (completedAtMs - stream.firstAudibleAtMs).coerceAtLeast(0L)
        } else lastTtsLatencyMs
        clearActiveSpeechState()
        ttsSuccessCount.incrementAndGet()
        lastTtsLatencyMs = completedAtMs - stream.startedAtMs
        diagnostics?.recordEvent("EVENT", "INFO", "VoiceEngine", "TTSCompleted", "Speech playback completed",
            metadata = org.json.JSONObject()
                .put("latencyMs", lastTtsLatencyMs)
                .put("playbackMs", playbackMs)
                .put("utterances", stream.enqueuedCount)
                .put("streamed", true).toString(),
            sessionId = stream.requestId, correlationId = stream.requestId, outcome = "success")
        if (commandSessionActive.getAndSet(false)) {
            transitionTo(WakeWordState.RETURNING_TO_WAKE)
            transitionTo(WakeWordState.DISABLED)
        }
        if (stream.requestId.isNotBlank()) finishVoiceGate(stream.requestId, "stream_playback_completed")
        abandonAudioFocus()
    }

    private fun handleUtteranceDoneOnMain(utteranceId: String) {
        val stream = activeSpeechStream
        if (stream != null && utteranceId in stream.utteranceIds) {
            stream.utteranceIds.remove(utteranceId)
            pendingUtteranceIds.remove(utteranceId)
            utteranceStartNanos.remove(utteranceId)
            activeTtsUtteranceId = stream.utteranceIds.lastOrNull()
            maybeCompleteStreamOnMain(stream)
            return
        }
        if (stream != null) return
        if (utteranceId != activeTtsUtteranceId || utteranceId !in pendingUtteranceIds) return
        val requestId = activeSpeechRequestId
        val firstAudibleAtMs = activeSingleFirstAudibleAtMs
        pendingUtteranceIds.remove(utteranceId)
        utteranceStartNanos.remove(utteranceId)
        if (firstUtteranceOfSession == utteranceId) firstUtteranceOfSession = null
        activeTtsUtteranceId = null
        activeSingleFirstAudibleAtMs = 0L
        activeSpeechRequestId = ""
        val completedAtMs = System.currentTimeMillis()
        val playbackMs = if (firstAudibleAtMs > 0L) {
            (completedAtMs - firstAudibleAtMs).coerceAtLeast(0L)
        } else (completedAtMs - ttsStartedAtMs).coerceAtLeast(0L)
        ttsSuccessCount.incrementAndGet()
        lastTtsLatencyMs = completedAtMs - ttsStartedAtMs
        diagnostics?.recordEvent("EVENT", "INFO", "VoiceEngine", "TTSCompleted", "Speech playback completed",
            metadata = org.json.JSONObject()
                .put("latencyMs", lastTtsLatencyMs)
                .put("playbackMs", playbackMs)
                .put("streamed", false).toString(),
            sessionId = requestId, correlationId = requestId, outcome = "success")
        if (commandSessionActive.getAndSet(false)) {
            transitionTo(WakeWordState.RETURNING_TO_WAKE)
            transitionTo(WakeWordState.DISABLED)
        }
        if (requestId.isNotBlank()) finishVoiceGate(requestId, "playback_completed")
        abandonAudioFocus()
    }

    private fun handleUtteranceErrorOnMain(utteranceId: String) {
        val stream = activeSpeechStream
        if (stream != null && utteranceId in stream.utteranceIds) {
            failSpeechStreamOnMain(stream, "Text-to-speech playback failed", "VoiceEngine.onUtteranceError", "Text-to-speech playback failed")
            return
        }
        if (stream != null) return
        if (utteranceId != activeTtsUtteranceId || utteranceId !in pendingUtteranceIds) return
        val requestId = activeSpeechRequestId
        pendingUtteranceIds.remove(utteranceId)
        utteranceStartNanos.remove(utteranceId)
        if (firstUtteranceOfSession == utteranceId) firstUtteranceOfSession = null
        activeTtsUtteranceId = null
        activeSpeechRequestId = ""
        activeSingleFirstAudibleAtMs = 0L
        ttsFailureCount.incrementAndGet()
        lastTtsLatencyMs = System.currentTimeMillis() - ttsStartedAtMs
        lastVoiceError = "Text-to-speech playback failed"
        diagnostics?.recordError("TTS", lastVoiceError, "VoiceEngine.onUtteranceError")
        commandSessionActive.set(false)
        if (requestId.isNotBlank()) finishVoiceGate(requestId, "playback_failed")
        abandonAudioFocus()
        transitionTo(WakeWordState.ERROR_RECOVERY, lastVoiceError)
    }

    private fun reportFirstUtteranceStartOnMain(utteranceId: String) {
        val startedNanos = utteranceStartNanos[utteranceId] ?: return
        if (firstUtteranceOfSession != utteranceId) return
        val nowNanos = System.nanoTime()
        val elapsedMs = ((nowNanos - startedNanos).coerceAtLeast(0L)) / 1_000_000L
        val nowMs = System.currentTimeMillis()
        val activeStream = activeSpeechStream
        if (activeStream != null) {
            activeStream.firstAudibleAtMs = nowMs
        } else {
            activeSingleFirstAudibleAtMs = nowMs
        }
        val requestId = activeStream?.requestId ?: activeSpeechRequestId
        val requestStartedNanos = if (requestId.isNotBlank()) voiceRequestStartedNanos[requestId] else null
        val metadata = org.json.JSONObject()
            .put("ttsFirstAudibleMs", elapsedMs)
            .put("streamed", activeStream != null)
        if (requestStartedNanos != null) {
            metadata.put("requestToFirstAudibleMs", ((nowNanos - requestStartedNanos).coerceAtLeast(0L)) / 1_000_000L)
        }
        // onStart is the closest Android TTS callback available for audible onset;
        // it measures speak dispatch to first synthesis/playback start.
        if (requestId.isNotBlank() && requestStartedNanos != null) {
            runCatching { onFirstAudio?.invoke(requestId, (nowNanos - requestStartedNanos).coerceAtLeast(0L)) }
        }
        diagnostics?.recordEvent(
            category = "PERFORMANCE",
            severity = "INFO",
            component = "VoiceEngine",
            eventType = "TTSPlaybackStarted",
            message = "First speech utterance started after monotonic speech dispatch",
            metadata = metadata.toString(),
            sessionId = requestId, correlationId = requestId, outcome = "started"
        )
    }

    private fun clearActiveSpeechState() {
        streamWatchdog?.let { mainHandler.removeCallbacks(it) }
        streamWatchdog = null
        activeSpeechStream = null
        activeSpeechStreamToken = 0L
        activeSpeechRequestId = ""
        activeSingleFirstAudibleAtMs = 0L
        pendingUtteranceIds.clear()
        activeTtsUtteranceId = null
        utteranceStartNanos.clear()
        firstUtteranceOfSession = null
    }

    /** Records the fixed voice request lifecycle timing/state without any user content. */
    private fun beginVoiceRequestTiming(requestId: String) {
        if (requestId.isBlank()) return
        voiceRequestStartedNanos[requestId] = System.nanoTime()
        diagnostics?.recordEvent(
            category = "EVENT", severity = "INFO", component = "VoiceEngine",
            eventType = "VoiceRequestStarted",
            message = "Voice request lifecycle started",
            sessionId = requestId, correlationId = requestId, outcome = "started"
        )
    }

    /**
     * Idempotent terminal release for the single active voice request gate.
     * Records release timing once and removes per-request timing entries. A
     * duplicate cleanup or stale callback sees false and changes no state.
     */
    private fun finishVoiceGate(requestId: String, reason: String): Boolean {
        val target = requestId.ifBlank { requestGate.activeId().orEmpty() }
        if (target.isBlank()) return false
        val finished = if (requestId.isNotBlank()) requestGate.finish(requestId) else requestGate.clear() != null
        if (!finished) return false
        val startedNanos = voiceRequestStartedNanos.remove(target)
        voiceTokenAllocatedNanos.remove(target)
        if (startedNanos != null) {
            val elapsedMs = ((System.nanoTime() - startedNanos).coerceAtLeast(0L)) / 1_000_000L
            diagnostics?.recordEvent(
                category = "EVENT", severity = "INFO", component = "VoiceEngine",
                eventType = "VoiceRequestReleased",
                message = "Voice request lifecycle released cleanly",
                metadata = org.json.JSONObject()
                    .put("releaseLatencyMs", elapsedMs)
                    .put("releaseReason", reason.take(48))
                    .toString(),
                sessionId = target, correlationId = target, outcome = "released"
            )
        }
        return true
    }

    private fun recordTtsDispatchedOnMain(requestId: String) {
        if (requestId.isBlank()) return
        val requestStartedNanos = voiceRequestStartedNanos[requestId] ?: return
        val tokenStartedNanos = voiceTokenAllocatedNanos[requestId]
        val nowNanos = System.nanoTime()
        val metadata = org.json.JSONObject()
            .put("requestToTtsMs", ((nowNanos - requestStartedNanos).coerceAtLeast(0L)) / 1_000_000L)
        if (tokenStartedNanos != null) {
            metadata.put("tokenToTtsMs", ((nowNanos - tokenStartedNanos).coerceAtLeast(0L)) / 1_000_000L)
        }
        diagnostics?.recordEvent(
            category = "PERFORMANCE", severity = "INFO", component = "VoiceEngine",
            eventType = "VoiceTtsDispatched",
            message = "Speech output dispatched to TTS",
            metadata = metadata.toString(),
            sessionId = requestId, correlationId = requestId, outcome = "dispatched"
        )
    }

    fun stopSpeaking() {
        finishVoiceGate("", "speech_stopped")
        commandSessionActive.set(false)
        mainHandler.post {
            clearActiveSpeechState()
            tts?.stop()
            abandonAudioFocus()
            transitionTo(WakeWordState.DISABLED, "speech stopped")
        }
    }

    private fun requestAudioFocus(): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
            .setWillPauseWhenDucked(false)
            .build()
        audioFocusRequest = request
        return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        audioFocusRequest = null
    }

    /**
     * Safe wrapper around normalizeForSpeech that never throws.
     * Returns the original text if normalization fails for any reason.
     */
    private fun normalizeForSpeechSafe(text: String): String {
        return runCatching { normalizeForSpeech(text) }.getOrDefault(text)
    }

    /**
     * Resolve the locale for speaking a given text, based on the dominant script.
     *
     * Root cause of the "authorize" -> "atarize" bug: the TTS voice was always the
     * configured voiceLanguage (default hi-IN). With a Hindi voice, English/Latin
     * words are pronounced using Hindi phonetics.
     *
     * This resolves the SPEECH locale only. The written response is never modified.
     */
    private fun resolveSpeechLocale(text: String): Locale {
        if (text.isBlank()) return Locale.forLanguageTag(settings.voiceLanguage)

        val devanagari = text.count { it.code in 0x0900..0x097F }
        val latin = text.count { it.code in 0x0041..0x005A || it.code in 0x0061..0x007A }

        return when {
            // Devanagari dominates -> keep the configured (Hindi/Hinglish) voice
            devanagari > 0 && devanagari >= latin -> Locale.forLanguageTag(settings.voiceLanguage)
            // Latin dominates, or text is purely Latin -> use an English voice so
            // technical/English words are pronounced correctly.
            latin > 0 -> resolveEnglishLocale()
            else -> Locale.forLanguageTag(settings.voiceLanguage)
        }
    }

    /**
     * Prefer Indian English when the configured language is Indian, otherwise US English.
     * Falls back to the configured locale when no English voice is available.
     */
    private fun resolveEnglishLocale(): Locale {
        val configured = Locale.forLanguageTag(settings.voiceLanguage)
        val preferred = when (configured.language.lowercase()) {
            "hi" -> Locale("en", "IN")   // Hinglish -> Indian English
            else -> Locale.US
        }
        // Only switch when the engine actually has this voice
        val availability = runCatching { tts?.isLanguageAvailable(preferred) }.getOrNull()
        return if (availability == TextToSpeech.LANG_AVAILABLE ||
            availability == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            availability == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        ) {
            preferred
        } else {
            configured
        }
    }

    /**
     * Apply a pronunciation dictionary to the SPEECH copy of a response.
     * Never applied to the displayed message — only the text handed to TTS.
     *
     * Fixes common Android TTS mispronunciations of technical English vocabulary
     * (e.g. "authorize" spoken as "atarize") by splitting into pronounceable
     * chunks the engine reads as English syllables.
     */
    private fun applyPronunciationDictionary(input: String): String {
        if (input.isBlank()) return input
        var t = input

        for ((word, respelling) in PRONUNCIATION_DICTIONARY) {
            // Case-insensitive whole-word replacement, preserving original casing
            t = t.replace(
                Regex("\\b${Regex.escape(word)}\\b", RegexOption.IGNORE_CASE)
            ) { match ->
                val original = match.value
                if (original.firstOrNull()?.isUpperCase() == true) {
                    respelling.replaceFirstChar { it.uppercaseChar() }
                } else {
                    respelling
                }
            }
        }

        // Expand common acronyms letter-by-letter so they are not read as words
        t = t.replace(Regex("\\bAPI\\b"), "A P I")
        t = t.replace(Regex("\\bURL\\b"), "U R L")
        t = t.replace(Regex("\\bAPK\\b"), "A P K")
        t = t.replace(Regex("\\bSTT\\b"), "S T T")
        t = t.replace(Regex("\\bTTS\\b"), "T T S")
        t = t.replace(Regex("\\bAI\\b"), "A I")
        t = t.replace(Regex("\\bUI\\b"), "U I")
        t = t.replace(Regex("\\bLLM\\b"), "L L M")

        return t
    }

    /**
     * Full speech normalization pipeline. Operates on a copy only:
     * Markdown strip -> emoji map -> pronunciation dictionary.
     */
    private fun prepareSpeechText(text: String): String {
        val normalized = normalizeForSpeechSafe(text)
        return runCatching { applyPronunciationDictionary(normalized) }.getOrDefault(normalized)
    }

    /** Normalize the separate TTS copy; displayed Markdown remains untouched. */
    fun normalizeForSpeech(text: String): String {
        return SpeechTextNormalizer.normalize(text)
    }

    fun destroy() {
        sessionGate.setForeground(false)
        activeCommandSession = null
            recognizerReady = false
        mainHandler.post {
            stopWakeWordDetection()
            clearActiveSpeechState()
            finishVoiceGate("", "engine_destroyed")
            commandSessionActive.set(false)
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            abandonAudioFocus()
        }
    }

    /** Wake activation is unavailable until a genuine licensed keyword model is integrated. */
    fun startWakeWordDetection() {
        mainHandler.post {
            if (!hostForeground || !settings.wakeWordEnabled) return@post
            if (!wakeUnavailableNoticeShown.compareAndSet(false, true)) return@post
            diagnostics?.recordEvent("WARNING", "WARNING", "VoiceEngine", "WakeWordUnavailable",
                "No genuine keyword model is installed; wake listening is safely disabled", outcome = "blocked")
            onVoiceState("error:Hey SYNA wake detection is unavailable until a licensed on-device keyword model is installed. You can still use the microphone button.")
        }
    }

    fun stopWakeWordDetection() {
        mainHandler.post { transitionTo(WakeWordState.DISABLED, "wake-word preference disabled") }
    }

    fun isWakeWordActive(): Boolean = false

    private fun mapError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice network error."
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer busy."
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ""
        else -> "Speech recognition error ($code)."
    }
}
