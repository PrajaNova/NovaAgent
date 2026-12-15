package dev.draco.launcher.voice.audio

import android.Manifest
import android.app.Application
import android.media.AudioRecord
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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

    private class FakeAudioInput(
        private val chunks: ArrayDeque<ShortArray>,
        private val onChunkRead: () -> Unit = {},
    ) : MicCapture.AudioInput {
        var stopped = false
            private set
        var released = false
            private set

        private var offsetInChunk = 0

        override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
            while (true) {
                val head = chunks.firstOrNull() ?: return AudioRecord.ERROR_DEAD_OBJECT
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
                onChunkRead()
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

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun permissionDeniedThrowsTypedError() = runBlocking {
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        var factoryCalled = false
        val mic = MicCapture(
            context = app,
            io = Dispatchers.Unconfined,
            audioInputFactory = {
                factoryCalled = true
                error("Factory must not be called without RECORD_AUDIO")
            },
        )

        try {
            mic.frames().toList()
            fail("Expected MicException.PermissionDenied")
        } catch (e: MicException.PermissionDenied) {
            assertTrue(!factoryCalled)
        }
    }

    @Test
    fun frameSizingAssemblesExact32msFramesAndNormalizesPcm16() = runBlocking {
        // 200 + 200 + 300 + 324 = 1024 shorts => exactly 2 frames of 512 samples
        val allSamples = ShortArray(1024) { i ->
            when (i) {
                0 -> Short.MIN_VALUE
                1 -> 0
                2 -> Short.MAX_VALUE
                512 -> 16384
                else -> 0
            }
        }
        val chunks = ArrayDeque(
            listOf(
                allSamples.copyOfRange(0, 200),
                allSamples.copyOfRange(200, 400),
                allSamples.copyOfRange(400, 700),
                allSamples.copyOfRange(700, 1024),
                // Padding frame: flowOn reads one frame ahead, so it must not hit end-of-data.
                ShortArray(512),
            ),
        )
        val input = FakeAudioInput(chunks)
        val mic = MicCapture(
            context = app,
            io = Dispatchers.Unconfined,
            audioInputFactory = { input },
        )

        val frames = mic.frames().take(2).toList()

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
    fun cancelReleasesMic() = runBlocking {
        val firstFrame = CompletableDeferred<Unit>()
        val infiniteInput = object : MicCapture.AudioInput {
            @Volatile
            var stopped = false

            @Volatile
            var released = false

            override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                buffer.fill(0, offset, offset + size)
                Thread.sleep(5)
                return size
            }

            override fun stop() {
                stopped = true
            }

            override fun release() {
                released = true
            }
        }

        val mic = MicCapture(
            context = app,
            io = Dispatchers.IO,
            audioInputFactory = { infiniteInput },
        )

        val job = launch {
            mic.frames().collect {
                firstFrame.complete(Unit)
            }
        }

        withTimeout(2_000) { firstFrame.await() }
        job.cancelAndJoin()

        assertTrue(infiniteInput.stopped)
        assertTrue(infiniteInput.released)
    }

    @Test
    fun errorMappingHandlesBusyHardwareAndSecurityErrors() = runBlocking {
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR_DEAD_OBJECT) is MicException.MicBusy)
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR_INVALID_OPERATION) is MicException.MicBusy)
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR_BAD_VALUE) is MicException.Unavailable)
        assertTrue(MicCapture.mapReadError(AudioRecord.ERROR) is MicException.Unavailable)
        assertTrue(MicCapture.mapMinBufferError(AudioRecord.ERROR_BAD_VALUE) is MicException.Unavailable)

        val busyMic = MicCapture(
            context = app,
            io = Dispatchers.Unconfined,
            audioInputFactory = { throw IllegalStateException("AudioRecord in use") },
        )
        try {
            busyMic.frames().toList()
            fail("Expected MicException.MicBusy")
        } catch (_: MicException.MicBusy) {
        }

        val deniedMic = MicCapture(
            context = app,
            io = Dispatchers.Unconfined,
            audioInputFactory = { throw SecurityException("Permission revoked") },
        )
        try {
            deniedMic.frames().toList()
            fail("Expected MicException.PermissionDenied")
        } catch (_: MicException.PermissionDenied) {
        }
    }

    @Test
    fun readFailureMidStreamThrowsMicBusyAndReleasesMic() = runBlocking {
        // One full frame, then the HAL reports a dead object (another app grabbed the mic).
        val input = FakeAudioInput(ArrayDeque(listOf(ShortArray(512))))
        val mic = MicCapture(
            context = app,
            io = Dispatchers.Unconfined,
            audioInputFactory = { input },
        )

        val received = mutableListOf<FloatArray>()
        try {
            mic.frames().collect { received.add(it) }
            fail("Expected MicException.MicBusy")
        } catch (_: MicException.MicBusy) {
        }

        assertEquals(1, received.size)
        assertTrue(input.stopped)
        assertTrue(input.released)
    }
}
