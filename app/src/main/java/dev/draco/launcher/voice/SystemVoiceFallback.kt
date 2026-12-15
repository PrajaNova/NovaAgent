package dev.draco.launcher.voice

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
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class VoiceUiState(
    val listening: Boolean = false,
    val speaking: Boolean = false,
)

/** Abstraction over platform [SpeechRecognizer] + [TextToSpeech] fallback for unit testing. */
interface VoiceFallback {
    val state: StateFlow<VoiceUiState>
    fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit = {})
    fun stopListening()
    fun speak(text: String, onDone: () -> Unit = {})
    fun stopSpeaking()
    fun shutdown()
}

/**
 * Fallback voice controller wrapping Android's [SpeechRecognizer] and [TextToSpeech] on the main
 * looper when on-device voice models have not been downloaded.
 */
class SystemVoiceFallback(context: Context) : VoiceFallback {
    private val ctx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(VoiceUiState())
    override val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingUtterance: Pair<String, () -> Unit>? = null
    private var onSpeakDone: (() -> Unit)? = null
    private var utteranceSeq = 0

    override fun startListening(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        stopSpeaking()
        if (_state.value.listening) {
            stopListening()
            return
        }
        val sr = createRecognizer() ?: run {
            onError("Speech recognition unavailable")
            return
        }
        recognizer?.destroy()
        recognizer = sr
        sr.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _state.update { it.copy(listening = true) }
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    _state.update { it.copy(listening = false) }
                }

                override fun onError(error: Int) {
                    _state.update { it.copy(listening = false) }
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        onResult("")
                    } else {
                        onError("Voice input error ($error)")
                    }
                }

                override fun onResults(results: Bundle?) {
                    _state.update { it.copy(listening = false) }
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    onResult(text)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                    if (!text.isNullOrEmpty()) onPartial(text)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            },
        )
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }
        _state.update { it.copy(listening = true) }
        sr.startListening(intent)
    }

    override fun stopListening() {
        recognizer?.stopListening()
        _state.update { it.copy(listening = false) }
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onDone()
            return
        }
        if (tts == null) {
            pendingUtterance = clean to onDone
            tts = TextToSpeech(ctx) { status ->
                main.post {
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.language = Locale.getDefault()
                        tts?.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    main.post { _state.update { it.copy(speaking = true) } }
                                }

                                override fun onDone(utteranceId: String?) {
                                    main.post {
                                        _state.update { it.copy(speaking = false) }
                                        val cb = onSpeakDone
                                        onSpeakDone = null
                                        cb?.invoke()
                                    }
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    main.post {
                                        _state.update { it.copy(speaking = false) }
                                        val cb = onSpeakDone
                                        onSpeakDone = null
                                        cb?.invoke()
                                    }
                                }
                            },
                        )
                        ttsReady = true
                        pendingUtterance?.let { (t, cb) ->
                            pendingUtterance = null
                            speakNow(t, cb)
                        }
                    } else {
                        val cb = pendingUtterance?.second
                        pendingUtterance = null
                        _state.update { it.copy(speaking = false) }
                        cb?.invoke()
                    }
                }
            }
            return
        }
        if (!ttsReady) {
            pendingUtterance = clean to onDone
            return
        }
        speakNow(clean, onDone)
    }

    private fun speakNow(text: String, onDone: () -> Unit) {
        onSpeakDone = onDone
        _state.update { it.copy(speaking = true) }
        val id = "draco_${++utteranceSeq}"
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    override fun stopSpeaking() {
        pendingUtterance = null
        onSpeakDone = null
        tts?.stop()
        _state.update { it.copy(speaking = false) }
    }

    override fun shutdown() {
        stopListening()
        stopSpeaking()
        recognizer?.destroy()
        recognizer = null
        tts?.shutdown()
        tts = null
        ttsReady = false
    }

    private fun createRecognizer(): SpeechRecognizer? = when {
        SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        SpeechRecognizer.isRecognitionAvailable(ctx) -> SpeechRecognizer.createSpeechRecognizer(ctx)
        else -> null
    }
}
