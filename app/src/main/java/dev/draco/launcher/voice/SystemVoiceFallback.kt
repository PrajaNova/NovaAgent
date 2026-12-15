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
    fun speak(text: String, onDone: (error: String?) -> Unit = {})
    fun stopSpeaking()
    fun shutdown()
}

/**
 * Fallback voice controller wrapping Android's [SpeechRecognizer] and [TextToSpeech] on the main
 * looper when on-device voice models have not been downloaded.
 */
class SystemVoiceFallback internal constructor(
    context: Context,
    private val ttsFactory: (Context, TextToSpeech.OnInitListener) -> PlatformSpeech,
    private val recognizerFactory: (Context) -> PlatformRecognizer?,
) : VoiceFallback {

    constructor(context: Context) : this(
        context = context,
        ttsFactory = { ctx, listener ->
            lateinit var engine: TextToSpeech
            engine = TextToSpeech(ctx, listener)
            object : PlatformSpeech {
                override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener) {
                    engine.language = Locale.getDefault()
                    engine.setOnUtteranceProgressListener(listener)
                }

                override fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int =
                    engine.speak(text, queueMode, params, utteranceId)

                override fun stop() {
                    engine.stop()
                }

                override fun shutdown() {
                    engine.shutdown()
                }
            }
        },
        recognizerFactory = { ctx ->
            val sr = when {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                SpeechRecognizer.isRecognitionAvailable(ctx) -> SpeechRecognizer.createSpeechRecognizer(ctx)
                else -> null
            }
            sr?.let {
                object : PlatformRecognizer {
                    override fun setRecognitionListener(listener: RecognitionListener) = it.setRecognitionListener(listener)
                    override fun startListening(intent: Intent) = it.startListening(intent)
                    override fun stopListening() = it.stopListening()
                    override fun destroy() = it.destroy()
                }
            }
        },
    )

    internal interface PlatformSpeech {
        fun setOnUtteranceProgressListener(listener: UtteranceProgressListener)
        fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int
        fun stop()
        fun shutdown()
    }

    internal interface PlatformRecognizer {
        fun setRecognitionListener(listener: RecognitionListener)
        fun startListening(intent: Intent)
        fun stopListening()
        fun destroy()
    }

    private val ctx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(VoiceUiState())
    override val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    private var recognizer: PlatformRecognizer? = null
    private var activeOnResult: ((String) -> Unit)? = null
    private var activeOnError: ((String) -> Unit)? = null

    private var tts: PlatformSpeech? = null
    private var ttsReady = false
    private var pendingUtterance: Pair<String, (String?) -> Unit>? = null
    private var onSpeakDone: ((String?) -> Unit)? = null
    private var activeUtteranceId: String? = null
    private var utteranceSeq = 0

    override fun startListening(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        stopSpeaking()
        // If an earlier listen was still active, notify its error callback and replace it.
        if (_state.value.listening || recognizer != null) {
            val prevError = activeOnError
            activeOnResult = null
            activeOnError = null
            recognizer?.destroy()
            recognizer = null
            _state.update { it.copy(listening = false) }
            prevError?.invoke("Voice input restarted")
        }
        val sr = try {
            recognizerFactory(ctx)
        } catch (_: Throwable) {
            null
        } ?: run {
            onError("Speech recognition unavailable")
            return
        }
        recognizer = sr
        activeOnResult = onResult
        activeOnError = onError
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
                    val resCb = activeOnResult
                    val errCb = activeOnError
                    activeOnResult = null
                    activeOnError = null
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        resCb?.invoke("")
                    } else {
                        errCb?.invoke("Voice input error ($error)")
                    }
                }

                override fun onResults(results: Bundle?) {
                    _state.update { it.copy(listening = false) }
                    val resCb = activeOnResult
                    activeOnResult = null
                    activeOnError = null
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    resCb?.invoke(text)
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
        try {
            sr.startListening(intent)
        } catch (t: Throwable) {
            _state.update { it.copy(listening = false) }
            val errCb = activeOnError
            activeOnResult = null
            activeOnError = null
            recognizer?.destroy()
            recognizer = null
            errCb?.invoke(t.message ?: "Speech recognition failed")
        }
    }

    override fun stopListening() {
        val sr = recognizer
        if (sr != null) {
            sr.stopListening()
        } else {
            val resCb = activeOnResult
            activeOnResult = null
            activeOnError = null
            resCb?.invoke("")
        }
        _state.update { it.copy(listening = false) }
    }

    override fun speak(text: String, onDone: (error: String?) -> Unit) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onDone(null)
            return
        }
        if (tts == null) {
            pendingUtterance = clean to onDone
            tts = ttsFactory(ctx) { status ->
                main.post {
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    main.post {
                                        if (utteranceId == null || utteranceId == activeUtteranceId) {
                                            _state.update { it.copy(speaking = true) }
                                        }
                                    }
                                }

                                override fun onDone(utteranceId: String?) {
                                    main.post { finishUtterance(utteranceId, error = null) }
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    main.post { finishUtterance(utteranceId, error = "Speech synthesis failed") }
                                }

                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    main.post { finishUtterance(utteranceId, error = "Speech synthesis failed ($errorCode)") }
                                }

                                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                    main.post {
                                        finishUtterance(
                                            utteranceId,
                                            error = if (interrupted) null else "Speech interrupted",
                                        )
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
                        cb?.invoke("Speech synthesis unavailable")
                    }
                }
            }
            return
        }
        if (!ttsReady) {
            pendingUtterance?.second?.invoke(null)
            pendingUtterance = clean to onDone
            return
        }
        speakNow(clean, onDone)
    }

    private fun finishUtterance(utteranceId: String?, error: String?) {
        if (utteranceId != null && utteranceId != activeUtteranceId) return
        activeUtteranceId = null
        _state.update { it.copy(speaking = false) }
        val cb = onSpeakDone
        onSpeakDone = null
        cb?.invoke(error)
    }

    private fun speakNow(text: String, onDone: (String?) -> Unit) {
        onSpeakDone = onDone
        val id = "draco_${++utteranceSeq}"
        activeUtteranceId = id
        _state.update { it.copy(speaking = true) }
        val rc = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) ?: TextToSpeech.ERROR
        if (rc != TextToSpeech.SUCCESS) {
            finishUtterance(id, error = "Speech synthesis failed")
        }
    }

    override fun stopSpeaking() {
        pendingUtterance = null
        activeUtteranceId = null
        onSpeakDone = null
        tts?.stop()
        _state.update { it.copy(speaking = false) }
    }

    override fun shutdown() {
        activeOnResult = null
        activeOnError = null
        recognizer?.destroy()
        recognizer = null
        _state.update { it.copy(listening = false) }
        stopSpeaking()
        tts?.shutdown()
        tts = null
        ttsReady = false
    }
}
