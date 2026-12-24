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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    private val gemmaUrl = "https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it.gguf"

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "m.preferences_pb") }
        registry = ModelRegistry(store, secrets) { "id${nextId++}" }
    }

    @After fun tearDown() { scope.cancel() }

    private suspend fun addGemma(token: String? = null): LlmModel =
        (registry.add(gemmaUrl, null, token) as AddResult.Added).model

    @Test fun omniIsDefaultActiveAndQwen4bKeepsItsFolder() = runTest {
        assertEquals(BuiltInModels.all, registry.models.first())
        assertEquals("lfm3_omni_2b", registry.active.first().id)
        assertEquals("llm_qwen3_5_4b", BuiltInModels.QWEN35_4B.folder)
        assertTrue(BuiltInModels.QWEN35_4B.builtIn)
        assertEquals(2_583_221_408L, BuiltInModels.QWEN35_4B.sizeBytes)
    }

    @Test fun addKeepsMinRamOnlyWhenPositive() = runTest {
        val m = (registry.add(gemmaUrl, null, null, minRamGb = 8) as AddResult.Added).model
        assertEquals(8, registry.models.first().first { it.id == m.id }.minTotalRamGb)
        val n = (registry.add("https://x/b.gguf", null, null, minRamGb = 0) as AddResult.Added).model
        assertEquals(null, registry.models.first().first { it.id == n.id }.minTotalRamGb)
    }

    @Test fun addValidatesLinks() = runTest {
        assertTrue(registry.add("http://x/a.gguf", null, null) is AddResult.Invalid)
        assertTrue(registry.add("https://x/page", null, null) is AddResult.Invalid)
        assertTrue(registry.add("not a url", null, null) is AddResult.Invalid)

        val added = registry.add("  https://h/m/gemma-4-E2B-it.gguf?download=true  ", null, null)
        added as AddResult.Added
        assertEquals("https://h/m/gemma-4-E2B-it.gguf?download=true", added.model.url)
        assertEquals("gemma-4-E2B-it", added.model.name)
        assertEquals("llm_id0", added.model.folder)
        assertFalse(added.model.builtIn)

        assertEquals(
            AddResult.Invalid("Already added"),
            registry.add("https://h/m/gemma-4-E2B-it.gguf?download=true", null, null),
        )
        assertEquals(
            AddResult.Invalid("Already added"),
            registry.add("  https://h/m/gemma-4-E2B-it.gguf?download=true  ", null, null),
        )
        assertEquals(AddResult.Invalid("Already added"), registry.add(BuiltInModels.QWEN35_4B.url, null, null))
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
        registry.remove(BuiltInModels.QWEN35_4B.id)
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

        registry.update(BuiltInModels.QWEN35_4B.id, "Nope", TokenChange.Set("x"))
        assertEquals(BuiltInModels.QWEN35_4B, registry.models.first().first { it.id == BuiltInModels.QWEN35_4B.id })
        assertNull(registry.token(BuiltInModels.QWEN35_4B.id))
    }

    @Test fun recordSizeIsKept() = runTest {
        val model = addGemma()
        registry.recordSize(model.id, 2_481_831_936L)
        assertEquals(2_481_831_936L, registry.models.first().last().sizeBytes)
    }

    @Test fun unreadableEntryIsKeptOnWrite() = runTest {
        val unreadable = """{"id":"x1","name":"Old"}"""
        val readable = """{"id":"x2","name":"Ok","url":"https://h/ok.gguf"}"""
        store.edit { it[MODELS] = "[$unreadable,$readable]" }
        assertEquals(listOf("lfm3_omni_2b", "lfm3_1_7b", "qwen3_5_2b", "qwen3_5_4b", "x2"), registry.models.first().map { it.id })

        val model = addGemma()
        val raw = store.data.first()[MODELS]!!
        assertTrue(raw, raw.contains("\"Old\"") && raw.contains("\"x1\""))
        assertTrue(raw, raw.contains("\"x2\"") && raw.contains(model.id))
        assertEquals(listOf("lfm3_omni_2b", "lfm3_1_7b", "qwen3_5_2b", "qwen3_5_4b", "x2", model.id), registry.models.first().map { it.id })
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
        val id = BuiltInModels.QWEN35_4B.id
        val otherId = addGemma().id
        suspend fun peak(target: String) = registry.models.first().first { it.id == target }.measuredPeakBytes
        registry.recordPeak(id, 5_000_000_000L)
        registry.recordPeak(otherId, 6_000_000_000L)
        registry.adjustPeaks(id) { it - 1_000_000_000L }
        assertEquals(4_000_000_000L, peak(id))
        assertEquals(6_000_000_000L, peak(otherId))
        registry.adjustPeaks(id) { null }
        assertEquals(BuiltInModels.QWEN35_4B.measuredPeakBytes, peak(id))
        assertEquals(6_000_000_000L, peak(otherId))
    }

    @Test fun recordPeakKeepsTheHigherValue() = runTest {
        val model = addGemma()
        registry.recordPeak(model.id, 4_000_000_000L)
        registry.recordPeak(model.id, 3_000_000_000L)
        assertEquals(4_000_000_000L, registry.models.first().last().measuredPeakBytes)
    }

    @Test fun peaksMeasuredUnderLiteRtAreIgnored() = runTest {
        store.edit { it[androidx.datastore.preferences.core.stringPreferencesKey("peaks")] = """{"qwen3_5_4b":5997025280}""" }
        assertEquals(null, registry.models.first().first { it.id == "qwen3_5_4b" }.measuredPeakBytes)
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

    @Test fun marketplaceIsEmptyUntilGgufEntriesAreVerified() = runTest {
        assertTrue(ModelMarketplace.all.isEmpty())
    }

    @Test fun only_gguf_links_are_accepted() = runTest {
        assertTrue(registry.add("https://huggingface.co/org/repo/resolve/main/model.litertlm", null, null) is AddResult.Invalid)
        assertTrue(registry.add("http://example.com/model.gguf", null, null) is AddResult.Invalid)
        val ok = registry.add("https://huggingface.co/org/repo/resolve/abc123/model.gguf", null, null)
        assertTrue(ok is AddResult.Added)
        assertEquals("model", (ok as AddResult.Added).model.name)
    }

    @Test fun storedOldDefaultMovesToLfm3OnlyOnceItIsInstalled() = runTest {
        store.edit { it[stringPreferencesKey("active_id")] = "qwen3_5_2b" }
        registry.isInstalled = { false }
        assertEquals("qwen3_5_2b", registry.active.first().id)
        registry.isInstalled = { it == "lfm3_1_7b" }
        assertEquals("lfm3_1_7b", registry.active.first().id)
        registry.isInstalled = { true }
        assertEquals("lfm3_omni_2b", registry.active.first().id)
    }

    @Test fun old_default_moves_to_omni() = runTest {
        // Nothing stored: the user was on LFM3 by default. It stays until Omni is installed.
        registry.isInstalled = { it == "lfm3_1_7b" }
        assertEquals("lfm3_1_7b", registry.active.first().id)
        registry.isInstalled = { it == "lfm3_1_7b" || it == "lfm3_omni_2b" }
        assertEquals("lfm3_omni_2b", registry.active.first().id)
        // A fresh install with nothing downloaded is offered Omni.
        registry.isInstalled = { false }
        assertEquals("lfm3_omni_2b", registry.active.first().id)
    }

    @Test fun a_live_collector_moves_to_omni_when_it_is_installed() = runTest {
        // The chat and Model settings hold one collector for the app's life: an install must re-emit.
        registry.isInstalled = { it == "lfm3_1_7b" }
        val seen = MutableStateFlow<String?>(null)
        val job = CoroutineScope(Dispatchers.Default).launch { registry.active.collect { seen.value = it.id } }
        try {
            withContext(Dispatchers.Default) { withTimeout(5_000) { seen.first { it == "lfm3_1_7b" } } }
            registry.isInstalled = { it == "lfm3_1_7b" || it == "lfm3_omni_2b" }
            registry.installsChanged()
            withContext(Dispatchers.Default) { withTimeout(5_000) { seen.first { it == "lfm3_omni_2b" } } }
        } finally {
            job.cancel()
        }
    }

    @Test fun picked_lfm3_is_kept_after_omni() = runTest {
        store.edit {
            it[stringPreferencesKey("active_id")] = "lfm3_1_7b"
            it[stringPreferencesKey("default_rev")] = "lfm3"
        }
        registry.isInstalled = { true }
        assertEquals("lfm3_1_7b", registry.active.first().id)
        registry.setActive("lfm3_1_7b")
        assertEquals("lfm3_1_7b", registry.active.first().id)
    }

    @Test fun omni_pins_projector() = runTest {
        val omni = BuiltInModels.LFM3_OMNI_2B
        assertEquals("LFM3 Omni 2B", omni.name)
        assertTrue(omni.url.endsWith("/LFM3-Omni-2B-Q4_0.gguf"))
        assertEquals(1_049_617_920L, omni.sizeBytes)
        val proj = omni.projector!!
        assertTrue(proj.url.endsWith("/mmproj-LFM3-Omni-2B-Q8_0.gguf"))
        assertEquals(506_842_528L, proj.sizeBytes)
        assertEquals(64, proj.sha256.length)
        assertTrue(omni.vision)
        assertTrue(omni.tools)
        assertEquals(6, omni.minTotalRamGb)
        assertNull(BuiltInModels.LFM3_1_7B.projector)
        assertFalse(BuiltInModels.LFM3_1_7B.vision)
    }

    @Test fun explicitPickAfterTheFlagIsKept() = runTest {
        store.edit { it[stringPreferencesKey("active_id")] = "qwen3_5_2b" }
        registry.isInstalled = { true }
        registry.setActive("qwen3_5_2b")
        assertEquals("qwen3_5_2b", registry.active.first().id)
        registry.setActive("qwen3_5_4b")
        assertEquals("qwen3_5_4b", registry.active.first().id)
    }

    @Test fun storedQwen4bAndAddedModelsKeepTheirChoice() = runTest {
        store.edit { it[stringPreferencesKey("active_id")] = "qwen3_5_4b" }
        assertEquals("qwen3_5_4b", registry.active.first().id)
    }

    @Test fun default_is_omni_and_lfm3_stays_built_in() = runTest {
        assertEquals(
            listOf(BuiltInModels.LFM3_OMNI_2B, BuiltInModels.LFM3_1_7B, BuiltInModels.QWEN35_2B, BuiltInModels.QWEN35_4B),
            BuiltInModels.all,
        )
        assertEquals(BuiltInModels.LFM3_OMNI_2B, BuiltInModels.DEFAULT)
        assertEquals("lfm3_omni_2b", registry.active.first().id)
        assertEquals(
            "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/cd0c74c575b5c416f3011b5b4c298077f26ca8c2/LFM3-1.7B-QAD-Q4_0.gguf",
            BuiltInModels.LFM3_1_7B.url,
        )
        assertEquals("43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452", BuiltInModels.LFM3_1_7B.sha256)
        assertEquals(1_049_615_680L, BuiltInModels.LFM3_1_7B.sizeBytes)
        assertTrue(BuiltInModels.LFM3_1_7B.tools)
        assertEquals("llm_lfm3_1_7b", BuiltInModels.LFM3_1_7B.folder)
        assertEquals(
            "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q4_0.gguf",
            BuiltInModels.QWEN35_2B.url,
        )
        assertEquals(
            "cd70221bebaee0503e0f6717e174250cd7825aa88438b3aabec9ad55731d9bb1",
            BuiltInModels.QWEN35_2B.sha256,
        )
        assertEquals(1_214_873_856L, BuiltInModels.QWEN35_2B.sizeBytes)
        assertTrue(BuiltInModels.QWEN35_2B.tools)
        assertEquals("llm_qwen3_5_2b", BuiltInModels.QWEN35_2B.folder)
        assertEquals(
            "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_0.gguf",
            BuiltInModels.QWEN35_4B.url,
        )
        assertEquals(
            "298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb",
            BuiltInModels.QWEN35_4B.sha256,
        )
        assertEquals(2_583_221_408L, BuiltInModels.QWEN35_4B.sizeBytes)
        assertEquals(8, BuiltInModels.QWEN35_4B.minTotalRamGb)
        assertEquals(4_096, BuiltInModels.QWEN35_4B.maxContextTokens)
        assertTrue(BuiltInModels.QWEN35_4B.tools)
        assertFalse(BuiltInModels.QWEN35_4B.vision)
        assertEquals(3_900_000_000L, BuiltInModels.QWEN35_4B.memoryBytes)
        assertEquals("llm_qwen3_5_4b", BuiltInModels.QWEN35_4B.folder)
    }
}
