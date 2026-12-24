package com.prajanova.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.prajanova.agent.platform.security.SecretStore
import com.prajanova.agent.voice.models.ModelState
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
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
import uniffi.nova_ffi.NoHandle
import uniffi.nova_ffi.FfiDownloadException
import uniffi.nova_ffi.CancelToken

class LlmModelsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var store: DataStore<Preferences>
    private lateinit var registry: ModelRegistry
    private lateinit var rootDir: File
    private lateinit var models: LlmModels

    private val emptySecrets = object : SecretStore {
        override fun get(name: String): String? = null
        override fun set(name: String, value: String?) = Unit
    }

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "models.preferences_pb") }
        registry = ModelRegistry(store, emptySecrets) { "added1" }
        rootDir = File(tmp.root, "voice").apply { mkdirs() }
        models = LlmModels(rootDir, registry, Dispatchers.IO)
    }

    @After fun tearDown() {
        scope.cancel()
    }

    @Test fun partial_download_is_not_ready() = runTest {
        // 1. Only a .part file exists for the built-in model.
        val builtIn = BuiltInModels.QWEN35_4B
        File(rootDir, "${builtIn.folder}.part").writeBytes(ByteArray(16))
        assertNull(models.readyFile(builtIn.id))
        assertEquals(ModelState.Missing, models.state(builtIn.id).value)

        // 2. Built-in file exists with matching .verified sha256, but truncated size.
        val builtInDir = File(rootDir, builtIn.folder).apply { mkdirs() }
        File(builtInDir, "Qwen3.5-4B-Q4_0.gguf").writeBytes(ByteArray(100))
        File(builtInDir, ".verified").writeText(builtIn.sha256!!)
        assertNull(models.readyFile(builtIn.id))
        assertEquals(ModelState.Missing, models.state(builtIn.id).value)

        // 3. Added model whose file size mismatches its .verified marker.
        val added = (registry.add("https://example.com/small.gguf", "Small", null) as AddResult.Added).model
        val addedDir = File(rootDir, added.folder).apply { mkdirs() }
        File(addedDir, "small.gguf").writeBytes(ByteArray(50))
        File(addedDir, ".verified").writeText("size:100")
        assertNull(models.readyFile(added.id))
        assertEquals(ModelState.Missing, models.state(added.id).value)

        // 4. Added model with matching size marker is Ready.
        File(addedDir, ".verified").writeText("size:50")
        assertNotNull(models.readyFile(added.id))
        assertEquals(ModelState.Ready(addedDir), models.state(added.id).value)
    }

    private fun installOmniModelOnly(): File {
        val omni = BuiltInModels.LFM3_OMNI_2B
        val dir = File(rootDir, omni.folder).apply { mkdirs() }
        java.io.RandomAccessFile(File(dir, "LFM3-Omni-2B-Q4_0.gguf"), "rw").use { it.setLength(omni.sizeBytes!!) }
        File(dir, ".verified").writeText(omni.sha256!!)
        return dir
    }

    @Test fun model_without_projector_file_is_not_ready() = runTest {
        val omni = BuiltInModels.LFM3_OMNI_2B
        val dir = installOmniModelOnly()
        assertNull(models.readyFile(omni.id))

        // The projector in place with its marker: ready.
        val proj = omni.projector!!
        java.io.RandomAccessFile(File(dir, "mmproj.gguf"), "rw").use { it.setLength(proj.sizeBytes) }
        File(dir, "mmproj.verified").writeText(proj.sha256)
        assertNotNull(models.readyFile(omni.id))

        // A truncated projector: not ready.
        java.io.RandomAccessFile(File(dir, "mmproj.gguf"), "rw").use { it.setLength(10) }
        assertNull(models.readyFile(omni.id))
    }

    /** A token that remembers [cancel], as the Rust one does: an install given a cancelled token stops at once. */
    private class FakeToken : CancelToken(NoHandle) {
        var cancelled = false
        override fun cancel() { cancelled = true }
    }

    @Test fun fresh_download_installs_model_and_projector() = runTest {
        val omni = BuiltInModels.LFM3_OMNI_2B
        val installed = ArrayList<String>()
        val downloads = LlmModels(
            rootDir, registry, Dispatchers.IO,
            newCancelToken = ::FakeToken,
            installFile = { args, token, _ ->
                if ((token as FakeToken).cancelled) throw FfiDownloadException.Cancelled()
                val dir = File(args.destDir)
                dir.deleteRecursively(); dir.mkdirs()
                val size = if (args.fileName == "mmproj.gguf") omni.projector!!.sizeBytes else omni.sizeBytes!!
                java.io.RandomAccessFile(File(dir, args.fileName), "rw").use { it.setLength(size) }
                File(dir, ".verified").writeText(args.sha256!!)
                installed += args.fileName
                size.toULong()
            },
        )
        // A user on LFM3 with nothing stored: a live collector of the active model moves to Omni once it's in.
        registry.isInstalled = { it == "lfm3_1_7b" || downloads.readyFile(it) != null }
        val seen = MutableStateFlow<String?>(null)
        val job = CoroutineScope(Dispatchers.Default).launch { registry.active.collect { seen.value = it.id } }
        try {
            withContext(Dispatchers.Default) { withTimeout(5_000) { seen.first { it == "lfm3_1_7b" } } }
            downloads.download(omni.id)
            assertEquals(listOf("LFM3-Omni-2B-Q4_0.gguf", "mmproj.gguf"), installed)
            assertNotNull(downloads.readyFile(omni.id))
            withContext(Dispatchers.Default) { withTimeout(5_000) { seen.first { it == "lfm3_omni_2b" } } }
        } finally {
            job.cancel()
        }
    }

    @Test fun resume_fetches_only_projector() = runTest {
        val omni = BuiltInModels.LFM3_OMNI_2B
        installOmniModelOnly()
        assertEquals(listOf(omni.projector!!.url), models.missingFiles(omni.id).map { it.url })
        File(rootDir, omni.folder).deleteRecursively()
        assertEquals(listOf(omni.url, omni.projector!!.url), models.missingFiles(omni.id).map { it.url })
    }

    @Test fun free_space_counts_the_projector() = runTest {
        val omni = BuiltInModels.LFM3_OMNI_2B
        val both = omni.sizeBytes!! + omni.projector!!.sizeBytes
        val tight = LlmModels(rootDir, registry, Dispatchers.IO, availableBytes = { (both * 1.1).toLong() - 1 })
        assertFalse(tight.freeSpaceOk(omni.id))
        val roomy = LlmModels(rootDir, registry, Dispatchers.IO, availableBytes = { (both * 1.1).toLong() + 1 })
        assertTrue(roomy.freeSpaceOk(omni.id))
    }

    @Test fun deleteLegacyLitertlmRemovesOnlyLitertlmFolders() {
        val legacyDir = File(rootDir, "llm_qwen3_1_7b").apply { mkdirs() }
        File(legacyDir, "Qwen3-1.7B.litertlm").writeBytes(ByteArray(8))
        val legacyPart = File(rootDir, "llm_qwen3_1_7b.part").apply { writeBytes(ByteArray(4)) }

        val ggufDir = File(rootDir, "llm_qwen3_5_4b").apply { mkdirs() }
        File(ggufDir, "Qwen3.5-4B-Q4_0.gguf").writeBytes(ByteArray(8))

        val voiceDir = File(rootDir, "vad").apply { mkdirs() }
        File(voiceDir, "silero_vad.int8.onnx").writeBytes(ByteArray(8))

        assertTrue(LlmModels.deleteLegacyLitertlm(tmp.root))
        assertFalse(legacyDir.exists())
        assertFalse(legacyPart.exists())
        assertTrue(ggufDir.exists())
        assertTrue(voiceDir.exists())

        assertFalse(LlmModels.deleteLegacyLitertlm(tmp.root))
    }
}
