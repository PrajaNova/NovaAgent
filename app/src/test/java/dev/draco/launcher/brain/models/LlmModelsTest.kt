package dev.draco.launcher.brain.models

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.draco.launcher.security.SecretStore
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.ResumableFetch
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Every host resolves to the mock server and `https` is rewritten to plain `http` on its port, so real model
 * links (huggingface.co, other hosts) can be used as-is and OkHttp's own redirect handling is exercised.
 */
class LlmModelsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var server: MockWebServer
    private lateinit var registry: ModelRegistry
    private lateinit var root: File
    private val secrets = FakeSecrets()
    private var nextId = 0

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        server = MockWebServer().apply { start() }
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "m.preferences_pb") }
        registry = ModelRegistry(store, secrets) { "id${nextId++}" }
        root = File(tmp.root, "voice")
    }

    @After fun tearDown() {
        server.shutdown()
        scope.cancel()
    }

    private fun models(builtIns: List<LlmModel> = BuiltInModels.all): LlmModels {
        val http = OkHttpClient.Builder()
            .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
            .addInterceptor { chain ->
                val url = chain.request().url
                chain.proceed(chain.request().newBuilder().url(url.newBuilder().scheme("http").port(server.port).build()).build())
            }
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        return LlmModels(root, ResumableFetch(http, Dispatchers.IO), registry, Dispatchers.IO, builtIns = builtIns)
    }

    private suspend fun add(url: String, token: String? = null): LlmModel =
        (registry.add(url, null, null, token) as AddResult.Added).model

    private val qwen = BuiltInModels.QWEN
    private val qwenFile get() = File(root, "llm_qwen3_1_7b/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm")

    @Test fun builtInVerifiesSha() = runBlocking {
        val body = "qwen-bytes".toByteArray()
        val pinned = qwen.copy(sha256 = sha256Hex(body))
        val mm = models(builtIns = listOf(pinned))
        server.enqueue(MockResponse().setBody("wrong-bytes"))
        mm.download(qwen.id)
        assertTrue(mm.state(qwen.id).value is ModelState.Failed)
        assertNull(mm.readyFile(qwen.id))
        assertFalse(File(root, "llm_qwen3_1_7b.part").exists())

        server.enqueue(MockResponse().setBody(Buffer().write(body)))
        mm.download(qwen.id)

        assertTrue(mm.state(qwen.id).value is ModelState.Ready)
        assertTrue(body.contentEquals(mm.readyFile(qwen.id)!!.readBytes()))
        assertEquals(qwenFile, mm.readyFile(qwen.id))
        assertEquals(pinned.sha256, File(root, "llm_qwen3_1_7b/.verified").readText())
        assertEquals("/litert-community/Qwen3-1.7B/resolve/3e71fdc616e563401dead2e0992fbf39c79390f6/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", server.takeRequest().path)
    }

    @Test fun existingQwenInstallIsReady() = runBlocking {
        qwenFile.parentFile!!.mkdirs()
        qwenFile.writeText("model")
        File(qwenFile.parentFile, ".verified").writeText(qwen.sha256!!)
        val mm = models()

        assertEquals(qwenFile, mm.readyFile(qwen.id))
        assertTrue(mm.state(qwen.id).value is ModelState.Ready)
        assertEquals(0, server.requestCount)
    }

    @Test fun probeSizeAsksTheServerAndRecordsIt() = runBlocking {
        val model = add("https://huggingface.co/m/big.litertlm", token = "hf_abc")
        server.enqueue(MockResponse().setHeader("Content-Length", "3486040064"))
        val mm = models()

        assertEquals(3_486_040_064L, mm.probeSize(model.id))

        val req = server.takeRequest()
        assertEquals("HEAD", req.method)
        assertEquals("Bearer hf_abc", req.getHeader("Authorization"))
        assertEquals(3_486_040_064L, registry.models.first().single { it.id == model.id }.sizeBytes)
        // Known now: no second request.
        assertEquals(3_486_040_064L, mm.probeSize(model.id))
        assertEquals(1, server.requestCount)
    }

    @Test fun probeSizeReadsTheRedirectsLinkedSize() = runBlocking {
        val model = add("https://huggingface.co/m/big.litertlm")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/cdn/big.litertlm").setHeader("X-Linked-Size", "5000").setHeader("Content-Length", "1068"))
        server.enqueue(MockResponse().setResponseCode(200))
        assertEquals(5000L, models().probeSize(model.id))
    }

    @Test fun probeSizeIsNullWhenTheServerWontSay() = runBlocking {
        val model = add("https://example.com/m/x.litertlm")
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(models().probeSize(model.id))
    }

    @Test fun addedModelReadyWhenSizeMatches() = runBlocking {
        val bytes = ByteArray(10_000).also(Random(1)::nextBytes)
        val model = add("https://example.com/m/small.litertlm?download=true")
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        val mm = models()

        mm.download(model.id)

        val file = mm.readyFile(model.id)
        assertEquals(File(root, "llm_id0/small.litertlm"), file)
        assertTrue(bytes.contentEquals(file!!.readBytes()))
        assertEquals("size:10000", File(root, "llm_id0/.verified").readText())
        assertEquals(10_000L, registry.models.first().single { it.id == model.id }.sizeBytes)
        assertTrue(mm.state(model.id).value is ModelState.Ready)
    }

    @Test fun noLengthIsNotReady() = runBlocking {
        val model = add("https://example.com/m/chunked.litertlm")
        server.enqueue(MockResponse().setChunkedBody("abcdefghij", 3))
        val mm = models()

        mm.download(model.id)

        val state = mm.state(model.id).value
        assertTrue("got $state", state is ModelState.Failed && state.retryable)
        assertNull(mm.readyFile(model.id))
    }

    @Test fun resumesAfterDrop() = runBlocking {
        val bytes = ByteArray(64 * 1024).also(Random(2)::nextBytes)
        val model = add("https://example.com/m/drop.litertlm")
        val ranges = mutableListOf<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                ranges += range
                if (range == null) {
                    return MockResponse()
                        .setBody(Buffer().write(bytes, 0, bytes.size / 2))
                        .setHeader("Content-Length", bytes.size) // after setBody, which sets its own
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }
                val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                    .setBody(Buffer().write(bytes, from, bytes.size - from))
            }
        }
        val mm = models()

        mm.download(model.id)
        assertNull(mm.readyFile(model.id))
        mm.download(model.id)

        assertEquals("bytes=${bytes.size / 2}-", ranges.last())
        assertTrue(bytes.contentEquals(mm.readyFile(model.id)!!.readBytes()))
    }

    @Test fun resumeAfterFileChangedRestarts() = runBlocking {
        val old = ByteArray(64 * 1024).also(Random(4)::nextBytes)
        val new = ByteArray(48 * 1024).also(Random(5)::nextBytes)
        val model = add("https://example.com/m/changed.litertlm")
        server.enqueue(
            MockResponse().setBody(Buffer().write(old, 0, old.size / 2)).setHeader("Content-Length", old.size)
                .setHeader("ETag", "\"a\"").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
        )
        server.enqueue(MockResponse().setHeader("ETag", "\"b\"").setBody(Buffer().write(new)))
        val mm = models()

        mm.download(model.id)
        assertNull(mm.readyFile(model.id))
        mm.download(model.id)

        server.takeRequest()
        assertEquals("\"a\"", server.takeRequest().getHeader("If-Range"))
        assertTrue(mm.state(model.id).value is ModelState.Ready)
        assertTrue(new.contentEquals(mm.readyFile(model.id)!!.readBytes()))
    }

    @Test fun partialContentShortIsRetryable() = runBlocking {
        val model = add("https://example.com/m/short206.litertlm")
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-599/1000")
                .setBody(Buffer().write(ByteArray(600))),
        )
        val mm = models()

        mm.download(model.id)

        val state = mm.state(model.id).value
        assertTrue("got $state", state is ModelState.Failed && state.retryable)
        assertEquals(600L, File(root, "llm_id0.part").length())
    }

    @Test fun shortFileIsFailed() = runBlocking {
        val model = add("https://example.com/m/short.litertlm")
        server.enqueue(
            MockResponse().setBody(Buffer().write(ByteArray(600))).setHeader("Content-Length", 1000)
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
        )
        val mm = models()

        mm.download(model.id)

        assertTrue(mm.state(model.id).value is ModelState.Failed)
        assertNull(mm.readyFile(model.id))
    }

    @Test fun tokenOnlySentToHuggingFace() = runBlocking {
        val hf = add("https://huggingface.co/org/repo/resolve/main/gated.litertlm", token = "hf_abc")
        val other = add("https://example.com/m/other.litertlm", token = "hf_abc")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://cdn-lfs.hf.co:${server.port}/blob/gated.litertlm"))
        server.enqueue(MockResponse().setBody("hf-model"))
        server.enqueue(MockResponse().setBody("other-model"))
        val mm = models()

        mm.download(hf.id)
        mm.download(other.id)

        val first = server.takeRequest()
        assertEquals("huggingface.co", first.getHeader("Host")!!.substringBefore(':'))
        assertEquals("Bearer hf_abc", first.getHeader("Authorization"))
        val cdn = server.takeRequest()
        assertEquals("cdn-lfs.hf.co", cdn.getHeader("Host")!!.substringBefore(':'))
        assertNull(cdn.getHeader("Authorization"))
        val third = server.takeRequest()
        assertEquals("example.com", third.getHeader("Host")!!.substringBefore(':'))
        assertNull(third.getHeader("Authorization"))
        assertNotNull(mm.readyFile(hf.id))
        assertNotNull(mm.readyFile(other.id))
    }

    @Test fun cancelKeepsPart() = runBlocking {
        val bytes = ByteArray(256 * 1024).also(Random(3)::nextBytes)
        val model = add("https://example.com/m/slow.litertlm")
        server.enqueue(
            MockResponse().setHeader("Content-Length", bytes.size).setBody(Buffer().write(bytes))
                .throttleBody(16 * 1024L, 100, TimeUnit.MILLISECONDS),
        )
        val mm = models()
        val job = launch(Dispatchers.IO) { mm.download(model.id) }
        mm.state(model.id).first { it is ModelState.Downloading && it.bytes > 0 }

        mm.cancel(model.id)
        job.join()

        assertEquals(ModelState.Missing, mm.state(model.id).value)
        val part = File(root, "llm_id0.part")
        assertTrue(part.isFile && part.length() in 1 until bytes.size)
    }

    @Test fun deleteRemovesFolderAndPart() = runBlocking {
        val model = add("https://example.com/m/del.litertlm")
        server.enqueue(MockResponse().setBody("whole"))
        val mm = models()
        mm.download(model.id)
        assertNotNull(mm.readyFile(model.id))
        File(root, "llm_id0.part").writeText("leftover")

        mm.delete(model.id)

        assertFalse(File(root, "llm_id0").exists())
        assertFalse(File(root, "llm_id0.part").exists())
        assertEquals(ModelState.Missing, mm.state(model.id).value)
        assertNull(mm.readyFile(model.id))
    }

    @Test fun deleteWorksAfterRegistryRemove() = runBlocking {
        val model = add("https://example.com/m/gone.litertlm")
        server.enqueue(MockResponse().setBody("whole"))
        val mm = models()
        mm.download(model.id)
        File(root, "llm_id0.part").writeText("leftover")
        File(root, "llm_id0.part.etag").writeText("\"a\"")
        registry.remove(model.id)

        mm.delete(model.id)
        mm.delete("../voice")

        assertFalse(File(root, "llm_id0").exists())
        assertFalse(File(root, "llm_id0.part").exists())
        assertFalse(File(root, "llm_id0.part.etag").exists())
        assertTrue(root.isDirectory)
    }

    @Test fun freeSpaceUsesKnownSize() = runBlocking {
        val size = qwen.sizeBytes!!
        val http = OkHttpClient()
        assertTrue(LlmModels(root, ResumableFetch(http, Dispatchers.IO), registry, Dispatchers.IO, availableBytes = { size * 2 }).freeSpaceOk(qwen.id))
        assertFalse(LlmModels(root, ResumableFetch(http, Dispatchers.IO), registry, Dispatchers.IO, availableBytes = { size }).freeSpaceOk(qwen.id))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class FakeSecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        override fun get(name: String): String? = values[name]
        override fun set(name: String, value: String?) {
            if (value.isNullOrBlank()) values.remove(name) else values[name] = value.trim()
        }
    }
}
