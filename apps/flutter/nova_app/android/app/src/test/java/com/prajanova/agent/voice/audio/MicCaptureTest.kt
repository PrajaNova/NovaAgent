package com.prajanova.agent.voice.audio

import android.Manifest
import android.app.Application
import android.media.AudioRecord
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class MicCaptureTest {

    private lateinit var app: Application

    /** Serves [chunks] then reports a dead object (mic lost). Reads happen on the audio thread. */
    private class FakeAudioInput(
        private val chunks: ArrayDeque<ShortArray>,
    ) : MicCapture.AudioInput {
        @Volatile var stopped = false
            private set
        @Volatile var released = false
            private set
        val exhausted = CompletableDeferred<Unit>()

        private var offsetInChunk = 0

        override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
            while (true) {
                val head = chunks.firstOrNull() ?: run {
                    exhausted.complete(Unit)
                    return AudioRecord.ERROR_DEAD_OBJECT
                }
                val available = head.size - offsetInChunk
                if (available <= 0) {
                    chunks.removeFirst()
                    offsetInChunk = 0
                    continue
                }
                val toCopy = minOf(size, available)
                System.arraycopy(head, offsetInChunk, buffer, offset, toCopy)
                offsetInChunk += toCopy
                if (offsetInChunk >= head.size) {
                    chunks.removeFirst()
                    offsetInChunk = 0
                }
                return toCopy
            }
        }

        override fun stop() {
            stopped = true
        }

        override fun release() {
            released = true
        }
    }

    /** Endless frames filled with [sample]; [silencedAfter] frames later reports client silencing. */
    private class EndlessInput(
        private val sample: Short,
        private val silencedAfter: Int = Int.MAX_VALUE,
        override val aecActive: Boolean = false,
    ) : MicCapture.AudioInput {
        @Volatile var stopped = false
        @Volatile var released = false
        val reads = AtomicInteger()

        override val isSilenced: Boolean get() = reads.get() >= silencedAfter

        override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
            buffer.fill(sample, offset, offset + size)
            reads.incrementAndGet()
            Thread.sleep(1)
            return size
        }

        override fun stop() {
            stopped = true
        }

        override fun release() {
            released = true
        }
    }

    private fun frames(n: Int, value: (Int) -> Short) = ArrayDeque(List(n) { i -> ShortArray(512) { value(i) } })

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun permissionDeniedThrowsTypedError() = runBlocking {
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        var factoryCalled = false
        val mic = MicCapture(app, audioInputFactory = {
            factoryCalled = true
            error("Factory must not be called without RECORD_AUDIO")
        })

        try {
            mic.frames().toList()
            fail("Expected MicException.PermissionDenied")
        } catch (_: MicException.PermissionDenied) {
            assertTrue(!factoryCalled)
        }
    }

    @Test
    fun frameSizingAssemblesExact32msFramesAndNormalizesPcm16() = runBlocking {
        // 200 + 200 + 300 + 324 = 1024 shorts => exactly 2 frames of 512 samples
        val allSamples = ShortArray(1024) { i ->
            when (i) {
                0 -> Short.MIN_VALUE
                2 -> Short.MAX_VALUE
                512 -> 16384
                else -> 0
            }
        }
        val input = FakeAudioInput(
            ArrayDeque(
                listOf(
                    allSamples.copyOfRange(0, 200),
                    allSamples.copyOfRange(200, 400),
                    allSamples.copyOfRange(400, 700),
                    allSamples.copyOfRange(700, 1024),
                ),
            ),
        )
        val mic = MicCapture(app, audioInputFactory = { input })

        val frames = withTimeout(5_000) { mic.frames().take(2).toList() }

        assertEquals(2, frames.size)
        assertEquals(512, frames[0].size)
        assertEquals(512, frames[1].size)
        assertEquals(-1.0f, frames[0][0], 1e-6f)
        assertEquals(0.0f, frames[0][1], 1e-6f)
        assertEquals(Short.MAX_VALUE / 32768f, frames[0][2], 1e-6f)
        assertEquals(0.5f, frames[1][0], 1e-6f)
        assertTrue(input.stopped)
        assertTrue(input.released)
    }

    @Test
    fun framesPerReadSplitsIntoFrames() = runBlocking {
        val dataReadSizes = mutableListOf<Int>()
        val chunk = ShortArray(4096) { i -> ((i / 512) * 1000 + 1).toShort() }
        val backing = FakeAudioInput(ArrayDeque(listOf(chunk)))
        val input = object : MicCapture.AudioInput by backing {
            override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                val n = backing.read(buffer, offset, size)
                if (n > 0) synchronized(dataReadSizes) { dataReadSizes += size }
                return n
            }
        }
        val mic = MicCapture(app, audioInputFactory = { input }, framesPerRead = 8)

        val frames = withTimeout(5_000) { mic.frames().take(8).toList() }

        assertEquals(8, frames.size)
        synchronized(dataReadSizes) {
            assertEquals(listOf(4096), dataReadSizes)
        }
        for (i in 0 until 8) {
            assertEquals(512, frames[i].size)
            assertEquals((i * 1000 + 1) / 32768f, frames[i][0], 1e-6f)
        }
        assertTrue(backing.stopped)
        assertTrue(backing.released)
    }

    @Test
    fun cancelReleasesMic() = runBlocking {
        val firstFrame = CompletableDeferred<Unit>()
        val input = EndlessInput(sample = 100)
        val mic = MicCapture(app, audioInputFactory = { input })

        val job = launch { mic.frames().collect { firstFrame.complete(Unit) } }

        withTimeout(2_000) { firstFrame.await() }
        job.cancelAndJoin()

        assertTrue(input.stopped)
        assertTrue(input.released)
    }

    @Test
    fun errorMappingHandlesBusyHardwareAndSecurityErrors() = runBlocking {
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR_DEAD_OBJECT) is MicException.MicBusy)
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR_INVALID_OPERATION) is MicException.MicBusy)
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR_BAD_VALUE) is MicException.Unavailable)
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR) is MicException.Unavailable)
        assertTrue(MicCapture.mapMinBufferError(AudioRecord.ERROR_BAD_VALUE) is MicException.Unavailable)

        val busyMic = MicCapture(app, audioInputFactory = { throw IllegalStateException("AudioRecord in use") })
        try {
            busyMic.frames().toList()
            fail("Expected MicException.MicBusy")
        } catch (_: MicException.MicBusy) {
        }

        val deniedMic = MicCapture(app, audioInputFactory = { throw SecurityException("Permission revoked") })
        try {
            deniedMic.frames().toList()
            fail("Expected MicException.PermissionDenied")
        } catch (_: MicException.PermissionDenied) {
        }
    }

    @Test
    fun readFailureMidStreamDeliversQueuedFramesThenThrowsMicBusy() = runBlocking {
        val input = FakeAudioInput(frames(1) { 1 })
        val mic = MicCapture(app, audioInputFactory = { input })

        val received = mutableListOf<FloatArray>()
        try {
            withTimeout(5_000) { mic.frames().collect { received.add(it) } }
            fail("Expected MicException.MicBusy")
        } catch (_: MicException.MicBusy) {
        }

        assertEquals(1, received.size)
        assertTrue(input.stopped)
        assertTrue(input.released)
    }

    @Test
    fun consecutiveAllZeroFramesThrowSilenced() = runBlocking {
        val input = EndlessInput(sample = 0)
        val mic = MicCapture(app, audioInputFactory = { input })

        var count = 0
        try {
            withTimeout(10_000) { mic.frames().collect { count++ } }
            fail("Expected MicException.Silenced")
        } catch (_: MicException.Silenced) {
        }

        // Detection fires on the SILENT_FRAME_LIMIT-th zero frame, which is not delivered.
        assertEquals(MicCapture.SILENT_FRAME_LIMIT, input.reads.get())
        assertTrue(count < MicCapture.SILENT_FRAME_LIMIT)
        assertTrue(input.released)
    }

    @Test
    fun nonZeroFramesResetTheSilenceCounter() = runBlocking {
        // limit-1 zero frames, one non-zero frame, limit-1 zero frames, then mic lost: never Silenced.
        val limit = MicCapture.SILENT_FRAME_LIMIT
        val input = FakeAudioInput(frames(2 * limit - 1) { i -> if (i == limit - 1) 7 else 0 })
        val mic = MicCapture(app, audioInputFactory = { input }, queueCapacity = 4 * limit)

        val received = mutableListOf<FloatArray>()
        try {
            withTimeout(5_000) { mic.frames().collect { received.add(it) } }
            fail("Expected MicException.MicBusy at end of data")
        } catch (_: MicException.MicBusy) {
        }
        assertEquals(2 * limit - 1, received.size)
    }

    @Test
    fun clientSilencedByPlatformThrowsSilenced() = runBlocking {
        val input = EndlessInput(sample = 500, silencedAfter = 3)
        val mic = MicCapture(app, audioInputFactory = { input })

        try {
            withTimeout(5_000) { mic.frames().collect {} }
            fail("Expected MicException.Silenced")
        } catch (_: MicException.Silenced) {
        }
        assertTrue(input.released)
    }

    @Test
    fun readsRunOnAnUrgentAudioPriorityThread() = runBlocking {
        var priority = Int.MIN_VALUE
        var threadName = ""
        val input = object : MicCapture.AudioInput {
            override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                priority = Process.getThreadPriority(Process.myTid())
                threadName = Thread.currentThread().name
                buffer.fill(9, offset, offset + size)
                return size
            }

            override fun stop() {}

            override fun release() {}
        }
        val mic = MicCapture(app, audioInputFactory = { input })

        withTimeout(5_000) { mic.frames().take(1).toList() }

        assertEquals(Process.THREAD_PRIORITY_URGENT_AUDIO, priority)
        assertTrue(threadName, threadName.startsWith(MicCapture.AUDIO_THREAD_NAME))
    }

    @Test
    fun slowConsumerDropsOldestFramesAndCountsThem() = runBlocking {
        val total = 20
        val input = FakeAudioInput(frames(total) { i -> (i + 1).toShort() })
        val mic = MicCapture(app, audioInputFactory = { input }, queueCapacity = 4)

        val received = mutableListOf<Int>()
        try {
            withTimeout(5_000) {
                mic.frames().collect { frame ->
                    // Stall until the reader has produced every frame.
                    input.exhausted.await()
                    received += Math.round(frame[0] * 32768f)
                }
            }
            fail("Expected MicException.MicBusy at end of data")
        } catch (_: MicException.MicBusy) {
        }

        assertTrue("expected drops, got ${mic.droppedFrames}", mic.droppedFrames > 0)
        assertEquals(total.toLong(), received.size + mic.droppedFrames)
        assertEquals(total, received.last())
        assertEquals(received.sorted(), received)
    }

    @Test
    fun audioSourceUsesVoiceCommunicationWhenEchoCancelRequested() {
        assertEquals(
            android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MicCapture.audioSourceFor(echoCancel = false),
        )
        assertEquals(
            android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MicCapture.audioSourceFor(echoCancel = true),
        )
    }

    @Test
    fun noiseSuppressorAttachesOnlyWhenEnabledAndAvailable() {
        var released = false
        val fake = object : MicCapture.AecHandle {
            override val active = true
            override fun release() { released = true }
        }
        var sid = -1
        val h = MicCapture.attachNoiseSuppressor(
            audioSessionId = 7, enabled = true, isAvailable = { true }, create = { id -> sid = id; fake },
        )
        assertEquals(7, sid)
        assertTrue(h?.active == true)
        h?.release()
        assertTrue(released)

        assertEquals(null, MicCapture.attachNoiseSuppressor(7, enabled = false, isAvailable = { true }, create = { error("no") }))
        assertEquals(null, MicCapture.attachNoiseSuppressor(7, enabled = true, isAvailable = { false }, create = { error("no") }))
        assertEquals(null, MicCapture.attachNoiseSuppressor(7, enabled = true, isAvailable = { true }, create = { throw RuntimeException("boom") }))
    }

    @Test
    fun automaticGainControlAttachesOnlyWhenEnabledAndAvailable() {
        val fake = object : MicCapture.AecHandle {
            override val active = true
            override fun release() {}
        }
        var sid = -1
        val h = MicCapture.attachAgc(
            audioSessionId = 9, enabled = true, isAvailable = { true }, create = { id -> sid = id; fake },
        )
        assertEquals(9, sid)
        assertTrue(h?.active == true)

        assertEquals(null, MicCapture.attachAgc(9, enabled = false, isAvailable = { true }, create = { error("no") }))
        assertEquals(null, MicCapture.attachAgc(9, enabled = true, isAvailable = { false }, create = { error("no") }))
        assertEquals(null, MicCapture.attachAgc(9, enabled = true, isAvailable = { true }, create = { throw RuntimeException("boom") }))
    }

    @Test
    fun aecIsAttachedAndReleasedWithInputAndAecActiveMirrorsState() = runBlocking {
        var releasedAec = false
        val fakeAec = object : MicCapture.AecHandle {
            override val active: Boolean = true
            override fun release() { releasedAec = true }
        }
        var createdSessionId = -1
        val handle = MicCapture.attachAec(
            audioSessionId = 42,
            echoCancel = true,
            isAvailable = { true },
            create = { id -> createdSessionId = id; fakeAec },
        )
        assertEquals(42, createdSessionId)
        assertTrue(handle?.active == true)
        handle?.release()
        assertTrue(releasedAec)

        val unavailableHandle = MicCapture.attachAec(
            audioSessionId = 42,
            echoCancel = true,
            isAvailable = { false },
            create = { error("Should not create when unavailable") },
        )
        assertEquals(null, unavailableHandle)

        val activeDuringCapture = CompletableDeferred<Boolean>()
        val input = object : MicCapture.AudioInput {
            override val aecActive: Boolean = true
            override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                buffer.fill(5, offset, offset + size)
                return size
            }
            override fun stop() {}
            override fun release() {}
        }
        val mic = MicCapture(app, echoCancel = true, audioInputFactory = { input })
        mic.frames().take(1).collect {
            activeDuringCapture.complete(mic.aecActive)
        }
        assertTrue(activeDuringCapture.await())
        assertTrue(!mic.aecActive)
    }

    @Test
    fun aecInputAllZeroFramesAreNotSilenced() = runBlocking {
        val input = EndlessInput(sample = 0, aecActive = true)
        val mic = MicCapture(app, echoCancel = true, audioInputFactory = { input })

        val received = withTimeout(10_000) { mic.frames().take(200).toList() }

        assertEquals(200, received.size)
        assertTrue(input.released)
    }

    @Test
    fun aecInputPlatformSilencedStillThrows() = runBlocking {
        val input = EndlessInput(sample = 0, silencedAfter = 0, aecActive = true)
        val mic = MicCapture(app, echoCancel = true, audioInputFactory = { input })

        try {
            withTimeout(5_000) { mic.frames().collect {} }
            fail("Expected MicException.Silenced")
        } catch (_: MicException.Silenced) {
        }
        assertTrue(input.released)
    }
}
