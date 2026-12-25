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
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * On-device Android SpeechRecognizer (streaming partial transcripts, zero STT API key)
 * + optional TextToSpeech spoken replies (queued via QUEUE_ADD so `done` doesn't cut off `say`,
 * customizable rate/voice, utterance completion callbacks for echo-free auto-listen, and
 * immediate barge-in interruption on touch/listen/Emergency Stop).
 */
class VoiceManager(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private val sessionCounter = AtomicLong(0L)
    private val utteranceCounter = AtomicLong(0L)
    private val pendingUtterances = ConcurrentHashMap<String, UtteranceCallback>()

    @Volatile
    private var configuredSpeechRate: Float = 1.0f
    @Volatile
    private var configuredVoiceName: String = ""

    private class UtteranceCallback(val onFinished: (() -> Unit)?)

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _rmsDb = MutableStateFlow(0f)
    val rmsDb: StateFlow<Float> = _rmsDb.asStateFlow()

    init {
        mainHandler.post {
            runCatching {
                val engine = TextToSpeech(context.applicationContext) { status ->
                    val ready = (status == TextToSpeech.SUCCESS)
                    ttsReady = ready
                    if (ready) {
                        runCatching { tts?.language = Locale.getDefault() }
                        applySpeechRateInternal(configuredSpeechRate)
                        if (configuredVoiceName.isNotBlank()) {
                            applyVoiceNameInternal(configuredVoiceName)
                        }
                    }
                }
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId != null && pendingUtterances.containsKey(utteranceId)) {
                            _isSpeaking.value = true
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        completeUtterance(utteranceId, invokeCallback = true)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        completeUtterance(utteranceId, invokeCallback = true)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        completeUtterance(utteranceId, invokeCallback = true)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        completeUtterance(utteranceId, invokeCallback = !interrupted)
                    }
                })
                tts = engine
            }
        }
    }

    private fun completeUtterance(utteranceId: String?, invokeCallback: Boolean) {
        val entry = if (utteranceId != null) pendingUtterances.remove(utteranceId) else null
        _isSpeaking.value = pendingUtterances.isNotEmpty()
        val cb = entry?.onFinished
        if (invokeCallback && cb != null) {
            mainHandler.post { cb() }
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

    /**
     * Set TTS speech rate clamped to [0.6f..1.8f]. Safe to call before TTS finishes initializing.
     */
    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        configuredSpeechRate = clamped
        mainHandler.post {
            if (ttsReady) {
                applySpeechRateInternal(clamped)
            }
        }
    }

    /**
     * Select an installed on-device voice by name, or blank to restore the system default voice.
     */
    fun setVoiceName(name: String) {
        val trimmed = name.trim()
        configuredVoiceName = trimmed
        mainHandler.post {
            if (ttsReady) {
                applyVoiceNameInternal(trimmed)
            }
        }
    }

    /**
     * Returns sorted names of installed on-device voices (never requiring a network roundtrip).
     */
    fun availableLocalVoices(): List<String> {
        if (!ttsReady) return emptyList()
        return runCatching {
            tts?.voices
                ?.asSequence()
                ?.filter { voice ->
                    !voice.isNetworkConnectionRequired &&
                        (voice.features == null || !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))
                }
                ?.map { it.name }
                ?.distinct()
                ?.sorted()
                ?.toList()
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * Queue spoken text using [TextToSpeech.QUEUE_ADD] so consecutive replies play in order.
     * [onFinished], if provided, is invoked on the main thread when this utterance finishes
     * naturally (never invoked if interrupted via [stopSpeaking]).
     */
    @JvmOverloads
    fun speak(text: String, onFinished: (() -> Unit)? = null) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        if (!ttsReady) {
            if (onFinished != null) {
                mainHandler.post { onFinished() }
            }
            return
        }
        mainHandler.post {
            if (!ttsReady) {
                onFinished?.invoke()
                return@post
            }
            val utteranceId = "skytap_${utteranceCounter.incrementAndGet()}"
            pendingUtterances[utteranceId] = UtteranceCallback(onFinished)
            val result = runCatching {
                tts?.speak(cleaned, TextToSpeech.QUEUE_ADD, null, utteranceId) ?: TextToSpeech.ERROR
            }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                pendingUtterances.remove(utteranceId)
                _isSpeaking.value = pendingUtterances.isNotEmpty()
                onFinished?.invoke()
            } else {
                _isSpeaking.value = true
            }
        }
    }

    /**
     * Interrupt any queued speech and play a short sample reply with the active rate & voice.
     */
    @JvmOverloads
    fun speakTestReply(onFinished: (() -> Unit)? = null) {
        stopSpeaking()
        speak(TEST_REPLY_PHRASE, onFinished)
    }

    fun stopSpeaking() {
        pendingUtterances.clear()
        _isSpeaking.value = false
        mainHandler.post {
            pendingUtterances.clear()
            _isSpeaking.value = false
            runCatching { tts?.stop() }
        }
    }

    fun shutdown() {
        sessionCounter.incrementAndGet()
        ttsReady = false
        pendingUtterances.clear()
        _isSpeaking.value = false
        mainHandler.post {
            destroyRecognizerInternal()
            pendingUtterances.clear()
            _isSpeaking.value = false
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
        }
    }

    private fun applySpeechRateInternal(rate: Float) {
        runCatching { tts?.setSpeechRate(rate) }
    }

    private fun applyVoiceNameInternal(name: String) {
        val engine = tts ?: return
        runCatching {
            if (name.isBlank()) {
                engine.language = Locale.getDefault()
                return
            }
            val match = engine.voices?.firstOrNull { voice ->
                voice.name == name && !voice.isNetworkConnectionRequired
            }
            if (match != null) {
                engine.voice = match
            }
        }
    }

    private fun destroyRecognizerInternal() {
        runCatching { recognizer?.cancel(); recognizer?.destroy() }
        recognizer = null
        _isListening.value = false
        _rmsDb.value = 0f
    }

    companion object {
        const val MIN_SPEECH_RATE = 0.6f
        const val MAX_SPEECH_RATE = 1.8f
        private const val TEST_REPLY_PHRASE = "SkyTap voice is ready."
    }
}
