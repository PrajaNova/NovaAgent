package com.prajanova.agent.voice.tts

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class Clock {
    @Volatile var now = 0L
}

private class FakeTrack(val rate: Int, val events: MutableList<String>, val clock: Clock) : PcmTrack {
    @Volatile var written = 0L
    @Volatile var paused = false
    @Volatile var released = false
    @Volatile var writeCalls = 0
    /** If set, the first write signals it, blocks until flush() and then accepts half. */
    var blockFirstWrite: CountDownLatch? = null
    val flushed = CountDownLatch(1)
    @Volatile var autoPlay = true // playback head follows the fake clock when true

    override fun play() { paused = false; events.add("play$rate") }
    override fun pause() { paused = true; events.add("pause$rate") }
    override fun flush() { flushed.countDown() }
    override fun write(samples: FloatArray, off: Int, len: Int): Int {
        writeCalls++
        val gate = blockFirstWrite
        if (writeCalls == 1 && gate != null) {
            gate.countDown()
            flushed.await(2, TimeUnit.SECONDS)
            return len / 2
        }
        written += len
        return len
    }
    override val headPosition: Long get() = if (autoPlay) minOf(written, clock.now * rate / 1000) else 0L
    override fun release() { released = true; events.add("release$rate") }
}

private class FakeFocus(val events: MutableList<String>) : FocusControl {
    @Volatile var throwOnRequest = false
    override fun request() {
        if (throwOnRequest) throw IllegalStateException("focus rejected")
        events.add("focus+")
    }
    override fun abandon() { events.add("focus-") }
}

class AudioTrackSinkTest {
    private val events = java.util.Collections.synchronizedList(ArrayList<String>())
    private val clock = Clock()
    private val tracks = java.util.concurrent.CopyOnWriteArrayList<FakeTrack>()
    private var customTrack: ((Int) -> FakeTrack)? = null

    private fun sink(sleeper: (Long) -> Unit = { clock.now += it }) = AudioTrackSink(
        factory = { rate -> (customTrack?.invoke(rate) ?: FakeTrack(rate, events, clock)).also { tracks.add(it) } },
        focus = FakeFocus(events),
        nowMs = { clock.now },
        sleeper = sleeper,
    )

    private fun focusEvents() = events.filter { it.startsWith("focus") }

    @Test
    fun writeIsDroppedUntilBeginAndAfterStop() {
        val s = sink()
        s.write(0, FloatArray(100), 1000)
        assertTrue(tracks.isEmpty())
        val e1 = s.begin()
        s.write(e1, FloatArray(100), 1000)
        assertEquals(100L, tracks.single().written)
        s.stop()
        s.write(e1, FloatArray(100), 1000) // late write from the old session
        assertEquals(100L, tracks.single().written)
        val e2 = s.begin()
        s.write(e1, FloatArray(30), 1000) // stale epoch, dropped
        s.write(e2, FloatArray(50), 1000)
        assertEquals(50L, tracks.last().written)
    }

    @Test
    fun stopDuringBlockedWriteEndsTheOldWriterEvenIfANewSessionBegins() {
        val s = sink()
        val started = CountDownLatch(1)
        customTrack = { rate -> FakeTrack(rate, events, clock).also { it.blockFirstWrite = started } }
        val e1 = s.begin()
        val t = thread { s.write(e1, FloatArray(1000), 1000) }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        s.stop()
        s.begin() // a new session starts before the old writer noticed
        t.join(2000)
        assertFalse(t.isAlive)
        assertEquals(1, tracks.first().writeCalls) // never wrote the remaining half
        assertEquals(0L, tracks.first().written)
    }

    @Test
    fun rateSwitchDrainsTheOldTrackBeforeReleasingIt() {
        val s = sink()
        val e = s.begin()
        s.write(e, FloatArray(2400), 24000) // 100 ms of audio
        s.write(e, FloatArray(2205), 22050)
        assertTrue("old track not fully played", tracks[0].headPosition >= 2400L)
        assertTrue(events.indexOf("release24000") > events.indexOf("pause24000"))
        assertTrue(clock.now >= 100)
        assertEquals(2205L, tracks[1].written)
        assertFalse(tracks[1].released)
    }

    @Test
    fun drainHasADeadlineAndPausesTheTrack() {
        customTrack = { rate -> FakeTrack(rate, events, clock).also { it.autoPlay = false } }
        val s = sink()
        val e = s.begin()
        s.write(e, FloatArray(1000), 1000) // 1 s expected, head never moves
        val t0 = clock.now
        s.drain(e)
        val elapsed = clock.now - t0
        assertTrue("elapsed $elapsed", elapsed in 1500..1600)
        assertTrue(tracks.single().paused)
    }

    @Test
    fun drainReturnsEarlyWhenPlaybackFinishes() {
        val s = sink()
        val e = s.begin()
        s.write(e, FloatArray(500), 1000)
        s.drain(e)
        assertTrue(clock.now in 500..600)
        assertTrue(tracks.single().paused)
    }

    @Test
    fun audioFocusIsHeldWhileSpeaking() {
        val s = sink()
        val e1 = s.begin()
        s.write(e1, FloatArray(10), 1000)
        assertEquals(listOf("focus+"), focusEvents())
        s.drain(e1)
        assertEquals(listOf("focus+", "focus-"), focusEvents())
        val e2 = s.begin()
        s.write(e2, FloatArray(10), 1000)
        s.stop()
        assertEquals(listOf("focus+", "focus-", "focus+", "focus-"), focusEvents())
    }

    @Test
    fun interruptedDrainDoesNotAbandonTheNextSessionsFocus() {
        customTrack = { rate -> FakeTrack(rate, events, clock).also { it.autoPlay = false } }
        lateinit var s: AudioTrackSink
        var e2 = -1
        var first = true
        s = sink(sleeper = {
            clock.now += it
            if (first) { // the drain is interrupted: stop, and a new session begins
                first = false
                s.stop()
                e2 = s.begin()
            }
        })
        val e1 = s.begin()
        s.write(e1, FloatArray(1000), 1000)
        s.drain(e1)
        assertTrue(e2 > e1)
        assertEquals(listOf("focus+", "focus-", "focus+"), focusEvents())
        s.stop(e1) // stale stop from the old session must not touch the new one either
        assertEquals(listOf("focus+", "focus-", "focus+"), focusEvents())
    }

    @Test
    fun beginDoesNotMarkFocusedWhenRequestThrows() {
        val focus = FakeFocus(events).apply { throwOnRequest = true }
        val s = AudioTrackSink(
            factory = { rate -> FakeTrack(rate, events, clock).also { tracks.add(it) } },
            focus = focus,
            nowMs = { clock.now },
            sleeper = { clock.now += it },
        )
        try {
            s.begin()
        } catch (_: IllegalStateException) {
        }
        s.stop()
        assertTrue(focusEvents().isEmpty())

        focus.throwOnRequest = false
        val e = s.begin()
        s.drain(e)
        assertEquals(listOf("focus+", "focus-"), focusEvents())
    }

    @Test
    fun midSessionWriteAfterDrainReacquiresFocus() {
        val s = sink()
        val e = s.begin()
        s.write(e, FloatArray(100), 1000)
        s.drain(e)
        assertEquals(listOf("focus+", "focus-"), focusEvents())

        s.write(e, FloatArray(100), 1000)
        assertEquals(listOf("focus+", "focus-", "focus+"), focusEvents())
        s.drain(e)
        assertEquals(listOf("focus+", "focus-", "focus+", "focus-"), focusEvents())
    }

    @Test
    fun midStreamDrainKeepFocusPausesTrackAndEndReleasesFocus() {
        val s = sink()
        val e = s.begin()
        s.write(e, FloatArray(100), 1000)
        assertEquals(listOf("focus+"), focusEvents())

        s.drainKeepFocus(e)
        assertTrue(tracks.single().paused)
        assertEquals(listOf("focus+"), focusEvents())

        s.write(e, FloatArray(100), 1000)
        assertFalse(tracks.single().paused)
        s.drainKeepFocus(e)
        assertTrue(tracks.single().paused)
        assertEquals(listOf("focus+"), focusEvents())

        s.end(e)
        assertEquals(listOf("focus+", "focus-"), focusEvents())
    }
}
