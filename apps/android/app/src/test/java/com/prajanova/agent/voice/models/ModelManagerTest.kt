package com.prajanova.agent.voice.models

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

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "voice").deleteRecursively()
        server = MockWebServer()
        server.start()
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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
                "sherpa-onnx-moonshine-base-en-quantized-2026-02-27/encoder_model.ort" to ByteArray(4096).also(rng::nextBytes),
                "sherpa-onnx-moonshine-base-en-quantized-2026-02-27/decoder_model_merged.ort" to ByteArray(4096).also(rng::nextBytes),
                "sherpa-onnx-moonshine-base-en-quantized-2026-02-27/tokens.txt" to "tokens".toByteArray(),
            ),
        )
        val spec = VoiceModelSpec(
            id = VoiceModelId.ASR_MOONSHINE_BASE_EN,
            url = server.url("/moonshine-base-en.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            archive = true,
            keep = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].keep,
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)
        assertTrue("First attempt should fail", mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)

        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)
        val state = mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value
        assertTrue("Resumed download should be Ready, got $state", state is ModelState.Ready)

        assertEquals(2, server.requestCount)
        assertNotNull(requestedRange)
        assertTrue("Expected Range bytes=<n>-, got $requestedRange", Regex("""^bytes=\d+-$""").matches(requestedRange!!))
        val resumedFrom = requestedRange!!.removePrefix("bytes=").removeSuffix("-").toInt()
        assertTrue("Expected partial resume > 0 and < ${archive.size}, got $resumedFrom", resumedFrom in 1 until archive.size)
    }

    @Test
    fun notEnoughSpaceGivesFailedNeedsXMbFree() = runBlocking {
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN]
        val mgr = ModelManager(
            context = context,
            io = Dispatchers.IO,
            availableBytes = { 50L * 1024L * 1024L },
        )

        assertFalse(mgr.freeSpaceOk(VoiceModelId.ASR_MOONSHINE_BASE_EN))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        val state = mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value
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
                "bundle/model.int8.onnx" to "int8".toByteArray(),
                "bundle/model.onnx" to "fp32-should-skip".toByteArray(),
                "bundle/voices.bin" to "voices".toByteArray(),
                "bundle/tokens.txt" to "tokens".toByteArray(),
                "bundle/lexicon-us-en.txt" to "lex".toByteArray(),
                "bundle/espeak-ng-data/phontab" to "espeak".toByteArray(),
                "bundle/test_wavs/0.wav" to "wav-should-skip".toByteArray(),
                "bundle/README.md" to "readme-should-skip".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/bundle.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
            keep = listOf("""model\.int8\.onnx$""", """voices\.bin$""", """tokens\.txt$""", """lexicon.*\.txt$""").map { Regex("(?:^|/)$it") },
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        val dir = mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN)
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        val first = async(Dispatchers.IO) { mgr.download(VoiceModelId.VAD) }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        val second = async(start = CoroutineStart.UNDISPATCHED) { mgr.download(VoiceModelId.VAD) }
        allowFinish.countDown()
        awaitAll(first, second)

        assertEquals(1, server.requestCount)
        assertTrue(mgr.state(VoiceModelId.VAD).value is ModelState.Ready)
    }

    @Test
    fun downloadPackDownloadsAllThreePackModelsAndReachesReady() = runBlocking {
        val files = mapOf(
            VoiceModelId.VAD to Pair("vad".toByteArray(), false),
            VoiceModelId.ASR_MOONSHINE_BASE_EN to Pair(
                buildTarBz2(
                    mapOf(
                        "base/encoder_model.ort" to "e".toByteArray(),
                        "base/decoder_model_merged.ort" to "d".toByteArray(),
                        "base/tokens.txt" to "t".toByteArray(),
                    ),
                ),
                true,
            ),
            VoiceModelId.TTS_SUPERTONIC_EN to Pair(
                buildTarBz2(
                    mapOf(
                        "sup/vocoder.int8.onnx" to "v".toByteArray(),
                        "sup/tts.json" to "{}".toByteArray(),
                        "sup/unicode_indexer.bin" to "u".toByteArray(),
                        "sup/voice.bin" to "vb".toByteArray(),
                    ),
                ),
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = catalog)
        mgr.downloadPack()

        assertEquals(3, server.requestCount)
        assertEquals(PackState.Ready, mgr.pack.value)
        for (id in VoiceModels.pack) {
            assertNotNull("Expected $id to be Ready", mgr.ready(id))
        }
    }

    @Test
    fun downloadPackInterruptedIsNeverReadyAndResumesOnNextCall() = runBlocking {
        val files = mapOf(
            VoiceModelId.VAD to "vad".toByteArray(),
            VoiceModelId.ASR_MOONSHINE_BASE_EN to buildTarBz2(
                mapOf(
                    "base/encoder_model.ort" to "e".toByteArray(),
                    "base/decoder_model_merged.ort" to "d".toByteArray(),
                    "base/tokens.txt" to "t".toByteArray(),
                ),
            ),
            VoiceModelId.TTS_SUPERTONIC_EN to buildTarBz2(
                mapOf(
                    "sup/vocoder.int8.onnx" to "v".toByteArray(),
                    "sup/tts.json" to "{}".toByteArray(),
                    "sup/unicode_indexer.bin" to "u".toByteArray(),
                    "sup/voice.bin" to "vb".toByteArray(),
                ),
            ),
        )
        val catalog = VoiceModels.byId.mapValues { (id, spec) ->
            val payload = files[id] ?: ByteArray(0)
            spec.copy(
                url = server.url("/${id.name}").toString(),
                sha256 = sha256Hex(payload),
                approxBytes = payload.size.toLong(),
            )
        }
        var failAsrOnce = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = VoiceModelId.valueOf(request.path!!.removePrefix("/"))
                if (id == VoiceModelId.ASR_MOONSHINE_BASE_EN && failAsrOnce) {
                    failAsrOnce = false
                    return MockResponse().setResponseCode(500)
                }
                return MockResponse().setBody(Buffer().write(files.getValue(id)))
            }
        }

        val mgr = ModelManager(context, Dispatchers.IO, catalog = catalog)
        mgr.downloadPack()
        assertTrue("Expected Failed pack state, got ${mgr.pack.value}", mgr.pack.value is PackState.Failed)
        assertFalse(mgr.pack.value is PackState.Ready)

        // Retry resumes from the remaining models and reaches Ready.
        mgr.downloadPack()
        assertEquals(PackState.Ready, mgr.pack.value)
        for (id in VoiceModels.pack) {
            assertNotNull(mgr.ready(id))
        }
    }

    @Test
    fun downloadPackNoSpaceReportsNeededMbAndLeavesNoHalfReadyModels() = runBlocking {
        val mgr = ModelManager(
            context = context,
            io = Dispatchers.IO,
            availableBytes = { 10L * 1024L * 1024L },
        )
        mgr.downloadPack()

        val state = mgr.pack.value
        assertTrue("Expected Failed, got $state", state is PackState.Failed)
        val err = (state as PackState.Failed).reason
        assertTrue("Expected NoSpace, got $err", err is PackError.NoSpace)
        assertTrue((err as PackError.NoSpace).neededMb > 0L)
        assertEquals("Not enough space. Free up ${err.neededMb} MB and try again.", err.userMessage())
        assertEquals(0, server.requestCount)
        for (id in VoiceModels.pack) {
            assertNull("No model should be marked ready on space failure", mgr.ready(id))
        }
    }

    @Test
    fun deletePackAndDeleteLegacyRemoveExpectedDirectories() = runBlocking {
        val voiceDir = File(context.filesDir, "voice").apply { mkdirs() }
        val legacyWhisper = File(voiceDir, "asr_whisper_base").apply { mkdirs(); File(this, "a").writeText("x") }
        val legacyPocket = File(voiceDir, "tts_pocket_en").apply { mkdirs(); File(this, "b").writeText("x") }
        val legacyPart = File(voiceDir, "asr_whisper_small.part").apply { writeText("p") }
        val vadDir = File(voiceDir, "vad").apply {
            mkdirs()
            File(this, "silero_vad.int8.onnx").writeText("v")
            File(this, ".verified").writeText(VoiceModels[VoiceModelId.VAD].sha256)
        }

        val mgr = ModelManager(context, Dispatchers.IO)
        mgr.deleteLegacy()
        assertFalse(legacyWhisper.exists())
        assertFalse(legacyPocket.exists())
        assertFalse(legacyPart.exists())
        assertTrue(vadDir.exists())

        mgr.deletePack()
        assertEquals(PackState.Missing, mgr.pack.value)
        assertFalse(vadDir.exists())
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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
                "base/encoder_model.ort" to "ok".toByteArray(),
                "../escaped.onnx" to "evil".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/evil-parent.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
        assertFalse(File(context.filesDir, "escaped.onnx").exists())
        assertFalse(File(context.filesDir, "voice/escaped.onnx").exists())
    }

    @Test
    fun tarWithAbsolutePathFailsInstall() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "base/encoder_model.ort" to "ok".toByteArray(),
                "/abs/decoder_model_merged.ort" to "evil".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/evil-abs.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
    }

    @Test
    fun tarWithBackslashAbsolutePathFailsInstall() = runBlocking {
        val archive = buildTarBz2(
            mapOf(
                "base/encoder_model.ort" to "ok".toByteArray(),
                """\abs\decoder_model_merged.ort""" to "evil".toByteArray(),
            ),
        )
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/evil-win-abs.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
    }

    @Test
    fun tarWithSymlinkEntrySkipsSymlink() = runBlocking {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                val regular = TarArchiveEntry("base/encoder_model.ort")
                val data = "encoder".toByteArray()
                regular.size = data.size.toLong()
                tar.putArchiveEntry(regular)
                tar.write(data)
                tar.closeArchiveEntry()

                val tokens = TarArchiveEntry("base/tokens.txt")
                val tokensData = "tokens".toByteArray()
                tokens.size = tokensData.size.toLong()
                tar.putArchiveEntry(tokens)
                tar.write(tokensData)
                tar.closeArchiveEntry()

                val symlink = TarArchiveEntry("base/decoder_model_merged.ort", TarConstants.LF_SYMLINK)
                symlink.linkName = "/etc/passwd"
                tar.putArchiveEntry(symlink)
                tar.closeArchiveEntry()
                tar.finish()
            }
        }
        val archive = baos.toByteArray()
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/symlink.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
        assertFalse(File(context.filesDir, "voice/asr_moonshine_base_en/decoder_model_merged.ort").exists())
    }

    @Test
    fun tarSizeBombFailsInstall() = runBlocking {
        val hugeZeroPayload = ByteArray(128 * 1024)
        val archive = buildTarBz2(mapOf("base/encoder_model.ort" to hugeZeroPayload))
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/bomb.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
    }

    @Test
    fun tarWithEmptyKeepFailsInstall() = runBlocking {
        val archive = buildTarBz2(mapOf("base/encoder_model.ort" to "ok".toByteArray()))
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/empty-keep.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            keep = emptyList(),
            approxBytes = archive.size.toLong(),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertNull(mgr.ready(VoiceModelId.VAD))
        assertEquals(ModelState.Missing, mgr.state(VoiceModelId.VAD).value)

        File(dest, ".verified").writeText("0".repeat(64))
        val mgrWrongSha = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertNull(mgrWrongSha.ready(VoiceModelId.VAD))
        assertEquals(ModelState.Missing, mgrWrongSha.state(VoiceModelId.VAD).value)

        File(dest, ".verified").writeText(spec.sha256)
        val mgrVerified = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        assertEquals(dest, mgrVerified.ready(VoiceModelId.VAD))
        assertEquals(ModelState.Ready(dest), mgrVerified.state(VoiceModelId.VAD).value)
    }

    @Test
    fun httpCatalogUrlRejectedWhenHttpsRequired() {
        val spec = VoiceModels[VoiceModelId.VAD].copy(url = "http://example.com/vad.onnx")
        assertThrows(IllegalArgumentException::class.java) {
            ModelManager(
                context = context,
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

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.VAD to spec))
        val flow = mgr.state(VoiceModelId.VAD)
        val ready = flow.first { it is ModelState.Ready }
        assertEquals(ModelState.Ready(dest), ready)
    }

    @Test
    fun packStateAwaitsInitialization() = runBlocking {
        val packFiles = mapOf(
            VoiceModelId.VAD to listOf("silero_vad.int8.onnx"),
            VoiceModelId.ASR_MOONSHINE_BASE_EN to listOf("encoder_model.ort", "decoder_model_merged.ort", "tokens.txt"),
            VoiceModelId.TTS_SUPERTONIC_EN to listOf("vocoder.int8.onnx", "tts.json", "unicode_indexer.bin", "voice.bin"),
        )
        for (id in VoiceModels.pack) {
            val spec = VoiceModels[id]
            val dir = File(context.filesDir, "voice/${id.name.lowercase()}").apply { mkdirs() }
            for (name in packFiles.getValue(id)) {
                File(dir, name).writeText("data")
            }
            File(dir, ".verified").writeText(spec.sha256)
        }

        val mgr = ModelManager(context, Dispatchers.IO)
        assertEquals(PackState.Ready, mgr.packState())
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
        val spec = VoiceModels[VoiceModelId.ASR_MOONSHINE_BASE_EN].copy(
            url = server.url("/entries-bomb.tar.bz2").toString(),
            sha256 = sha256Hex(archive),
            approxBytes = archive.size.toLong().coerceAtLeast(1024L),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(archive)))

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.ASR_MOONSHINE_BASE_EN to spec))
        mgr.download(VoiceModelId.ASR_MOONSHINE_BASE_EN)

        assertTrue(mgr.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).value is ModelState.Failed)
        assertNull(mgr.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN))
    }

    @Test
    fun singleFileModelNeedsRoughlyItsOwnSizeFree() = runBlocking {
        val size = VoiceModels[VoiceModelId.VAD].approxBytes
        val roomy = ModelManager(context, Dispatchers.IO, availableBytes = { size * 13 / 10 })
        assertTrue(roomy.freeSpaceOk(VoiceModelId.VAD))
        val tight = ModelManager(context, Dispatchers.IO, availableBytes = { size })
        assertFalse(tight.freeSpaceOk(VoiceModelId.VAD))
    }

    @Test
    fun archiveDirMissingKeptFileIsNotReady() = runBlocking {
        val spec = VoiceModels[VoiceModelId.KWS_EN]
        val dest = File(context.filesDir, "voice/kws_en").apply { mkdirs() }
        File(dest, "tokens.txt").writeText("tokens")
        File(dest, ".verified").writeText(spec.sha256)

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.KWS_EN to spec))
        assertNull(mgr.ready(VoiceModelId.KWS_EN))
        assertEquals(ModelState.Missing, mgr.state(VoiceModelId.KWS_EN).value)
    }

    @Test
    fun archiveDirWithAllKeptFilesIsReady() = runBlocking {
        val spec = VoiceModels[VoiceModelId.KWS_EN]
        val dest = File(context.filesDir, "voice/kws_en").apply { mkdirs() }
        File(dest, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").writeText("enc")
        File(dest, "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").writeText("dec")
        File(dest, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx").writeText("join")
        File(dest, "tokens.txt").writeText("tokens")
        File(dest, ".verified").writeText(spec.sha256)

        val mgr = ModelManager(context, Dispatchers.IO, catalog = mapOf(VoiceModelId.KWS_EN to spec))
        assertEquals(dest, mgr.ready(VoiceModelId.KWS_EN))
        assertEquals(ModelState.Ready(dest), mgr.state(VoiceModelId.KWS_EN).value)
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
