package com.syna.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat
import com.syna.assistant.bridge.SettingsStore
import com.syna.assistant.diagnostics.DiagnosticsManager
import java.util.Locale
import java.util.regex.Pattern
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Handles Android Speech-to-Text (STT) and Text-to-Speech (TTS) with permission checks and lifecycle cleanup.
 * Wake word detection runs ONLY when app is in foreground using lightweight AudioRecord energy detection.
 * Continuous SpeechRecognizer is NOT used for wake word detection.
 */
class VoiceEngine(
    private val context: Context,
    private val settings: SettingsStore,
    private val onTranscript: (String) -> Unit,
    private val onVoiceState: (String) -> Unit,
    private val diagnostics: DiagnosticsManager? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    
    // Wake word detection - foreground only, AudioRecord-based energy detection
    private val wakeWordActive = AtomicBoolean(false)
    private var wakeWordAudioRecord: AudioRecord? = null
    private var wakeWordThread: Thread? = null
    private val WAKE_WORD = "hey syna"
    private val WAKE_WORD_ALT = "hi syna"
    private val WAKE_CONFIRMATION = "Yes sir."
    private val SAMPLE_RATE = 16000
    private val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    private val FRAME_SIZE = 512 // ~32ms at 16kHz
    private val ENERGY_THRESHOLD = 400.0 // Energy threshold for voice activity detection
    private val VERIFICATION_MAX_RESULTS = 3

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
    
    /**
     * Voice state machine per Phase 1 requirements.
     * IDLE → WAKE_WORD_DETECTION → WAKE_DETECTED → ACKNOWLEDGEMENT
     *      → COMMAND_LISTENING → SPEECH_RECOGNITION → COMMAND_PROCESSING
     *      → RESPONSE_GENERATION → TTS_PLAYBACK → IDLE
     */
    private enum class WakeWordState {
        IDLE,
        WAKE_WORD_DETECTION,
        WAKE_DETECTED,
        ACKNOWLEDGEMENT,
        COMMAND_LISTENING,
        SPEECH_RECOGNITION,
        COMMAND_PROCESSING,
        RESPONSE_GENERATION,
        TTS_PLAYBACK,
        ERROR
    }

    /**
     * Atomically transition the voice state machine and emit a UI status event.
     * Guarantees every stage is visible for diagnostics and UI feedback.
     */
    private fun transitionTo(newState: WakeWordState, detail: String = "") {
        val previous = wakeWordState.getAndSet(newState)
        if (previous == newState) return
        diagnostics?.recordError(
            type = "VoiceState",
            message = "$previous -> $newState${if (detail.isNotBlank()) " ($detail)" else ""}",
            source = "VoiceEngine.transitionTo"
        )
        val uiState = when (newState) {
            WakeWordState.IDLE -> "idle"
            WakeWordState.WAKE_WORD_DETECTION -> "wake_word_listening"
            WakeWordState.WAKE_DETECTED -> "wake_word_detected"
            WakeWordState.ACKNOWLEDGEMENT -> "acknowledging"
            WakeWordState.COMMAND_LISTENING -> "listening"
            WakeWordState.SPEECH_RECOGNITION -> "listening"
            WakeWordState.COMMAND_PROCESSING -> "processing"
            WakeWordState.RESPONSE_GENERATION -> "processing"
            WakeWordState.TTS_PLAYBACK -> "speaking"
            WakeWordState.ERROR -> "error:Voice processing failed"
        }
        onVoiceState(uiState)
    }

    private val wakeWordState = AtomicReference(WakeWordState.IDLE)
    private val ttsUtteranceId = "syna_wake_confirm"

    // Track if we're in a command session (after wake word confirmed)
    private val commandSessionActive = AtomicBoolean(false)

    // Prevent overlapping SpeechRecognizer verifications. A single energy burst
    // can enqueue several verification posts; only one may own the recognizer.
    private val verificationInProgress = AtomicBoolean(false)

    // The active wake-word verifier, tracked so it can be destroyed on stop.
    @Volatile
    private var wakeWordVerifier: SpeechRecognizer? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                tts?.language = Locale.forLanguageTag(settings.voiceLanguage)
                tts?.setOnUtteranceCompletedListener { utteranceId ->
                    if (utteranceId == ttsUtteranceId) {
                        // "Yes sir." finished speaking — begin command capture
                        transitionTo(WakeWordState.COMMAND_LISTENING)
                        mainHandler.post { startCommandListening() }
                    } else if (commandSessionActive.get()) {
                        // AI response TTS finished — re-arm wake word detection
                        commandSessionActive.set(false)
                        transitionTo(WakeWordState.IDLE)
                        mainHandler.postDelayed({
                            if (settings.wakeWordEnabled && wakeWordState.get() == WakeWordState.IDLE) {
                                startWakeWordDetection()
                            }
                        }, 1000)
                    }
                }
            } else {
                diagnostics?.recordError(
                    type = "TTS",
                    message = "TextToSpeech initialization failed (status=$status)",
                    source = "VoiceEngine.init"
                )
            }
        }
    }

    fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startListening() {
        mainHandler.post {
            if (!hasMicPermission()) {
                onVoiceState("error:Microphone permission denied. Please allow RECORD_AUDIO in Android Settings.")
                return@post
            }
            // Only one microphone consumer at a time: release wake-word capture
            // before creating the SpeechRecognizer (AudioRecord + recognizer
            // cannot safely share the mic).
            runCatching { wakeWordAudioRecord?.stop() }
            runCatching { wakeWordAudioRecord?.release() }
            wakeWordAudioRecord = null
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onVoiceState("error:Speech recognition unavailable on this device")
                return@post
            }
            tts?.stop()
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = onVoiceState("listening")
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() = onVoiceState("processing")
                    override fun onError(error: Int) {
                        val msg = mapError(error)
                        if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            diagnostics?.recordError("VoiceRecognition", msg, "VoiceEngine.onError")
                        }
                        transitionTo(WakeWordState.COMMAND_PROCESSING, "STT error: $msg")
                        if (msg.isNotEmpty()) {
                            onVoiceState("error:$msg")
                        }
                        // Recover to IDLE so a later wake-word attempt still works
                        mainHandler.postDelayed({
                            commandSessionActive.set(false)
                            transitionTo(WakeWordState.IDLE, "STT error recovery")
                            if (settings.wakeWordEnabled) {
                                startWakeWordDetection()
                            }
                        }, 1200)
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull().orEmpty().trim()
                        if (text.isNotEmpty()) {
                            transitionTo(WakeWordState.COMMAND_PROCESSING, "STT transcript received")
                            onTranscript(text)
                        } else {
                            // Empty transcription — surface it instead of silently dropping
                            diagnostics?.recordError(
                                type = "VoiceRecognition",
                                message = "Empty speech-to-text transcription",
                                source = "VoiceEngine.onResults"
                            )
                            commandSessionActive.set(false)
                            transitionTo(WakeWordState.IDLE, "empty transcript")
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
            recognizer?.startListening(intent)
        }
    }

    fun stopListening() {
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
            transitionTo(WakeWordState.IDLE, "manual stop")
        }
    }

    fun speak(text: String) {
        if (!settings.autoSpeak || text.isBlank()) {
            // Voice output disabled — response is already in chat; ensure we return to IDLE
            if (commandSessionActive.get()) {
                commandSessionActive.set(false)
                mainHandler.postDelayed({
                    transitionTo(WakeWordState.IDLE, "autoSpeak disabled")
                    if (settings.wakeWordEnabled) startWakeWordDetection()
                }, 500)
            }
            return
        }
        mainHandler.post {
            if (ttsReady) {
                try {
                    transitionTo(WakeWordState.TTS_PLAYBACK, "speaking AI response")
                    val speechLocale = resolveSpeechLocale(text)
                    tts?.language = speechLocale
                    val speechText = prepareSpeechText(text)
                    if (speechText.isNotBlank()) {
                        commandSessionActive.set(true)
                        tts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, "syna31_tts")
                    } else {
                        diagnostics?.recordError(
                            type = "TTS",
                            message = "Normalized speech text was empty; original preserved in chat",
                            source = "VoiceEngine.speak"
                        )
                        commandSessionActive.set(false)
                        transitionTo(WakeWordState.IDLE, "empty TTS text")
                    }
                } catch (e: Exception) {
                    diagnostics?.recordThrowable("TTS", e, "VoiceEngine.speak")
                    // TTS failure must never crash the app — response is already shown in chat
                    commandSessionActive.set(false)
                    transitionTo(WakeWordState.IDLE, "TTS exception")
                    if (settings.wakeWordEnabled) startWakeWordDetection()
                }
            } else {
                // TTS not ready — chat still shows the response, do not crash
                diagnostics?.recordError(
                    type = "TTS",
                    message = "TextToSpeech not ready; response shown in chat without speech",
                    source = "VoiceEngine.speak"
                )
                commandSessionActive.set(false)
                transitionTo(WakeWordState.IDLE, "TTS not ready")
            }
        }
    }

    /**
     * Force-speak text regardless of autoSpeak setting, with an utterance ID for completion tracking.
     * Used for wake word confirmation ("Yes sir").
     */
    fun speakForce(text: String, utteranceId: String) {
        if (text.isBlank()) return
        mainHandler.post {
            if (ttsReady) {
                try {
                    tts?.language = resolveSpeechLocale(text)
                    val speechText = prepareSpeechText(text)
                    if (speechText.isNotBlank()) {
                        val params = HashMap<String, String>()
                        params[TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID] = utteranceId
                        tts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, params)
                    } else {
                        diagnostics?.recordError(
                            type = "TTS",
                            message = "Acknowledgement speech text empty",
                            source = "VoiceEngine.speakForce"
                        )
                    }
                } catch (e: Exception) {
                    diagnostics?.recordThrowable("TTS", e, "VoiceEngine.speakForce")
                }
            }
        }
    }

    fun stopSpeaking() {
        mainHandler.post { tts?.stop() }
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

    /**
     * Normalize text for TTS: strip Markdown, handle emojis, preserve numbers/URLs/technical terms.
     * Mirrors the JS normalizeForSpeech in chat.js
     */
    fun normalizeForSpeech(text: String): String {
        if (text.isBlank()) return ""
        var t = text
        
        // Remove Markdown formatting
        t = Pattern.compile("\\*\\*([^*]+)\\*\\*").matcher(t).replaceAll("$1")           // **bold**
        t = Pattern.compile("\\*([^*]+)\\*").matcher(t).replaceAll("$1")               // *italic*
        t = Pattern.compile("`([^`]+)`").matcher(t).replaceAll("$1")                   // `code`
        t = Pattern.compile("```[\\w]*\\n?([\\s\\S]*?)```", Pattern.DOTALL).matcher(t).replaceAll("$1")  // code blocks
        t = Pattern.compile("^#{1,6}\\s+", Pattern.MULTILINE).matcher(t).replaceAll("") // headings
        t = Pattern.compile("^\\s*[-*+]\\s+", Pattern.MULTILINE).matcher(t).replaceAll("") // list bullets
        t = Pattern.compile("^\\s*\\d+\\.\\s+", Pattern.MULTILINE).matcher(t).replaceAll("") // numbered lists
        t = Pattern.compile("^\\s*>\\s+", Pattern.MULTILINE).matcher(t).replaceAll("")  // blockquotes
        t = Pattern.compile("\\[([^\\]]+)\\]\\([^)]+\\)").matcher(t).replaceAll("$1")    // [link](url)
        
        // Emoji replacements (subset of common ones)
        val emojiMap = mapOf(
            "😊" to "smile", "😀" to "smile", "😄" to "smile", "😁" to "grin",
            "😂" to "laugh", "🤣" to "laugh", "😍" to "love", "😘" to "kiss",
            "👍" to "thumbs up", "👎" to "thumbs down", "👏" to "clap",
            "🙏" to "prayer", "🎉" to "celebration", "🔥" to "fire",
            "✨" to "sparkles", "💡" to "idea", "⚡" to "lightning",
            "📱" to "phone", "💻" to "laptop", "🖥️" to "computer",
            "❤️" to "heart", "🧡" to "orange heart", "💛" to "yellow heart",
            "💚" to "green heart", "💙" to "blue heart", "💜" to "purple heart",
            "🤔" to "thinking", "😎" to "cool", "😴" to "sleeping",
            "😭" to "crying", "😡" to "angry", "😱" to "screaming",
            "🤷" to "shrug", "👌" to "ok", "✅" to "check", "❌" to "cross",
            "⚠️" to "warning", "ℹ️" to "info", "🔔" to "bell", "🔕" to "mute"
        )
        emojiMap.forEach { (emoji, word) -> t = t.replace(emoji, word) }
        
        // Remove any remaining emoji characters (Unicode range for emojis)
        // Note: UNICODE_CHARACTER_CLASS flag is not supported on Android Java runtime.
        // Use inline Unicode property escape instead, which is supported on Android API 24+.
        t = Pattern.compile("\\p{Emoji}").matcher(t).replaceAll("")
        
        // Clean up extra whitespace
        t = Pattern.compile("\\s+").matcher(t).replaceAll(" ").trim()
        
        return t
    }

    fun destroy() {
        mainHandler.post {
            stopWakeWordDetection()
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
        }
    }

    /**
     * Start wake word detection using AudioRecord energy detection.
     * Runs only while the app is in foreground. Uses lightweight energy-based VAD:
     * AudioRecord captures audio, energy is computed per frame, and when speech
     * energy exceeds threshold, SpeechRecognizer briefly verifies "Hey SYNA".
     * No continuous SpeechRecognizer is used.
     */
    fun startWakeWordDetection() {
        mainHandler.post {
            // Re-entrancy: only skip when the audio loop is actually running.
            // After a wake-word verification the AudioRecord is released while
            // wakeWordActive stays true; in that state we must re-arm capture,
            // otherwise the detector silently dies (previous bug).
            if (wakeWordActive.get() && wakeWordAudioRecord != null) return@post
            wakeWordActive.set(true)
            if (!hasMicPermission()) {
                onVoiceState("error:Microphone permission denied for wake word")
                wakeWordActive.set(false)
                return@post
            }
            
            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT
            )
            if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
                diagnostics?.recordError("WakeWord", "AudioRecord buffer size error", "startWakeWordDetection")
                wakeWordActive.set(false)
                return@post
            }
            
            wakeWordAudioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                minBufferSize
            )
            
            if (wakeWordAudioRecord!!.state != AudioRecord.STATE_INITIALIZED) {
                diagnostics?.recordError("WakeWord", "AudioRecord not initialized", "startWakeWordDetection")
                wakeWordAudioRecord = null
                wakeWordActive.set(false)
                return@post
            }
            
            wakeWordAudioRecord!!.startRecording()
            transitionTo(WakeWordState.WAKE_WORD_DETECTION, "AudioRecord armed")
            wakeWordThread = Thread({ runWakeWordDetectionLoop() }, "syna-wake-word")
            wakeWordThread!!.isDaemon = true
            wakeWordThread!!.start()
        }
    }
    
    private fun runWakeWordDetectionLoop() {
        val buffer = ShortArray(FRAME_SIZE)
        var consecutiveEnergyFrames = 0
        var silenceFrames = 0
        
        while (wakeWordActive.get()) {
            val audioRecord = wakeWordAudioRecord ?: break
            val read = audioRecord.read(buffer, 0, FRAME_SIZE)
            if (read <= 0) continue
            
            val energy = computeEnergy(buffer, read)
            
            if (energy > ENERGY_THRESHOLD) {
                consecutiveEnergyFrames++
                silenceFrames = 0
                if (consecutiveEnergyFrames >= 3) {
                    // Potential speech detected - verify with SpeechRecognizer
                    consecutiveEnergyFrames = 0
                    silenceFrames = 0
                    mainHandler.post { verifyWakeWordWithRecognizer() }
                    // Brief pause to allow verification
                    Thread.sleep(500)
                }
            } else {
                silenceFrames++
                if (silenceFrames > 50) {
                    consecutiveEnergyFrames = 0
                }
            }
        }
    }
    
    private fun computeEnergy(buffer: ShortArray, length: Int): Double {
        var sum = 0L
        for (i in 0 until length) {
            sum += buffer[i].toLong() * buffer[i].toLong()
        }
        return Math.sqrt(sum.toDouble() / length)
    }
    
    private fun verifyWakeWordWithRecognizer() {
        if (!wakeWordActive.get()) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return

        // Only one verification may own the recognizer at a time. A single
        // energy burst can enqueue several posts; drop the extras.
        if (!verificationInProgress.compareAndSet(false, true)) return

        runCatching { wakeWordAudioRecord?.stop() }
        runCatching { wakeWordAudioRecord?.release() }
        wakeWordAudioRecord = null

        val verifier = SpeechRecognizer.createSpeechRecognizer(context)
        wakeWordVerifier = verifier
        verifier.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            
            override fun onError(error: Int) {
                verifier.destroy()
                if (wakeWordVerifier === verifier) wakeWordVerifier = null
                verificationInProgress.set(false)
                val msg = mapError(error)
                diagnostics?.recordError(
                    type = "WakeWord",
                    message = "Verification recognizer error: $msg",
                    source = "verifyWakeWordWithRecognizer.onError"
                )
                // Recoverable errors: re-arm the wake word detector.
                // Fatal/permission errors: return to IDLE rather than looping forever.
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_AUDIO
                ) {
                    wakeWordActive.set(false)
                    transitionTo(WakeWordState.IDLE, "verifier fatal error: $msg")
                } else if (wakeWordActive.get()) {
                    mainHandler.post { startWakeWordAudioLoop() }
                }
            }
            
            override fun onResults(results: Bundle?) {
                verifier.destroy()
                if (wakeWordVerifier === verifier) wakeWordVerifier = null
                verificationInProgress.set(false)
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim()?.lowercase() ?: ""
                val detected = text.contains(WAKE_WORD) || text.contains(WAKE_WORD_ALT)
                // FIX: previously required WakeWordState.VERIFYING which was never
                // assigned, so the wake phrase could never be confirmed. Accept the
                // phrase whenever we are still in the wake-word detection stage.
                val inWakeStage = wakeWordState.get() in setOf(
                    WakeWordState.WAKE_WORD_DETECTION,
                    WakeWordState.WAKE_DETECTED
                )
                if (detected && inWakeStage && wakeWordActive.get()) {
                    wakeWordActive.set(false)
                    transitionTo(WakeWordState.WAKE_DETECTED, "phrase matched")
                    mainHandler.postDelayed({
                        transitionTo(WakeWordState.ACKNOWLEDGEMENT)
                        speakForce(WAKE_CONFIRMATION, ttsUtteranceId)
                    }, 80)
                } else if (wakeWordActive.get()) {
                    // False wake detection or non-matching speech — re-arm detector
                    diagnostics?.recordError(
                        type = "WakeWord",
                        message = "Verification did not match wake phrase (heard='${text.take(60)}')",
                        source = "verifyWakeWordWithRecognizer"
                    )
                    mainHandler.post { startWakeWordAudioLoop() }
                }
            }
            
            // Partial results are NOT used for wake word confirmation —
            // this prevents arbitrary speech like "Hey" from triggering activation.
            override fun onPartialResults(partialResults: Bundle?) {
                // Intentionally empty — only final results confirm the wake word
            }
            
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, settings.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, VERIFICATION_MAX_RESULTS)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        try {
            verifier.startListening(intent)
        } catch (e: Exception) {
            verifier.destroy()
            if (wakeWordVerifier === verifier) wakeWordVerifier = null
            verificationInProgress.set(false)
            diagnostics?.recordThrowable("WakeWord", e, "verifyWakeWordWithRecognizer")
            if (wakeWordActive.get()) {
                mainHandler.post { startWakeWordAudioLoop() }
            }
        }
    }
    
    private fun startWakeWordAudioLoop() {
        if (!wakeWordActive.get()) return
        mainHandler.post { startWakeWordDetection() }
    }

    /**
     * Start command recognition after wake word confirmation ("Yes sir") has been spoken.
     * The command transcript flows through onTranscript → JavaScript → AI pipeline.
     */
    private fun startCommandListening() {
        commandSessionActive.set(true)
        transitionTo(WakeWordState.COMMAND_LISTENING, "command capture starting")
        mainHandler.postDelayed({ startListening() }, 200)
    }
    
    fun stopWakeWordDetection() {
        mainHandler.post {
            if (!wakeWordActive.getAndSet(false)) {
                // Still reset state in case we are mid-command
                if (wakeWordState.get() == WakeWordState.IDLE) return@post
            }
            runCatching { wakeWordAudioRecord?.stop() }
            runCatching { wakeWordAudioRecord?.release() }
            wakeWordAudioRecord = null
            wakeWordThread = null
            runCatching { wakeWordVerifier?.cancel() }
            runCatching { wakeWordVerifier?.destroy() }
            wakeWordVerifier = null
            verificationInProgress.set(false)
            runCatching { recognizer?.stopListening() }
            runCatching { recognizer?.destroy() }
            recognizer = null
            commandSessionActive.set(false)
            transitionTo(WakeWordState.IDLE, "stopped")
        }
    }
    
    fun isWakeWordActive(): Boolean = wakeWordActive.get()

    private fun mapError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice network error."
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer busy."
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ""
        else -> "Speech recognition error ($code)."
    }
}
