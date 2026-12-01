package com.syna.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import com.syna.assistant.bridge.SettingsStore
import java.util.Locale

/**
 * Handles Android Speech-to-Text (STT) and Text-to-Speech (TTS) on the main looper.
 */
class VoiceEngine(
    private val context: Context,
    private val settings: SettingsStore,
    private val onTranscript: (String) -> Unit,
    private val onVoiceState: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                val loc = Locale.forLanguageTag(settings.voiceLanguage)
                tts?.language = loc
            }
        }
    }

    fun startListening() {
        mainHandler.post {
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
                    override fun onError(error: Int) = onVoiceState("idle")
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
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer?.startListening(intent)
        }
    }

    fun stopListening() {
        mainHandler.post {
            recognizer?.stopListening()
            onVoiceState("idle")
        }
    }

    fun speak(text: String) {
        if (!settings.autoSpeak || text.isBlank()) return
        mainHandler.post {
            if (ttsReady) {
                tts?.language = Locale.forLanguageTag(settings.voiceLanguage)
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "syna3_tts")
            }
        }
    }

    fun stopSpeaking() {
        mainHandler.post { tts?.stop() }
    }

    fun destroy() {
        mainHandler.post {
            recognizer?.destroy()
            recognizer = null
            tts?.stop()
            tts?.shutdown()
            tts = null
        }
    }
}
