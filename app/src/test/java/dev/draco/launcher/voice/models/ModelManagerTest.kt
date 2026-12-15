package dev.draco.launcher.voice.models

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
        assertEquals(spec.sha256, File(dir, ".verified").readText())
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
        val rng = Random(42)
        val archive = buildTarBz2(
            mapOf(
                "sherpa-onnx-whisper-base/base-encoder.int8.onnx" to ByteArray(4096).also(rng::nextBytes),
                "sherpa-onnx-whisper-base/base-decoder.int8.onnx" to ByteArray(4096).also(rng::nextBytes),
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
        assertFalse(File(dir, "espeak-ng-data/phontab").exists())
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
        val second = async(start = CoroutineStart.UNDISPATCHED) { mgr.download(VoiceModelId.VAD) }
        allowFinish.countDown()
        awaitAll(first, second)

        assertEquals(1, server.requestCount)
        assertTrue(mgr.state(VoiceModelId.VAD).value is ModelState.Ready)
    }

    @Test
    fun downloadDefaultsDownloadsAllThreeDefaults() = runBlocking {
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

        assertEquals(3, server.requestCount)
        for (id in VoiceModels.defaults) {
            assertNotNull("Expected $id to be Ready", mgr.ready(id))
        }
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_SMALL))
    }

    @Test
    fun serverReturns200IgnoringRangeRestartsFromZero() = runBlocking {
        val bytes = "fresh-full-vad-bytes".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/vad.onnx").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        val voiceDir = File(context.filesDir, "voice").apply { mkdirs() }
        File(voiceDir, "vad.part").writeText("stale-partial")

        var seenRange: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenRange = request.getHeader("Range")
                return MockResponse().setResponseCode(200).setBody(Buffer().write(bytes))
            }
        }

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        mgr.download(VoiceModelId.VAD)

        assertEquals("bytes=13-", seenRange)
        assertEquals(1, server.requestCount)
        val dir = mgr.ready(VoiceModelId.VAD)
        assertNotNull(dir)
        assertEquals("fresh-full-vad-bytes", File(dir!!, "vad.onnx").readText())
    }

    @Test
    fun serverReturns416RestartsFromZeroOnce() = runBlocking {
        val bytes = "restarted-vad-bytes".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/vad.onnx").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        val voiceDir = File(context.filesDir, "voice").apply { mkdirs() }
        File(voiceDir, "vad.part").writeText("oversized-stale-part-that-triggers-416")

        val ranges = mutableListOf<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                ranges += request.getHeader("Range")
                return if (ranges.size == 1) {
                    MockResponse().setResponseCode(416)
                } else {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(bytes))
                }
            }
        }

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        mgr.download(VoiceModelId.VAD)

        assertEquals(listOf("bytes=38-", null), ranges)
        val dir = mgr.ready(VoiceModelId.VAD)
        assertNotNull(dir)
        assertEquals("restarted-vad-bytes", File(dir!!, "vad.onnx").readText())
    }

    @Test
    fun serverReturns206WithMismatchedContentRangeRestartsFromZero() = runBlocking {
        val bytes = "0123456789".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/vad.onnx").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        val voiceDir = File(context.filesDir, "voice").apply { mkdirs() }
        File(voiceDir, "vad.part").writeText("01234")

        val ranges = mutableListOf<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                ranges += request.getHeader("Range")
                return if (ranges.size == 1) {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-9/10")
                        .setBody(Buffer().write(bytes))
                } else {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(bytes))
                }
            }
        }

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        mgr.download(VoiceModelId.VAD)

        assertEquals(listOf("bytes=5-", null), ranges)
        val dir = mgr.ready(VoiceModelId.VAD)
        assertNotNull(dir)
        assertEquals("0123456789", File(dir!!, "vad.onnx").readText())
    }

    @Test
    fun tarWithParentTraversalFailsAndWritesNothingOutside() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "base/base-encoder.int8.onnx" to "ok".toByteArray(),
                "../escaped.onnx" to "evil".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/evil-parent.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        assertTrue(mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_BASE))
        assertFalse(File(context.filesDir, "escaped.onnx").exists())
        assertFalse(File(context.filesDir, "voice/escaped.onnx").exists())
    }

    @Test
    fun tarWithAbsolutePathFailsInstall() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "base/base-encoder.int8.onnx" to "ok".toByteArray(),
                "/abs/base-decoder.int8.onnx" to "evil".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/evil-abs.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        assertTrue(mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_BASE))
    }

    @Test
    fun tarWithBackslashAbsolutePathFailsInstall() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "base/base-encoder.int8.onnx" to "ok".toByteArray(),
                """\abs\base-decoder.int8.onnx""" to "evil".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/evil-win-abs.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        assertTrue(mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_BASE))
    }

    @Test
    fun tarWithSymlinkEntrySkipsSymlink() = runBlocking {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                val regular = TarArchiveEntry("base/base-encoder.int8.onnx")
                val data = "encoder".toByteArray()
                regular.size = data.size.toLong()
                tar.putArchiveEntry(regular)
                tar.write(data)
                tar.closeArchiveEntry()

                val symlink = TarArchiveEntry("base/base-decoder.int8.onnx", TarConstants.LF_SYMLINK)
                symlink.linkName = "/etc/passwd"
                tar.putArchiveEntry(symlink)
                tar.closeArchiveEntry()
                tar.finish()
            }
        }
        val archive = baos.toByteArray()
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/symlink.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        val dir = mgr.ready(VoiceModelId.ASR_WHISPER_BASE)
        assertNotNull(dir)
        assertTrue(File(dir!!, "base-encoder.int8.onnx").exists())
        assertFalse(File(dir, "base-decoder.int8.onnx").exists())
    }

    @Test
    fun tarSizeBombFailsInstall() = runBlocking {
        val hugeZeroPayload = ByteArray(128 * 1024)
        val archive = buildTarBz2(mapOf("base/base-encoder.int8.onnx" to hugeZeroPayload))
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/bomb.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        assertTrue(mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_BASE))
    }

    @Test
    fun tarWithEmptyKeepFailsInstall() = runBlocking {
        val archive = buildTarBz2(mapOf("base/base-encoder.int8.onnx" to "ok".toByteArray()))
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/empty-keep.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            keep = emptyList(),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        assertTrue(mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_BASE))
    }

    @Test
    fun deleteDuringActiveDownloadCancelsAndLeavesMissing() = runBlocking {
        val bytes = "slow-vad-bytes".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/slow-vad.onnx").toString(),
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
        val downloadJob = launch(Dispatchers.IO) { mgr.download(VoiceModelId.VAD) }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

        mgr.delete(VoiceModelId.VAD)
        allowFinish.countDown()
        downloadJob.join()

        assertEquals(ModelState.Missing, mgr.state(VoiceModelId.VAD).value)
        assertNull(mgr.ready(VoiceModelId.VAD))
        val voiceDir = File(context.filesDir, "voice")
        val remaining = voiceDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("Expected no leftover files, found $remaining", remaining.isEmpty())
    }

    @Test
    fun callerCancellationDoesNotKillSharedDownload() = runBlocking {
        val bytes = "shared-vad-bytes".toByteArray()
        val spec = VoiceModels[VoiceModelId.VAD].copy(
            url = server.url("/shared-vad.onnx").toString(),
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
        val first = launch(Dispatchers.IO) { mgr.download(VoiceModelId.VAD) }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        val second = async(start = CoroutineStart.UNDISPATCHED) { mgr.download(VoiceModelId.VAD) }

        first.cancelAndJoin()
        allowFinish.countDown()
        second.await()

        assertEquals(1, server.requestCount)
        assertTrue(mgr.state(VoiceModelId.VAD).value is ModelState.Ready)
        assertNotNull(mgr.ready(VoiceModelId.VAD))
    }

    @Test
    fun corruptDestWithoutVerifiedMarkerIsNotReady() = runBlocking {
        val spec = VoiceModels[VoiceModelId.VAD]
        val dest = File(context.filesDir, "voice/vad").apply { mkdirs() }
        File(dest, "silero_vad.int8.onnx").writeText("partial-or-corrupt")

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertNull(mgr.ready(VoiceModelId.VAD))
        assertEquals(ModelState.Missing, mgr.state(VoiceModelId.VAD).value)

        File(dest, ".verified").writeText("0".repeat(64))
        val mgrWrongSha = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertNull(mgrWrongSha.ready(VoiceModelId.VAD))
        assertEquals(ModelState.Missing, mgrWrongSha.state(VoiceModelId.VAD).value)

        File(dest, ".verified").writeText(spec.sha256)
        val mgrVerified = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertEquals(dest, mgrVerified.ready(VoiceModelId.VAD))
        assertEquals(ModelState.Ready(dest), mgrVerified.state(VoiceModelId.VAD).value)
    }

    @Test
    fun httpCatalogUrlRejectedWhenHttpsRequired() {
        val spec = VoiceModels[VoiceModelId.VAD].copy(url = "http://example.com/vad.onnx")
        assertThrows(IllegalArgumentException::class.java) {
            ModelManager(
                context = context,
                http = http,
                io = Dispatchers.IO,
                catalog = mapOf(VoiceModelId.VAD to spec),
                requireHttps = true,
            )
        }
    }

    @Test
    fun stateFlowInitializesLazilyOnIoForVerifiedDirOnDisk() = runBlocking {
        val spec = VoiceModels[VoiceModelId.VAD]
        val dest = File(context.filesDir, "voice/vad").apply { mkdirs() }
        File(dest, "silero_vad.int8.onnx").writeText("vad")
        File(dest, ".verified").writeText(spec.sha256)

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        val flow = mgr.state(VoiceModelId.VAD)
        val ready = flow.first { it is ModelState.Ready }
        assertEquals(ModelState.Ready(dest), ready)
    }

    @Test
    fun tarEntryCountBombFailsInstall() = runBlocking {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tar ->
                for (i in 0..10_000) {
                    val entry = TarArchiveEntry("base/dir_$i/")
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
        val archive = baos.toByteArray()
        val spec = VoiceModels[VoiceModelId.ASR_WHISPER_BASE].copy(
            url = server.url("/entries-bomb.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong().coerceAtLeast(1024L),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_WHISPER_BASE to spec))
        mgr.download(VoiceModelId.ASR_WHISPER_BASE)

        assertTrue(mgr.state(VoiceModelId.ASR_WHISPER_BASE).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_WHISPER_BASE))
    }

    @Test
    fun singleFileModelResumesVerifiesAndInstallsAsOneFile() = runBlocking {
        val bytes = ByteArray(64 * 1024).also(Random(7)::nextBytes)
        val spec = VoiceModels[VoiceModelId.LLM_QWEN3_1_7B].copy(
            url = server.url("/resolve/abc/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        var attempt = 0
        var requestedRange: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                attempt++
                requestedRange = request.getHeader("Range")
                if (attempt == 1) {
                    return MockResponse()
                        .setHeader("Content-Length", bytes.size)
                        .setBody(Buffer().write(bytes))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                val offset = requestedRange?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $offset-${bytes.size - 1}/${bytes.size}")
                    .setBody(Buffer().write(bytes, offset, bytes.size - offset))
            }
        }
        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(VoiceModelId.LLM_QWEN3_1_7B to spec))

        mgr.download(VoiceModelId.LLM_QWEN3_1_7B)
        assertNull(mgr.readyFile(VoiceModelId.LLM_QWEN3_1_7B))
        mgr.download(VoiceModelId.LLM_QWEN3_1_7B)

        val file = mgr.readyFile(VoiceModelId.LLM_QWEN3_1_7B)
        assertNotNull(file)
        assertEquals("Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", file!!.name)
        assertTrue(bytes.contentEquals(file.readBytes()))
        val resumedFrom = requestedRange!!.removePrefix("bytes=").removeSuffix("-").toInt()
        assertTrue("Expected a partial resume, got $resumedFrom", resumedFrom in 1 until bytes.size)
        val leftovers = File(context.filesDir, "voice").listFiles()!!.map { it.name }
        assertEquals(listOf("llm_qwen3_1_7b"), leftovers)
    }

    @Test
    fun singleFileModelNeedsRoughlyItsOwnSizeFree() = runBlocking {
        val size = VoiceModels[VoiceModelId.LLM_QWEN3_1_7B].approxBytes
        val roomy = ModelManager(context, http, Dispatchers.IO, availableBytes = { size * 13 / 10 })
        assertTrue(roomy.freeSpaceOk(VoiceModelId.LLM_QWEN3_1_7B))
        val tight = ModelManager(context, http, Dispatchers.IO, availableBytes = { size })
        assertFalse(tight.freeSpaceOk(VoiceModelId.LLM_QWEN3_1_7B))
    }

    @Test
    fun cancelStopsTheDownloadAndKeepsThePartialForResume() = runBlocking {
        val bytes = ByteArray(256 * 1024).also(Random(9)::nextBytes)
        val spec = VoiceModels[VoiceModelId.LLM_QWEN3_1_7B].copy(
            url = server.url("/resolve/abc/q.litertlm").toString(),
            sha256 = sha256Hex(bytes),
            approxBytes = bytes.size.toLong(),
        )
        var requestedRange: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestedRange = request.getHeader("Range")
                val offset = requestedRange?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                if (offset == 0) {
                    // Slow first attempt: 16 KB every 100 ms.
                    return MockResponse()
                        .setHeader("Content-Length", bytes.size)
                        .setBody(Buffer().write(bytes))
                        .throttleBody(16 * 1024L, 100, TimeUnit.MILLISECONDS)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $offset-${bytes.size - 1}/${bytes.size}")
                    .setBody(Buffer().write(bytes, offset, bytes.size - offset))
            }
        }
        val id = VoiceModelId.LLM_QWEN3_1_7B
        val mgr = ModelManager(context, http, Dispatchers.IO, catalog = mapOf(id to spec))
        val download = launch(Dispatchers.IO) { mgr.download(id) }
        mgr.state(id).first { it is ModelState.Downloading && it.bytes > 0 }

        mgr.cancel(id)
        download.join()

        assertEquals(ModelState.Missing, mgr.state(id).value)
        val part = File(context.filesDir, "voice/llm_qwen3_1_7b.part")
        assertTrue("partial download kept", part.isFile && part.length() in 1 until bytes.size)

        mgr.download(id)
        assertNotNull(mgr.readyFile(id))
        assertTrue(Regex("""^bytes=[1-9]\d*-$""").matches(requestedRange!!))
    }

    @Test
    fun readyFileIsNullForMissingModel() = runBlocking {
        val mgr = ModelManager(context, http, Dispatchers.IO)
        assertNull(mgr.readyFile(VoiceModelId.LLM_QWEN3_1_7B))
    }

    private fun buildTarBz2(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, data) in entries) {
                    val entry = TarArchiveEntry(name, true)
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
