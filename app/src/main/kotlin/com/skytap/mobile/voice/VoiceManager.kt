package com.skytap.mobile.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * On-device Android SpeechRecognizer (streaming partial transcripts, zero STT API key)
 * + optional TextToSpeech spoken replies (off by default, interrupted immediately on touch/stop).
 */
class VoiceManager(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private val sessionCounter = AtomicLong(0L)

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _rmsDb = MutableStateFlow(0f)
    val rmsDb: StateFlow<Float> = _rmsDb.asStateFlow()

    init {
        mainHandler.post {
            runCatching {
                tts = TextToSpeech(context.applicationContext) { status ->
                    val ready = (status == TextToSpeech.SUCCESS)
                    ttsReady = ready
                    if (ready) {
                        runCatching { tts?.language = Locale.getDefault() }
                    }
                }
            }
        }
    }

    fun startListening(
        languageTag: String = "",
        onPartial: (String) -> Unit = {},
        onFinal: (String) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        stopSpeaking()
        val sessionId = sessionCounter.incrementAndGet()
        mainHandler.post {
            if (sessionCounter.get() != sessionId) return@post
            val available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
            if (!available) {
                onError("On-device speech recognition is unavailable on this device.")
                return@post
            }
            destroyRecognizerInternal()
            val sr = runCatching {
                SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            }.getOrElse { err ->
                destroyRecognizerInternal()
                onError("Failed to initialize speech recognizer: ${err.message ?: "unavailable"}")
                return@post
            }
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                private fun isCurrentSession(): Boolean = sessionCounter.get() == sessionId

                override fun onReadyForSpeech(params: Bundle?) {
                    if (!isCurrentSession()) return
                    _isListening.value = true
                    _partialTranscript.value = ""
                }

                override fun onBeginningOfSpeech() = Unit

                override fun onRmsChanged(rmsdB: Float) {
                    if (!isCurrentSession()) return
                    _rmsDb.value = rmsdB.coerceAtLeast(0f)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (!isCurrentSession()) return
                    _isListening.value = false
                    _rmsDb.value = 0f
                }

                override fun onError(error: Int) {
                    if (!isCurrentSession()) return
                    destroyRecognizerInternal()
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that — try speaking again."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
                        SpeechRecognizer.ERROR_AUDIO -> "Audio capture error."
                        else -> "Speech recognition error ($error)."
                    }
                    onError(msg)
                }

                override fun onResults(results: Bundle?) {
                    if (!isCurrentSession()) return
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    destroyRecognizerInternal()
                    _partialTranscript.value = text
                    if (text.isNotEmpty()) {
                        onFinal(text)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isCurrentSession()) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        _partialTranscript.value = partial
                        onPartial(partial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (languageTag.isNotBlank()) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                }
            }
            val started = runCatching { sr.startListening(intent) }
            if (started.isFailure) {
                destroyRecognizerInternal()
                onError("Could not start listening: ${started.exceptionOrNull()?.message ?: "permission or service error"}")
            }
        }
    }

    /**
     * Gracefully finishes recording and allows Android to deliver the buffered speech result.
     * Use [cancelListening] for Emergency STOP so buffered speech cannot trigger a command.
     */
    fun stopListening() {
        mainHandler.post {
            _isListening.value = false
            _rmsDb.value = 0f
            runCatching { recognizer?.stopListening() }
        }
    }

    /**
     * Immediately aborts active speech recognition, destroys the recognizer, and invalidates
     * the session token so any late buffered callbacks are ignored.
     */
    fun cancelListening() {
        sessionCounter.incrementAndGet()
        _isListening.value = false
        _rmsDb.value = 0f
        _partialTranscript.value = ""
        mainHandler.post {
            destroyRecognizerInternal()
        }
    }

    fun speak(text: String) {
        if (!ttsReady || text.isBlank()) return
        mainHandler.post {
            if (!ttsReady) return@post
            runCatching {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "skytap_${System.currentTimeMillis()}")
            }
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            runCatching { tts?.stop() }
        }
    }

    fun shutdown() {
        sessionCounter.incrementAndGet()
        ttsReady = false
        mainHandler.post {
            destroyRecognizerInternal()
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
        }
    }

    private fun destroyRecognizerInternal() {
        runCatching { recognizer?.cancel(); recognizer?.destroy() }
        recognizer = null
        _isListening.value = false
        _rmsDb.value = 0f
    }
}

