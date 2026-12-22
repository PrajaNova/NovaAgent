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
