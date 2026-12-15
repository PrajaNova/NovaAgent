package dev.draco.launcher.brain.models

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.draco.launcher.security.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelRegistryTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var store: DataStore<Preferences>
    private val secrets = FakeSecrets()
    private var nextId = 0
    private lateinit var registry: ModelRegistry

    private val gemmaUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "m.preferences_pb") }
        registry = ModelRegistry(store, secrets) { "id${nextId++}" }
    }

    @After fun tearDown() { scope.cancel() }

    private suspend fun addGemma(token: String? = null): LlmModel =
        (registry.add(gemmaUrl, null, null, token) as AddResult.Added).model

    @Test fun qwenIsBuiltInAndDefaultActive() = runTest {
        assertEquals(listOf(BuiltInModels.QWEN), registry.models.first())
        assertEquals("qwen3_1_7b", registry.active.first().id)
        assertEquals("llm_qwen3_1_7b", BuiltInModels.QWEN.folder)
        assertTrue(BuiltInModels.QWEN.builtIn)
        assertEquals(977_184_032L, BuiltInModels.QWEN.sizeBytes)
    }

    @Test fun addValidatesLinks() = runTest {
        assertTrue(registry.add("http://x/a.litertlm", null, null, null) is AddResult.Invalid)
        assertTrue(registry.add("https://x/page", null, null, null) is AddResult.Invalid)
        assertTrue(registry.add("not a url", null, null, null) is AddResult.Invalid)

        val added = registry.add("  https://h/m/gemma-4-E2B-it.litertlm?download=true  ", null, null, null)
        added as AddResult.Added
        assertEquals("https://h/m/gemma-4-E2B-it.litertlm?download=true", added.model.url)
        assertEquals("gemma-4-E2B-it", added.model.name)
        assertEquals(PromptStyle.GEMMA, added.model.style)
        assertEquals("llm_id0", added.model.folder)
        assertFalse(added.model.builtIn)

        assertEquals(
            AddResult.Invalid("Already added"),
            registry.add("https://h/m/gemma-4-E2B-it.litertlm?download=true", null, null, null),
        )
        assertEquals(
            AddResult.Invalid("Already added"),
            registry.add("  https://h/m/gemma-4-E2B-it.litertlm?download=true  ", null, null, null),
        )
        assertEquals(AddResult.Invalid("Already added"), registry.add(BuiltInModels.QWEN.url, null, null, null))
        assertEquals(listOf(BuiltInModels.QWEN, added.model), registry.models.first())
    }

    @Test fun styleIsGuessedFromLinkOrName() {
        assertEquals(PromptStyle.GEMMA, PromptStyle.guess("My GEMMA model"))
        assertEquals(PromptStyle.QWEN, PromptStyle.guess("https://h/phi.litertlm"))
    }

    @Test fun styleCanBeOverridden() = runTest {
        val added = registry.add(gemmaUrl, "Mine", PromptStyle.QWEN, null) as AddResult.Added
        assertEquals(PromptStyle.QWEN, added.model.style)
        assertEquals("Mine", added.model.name)
    }

    @Test fun tokenStoredEncryptedNotInJson() = runTest {
        val model = addGemma(token = "hf_abc")
        assertEquals("hf_abc", registry.token(model.id))
        assertEquals("hf_abc", secrets.values["hf_token_${model.id}"])
        val json = store.data.first()[stringPreferencesKey("models")]!!
        assertTrue(json.contains(model.id))
        assertFalse(json.contains("hf_abc"))
    }

    @Test fun removingActiveFallsBackToQwen() = runTest {
        val model = addGemma(token = "hf_abc")
        registry.setActive(model.id)
        assertEquals(model.id, registry.active.first().id)

        registry.remove(model.id)
        assertEquals(BuiltInModels.QWEN, registry.active.first())
        assertEquals(listOf(BuiltInModels.QWEN), registry.models.first())
        assertNull(registry.token(model.id))
    }

    @Test fun unknownActiveIdReadsAsQwen() = runTest {
        store.edit { it[stringPreferencesKey("active_id")] = "gone" }
        assertEquals(BuiltInModels.QWEN, registry.active.first())
        registry.setActive("also-gone")
        assertEquals(BuiltInModels.QWEN, registry.active.first())
    }

    @Test fun builtInCannotBeRemoved() = runTest {
        registry.remove(BuiltInModels.QWEN.id)
        assertEquals(listOf(BuiltInModels.QWEN), registry.models.first())
    }

    @Test fun updateChangesNameStyleAndToken() = runTest {
        val model = addGemma(token = "hf_abc")

        registry.update(model.id, "Renamed", PromptStyle.QWEN, TokenChange.Keep)
        val updated = registry.models.first().last()
        assertEquals("Renamed", updated.name)
        assertEquals(PromptStyle.QWEN, updated.style)
        assertEquals(gemmaUrl, updated.url)
        assertEquals("hf_abc", registry.token(model.id))

        registry.update(model.id, "Renamed", PromptStyle.QWEN, TokenChange.Set("hf_new"))
        assertEquals("hf_new", registry.token(model.id))

        registry.update(model.id, "Renamed", PromptStyle.QWEN, TokenChange.Clear)
        assertNull(registry.token(model.id))

        registry.update(BuiltInModels.QWEN.id, "Nope", PromptStyle.GEMMA, TokenChange.Set("x"))
        assertEquals(BuiltInModels.QWEN, registry.models.first().first())
        assertNull(registry.token(BuiltInModels.QWEN.id))
    }

    @Test fun recordSizeIsKept() = runTest {
        val model = addGemma()
        registry.recordSize(model.id, 2_481_831_936L)
        assertEquals(2_481_831_936L, registry.models.first().last().sizeBytes)
    }

    @Test fun unreadableEntryIsKeptOnWrite() = runTest {
        val unreadable = """{"id":"x1","name":"Old","url":"https://h/old.litertlm","style":"FUTURE"}"""
        val readable = """{"id":"x2","name":"Ok","url":"https://h/ok.litertlm","style":"QWEN"}"""
        store.edit { it[MODELS] = "[$unreadable,$readable]" }
        assertEquals(listOf("qwen3_1_7b", "x2"), registry.models.first().map { it.id })

        val model = addGemma()
        val raw = store.data.first()[MODELS]!!
        assertTrue(raw, raw.contains("\"FUTURE\"") && raw.contains("\"x1\""))
        assertTrue(raw, raw.contains("\"x2\"") && raw.contains(model.id))
        assertEquals(listOf("qwen3_1_7b", "x2", model.id), registry.models.first().map { it.id })
    }

    @Test fun corruptJsonRefusesWrites() = runTest {
        store.edit { it[MODELS] = "{not json" }
        assertEquals(listOf(BuiltInModels.QWEN), registry.models.first())

        assertEquals(AddResult.Invalid("Saved models can't be read"), registry.add(gemmaUrl, null, null, "hf_abc"))
        registry.update("x", "Name", PromptStyle.QWEN, TokenChange.Set("hf_x"))
        registry.remove("x")
        registry.recordSize("x", 1L)
        assertEquals("{not json", store.data.first()[MODELS])
        assertTrue(secrets.values.isEmpty())
    }

    @Test fun tokenFailureLeavesNoModel() = runTest {
        val failing = ModelRegistry(store, object : SecretStore {
            override fun get(name: String): String? = null
            override fun set(name: String, value: String?) {
                if (!value.isNullOrBlank()) throw IllegalStateException("keystore broken")
            }
        }) { "id${nextId++}" }

        assertEquals(AddResult.Invalid("Couldn't save the token"), failing.add(gemmaUrl, null, null, "hf_abc"))
        assertEquals(listOf(BuiltInModels.QWEN), failing.models.first())
    }

    private val MODELS = stringPreferencesKey("models")

    private class FakeSecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        override fun get(name: String): String? = values[name]
        override fun set(name: String, value: String?) {
            if (value.isNullOrBlank()) values.remove(name) else values[name] = value.trim()
        }
    }

    @Test fun recordPeakKeepsTheHigherValue() = runTest {
        val model = addGemma()
        registry.recordPeak(model.id, 4_000_000_000L)
        registry.recordPeak(model.id, 3_000_000_000L)
        assertEquals(4_000_000_000L, registry.models.first().last().measuredPeakBytes)
    }

    @Test fun builtInPeakIsStoredToo() = runTest {
        registry.recordPeak(BuiltInModels.QWEN.id, 3_100_000_000L)
        registry.recordPeak(BuiltInModels.QWEN.id, 2_900_000_000L)
        assertEquals(3_100_000_000L, registry.models.first().first().measuredPeakBytes)
        assertEquals(3_100_000_000L, registry.active.first().measuredPeakBytes)
        registry.recordPeak("unknown", 1L) // ignored
        assertEquals(1, registry.models.first().size)
    }
}
