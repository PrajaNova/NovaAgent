package dev.draco.launcher.voice.tts

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/**
 * Speaks a streamed reply sentence by sentence. Synthesis runs on [synthDispatcher]; PCM is written to
 * [sink] from one dedicated audio thread, so synthesis of sentence N+1 overlaps playback of N. Speech stops
 * after [maxSentences] sentences or [maxSeconds] of audio; the caller then shows "more on screen".
 * [engines] is called once per sentence and should return cached instances.
 */
class SpeechPlayer(
    private val engines: (SpeechLang) -> TtsEngine,
    private val sink: AudioSink,
    private val maxSentences: Int = 2,
    private val maxSeconds: Float = 20f,
    private val synthDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val audioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tts-audio").apply { isDaemon = true } }
    private val audioDispatcher = audioExecutor.asCoroutineDispatcher()
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking

    private class Chunk(val samples: FloatArray, val rate: Int)
    private class Done : RuntimeException(null, null, false, false)

    private inner class Session {
        @Volatile var stopped = false
        @Volatile var job: Job? = null
        val more = AtomicBoolean(false)
        val timeCapped = AtomicBoolean(false)

        suspend fun run(textFlow: Flow<String>): Boolean {
            try {
                coroutineScope {
                    job = coroutineContext[Job]
                    val sentences = Channel<String>(Channel.UNLIMITED)
                    val audio = Channel<Chunk>(Channel.UNLIMITED)
                    val collector = launch { collect(textFlow, sentences) }
                    val synth = launch(synthDispatcher) { synthesize(sentences, audio) }
                    val play = launch(audioDispatcher) { play(audio) }
                    joinAll(collector, synth, play)
                }
            } catch (e: CancellationException) {
                if (!stopped || !currentCoroutineContext().isActive) throw e
                more.set(true)
            } catch (e: Throwable) {
                sink.stop()
                throw e
            }
            return more.get()
        }

        private suspend fun collect(textFlow: Flow<String>, out: Channel<String>) {
            val buffer = StringBuilder()
            var pushed = 0
            fun process(final: Boolean) {
                val text = buffer.toString()
                val done = SpeechText.completed(text, final)
                while (pushed < done.size) {
                    if (pushed >= maxSentences || timeCapped.get()) {
                        more.set(true)
                        throw Done()
                    }
                    out.trySend(done[pushed++])
                }
                if (SpeechText.sentences(text).size > maxSentences) {
                    more.set(true)
                    throw Done()
                }
            }
            try {
                textFlow.collect { delta ->
                    buffer.append(delta)
                    process(false)
                }
                process(true)
            } catch (_: Done) {
            } finally {
                out.close()
            }
        }

        private suspend fun synthesize(sentences: Channel<String>, audio: Channel<Chunk>) {
            var samples = 0L
            val limit = maxSeconds
            try {
                for (sentence in sentences) {
                    if (stopped) break
                    if (timeCapped.get()) {
                        more.set(true)
                        break
                    }
                    val lang = if (SpeechText.isDevanagari(sentence)) SpeechLang.HI else SpeechLang.EN
                    val engine = engines(lang)
                    engine.synth(sentence) { chunk ->
                        val rate = engine.sampleRate
                        if (stopped) return@synth false
                        if (samples.toFloat() / rate >= limit) {
                            timeCapped.set(true)
                            more.set(true)
                            return@synth false
                        }
                        samples += chunk.size
                        audio.trySend(Chunk(chunk, rate))
                        true
                    }
                    if (samples.toFloat() / engine.sampleRate >= limit) timeCapped.set(true)
                }
            } finally {
                audio.close()
            }
        }

        private suspend fun play(audio: Channel<Chunk>) {
            // Runs on the audio thread; sink writes block there, never on the synthesis threads.
            for (c in audio) {
                if (stopped) return
                _speaking.value = true
                sink.write(c.samples, c.rate)
            }
            if (!stopped) sink.drain()
        }
    }

    @Volatile private var current: Session? = null

    /**
     * Speaks [textFlow] (text deltas, markdown allowed). Returns true if text was left unspoken ("more on
     * screen"), including when [stop] cut it short.
     */
    suspend fun speakStreaming(textFlow: Flow<String>): Boolean {
        stop()
        val s = Session()
        current = s
        try {
            return s.run(textFlow)
        } finally {
            if (current === s) {
                current = null
                _speaking.value = false
            }
        }
    }

    /** Stops speech: flushes the sink immediately and tells synthesis to cease. */
    fun stop() {
        val s = current
        if (s != null) {
            s.stopped = true
            s.job?.cancel()
        }
        sink.stop()
        if (s != null && current === s) _speaking.value = false
    }

    /** Stops and frees the audio thread and sink. The player cannot be reused. */
    fun release() {
        stop()
        sink.release()
        audioExecutor.shutdown()
    }
}
