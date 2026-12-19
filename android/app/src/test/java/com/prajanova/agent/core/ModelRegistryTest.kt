package com.prajanova.agent.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prajanova.agent.platform.security.SecretStore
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
        (registry.add(gemmaUrl, null, token) as AddResult.Added).model

    @Test fun gemmaIsDefaultActiveAndQwenKeepsItsFolder() = runTest {
        assertEquals(BuiltInModels.all, registry.models.first())
        assertEquals("gemma4_e2b", registry.active.first().id)
        assertEquals("llm_qwen3_1_7b", BuiltInModels.QWEN.folder)
        assertTrue(BuiltInModels.QWEN.builtIn)
        assertEquals(977_184_032L, BuiltInModels.QWEN.sizeBytes)
    }

    @Test fun addKeepsMinRamOnlyWhenPositive() = runTest {
        val m = (registry.add(gemmaUrl, null, null, minRamGb = 8) as AddResult.Added).model
        assertEquals(8, registry.models.first().first { it.id == m.id }.minTotalRamGb)
        val n = (registry.add("https://x/b.litertlm", null, null, minRamGb = 0) as AddResult.Added).model
        assertEquals(null, registry.models.first().first { it.id == n.id }.minTotalRamGb)
    }

    @Test fun addValidatesLinks() = runTest {
        assertTrue(registry.add("http://x/a.litertlm", null, null) is AddResult.Invalid)
        assertTrue(registry.add("https://x/page", null, null) is AddResult.Invalid)
        assertTrue(registry.add("not a url", null, null) is AddResult.Invalid)

        val added = registry.add("  https://h/m/gemma-4-E2B-it.litertlm?download=true  ", null, null)
        added as AddResult.Added
        assertEquals("https://h/m/gemma-4-E2B-it.litertlm?download=true", added.model.url)
        assertEquals("gemma-4-E2B-it", added.model.name)
        assertEquals("llm_id0", added.model.folder)
        assertFalse(added.model.builtIn)

        assertEquals(
            AddResult.Invalid("Already added"),
            registry.add("https://h/m/gemma-4-E2B-it.litertlm?download=true", null, null),
        )
        assertEquals(
            AddResult.Invalid("Already added"),
            registry.add("  https://h/m/gemma-4-E2B-it.litertlm?download=true  ", null, null),
        )
        assertEquals(AddResult.Invalid("Already added"), registry.add(BuiltInModels.QWEN.url, null, null))
        assertEquals(BuiltInModels.all + added.model, registry.models.first())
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
        assertEquals(BuiltInModels.DEFAULT, registry.active.first())
        assertEquals(BuiltInModels.all, registry.models.first())
        assertNull(registry.token(model.id))
    }

    @Test fun unknownActiveIdReadsAsQwen() = runTest {
        store.edit { it[stringPreferencesKey("active_id")] = "gone" }
        assertEquals(BuiltInModels.DEFAULT, registry.active.first())
        registry.setActive("also-gone")
        assertEquals(BuiltInModels.DEFAULT, registry.active.first())
    }

    @Test fun builtInCannotBeRemoved() = runTest {
        registry.remove(BuiltInModels.QWEN.id)
        assertEquals(BuiltInModels.all, registry.models.first())
    }

    @Test fun updateChangesNameStyleAndToken() = runTest {
        val model = addGemma(token = "hf_abc")

        registry.update(model.id, "Renamed", TokenChange.Keep)
        val updated = registry.models.first().last()
        assertEquals("Renamed", updated.name)
        assertEquals(gemmaUrl, updated.url)
        assertEquals("hf_abc", registry.token(model.id))

        registry.update(model.id, "Renamed", TokenChange.Set("hf_new"))
        assertEquals("hf_new", registry.token(model.id))

        registry.update(model.id, "Renamed", TokenChange.Clear)
        assertNull(registry.token(model.id))

        registry.update(BuiltInModels.QWEN.id, "Nope", TokenChange.Set("x"))
        assertEquals(BuiltInModels.QWEN, registry.models.first().first { it.id == BuiltInModels.QWEN.id })
        assertNull(registry.token(BuiltInModels.QWEN.id))
    }

    @Test fun recordSizeIsKept() = runTest {
        val model = addGemma()
        registry.recordSize(model.id, 2_481_831_936L)
        assertEquals(2_481_831_936L, registry.models.first().last().sizeBytes)
    }

    @Test fun unreadableEntryIsKeptOnWrite() = runTest {
        val unreadable = """{"id":"x1","name":"Old"}"""
        val readable = """{"id":"x2","name":"Ok","url":"https://h/ok.litertlm"}"""
        store.edit { it[MODELS] = "[$unreadable,$readable]" }
        assertEquals(listOf("gemma4_e2b", "qwen3_1_7b", "x2"), registry.models.first().map { it.id })

        val model = addGemma()
        val raw = store.data.first()[MODELS]!!
        assertTrue(raw, raw.contains("\"Old\"") && raw.contains("\"x1\""))
        assertTrue(raw, raw.contains("\"x2\"") && raw.contains(model.id))
        assertEquals(listOf("gemma4_e2b", "qwen3_1_7b", "x2", model.id), registry.models.first().map { it.id })
    }

    @Test fun corruptJsonRefusesWrites() = runTest {
        store.edit { it[MODELS] = "{not json" }
        assertEquals(BuiltInModels.all, registry.models.first())

        assertEquals(AddResult.Invalid("Saved models can't be read"), registry.add(gemmaUrl, null, "hf_abc"))
        registry.update("x", "Name", TokenChange.Set("hf_x"))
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

        assertEquals(AddResult.Invalid("Couldn't save the token"), failing.add(gemmaUrl, null, "hf_abc"))
        assertEquals(BuiltInModels.all, failing.models.first())
    }

    private val MODELS = stringPreferencesKey("models")

    private class FakeSecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        override fun get(name: String): String? = values[name]
        override fun set(name: String, value: String?) {
            if (value.isNullOrBlank()) values.remove(name) else values[name] = value.trim()
        }
    }

    @Test fun adjustPeaksMovesOrForgetsThem() = runTest {
        val id = BuiltInModels.QWEN.id
        val otherId = BuiltInModels.DEFAULT.id
        suspend fun peak(target: String) = registry.models.first().first { it.id == target }.measuredPeakBytes
        registry.recordPeak(id, 5_000_000_000L)
        registry.recordPeak(otherId, 6_000_000_000L)
        registry.adjustPeaks(id) { it - 1_000_000_000L }
        assertEquals(4_000_000_000L, peak(id))
        assertEquals(6_000_000_000L, peak(otherId))
        registry.adjustPeaks(id) { null }
        assertEquals(BuiltInModels.QWEN.measuredPeakBytes, peak(id))
        assertEquals(6_000_000_000L, peak(otherId))
    }

    @Test fun recordPeakKeepsTheHigherValue() = runTest {
        val model = addGemma()
        registry.recordPeak(model.id, 4_000_000_000L)
        registry.recordPeak(model.id, 3_000_000_000L)
        assertEquals(4_000_000_000L, registry.models.first().last().measuredPeakBytes)
    }

    @Test fun builtInPeakIsStoredToo() = runTest {
        registry.recordPeak(BuiltInModels.DEFAULT.id, 4_100_000_000L)
        registry.recordPeak(BuiltInModels.DEFAULT.id, 3_900_000_000L)
        assertEquals(4_100_000_000L, registry.models.first().first().measuredPeakBytes)
        assertEquals(4_100_000_000L, registry.active.first().measuredPeakBytes)
        registry.recordPeak("unknown", 1L) // ignored
        assertEquals(BuiltInModels.all.size, registry.models.first().size)
    }

    @Test fun visionAndTextPeaksAreStoredSeparately() = runTest {
        val builtIn = BuiltInModels.DEFAULT
        registry.recordPeak(builtIn.id, 3_200_000_000L, vision = false)
        registry.recordPeak(builtIn.id, 4_100_000_000L, vision = true)
        val storedBuiltIn = registry.models.first().first { it.id == builtIn.id }
        assertEquals(3_200_000_000L, storedBuiltIn.measuredPeakBytes)
        assertEquals(4_100_000_000L, storedBuiltIn.measuredVisionPeakBytes)

        val added = addGemma()
        registry.recordPeak(added.id, 2_800_000_000L, vision = false)
        registry.recordPeak(added.id, 3_900_000_000L, vision = true)
        val storedAdded = registry.models.first().last()
        assertEquals(2_800_000_000L, storedAdded.measuredPeakBytes)
        assertEquals(3_900_000_000L, storedAdded.measuredVisionPeakBytes)
    }

    @Test fun marketplaceModelsUseLitertCommunityUrlsAndCanBeAdded() = runTest {
        assertEquals(6, ModelMarketplace.all.size)
        for (entry in ModelMarketplace.all) {
            val m = entry.model
            assertTrue(m.url.startsWith("https://huggingface.co/litert-community/"))
            assertTrue(m.url.endsWith(".litertlm"))
            assertTrue((m.sizeBytes ?: 0L) > 0L)
            assertTrue(!m.sha256.isNullOrBlank())
            val res = registry.add(
                url = m.url,
                name = m.name,
                token = null,
                minRamGb = m.minTotalRamGb,
                sizeBytes = m.sizeBytes,
                sha256 = m.sha256,
                maxContextTokens = m.maxContextTokens,
            )
            assertTrue(res is AddResult.Added)
            val added = (res as AddResult.Added).model
            assertEquals(m.sizeBytes, added.sizeBytes)
            assertEquals(m.sha256, added.sha256)
        }
    }
}
