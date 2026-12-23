package com.prajanova.agent.voice.wake

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Process
import android.util.Log
import com.prajanova.agent.voice.audio.MicException
import com.prajanova.agent.voice.audio.MicOwner
import com.prajanova.agent.voice.audio.MicStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class WakeState { Off, Waiting, Paused }

enum class PauseReason { Call, MicBusy, BatterySaver, ScreenOff, VoiceInUse }

/**
 * Listens for the wake phrase through [WakeGate], coordinating exclusive microphone access with
 * [micOwner], pausing on [pauseSignals] or mic contention, and backing off on [MicException.MicBusy]
 * or [MicException.Silenced].
 */
class WakeListener(
    private val scope: CoroutineScope,
    private val micFactory: () -> MicStream,
    private val gateFactory: () -> WakeGate,
    private val pauseSignals: Flow<PauseReason?>,
    private val onWake: () -> Unit,
    private val idleUnload: () -> Unit = {},
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val micOwner: MicOwner = MicOwner.shared,
    private val playBeep: () -> Unit = ::playDefaultBeep,
    private val log: (String, Throwable?) -> Unit = { msg, err -> Log.w(TAG, msg, err) },
    private val statsLog: ((WakeStats) -> Unit)? = null,
    private val cpuMs: () -> Long = Process::getElapsedCpuTime,
    private val timingLog: ((String) -> Unit)? = null,
    private val rawTap: ((FloatArray) -> Unit)? = null,
) {
    private class WakeHit : CancellationException("wake hit")

    private val _state = MutableStateFlow(WakeState.Off)
    val state: StateFlow<WakeState> = _state.asStateFlow()

    private var runJob: Job? = null
    private var idleJob: Job? = null
    private var idleUnloaded = false
    private var backoffMs = 0L

    private class MinuteAccumulator {
        val stats = WakeStats()
        var hits = 0L
        var cpuMs = 0L
    }

    fun start() {
        if (runJob?.isActive == true) return
        backoffMs = 0L
        idleUnloaded = false
        runJob = scope.launch {
            val timerScope = this
            var wakeJob: Job? = null
            var gate: WakeGate? = null
            val minute = MinuteAccumulator()
            val obtainGate: () -> WakeGate = {
                val existing = gate
                if (existing == null) {
                    gateFactory().also { gate = it }
                } else {
                    existing.reset()
                    existing
                }
            }

            try {
                effectivePause().collect { reason ->
                    if (reason != null) {
                        wakeJob?.cancelAndJoin()
                        wakeJob = null
                        cancelIdleTimer()
                        if (reason == PauseReason.VoiceInUse) {
                            idleUnloaded = false
                        }
                        _state.value = WakeState.Paused
                    } else if (wakeJob?.isActive != true) {
                        wakeJob = launch { runWakeLoop(timerScope, obtainGate, minute) }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    wakeJob?.cancelAndJoin()
                    wakeJob = null
                    cancelIdleTimer()
                    try {
                        gate?.close()
                    } catch (t: Throwable) {
                        log("Failed to close wake gate", t)
                    }
                    gate = null
                    _state.value = WakeState.Off
                }
            }
        }
    }

    fun stop() {
        runJob?.cancel()
        runJob = null
        cancelIdleTimer()
        idleUnloaded = false
        backoffMs = 0L
        _state.value = WakeState.Off
    }

    private fun effectivePause(): Flow<PauseReason?> = combine(
        pauseSignals.onStart { if (pauseSignals !is StateFlow<*>) emit(null) },
        micOwner.owner,
    ) { signal, owner ->
        when {
            owner == MicOwner.Who.VOICE -> PauseReason.VoiceInUse
            signal != null -> signal
            else -> null
        }
    }.distinctUntilChanged()

    private suspend fun runWakeLoop(
        timerScope: CoroutineScope,
        obtainGate: () -> WakeGate,
        minute: MinuteAccumulator,
    ) {
        while (currentCoroutineContext().isActive) {
            if (!micOwner.tryClaimWake()) {
                cancelIdleTimer()
                _state.value = WakeState.Paused
                micOwner.owner.first { it != MicOwner.Who.VOICE }
                continue
            }

            var woke = false
            var retryDelayMs = 0L
            var segmentCpuStartMs = -1L
            try {
                val gate = obtainGate()
                val mic = micFactory()
                _state.value = WakeState.Waiting
                if (timingLog != null) {
                    segmentCpuStartMs = cpuMs()
                }
                startIdleTimer(timerScope)
                var goodAudioStartMs = -1L
                var framesSinceStats = 0

                try {
                    mic.frames().collect { frame ->
                        val now = clockMs()
                        if (goodAudioStartMs < 0L) {
                            goodAudioStartMs = now
                        } else if (backoffMs > 0L && now - goodAudioStartMs >= GOOD_AUDIO_RESET_MS) {
                            backoffMs = 0L
                        }
                        if (_state.value == WakeState.Waiting) {
                            rawTap?.invoke(frame)
                        }
                        val isHit = gate.accept(frame)
                        if (_state.value == WakeState.Waiting && (statsLog != null || timingLog != null)) {
                            framesSinceStats++
                            if (isHit) minute.hits++
                            val emitStats = statsLog != null && framesSinceStats >= STATS_INTERVAL_FRAMES
                            val emitMinute = timingLog != null &&
                                (minute.stats.frames + gate.stats.frames) >= STATS_MINUTE_FRAMES
                            if (emitStats || emitMinute || (isHit && timingLog != null)) {
                                val snap = gate.stats.snapshotAndReset()
                                framesSinceStats = 0
                                if (emitStats) {
                                    statsLog(snap)
                                }
                                if (timingLog != null) {
                                    minute.stats.frames += snap.frames
                                    minute.stats.vadFrames += snap.vadFrames
                                    minute.stats.kwsFrames += snap.kwsFrames
                                    if (minute.stats.frames >= STATS_MINUTE_FRAMES) {
                                        val nowCpu = cpuMs()
                                        val deltaCpu = minute.cpuMs + (nowCpu - segmentCpuStartMs)
                                        timingLog(
                                            "wake frames=${minute.stats.frames} vad=${minute.stats.vadFrames} " +
                                                "kws=${minute.stats.kwsFrames} hits=${minute.hits} cpuMs=$deltaCpu",
                                        )
                                        minute.stats.snapshotAndReset()
                                        minute.hits = 0L
                                        minute.cpuMs = 0L
                                        segmentCpuStartMs = nowCpu
                                    }
                                }
                            }
                        }
                        if (isHit) {
                            woke = true
                            throw WakeHit()
                        }
                    }
                } catch (_: WakeHit) {
                    // Normal wake exit: mic.frames() has closed its AudioRecord before unwinding.
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MicException) {
                cancelIdleTimer()
                _state.value = WakeState.Paused
                retryDelayMs = if (e is MicException.MicBusy || e is MicException.Silenced) {
                    backoffMs = nextBackoffMs(backoffMs)
                    backoffMs
                } else {
                    MAX_BACKOFF_MS
                }
            } catch (e: Exception) {
                log("Unexpected wake listener error", e)
                cancelIdleTimer()
                _state.value = WakeState.Paused
                retryDelayMs = MAX_BACKOFF_MS
            } finally {
                if (segmentCpuStartMs >= 0L) {
                    minute.cpuMs += cpuMs() - segmentCpuStartMs
                }
                micOwner.releaseWake()
            }

            if (woke) {
                cancelIdleTimer()
                idleUnloaded = false
                _state.value = WakeState.Paused
                playBeep()
                onWake()
                // Give onWake() a moment to claim VOICE; if it doesn't, resume listening so we don't go deaf.
                delay(HIT_RESUME_DELAY_MS)
                continue
            }

            if (retryDelayMs == 0L) {
                retryDelayMs = INITIAL_BACKOFF_MS
            }
            delay(retryDelayMs)
        }
    }

    private fun startIdleTimer(timerScope: CoroutineScope) {
        if (idleUnloaded || idleJob?.isActive == true) return
        idleJob = timerScope.launch {
            delay(IDLE_UNLOAD_MS)
            if (_state.value == WakeState.Waiting && !idleUnloaded) {
                idleUnloaded = true
                idleUnload()
            }
        }
    }

    private fun cancelIdleTimer() {
        idleJob?.cancel()
        idleJob = null
    }

    companion object {
        const val TAG = "NovaWake"
        const val IDLE_UNLOAD_MS = 60_000L
        const val INITIAL_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val GOOD_AUDIO_RESET_MS = 30_000L
        internal const val STATS_MINUTE_FRAMES = 1_875L // 60 s at 32 ms per 512-sample frame
        private const val HIT_RESUME_DELAY_MS = 500L
        private const val STATS_INTERVAL_FRAMES = 63 // ~2 s at 32 ms per 512-sample frame
        private const val BEEP_VOLUME = 60
        private const val BEEP_DURATION_MS = 120

        internal fun nextBackoffMs(current: Long): Long =
            if (current <= 0L) INITIAL_BACKOFF_MS else (current * 2L).coerceAtMost(MAX_BACKOFF_MS)

        private fun playDefaultBeep() {
            try {
                val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, BEEP_VOLUME)
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_DURATION_MS)
                Thread {
                    try {
                        Thread.sleep(BEEP_DURATION_MS.toLong() + 50L)
                    } catch (_: InterruptedException) {
                    } finally {
                        try {
                            tone.release()
                        } catch (_: Throwable) {
                        }
                    }
                }.apply { isDaemon = true }.start()
            } catch (_: Throwable) {
            }
        }
    }
}
