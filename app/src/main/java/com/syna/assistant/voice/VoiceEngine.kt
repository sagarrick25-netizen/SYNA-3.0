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
    
    // Wake word state machine
    private enum class WakeWordState { IDLE, VERIFYING, CONFIRMED, COMMAND_LISTENING }
    private val wakeWordState = AtomicReference(WakeWordState.IDLE)
    private val ttsUtteranceId = "syna_wake_confirm"
    
    // Track if we're in a command session (after wake word confirmed)
    private var commandSessionActive = AtomicBoolean(false)

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                tts?.language = Locale.forLanguageTag(settings.voiceLanguage)
                tts?.setOnUtteranceCompletedListener { utteranceId ->
                    if (utteranceId == ttsUtteranceId) {
                        // Wake word confirmation ("Yes sir") finished speaking
                        // Start command recognition
                        wakeWordState.set(WakeWordState.COMMAND_LISTENING)
                        mainHandler.post { startCommandListening() }
                    } else if (commandSessionActive.get()) {
                        // AI response TTS finished — re-arm wake word detection
                        commandSessionActive.set(false)
                        wakeWordState.set(WakeWordState.IDLE)
                        mainHandler.postDelayed({
                            if (settings.wakeWordEnabled && !wakeWordActive.get()) {
                                startWakeWordDetection()
                            }
                        }, 1000)
                    }
                }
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
                        onVoiceState(if (msg.isNotEmpty()) "error:$msg" else "idle")
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull().orEmpty().trim()
                        onVoiceState("idle")
                        if (text.isNotEmpty()) onTranscript(text)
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
            onVoiceState("idle")
        }
    }

    fun speak(text: String) {
        if (!settings.autoSpeak || text.isBlank()) return
        mainHandler.post {
            if (ttsReady) {
                try {
                    tts?.language = Locale.forLanguageTag(settings.voiceLanguage)
                    val speechText = normalizeForSpeechSafe(text)
                    if (speechText.isNotBlank()) {
                        commandSessionActive.set(true)
                        tts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, "syna31_tts")
                    }
                } catch (e: Exception) {
                    diagnostics?.recordThrowable("TTS", e, "VoiceEngine.speak")
                    // TTS failure must never crash the app — response is already shown in chat
                }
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
                    tts?.language = Locale.forLanguageTag(settings.voiceLanguage)
                    val speechText = normalizeForSpeechSafe(text)
                    if (speechText.isNotBlank()) {
                        val params = HashMap<String, String>()
                        params[TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID] = utteranceId
                        tts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, params)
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
            if (wakeWordActive.getAndSet(true)) return@post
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
        
        runCatching { wakeWordAudioRecord?.stop() }
        runCatching { wakeWordAudioRecord?.release() }
        wakeWordAudioRecord = null
        
        val verifier = SpeechRecognizer.createSpeechRecognizer(context)
        verifier.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            
            override fun onError(error: Int) {
                verifier.destroy()
                if (wakeWordActive.get()) {
                    // Restart AudioRecord loop
                    mainHandler.post { startWakeWordAudioLoop() }
                }
            }
            
            override fun onResults(results: Bundle?) {
                verifier.destroy()
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim()?.lowercase() ?: ""
                val detected = text.contains(WAKE_WORD) || text.contains(WAKE_WORD_ALT)
                if (detected && wakeWordState.get() == WakeWordState.VERIFYING) {
                    wakeWordState.set(WakeWordState.CONFIRMED)
                    wakeWordActive.set(false)
                    // Speak "Yes sir" confirmation, then start command listening on TTS completion
                    speakForce(WAKE_CONFIRMATION, ttsUtteranceId)
                } else if (wakeWordActive.get()) {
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
        wakeWordState.set(WakeWordState.COMMAND_LISTENING)
        commandSessionActive.set(true)
        mainHandler.postDelayed({ startListening() }, 200)
    }
    
    fun stopWakeWordDetection() {
        mainHandler.post {
            if (!wakeWordActive.getAndSet(false)) return@post
            wakeWordState.set(WakeWordState.IDLE)
            commandSessionActive.set(false)
            runCatching { wakeWordAudioRecord?.stop() }
            runCatching { wakeWordAudioRecord?.release() }
            wakeWordAudioRecord = null
            wakeWordThread = null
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
