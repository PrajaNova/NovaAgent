package com.prajanova.agent.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.prajanova.agent.brain.llm.LlmError
import com.prajanova.agent.brain.llm.MemoryGate
import com.prajanova.agent.brain.llm.SlotState
import com.prajanova.agent.brain.models.AddResult
import com.prajanova.agent.brain.models.BuiltInModels
import com.prajanova.agent.brain.models.ModelRegistry
import com.prajanova.agent.brain.models.TokenChange
import com.prajanova.agent.security.SecretStore
import com.prajanova.agent.voice.models.ModelState
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBrainSettingsTest {
    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class FailingPrefs : DataStore<Preferences> {
        override val data = kotlinx.coroutines.flow.flowOf(androidx.datastore.preferences.core.emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            throw java.io.IOException("disk full")
    }

    private class FakeSecrets : SecretStore {
        val values = mutableMapOf<String, String>()
        var reads = 0
        override fun get(name: String): String? = values[name].also { reads++ }
        override fun set(name: String, value: String?) {
            if (value == null) values.remove(name) else values[name] = value
        }
    }

    private val defaultId = BuiltInModels.DEFAULT.id
    private val qwenId = BuiltInModels.QWEN.id
    private val builtInIds = BuiltInModels.all.map { it.id }
    private val gemmaUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm"
    private val e2bUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"

    private val modelStates = mutableMapOf<String, MutableStateFlow<ModelState>>()
    private val slot = MutableStateFlow<SlotState>(SlotState.Unloaded)
    private val secrets = FakeSecrets()
    private var nextId = 0
    private var spaceOk = true
    private var metered = false
    private var totalRamBytes = 12_000_000_000L
    private val calls = mutableListOf<String>()
    private val usedIds = mutableListOf<String>()
    private var downloadGate: CompletableDeferred<Unit>? = null
    private lateinit var registry: ModelRegistry
    private val probedSizes = mutableMapOf<String, Long>()

    private fun stateOf(id: String): MutableStateFlow<ModelState> =
        modelStates.getOrPut(id) { MutableStateFlow(ModelState.Missing) }

    private fun TestScope.settings(
        freeSpaceOk: suspend (String) -> Boolean = { spaceOk },
        download: suspend (String) -> Unit = { id ->
            calls += "download:$id"
            downloadGate?.await()
        },
        cancelDownload: suspend (String) -> Unit = { id -> calls += "cancel:$id" },
        deleteModel: suspend (String) -> Unit = { id -> calls += "delete:$id" },
        evict: suspend (suspend () -> Unit) -> Unit = { block ->
            calls += "unload"
            block()
            calls += "unload done"
        },
        useModel: suspend (String) -> Unit = { id ->
            usedIds += id
            calls += "use:$id"
            registry.setActive(id)
        },
        probeSize: suspend (String) -> Long? = { id -> probedSizes[id]?.also { registry.recordSize(id, it) } },
    ): PhoneBrainSettings {
        if (!::registry.isInitialized) {
            registry = ModelRegistry(InMemoryPrefs(), secrets) { "m${nextId++}" }
        }
        val gate = MemoryGate(availBytes = { 4_000_000_000L }, totalBytes = { totalRamBytes })
        return PhoneBrainSettings(
            registry = registry,
            modelState = ::stateOf,
            slotState = slot,
            freeSpaceOk = freeSpaceOk,
            download = download,
            cancelDownload = cancelDownload,
            deleteModel = deleteModel,
            evict = evict,
            useModel = useModel,
            probeSize = probeSize,
            memoryNeed = gate::need,
            likelyTooBig = gate::likelyTooBig,
            metered = { metered },
            scope = backgroundScope,
            io = StandardTestDispatcher(testScheduler),
        ).also { runCurrent() }
    }

    @Test
    fun modelRowFollowsTheDownload() = runTest {
        val s = settings()
        val qwen = stateOf(qwenId)
        assertEquals(ModelRow.NotDownloaded, s.rows.value.first { it.model.id == qwenId }.row)

        qwen.value = ModelState.Downloading(bytes = 250, total = 1_000); runCurrent()
        assertEquals(ModelRow.Downloading(25), s.rows.value.first { it.model.id == qwenId }.row)

        qwen.value = ModelState.Downloading(bytes = 0, total = 0); runCurrent()
        assertEquals(ModelRow.Downloading(0), s.rows.value.first { it.model.id == qwenId }.row)

        qwen.value = ModelState.Extracting; runCurrent()
        assertEquals(ModelRow.Downloading(100), s.rows.value.first { it.model.id == qwenId }.row)

        qwen.value = ModelState.Ready(File("/m")); runCurrent()
        assertEquals(ModelRow.Ready, s.rows.value.first { it.model.id == qwenId }.row)

        qwen.value = ModelState.Failed("SHA-256 mismatch", retryable = true); runCurrent()
        assertEquals(ModelRow.Error("SHA-256 mismatch"), s.rows.value.first { it.model.id == qwenId }.row)
    }

    @Test
    fun downloadOnWifiStartsRightAway() = runTest {
        val s = settings()
        s.onDownload(qwenId); runCurrent()
        assertEquals(listOf("download:$qwenId"), calls)
        assertNull(s.prompt.value)
    }

    @Test
    fun downloadOnMobileDataAsksFirst() = runTest {
        metered = true
        val s = settings()
        s.onDownload(qwenId); runCurrent()
        assertEquals(PhoneBrainPrompt.MeteredWarning(qwenId), s.prompt.value)
        assertEquals(emptyList<String>(), calls)

        s.onConfirmDownload(); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(listOf("download:$qwenId"), calls)
    }

    @Test
    fun dismissingTheMobileDataWarningDoesNotDownload() = runTest {
        metered = true
        val s = settings()
        s.onDownload(qwenId); runCurrent()
        s.onDismissPrompt(); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun lowSpaceShowsAClearMessageAndDoesNotDownload() = runTest {
        spaceOk = false
        metered = true // space is checked first: no point warning about data for a download that can't fit
        val s = settings()
        s.onDownload(qwenId); runCurrent()
        assertEquals(PhoneBrainPrompt.LowSpace, s.prompt.value)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun cancelStopsTheDownload() = runTest {
        downloadGate = CompletableDeferred()
        val s = settings()
        s.onDownload(qwenId); runCurrent()
        stateOf(qwenId).value = ModelState.Downloading(10, 100); runCurrent()

        s.onCancel(qwenId); runCurrent()
        stateOf(qwenId).value = ModelState.Missing; runCurrent()

        assertEquals(listOf("download:$qwenId", "cancel:$qwenId"), calls)
        assertEquals(ModelRow.NotDownloaded, s.rows.value.first { it.model.id == qwenId }.row)
    }

    @Test
    fun retryAfterAnErrorDownloadsAgain() = runTest {
        stateOf(qwenId).value = ModelState.Failed("HTTP 503", retryable = true)
        val s = settings()
        assertEquals(ModelRow.Error("HTTP 503"), s.rows.value.first { it.model.id == qwenId }.row)

        s.onDownload(qwenId); runCurrent()
        assertEquals(listOf("download:$qwenId"), calls)
    }

    @Test
    fun deleteUnloadsTheModelBeforeDeletingIt() = runTest {
        stateOf(defaultId).value = ModelState.Ready(File("/m"))
        slot.value = SlotState.Ready("GPU")
        val s = settings()
        s.onDelete(defaultId); runCurrent()
        assertEquals(listOf("unload", "delete:$defaultId", "unload done"), calls)
    }

    @Test
    fun statusFollowsTheModelSlot() = runTest {
        val s = settings()
        assertEquals("Not loaded", s.status.value)
        slot.value = SlotState.Loading; runCurrent()
        assertEquals("Loading…", s.status.value)
        slot.value = SlotState.Ready("GPU"); runCurrent()
        assertEquals("Ready on GPU", s.status.value)
        slot.value = SlotState.Ready("CPU"); runCurrent()
        assertEquals("Ready on CPU", s.status.value)
        slot.value = SlotState.Failed(LlmError.OutOfMemory(null)); runCurrent()
        assertEquals("Error: Not enough memory to load the phone brain", s.status.value)
    }

    @Test
    fun exceptionInActionDoesNotCrashAndSurfacesError() = runTest {
        val s = settings(freeSpaceOk = { throw IllegalStateException("storage check failed") })

        s.onDownload(qwenId); runCurrent()

        assertEquals(ModelRow.Error("storage check failed"), s.rows.value.first { it.model.id == qwenId }.row)

        // Subsequent modelState updates clear the transient action error.
        stateOf(qwenId).value = ModelState.Downloading(10, 100); runCurrent()
        assertEquals(ModelRow.Downloading(10), s.rows.value.first { it.model.id == qwenId }.row)
    }

    @Test
    fun exceptionsInOtherActionsDoNotCrashAndSurfaceError() = runTest {
        val s = settings(
            download = { throw RuntimeException("download failed") },
            cancelDownload = { throw RuntimeException("cancel failed") },
            deleteModel = { throw RuntimeException("delete failed") },
            evict = { it() },
        )

        s.onDownload(qwenId); runCurrent()
        assertEquals(ModelRow.Error("download failed"), s.rows.value.first { it.model.id == qwenId }.row)

        s.onCancel(qwenId); runCurrent()
        assertEquals(ModelRow.Error("cancel failed"), s.rows.value.first { it.model.id == qwenId }.row)

        s.onDelete(qwenId); runCurrent()
        assertEquals(ModelRow.Error("delete failed"), s.rows.value.first { it.model.id == qwenId }.row)
    }

    @Test
    fun rowsListQwenFirstThenAdded() = runTest {
        val s = settings()
        val first = (s.onAdd(gemmaUrl, "E4B", null) as AddResult.Added).model
        val second = (s.onAdd(e2bUrl, "E2B", null) as AddResult.Added).model
        runCurrent()

        assertEquals(builtInIds + listOf(first.id, second.id), s.rows.value.map { it.model.id })
    }

    @Test
    fun exactlyOneActive() = runTest {
        val s = settings()
        val added = (s.onAdd(e2bUrl, "E2B", null) as AddResult.Added).model
        runCurrent()

        assertEquals(listOf(true, false, false), s.rows.value.map { it.active })

        s.onUse(added.id); runCurrent()
        assertEquals(listOf(false, false, true), s.rows.value.map { it.active })
    }

    @Test
    fun useSwitchesViaEvict() = runTest {
        val s = settings()
        val added = (s.onAdd(e2bUrl, "E2B", null) as AddResult.Added).model
        runCurrent()

        s.onUse(added.id); runCurrent()

        assertEquals(listOf(added.id), usedIds)
        assertEquals(added.id, registry.active.first().id)
    }

    @Test
    fun downloadChecksSpaceThenSizeThenMetered() = runTest {
        totalRamBytes = 8_000_000_000L // 50% = 4.0 GB; 3.5 GB * 1.5 = 5.25 GB -> maybeTooBig = true
        spaceOk = false
        metered = true
        val s = settings()
        val added = (s.onAdd(gemmaUrl, "E4B", null) as AddResult.Added).model
        registry.recordSize(added.id, 3_500_000_000L)
        runCurrent()

        assertTrue(s.rows.value.first { it.model.id == added.id }.maybeTooBig)

        // 1. LowSpace wins over MaybeTooBig and MeteredWarning.
        s.onDownload(added.id); runCurrent()
        assertEquals(PhoneBrainPrompt.LowSpace, s.prompt.value)
        assertEquals(emptyList<String>(), calls)

        // 2. Once space is ok, MaybeTooBig comes before MeteredWarning.
        spaceOk = true
        s.onDismissPrompt(); runCurrent()
        s.onDownload(added.id); runCurrent()
        assertEquals(PhoneBrainPrompt.MaybeTooBig(added.id), s.prompt.value)
        assertEquals(emptyList<String>(), calls)

        // 3. Confirming MaybeTooBig on metered data leads to MeteredWarning.
        s.onConfirmDownload(); runCurrent()
        assertEquals(PhoneBrainPrompt.MeteredWarning(added.id), s.prompt.value)
        assertEquals(emptyList<String>(), calls)

        // 4. Confirming MeteredWarning starts the download.
        s.onConfirmDownload(); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(listOf("download:${added.id}"), calls)
    }

    @Test
    fun unknownSizeIsAskedForBeforeTheTooBigCheck() = runTest {
        totalRamBytes = 8_000_000_000L
        val s = settings()
        val added = (s.onAdd(gemmaUrl, "E4B", null) as AddResult.Added).model
        probedSizes[added.id] = 3_486_040_064L
        runCurrent()

        s.onDownload(added.id); runCurrent()

        assertEquals(PhoneBrainPrompt.MaybeTooBig(added.id), s.prompt.value)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun addFailureIsShownNotThrown() = runTest {
        registry = ModelRegistry(FailingPrefs(), secrets) { "m${nextId++}" }
        val s = settings()
        val r = s.onAdd(gemmaUrl, null, null)
        assertEquals(AddResult.Invalid("disk full"), r)
    }

    @Test
    fun useFailureKeepsTheRowAndShowsANotice() = runTest {
        val s = settings(useModel = { error("switch broke") })
        val added = (s.onAdd(gemmaUrl, "E4B", null) as AddResult.Added).model
        stateOf(added.id).value = ModelState.Ready(java.io.File("/x"))
        runCurrent()
        s.onUse(added.id); runCurrent()
        assertEquals(ModelRow.Ready, s.rows.value.first { it.model.id == added.id }.row)
        assertEquals("switch broke", s.notice.value)
    }

    @Test
    fun tokensAreNotReReadWhenOnlyTheActiveModelChanges() = runTest {
        val s = settings()
        val added = (s.onAdd(gemmaUrl, "E4B", "hf_abc") as AddResult.Added).model
        runCurrent()
        val before = secrets.reads
        registry.setActive(added.id); runCurrent()
        registry.recordSize(added.id, 123L); runCurrent()
        assertEquals(before, secrets.reads)
        assertTrue(s.rows.value.first { it.model.id == added.id }.hasToken)
    }

    @Test
    fun memoryLabelIncludesTheLaunchersReserve() = runTest {
        val s = settings()
        val qwen = s.rows.value.first { it.model.id == qwenId }
        assertEquals(BuiltInModels.QWEN.memoryBytes!! + MemoryGate.RESERVE_BYTES, qwen.memoryNeedBytes)
    }

    @Test
    fun removeAsksFirstAndDeletesFile() = runTest {
        val s = settings()
        val added = (s.onAdd(e2bUrl, "E2B", "hf_secret") as AddResult.Added).model
        runCurrent()
        assertTrue(s.rows.value.first { it.model.id == added.id }.hasToken)

        s.onRemove(added.id); runCurrent()
        assertEquals(PhoneBrainPrompt.ConfirmRemove(added.id), s.prompt.value)
        assertEquals(3, s.rows.value.size)
        assertEquals(emptyList<String>(), calls)

        s.onConfirmRemove(); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(listOf("delete:${added.id}"), calls)
        assertEquals(builtInIds, s.rows.value.map { it.model.id })
        assertNull(registry.token(added.id))
    }

    @Test
    fun removingActiveModelSwitchesToQwenBeforeDeleting() = runTest {
        val s = settings()
        val added = (s.onAdd(e2bUrl, "E2B", null) as AddResult.Added).model
        s.onUse(added.id); runCurrent()
        calls.clear()

        s.onRemove(added.id); runCurrent()
        s.onConfirmRemove(); runCurrent()

        assertEquals(listOf("use:$defaultId", "delete:${added.id}"), calls)
        assertEquals(defaultId, registry.active.first().id)
        assertEquals(builtInIds, s.rows.value.map { it.model.id })
    }

    @Test
    fun qwenRowHasNoRemove() = runTest {
        val s = settings()
        s.onRemove(qwenId); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(builtInIds, s.rows.value.map { it.model.id })
    }

    @Test
    fun addInvalidShowsReason() = runTest {
        val s = settings()
        val result = s.onAdd("http://example.com/model.litertlm", null, null)
        runCurrent()

        assertTrue(result is AddResult.Invalid)
        assertTrue((result as AddResult.Invalid).reason.isNotBlank())
        assertEquals(builtInIds, s.rows.value.map { it.model.id })
    }

    @Test
    fun memoryNeedAndMeasuredPeakAndTokenSavedOnRows() = runTest {
        val s = settings()
        val qwenRow = s.rows.value.first { it.model.id == qwenId }
        assertEquals(3_300_000_000L + MemoryGate.RESERVE_BYTES, qwenRow.memoryNeedBytes)
        assertFalse(qwenRow.hasToken)

        registry.recordPeak(qwenId, 3_050_000_000L); runCurrent()
        assertEquals(3_050_000_000L + MemoryGate.RESERVE_BYTES, s.rows.value.first { it.model.id == qwenId }.memoryNeedBytes)

        val added = (s.onAdd(e2bUrl, "E2B", "hf_tok") as AddResult.Added).model
        runCurrent()
        val addedRow = s.rows.value.first { it.model.id == added.id }
        assertTrue(addedRow.hasToken)
        assertNull(addedRow.memoryNeedBytes)

        registry.recordSize(added.id, 2_400_000_000L); runCurrent()
        assertEquals(3_600_000_000L + MemoryGate.RESERVE_BYTES, s.rows.value.first { it.model.id == added.id }.memoryNeedBytes)

        s.onEdit(added.id, "E2B Updated", TokenChange.Clear); runCurrent()
        val edited = s.rows.value.first { it.model.id == added.id }
        assertEquals("E2B Updated", edited.model.name)
        assertFalse(edited.hasToken)
    }
}
