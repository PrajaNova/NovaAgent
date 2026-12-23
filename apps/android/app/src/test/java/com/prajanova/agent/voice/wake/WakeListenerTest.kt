package com.prajanova.agent.voice.wake

import com.prajanova.agent.voice.audio.MicException
import com.prajanova.agent.voice.audio.MicOwner
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.vad.VadEngine
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeListenerTest {

    private class FakeVad(private val speech: Boolean = false) : VadEngine, AutoCloseable {
        var resets = 0
        var closes = 0
        override fun accept(samples: FloatArray): Boolean = speech
        override fun reset() { resets++ }
        override fun close() { closes++ }
    }

    private class FakeKws(private val hitOnCall: Int = -1) : KeywordEngine {
        var calls = 0
        var resets = 0
        var closes = 0
        override fun accept(samples: FloatArray): Boolean = calls++ == hitOnCall
        override fun finish(): Boolean = false
        override fun reset() { resets++ }
        override fun close() { closes++ }
    }

    private class ControlledMic(
        private val onOpen: () -> Unit = {},
        private val onClose: () -> Unit = {},
        private val body: suspend kotlinx.coroutines.flow.FlowCollector<FloatArray>.() -> Unit = {
            awaitCancellation()
        },
    ) : MicStream {
        override val aecActive: Boolean = false
        var active: Boolean = false
            private set

        override fun frames(): Flow<FloatArray> = flow {
            active = true
            onOpen()
            try {
                body()
            } finally {
                active = false
                onClose()
            }
        }
    }

    private fun alwaysPassGate(hitOnCall: Int = -1): WakeGate = WakeGate(
        vad = FakeVad(speech = true),
        kws = FakeKws(hitOnCall = hitOnCall),
        minRms = 0f,
    )

    @Test
    fun wakeMicClosedWhileConversationOwnsMic() = runTest {
        val owner = MicOwner()
        var micActive = false
        val opens = AtomicInteger()
        val closes = AtomicInteger()
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    onOpen = {
                        micActive = true
                        opens.incrementAndGet()
                    },
                    onClose = {
                        micActive = false
                        closes.incrementAndGet()
                    },
                )
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertTrue(micActive)
        assertEquals(1, opens.get())
        assertEquals(MicOwner.Who.WAKE, owner.owner.value)

        val claimJob = launch { owner.claimVoice() }
        runCurrent()
        assertTrue("claimVoice must finish once wake mic closes", claimJob.isCompleted)
        assertFalse("wake mic must be closed while voice owns mic", micActive)
        assertEquals(1, closes.get())
        assertEquals(WakeState.Paused, listener.state.value)
        assertEquals(MicOwner.Who.VOICE, owner.owner.value)

        owner.releaseVoice()
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertTrue(micActive)
        assertEquals(2, opens.get())
        assertEquals(MicOwner.Who.WAKE, owner.owner.value)

        listener.stop()
        runCurrent()
        assertFalse(micActive)
        assertNull(owner.owner.value)
        assertEquals(WakeState.Off, listener.state.value)
    }

    @Test
    fun voiceClaimSuspendsUntilWakeMicFinishesClosing() = runTest {
        val owner = MicOwner()
        val allowClose = CompletableDeferred<Unit>()
        var wakeClosed = false
        var voiceOpenedAfterWakeClosed = false
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    body = {
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                allowClose.await()
                                wakeClosed = true
                            }
                        }
                    },
                )
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        assertEquals(MicOwner.Who.WAKE, owner.owner.value)

        val voiceJob = launch {
            owner.claimVoice()
            voiceOpenedAfterWakeClosed = wakeClosed
            owner.releaseVoice()
        }
        runCurrent()
        assertFalse("claimVoice must suspend until wake releases its mic", voiceJob.isCompleted)
        assertFalse(wakeClosed)

        allowClose.complete(Unit)
        runCurrent()
        assertTrue(voiceJob.isCompleted)
        assertTrue(wakeClosed)
        assertTrue(voiceOpenedAfterWakeClosed)

        listener.stop()
        runCurrent()
    }

    @Test
    fun pausesInCallAndResumes() = runTest {
        val owner = MicOwner()
        val pause = MutableSharedFlow<PauseReason?>(extraBufferCapacity = 4)
        var micActive = false
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    onOpen = { micActive = true },
                    onClose = { micActive = false },
                )
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = pause,
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertTrue(micActive)

        pause.emit(PauseReason.Call)
        runCurrent()
        assertEquals(WakeState.Paused, listener.state.value)
        assertFalse(micActive)

        pause.emit(null)
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertTrue(micActive)

        listener.stop()
        runCurrent()
    }

    @Test
    fun initialPauseSignalDoesNotOpenMic() = runTest {
        val owner = MicOwner()
        val pause = MutableStateFlow<PauseReason?>(PauseReason.Call)
        var opens = 0
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                opens++
                ControlledMic()
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = pause,
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Paused, listener.state.value)
        assertEquals(0, opens)

        pause.value = null
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertEquals(1, opens)

        listener.stop()
        runCurrent()
    }

    @Test
    fun micBusyBacksOffNotSpins() = runTest {
        val owner = MicOwner()
        var opens = 0
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                opens++
                ControlledMic(body = { throw MicException.MicBusy() })
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Paused, listener.state.value)
        assertEquals(1, opens)

        advanceTimeBy(30_000L)
        runCurrent()
        // Backoff: 0s (1), 2s (2), 6s (3), 14s (4), 30s (5)
        assertTrue("expected at most 5 opens in 30s, got $opens", opens <= 5)
        assertEquals(5, opens)

        listener.stop()
        runCurrent()
    }

    @Test
    fun backoffResetsAfterThirtySecondsOfGoodAudio() = runTest {
        val owner = MicOwner()
        val openTimes = mutableListOf<Long>()
        var attempt = 0
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                attempt++
                val thisAttempt = attempt
                ControlledMic(
                    onOpen = { openTimes += testScheduler.currentTime },
                    body = {
                        when (thisAttempt) {
                            1, 2 -> throw MicException.MicBusy()
                            3 -> {
                                emit(FloatArray(512) { 0.01f })
                                kotlinx.coroutines.delay(30_000L)
                                emit(FloatArray(512) { 0.01f })
                                throw MicException.Silenced()
                            }
                            else -> awaitCancellation()
                        }
                    },
                )
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        // attempt 1 @ 0 -> backoff 2s
        advanceTimeBy(2_000L)
        runCurrent()
        // attempt 2 @ 2_000 -> backoff 4s
        advanceTimeBy(4_000L)
        runCurrent()
        // attempt 3 @ 6_000 -> good audio for 30s, resets backoff, then Silenced @ 36_000 -> backoff 2s (not 8s)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(3, openTimes.size)
        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(3, openTimes.size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(4, openTimes.size)
        assertEquals(38_000L, openTimes[3])

        listener.stop()
        runCurrent()
    }

    @Test
    fun hitCallsOnWakeOnce() = runTest {
        val owner = MicOwner()
        var micActive = false
        var micActiveAtBeep = true
        var micActiveAtWake = true
        var ownerAtWake: MicOwner.Who? = MicOwner.Who.WAKE
        var beeps = 0
        var wakes = 0
        val events = mutableListOf<String>()
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    onOpen = {
                        micActive = true
                        events += "open"
                    },
                    onClose = {
                        micActive = false
                        events += "close"
                    },
                    body = {
                        emit(FloatArray(512) { 0.5f })
                        awaitCancellation()
                    },
                )
            },
            gateFactory = { alwaysPassGate(hitOnCall = 0) },
            pauseSignals = emptyFlow(),
            onWake = {
                wakes++
                micActiveAtWake = micActive
                ownerAtWake = owner.owner.value
                events += "wake"
            },
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {
                beeps++
                micActiveAtBeep = micActive
                events += "beep"
            },
        )

        listener.start()
        runCurrent()

        assertEquals(1, wakes)
        assertEquals(1, beeps)
        assertFalse(micActiveAtBeep)
        assertFalse(micActiveAtWake)
        assertNull(ownerAtWake)
        assertEquals(listOf("open", "close", "beep", "wake"), events)

        listener.stop()
        runCurrent()
    }

    @Test
    fun idleUnloadAfterSixtySeconds() = runTest {
        val owner = MicOwner()
        var unloads = 0
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = { ControlledMic() },
            gateFactory = { alwaysPassGate() },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = { unloads++ },
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)

        advanceTimeBy(59_999L)
        runCurrent()
        assertEquals(0, unloads)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, unloads)

        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(1, unloads)

        listener.stop()
        runCurrent()
    }

    @Test
    fun gateCreatedOncePerStartAndClosedOnStop() = runTest {
        val owner = MicOwner()
        val pause = MutableSharedFlow<PauseReason?>(extraBufferCapacity = 4)
        var gateCreates = 0
        val vad = FakeVad(speech = false)
        val kws = FakeKws()
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = { ControlledMic() },
            gateFactory = {
                gateCreates++
                WakeGate(vad = vad, kws = kws, minRms = 0f)
            },
            pauseSignals = pause,
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
            log = { _, _ -> },
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertEquals(1, gateCreates)
        assertEquals(0, vad.closes)
        assertEquals(0, kws.closes)

        repeat(2) {
            pause.emit(PauseReason.Call)
            runCurrent()
            assertEquals(WakeState.Paused, listener.state.value)
            pause.emit(null)
            runCurrent()
            assertEquals(WakeState.Waiting, listener.state.value)
        }

        assertEquals(1, gateCreates)
        assertEquals(2, vad.resets)
        assertEquals(2, kws.resets)
        assertEquals(0, vad.closes)
        assertEquals(0, kws.closes)

        listener.stop()
        runCurrent()
        assertEquals(WakeState.Off, listener.state.value)
        assertEquals(1, gateCreates)
        assertEquals(1, vad.closes)
        assertEquals(1, kws.closes)
    }

    @Test
    fun unexpectedErrorPausesAndRetries() = runTest {
        val owner = MicOwner()
        var gateCreates = 0
        val vad = FakeVad(speech = false)
        val kws = FakeKws()
        val logged = mutableListOf<Throwable?>()
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = { ControlledMic() },
            gateFactory = {
                gateCreates++
                if (gateCreates == 1) throw IllegalArgumentException("bad gate")
                WakeGate(vad = vad, kws = kws, minRms = 0f)
            },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
            log = { _, err -> logged += err },
        )

        listener.start()
        runCurrent()
        assertEquals(WakeState.Paused, listener.state.value)
        assertEquals(1, gateCreates)
        assertEquals(1, logged.size)
        assertTrue(logged[0] is IllegalArgumentException)

        advanceTimeBy(WakeListener.MAX_BACKOFF_MS - 1L)
        runCurrent()
        assertEquals(WakeState.Paused, listener.state.value)
        assertEquals(1, gateCreates)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(WakeState.Waiting, listener.state.value)
        assertEquals(2, gateCreates)

        listener.stop()
        runCurrent()
        assertEquals(1, vad.closes)
        assertEquals(1, kws.closes)
    }

    @Test
    fun timingLogsOneLinePerMinuteWithDeltas() = runTest {
        val owner = MicOwner()
        var cpu = 100L
        val timingLines = mutableListOf<String>()
        val statsSnapshots = mutableListOf<WakeStats>()
        val speechFrame = FloatArray(512) { 0.5f }
        val loudFrame = FloatArray(512) { 0.2f }
        val quietFrame = FloatArray(512)
        val vad = object : VadEngine {
            override fun accept(samples: FloatArray): Boolean = samples === speechFrame
            override fun reset() {}
        }
        // Hit on the 10th KWS call (the last of the 10 pre-roll frames at onset).
        val kws = FakeKws(hitOnCall = 9)
        var emitted = 0
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    body = {
                        while (emitted < WakeListener.STATS_MINUTE_FRAMES * 2) {
                            val idx = emitted++
                            val frame = when {
                                idx in 0 until 100 -> loudFrame
                                idx == 100 -> speechFrame
                                idx in 1_885 until 1_890 -> loudFrame
                                else -> quietFrame
                            }
                            if (idx == 1_874) cpu = 142L
                            if (idx == 3_749) cpu = 157L
                            emit(frame)
                        }
                        awaitCancellation()
                    },
                )
            },
            gateFactory = { WakeGate(vad = vad, kws = kws, minRms = 0.05f, floorAdapt = 0f) },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
            statsLog = { statsSnapshots += it },
            cpuMs = { cpu },
            timingLog = { timingLines += it },
        )

        listener.start()
        runCurrent()
        // Advance past the post-hit resume delay so the listener reopens and finishes both minutes.
        advanceTimeBy(1_000L)
        runCurrent()

        assertTrue("expected 2 s statsLog snapshots to have run", statsSnapshots.isNotEmpty())
        assertEquals(
            listOf(
                "wake frames=1875 vad=101 kws=10 hits=1 cpuMs=42",
                "wake frames=1875 vad=5 kws=0 hits=0 cpuMs=15",
            ),
            timingLines,
        )

        listener.stop()
        runCurrent()
    }

    @Test
    fun noTimingLogWhenLoggerIsNull() = runTest {
        val owner = MicOwner()
        var cpuCalls = 0
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    body = {
                        repeat(WakeListener.STATS_MINUTE_FRAMES.toInt() * 2) {
                            emit(FloatArray(512))
                        }
                        awaitCancellation()
                    },
                )
            },
            gateFactory = { alwaysPassGate() },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
            cpuMs = {
                cpuCalls++
                10L
            },
            timingLog = null,
        )

        listener.start()
        runCurrent()

        assertEquals(0, cpuCalls)

        listener.stop()
        runCurrent()
    }

    @Test
    fun rawTapReceivesFramesBeforeGateWhileWaiting() = runTest {
        val owner = MicOwner()
        val events = mutableListOf<String>()
        val f1 = FloatArray(512) { 0.001f }
        val f2 = FloatArray(512) { 0.002f }
        val vad = object : VadEngine {
            override fun accept(samples: FloatArray): Boolean {
                events += "vad:${samples[0]}"
                return false
            }
            override fun reset() {}
        }
        val listener = WakeListener(
            scope = backgroundScope,
            micFactory = {
                ControlledMic(
                    body = {
                        emit(f1)
                        emit(f2)
                        awaitCancellation()
                    },
                )
            },
            gateFactory = { WakeGate(vad = vad, kws = FakeKws(), minRms = 0f, floorAdapt = 0f) },
            pauseSignals = emptyFlow(),
            onWake = {},
            idleUnload = {},
            clockMs = { testScheduler.currentTime },
            micOwner = owner,
            playBeep = {},
            rawTap = { frame -> events += "tap:${frame[0]}" },
        )

        listener.start()
        runCurrent()

        assertEquals(listOf("tap:0.001", "vad:0.001", "tap:0.002", "vad:0.002"), events)

        listener.stop()
        runCurrent()
    }
}
