package com.prajanova.agent.voice.tts

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Outcome of [SpeechPlayer.speakStreaming]. [moreOnScreen] is true when text was left unspoken (caps, a
 * stop, or a failure); [error] is set if the engine failed (show the text only).
 */
data class SpeechResult(val moreOnScreen: Boolean, val error: Throwable? = null, val spoke: Boolean = false)

/**
 * Speaks a streamed reply sentence by sentence. Synthesis runs on [synthDispatcher]; PCM is written to
 * [sink] from one dedicated audio thread, so synthesis of sentence N+1 overlaps playback of N. Speech stops
 * after [maxSentences] sentences or [maxSeconds] of audio (counted per chunk at each engine's own rate and
 * enforced inside a chunk). [engine] is called once per sentence and should return a cached instance.
 */
class SpeechPlayer(
    private val engine: () -> TtsEngine,
    private val sink: AudioSink,
    private val maxSentences: Int = 2,
    private val maxSeconds: Float = 20f,
    private val gapMs: Int = 0,
    private val synthDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val customAudioDispatcher: CoroutineDispatcher? = null,
) {
    private val audioExecutor = if (customAudioDispatcher == null) {
        Executors.newSingleThreadExecutor { r -> Thread(r, "tts-audio").apply { isDaemon = true } }
    } else {
        null
    }
    private val audioDispatcher = customAudioDispatcher ?: audioExecutor!!.asCoroutineDispatcher()
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking
    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level

    /**
     * Loudest 50 ms of the chunk now being played, 0 when nothing is. Unlike [level], which animates the meter and
     * skips parts of a chunk when writes return early, this never under-reports what the speaker is putting out.
     */
    @Volatile var outputPeak = 0f
        private set

    private class Chunk(val samples: FloatArray, val rate: Int, val silent: Boolean = false)
    private class Done : RuntimeException(null, null, false, false)

    private inner class Session(
        private val maxSentences: Int,
        private val maxSeconds: Float,
        private val openingOnly: Boolean = false,
        private val moreLine: String? = null,
        private val allLine: String? = null,
    ) {
        @Volatile var stopped = false
        @Volatile var epoch = -1
        @Volatile var job: Job? = null
        val more = AtomicBoolean(false)
        val timeCapped = AtomicBoolean(false)
        val spoke = AtomicBoolean(false)
        @Volatile var error: Throwable? = null

        suspend fun run(textFlow: Flow<String>): SpeechResult {
            try {
                coroutineScope {
                    job = coroutineContext[Job]
                    if (stopped) throw CancellationException("stopped before start")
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
            }
            return SpeechResult(more.get(), error, spoke.get())
        }

        private suspend fun collect(textFlow: Flow<String>, out: Channel<String>) {
            val buffer = StringBuilder()
            var pushed = 0
            fun process(final: Boolean) {
                val text = buffer.toString()
                if (openingOnly) {
                    val op = SpeechText.opening(text, final, maxSentences)
                    while (pushed < op.sentences.size) {
                        if (timeCapped.get()) {
                            more.set(true)
                            throw Done()
                        }
                        out.trySend(op.sentences[pushed++])
                    }
                    if (op.cut) {
                        more.set(true)
                        val line = if (pushed == 0) allLine else moreLine
                        if (line != null && !timeCapped.get()) out.trySend(line)
                        throw Done()
                    }
                    return
                }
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
                    if (stopped) throw Done()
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
            var seconds = 0.0
            var spokeAny = false
            var isFirst = true
            // An engine that speaks a reply best whole (Omni) gets the capped reply in one call, once it is complete.
            val whole = try {
                engine().wholeReply
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }

            /** Speaks one sentence (or the whole reply); false stops speaking. */
            suspend fun speakOne(sentence: String): Boolean {
                if (stopped) return false
                if (timeCapped.get()) {
                    more.set(true)
                    return false
                }
                val parts = if (isFirst && !whole) SpeechText.splitFirst(sentence) else listOf(sentence)
                isFirst = false
                try {
                    val engine = engine()
                    // Let the reply breathe: a silent gap between sentences. It is not counted toward the
                    // time cap and (being marked silent) does not register as spoken audio or move the meter.
                    if (spokeAny && gapMs > 0 && !stopped) {
                        val gapSamples = (gapMs.toLong() * engine.sampleRate / 1000L).toInt()
                        if (gapSamples > 0) audio.trySend(Chunk(FloatArray(gapSamples), engine.sampleRate, silent = true))
                    }
                    spokeAny = true
                    for (part in parts) {
                        if (stopped || timeCapped.get()) break
                        engine.synth(part) { chunk ->
                            if (stopped) return@synth false
                            val rate = engine.sampleRate
                            val room = ((maxSeconds - seconds) * rate).toLong()
                            if (room <= 0) {
                                timeCapped.set(true)
                                more.set(true)
                                return@synth false
                            }
                            val out = if (chunk.size > room) chunk.copyOf(room.toInt()) else chunk
                            seconds += out.size.toDouble() / rate
                            audio.trySend(Chunk(out, rate))
                            if (out.size < chunk.size) {
                                timeCapped.set(true)
                                more.set(true)
                                false
                            } else {
                                true
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e
                    more.set(true)
                    return false
                }
                if (seconds >= maxSeconds - 1e-9) timeCapped.set(true)
                return true
            }

            try {
                if (whole) {
                    val all = buildList { for (sentence in sentences) add(sentence) }
                    if (all.isNotEmpty() && !stopped) speakOne(all.joinToString(" "))
                } else {
                    for (sentence in sentences) if (!speakOne(sentence)) break
                }
            } finally {
                audio.close()
            }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun play(audio: Channel<Chunk>) {
            // Runs on the audio thread; sink writes block there, never on the synthesis threads.
            var drained = false
            try {
                while (!stopped) {
                    var c = audio.receiveCatching().getOrNull() ?: break
                    _speaking.value = true
                    _playing.value = true
                    while (!stopped) {
                        drained = false
                        if (!c.silent) spoke.set(true)
                        val windowSamples = (c.rate / 20).coerceAtLeast(1)
                        val firstEnd = minOf(windowSamples, c.samples.size)
                        outputPeak = (c.samples.indices step windowSamples)
                            .maxOfOrNull { chunkRms(c.samples, it, minOf(it + windowSamples, c.samples.size)) } ?: 0f
                        _level.value = chunkRms(c.samples, 0, firstEnd)
                        coroutineScope {
                            val levelJob = if (firstEnd < c.samples.size) {
                                launch(synthDispatcher) {
                                    var off = firstEnd
                                    while (!stopped && off < c.samples.size) {
                                        delay(LEVEL_WINDOW_MS)
                                        if (stopped) break
                                        val end = minOf(off + windowSamples, c.samples.size)
                                        _level.value = chunkRms(c.samples, off, end)
                                        off = end
                                    }
                                }
                            } else {
                                null
                            }
                            sink.write(epoch, c.samples, c.rate)
                            levelJob?.cancel()
                        }
                        // A streaming voice may be a moment behind; the track still holds audio, so wait before pausing.
                        val next = select {
                            audio.onReceiveCatching { it.getOrNull() }
                            onTimeout(NEXT_CHUNK_WAIT_MS) { null }
                        }
                        if (next != null) {
                            c = next
                            continue
                        }
                        if (!stopped) {
                            coroutineScope {
                                val decayJob = if (_level.value > MIN_DECAY_LEVEL) {
                                    launch(synthDispatcher) {
                                        var lvl = _level.value
                                        while (!stopped && lvl > MIN_DECAY_LEVEL) {
                                            delay(DRAIN_DECAY_STEP_MS)
                                            lvl *= DRAIN_DECAY_FACTOR
                                            _level.value = if (lvl <= MIN_DECAY_LEVEL) 0f else lvl
                                        }
                                        _level.value = 0f
                                    }
                                } else {
                                    null
                                }
                                sink.drainKeepFocus(epoch)
                                decayJob?.cancel()
                            }
                            _level.value = 0f
                            outputPeak = 0f
                            drained = true
                        }
                        val arrivedDuringDrain = audio.tryReceive().getOrNull()
                        if (arrivedDuringDrain != null) {
                            c = arrivedDuringDrain
                            continue
                        }
                        _playing.value = false
                        break
                    }
                }
                if (!stopped) {
                    if (!drained) sink.drain(epoch) else sink.end(epoch)
                }
            } finally {
                _playing.value = false
                _level.value = 0f
                outputPeak = 0f
            }
        }
    }

    private fun chunkRms(samples: FloatArray, start: Int = 0, end: Int = samples.size): Float {
        val count = end - start
        if (count <= 0) return 0f
        var sum = 0.0
        for (i in start until end) {
            val s = samples[i]
            sum += s * s
        }
        return kotlin.math.sqrt(sum / count).toFloat().coerceIn(0f, 1f)
    }

    private companion object {
        const val LEVEL_WINDOW_MS = 50L
        const val NEXT_CHUNK_WAIT_MS = 200L // under AudioSink's 250 ms track buffer
        const val DRAIN_DECAY_STEP_MS = 35L
        const val DRAIN_DECAY_FACTOR = 0.55f
        const val MIN_DECAY_LEVEL = 0.01f
    }

    private val speakMutex = Mutex()
    private val enterSeq = AtomicLong(0)
    private val stopSeq = AtomicLong(0)
    @Volatile private var current: Session? = null

    /** Test hook: runs after a session is registered, before the sink is begun. */
    internal var afterRegister: (() -> Unit)? = null

    /** Speaks [textFlow] (text deltas, markdown allowed); engine failures are reported in the result, not thrown. */
    suspend fun speakStreaming(
        textFlow: Flow<String>,
        maxSentences: Int = this.maxSentences,
        maxSeconds: Float = this.maxSeconds,
        openingOnly: Boolean = false,
        moreLine: String? = null,
        allLine: String? = null,
    ): SpeechResult {
        val ticket = enterSeq.incrementAndGet()
        val stopSnapshot = stopSeq.get()
        stopCurrent()
        return speakMutex.withLock {
            if (enterSeq.get() != ticket || stopSeq.get() != stopSnapshot) {
                return@withLock SpeechResult(moreOnScreen = true)
            }
            stopCurrent()
            val s = Session(maxSentences, maxSeconds, openingOnly, moreLine, allLine)
            current = s
            afterRegister?.invoke()
            synchronized(s) { if (!s.stopped) s.epoch = sink.begin() }
            var normal = false
            try {
                val r = s.run(textFlow)
                normal = !s.stopped
                r
            } finally {
                // Cancellation, failure or stop: make sure this session's audio and focus are gone.
                if (!normal) sink.stop(s.epoch)
                if (current === s) {
                    current = null
                    _speaking.value = false
                    _playing.value = false
                    _level.value = 0f
                }
            }
        }
    }

    /** Stops speech: flushes the sink immediately and tells synthesis to cease. */
    fun stop() {
        stopSeq.incrementAndGet()
        stopCurrent()
    }

    private fun stopCurrent() {
        val s = current
        if (s != null) {
            synchronized(s) { s.stopped = true }
            s.job?.cancel()
        }
        sink.stop()
        if (s != null && current === s) {
            _speaking.value = false
            _playing.value = false
            _level.value = 0f
        }
    }

    /** Stops and frees the audio thread and sink. The player cannot be reused. */
    fun release() {
        stop()
        sink.release()
        audioExecutor?.shutdown()
    }
}
