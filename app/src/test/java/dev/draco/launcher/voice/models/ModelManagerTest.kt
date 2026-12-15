package dev.draco.launcher.voice.models

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ModelManagerTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "voice").deleteRecursively()
        server = MockWebServer()
        server.start()
        http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        File(context.filesDir, "voice").deleteRecursively()
    }

    @Test
    fun fullDownloadAndVerifyGivesReady() = runBlocking {
        val bytes = "silero-vad-onnx-bytes".toByteArray()
        val spec = VoiceModelSpec(
            id = VoiceModelId.VAD,
            url = server.url("/silero_vad.int8.onnx").toString(),
            sha256 = sha256Hex(bytes),
            archive = false,
            keep = listOf(Regex("""silero_vad\.int8\.onnx$""")),
            approxBytes = bytes.size.toLong(),
            license = "MIT",
        )
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertEquals(ModelState.Missing, mgr.state(VoiceModelId.VAD).value)

        mgr.download(VoiceModelId.VAD)

        val state = mgr.state(VoiceModelId.VAD).value
        assertTrue("Expected Ready, got $state", state is ModelState.Ready)
        val dir = (state as ModelState.Ready).dir
        assertEquals(dir, mgr.ready(VoiceModelId.VAD))
        assertTrue(File(dir, "silero_vad.int8.onnx").exists())
        assertEquals(bytes.decodeToString(), File(dir, "silero_vad.int8.onnx").readText())
    }

    @Test
    fun hashMismatchGivesFailedAndNoFiles() = runBlocking {
        val bytes = "corrupt-model-data".toByteArray()
        val spec = VoiceModelSpec(
            id = VoiceModelId.VAD,
            url = server.url("/silero_vad.int8.onnx").toString(),
            sha256 = "0".repeat(64),
            archive = false,
            keep = listOf(Regex("""silero_vad\.int8\.onnx$""")),
            approxBytes = bytes.size.toLong(),
            license = "MIT",
        )
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        mgr.download(VoiceModelId.VAD)

        val state = mgr.state(VoiceModelId.VAD).value
        assertTrue("Expected Failed, got $state", state is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.VAD))
        val voiceDir = File(context.filesDir, "voice")
        val remaining = voiceDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("Expected no leftover files, found $remaining", remaining.isEmpty())
    }

    @Test
    fun interruptedDownloadResumesUsingRange() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "sherpa-onnx-whisper-base/base-encoder.int8.onnx" to ByteArray(4096) { 1 },
                "sherpa-onnx-whisper-base/base-decoder.int8.onnx" to ByteArray(4096) { 2 },
                "sherpa-onnx-whisper-base/base-tokens.txt" to "tokens".toByteArray(),
            ),
        )
        val spec = VoiceModelSpec(
            id = VoiceModelId.ASR_WHISPER_BASE,
            url = server.url("/whisper-base.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            archive = true,
            keep = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].keep,
            approxBytes = archive.size.toLong(),
            license = "MIT",
        )
        var attempt = 0
        var requestedRange: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                attempt++
                requestedRange = request.getHeader("Range")
                if (attempt == 1) {
                    return MockResponse()
                        .setHeader("Content-Length", archive.size)
                        .setBody(Buffer().write(archive))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                val offset = requestedRange?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $offset-${archive.size - 1}/${archive.size}")
                    .setBody(Buffer().write(archive, offset, archive.size - offset))
            }
        }

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)
        assertTrue("First attempt should fail", mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)

        mgr.download(VoiceModelId.ASR_WHISPER_BASE)
        val state = mgr.state(VoiceModelId.ASR_WHISPER_BASE).value
        assertTrue("Resumed download should be Ready, got $state", state is ModelState.Ready)

        assertEquals(2, server.requestCount)
        assertNotNull(requestedRange)
        assertTrue("Expected Range bytes=<n>-, got $requestedRange", Regex("""^bytes=\d+-$""").matches(requestedRange!!))
        val resumedFrom = requestedRange!!.removePrefix("bytes=").removeSuffix("-").toInt()
        assertTrue("Expected partial resume > 0 and < ${archive.size}, got $resumedFrom", resumedFrom in 1 until archive.size)
    }

    @Test
    fun notEnoughSpaceGivesFailedNeedsXMbFree() = runBlocking {
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE] // ~207 MB -> 2.2x ~ 436 MB
        val mgr = ModelManager(
            context = context,
            http = http,
            io = Dispatchers.IO,
            availableBytes = { 50L * 1024L * 1024L },
        )

        assertFalse(mgr.freeSpaceOk(VoiceModelId.ASR_WHISPER_BASE))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        val state = mgr.state(VoiceModelId.ASR_WHISPER_BASE).value
        assertTrue("Expected Failed, got $state", state is ModelState.Failed)
        val reason = (state as ModelState.Failed).reason
        assertTrue(
            "Expected 'Needs X MB free', got '$reason'",
            Regex("""^Needs \d+ MB free$""").matches(reason),
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun extractionKeepsOnlyAllowedFiles() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "kokoro-int8-multi-lang-v1_0/model.int8.onnx" to "int8".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/model.onnx" to "fp32-should-skip".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/voices.bin" to "voices".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/tokens.txt" to "tokens".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/lexicon-us-en.txt" to "lex".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/espeak-ng-data/phontab" to "espeak".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/test_wavs/0.wav" to "wav-should-skip".toByteArray(),
                "kokoro-int8-multi-lang-v1_0/README.md" to "readme-should-skip".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.TTS_KOKORO_EN].copy(
            url = server.url("/kokoro.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.TTS_KOKORO_EN to spec))
        mgr.download(VoiceModelId.TTS_KOKORO_EN)

        val dir = mgr.ready(VoiceModelId.TTS_KOKORO_EN)
        assertNotNull(dir)
        assertTrue(File(dir!!, "model.int8.onnx").exists())
        assertTrue(File(dir, "voices.bin").exists())
        assertTrue(File(dir, "tokens.txt").exists())
        assertTrue(File(dir, "lexicon-us-en.txt").exists())
        assertTrue(File(dir, "espeak-ng-data/phontab").exists())
        assertFalse(File(dir, "model.onnx").exists())
        assertFalse(File(dir, "test_wavs/0.wav").exists())
        assertFalse(File(dir, "README.md").exists())
    }

    @Test
    fun deleteGivesMissing() = runBlocking {
        val bytes = "vad-bytes".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/vad.onnx").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        mgr.download(VoiceModelId.VAD)
        val dir = mgr.ready(VoiceModelId.VAD)!!
        assertTrue(dir.exists())

        mgr.delete(VoiceModelId.VAD)

        assertEquals(ModelState.Missing, mgr.state(VoiceModelId.VAD).value)
        assertNull(mgr.ready(VoiceModelId.VAD))
        assertFalse(dir.exists())
    }

    @Test
    fun concurrentDownloadOfSameIdIsDeduplicated() = runBlocking {
        val bytes = "dedup-vad-bytes".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/vad.onnx").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        val requestStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestStarted.countDown()
                allowFinish.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody(Buffer().write(bytes))
            }
        }

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        val first = async(Dispatchers.IO) { mgr.download(VoiceModelId.VAD) }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { mgr.download(VoiceModelId.VAD) }
        Thread.sleep(50)
        allowFinish.countDown()
        awaitAll(first, second)

        assertEquals(1, server.requestCount)
        assertTrue(mgr.state(VoiceModelId.VAD).value is ModelState.Ready)
    }

    @Test
    fun downloadDefaultsDownloadsAllFourDefaults() = runBlocking {
        val files = mapOf(
            VoiceModelId.VAD to Pair("vad".toByteArray(), false),
            VoiceModelId.ASR_WHISPER_BASE to Pair(
                buildTarBz2(mapOf("base/base-encoder.int8.onnx" to "e".toByteArray())),
                true,
            ),
            VoiceModelId.TTS_KOKORO_EN to Pair(
                buildTarBz2(mapOf("kokoro/model.int8.onnx" to "k".toByteArray())),
                true,
            ),
            VoiceModelId.TTS_PIPER_HI to Pair(
                buildTarBz2(mapOf("piper/hi_IN-pratham-medium.onnx" to "h".toByteArray())),
                true,
            ),
        )
        val catalog = VoiceModels.byId.mapValues { (id, spec) ->
            val payload = files[id]?.first ?: ByteArray(0)
            spec.copy(
                url = server.url("/${id.name}").toString(),
                sha256 = sha256Hex(payload),
                approxBytes = payload.size.toLong(),
            )
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = VoiceModelId.valueOf(request.path!!.removePrefix("/"))
                val payload = files.getValue(id).first
                return MockResponse().setBody(Buffer().write(payload))
            }
        }

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = catalog)
        mgr.downloadDefaults()

        assertEquals(4, server.requestCount)
        for (id in VoiceModels.defaults) {
            assertNotNull("Expected $id to be Ready", mgr.ready(id))
        }
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_SMALL))
        assertNull(mgr.ready(VoiceModelId.TTS_PIPER_EN_LIGHT))
    }

    private fun buildTarBz2(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, data) in entries) {
                    val entry = TarArchiveEntry(name)
                    entry.size = data.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(data)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
