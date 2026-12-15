package dev.draco.launcher.ui.home

import dev.draco.launcher.brain.llm.LlmError
import dev.draco.launcher.brain.llm.SlotState
import dev.draco.launcher.voice.models.ModelState
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBrainSettingsTest {
    private val model = MutableStateFlow<ModelState>(ModelState.Missing)
    private val slot = MutableStateFlow<SlotState>(SlotState.Unloaded)
    private var spaceOk = true
    private var metered = false
    private val calls = mutableListOf<String>()
    private var downloadGate: CompletableDeferred<Unit>? = null

    private fun TestScope.settings() = PhoneBrainSettings(
        modelState = model,
        slotState = slot,
        freeSpaceOk = { spaceOk },
        download = {
            calls += "download"
            downloadGate?.await()
        },
        cancelDownload = { calls += "cancel" },
        deleteModel = { calls += "delete" },
        evict = { block ->
            calls += "unload"
            block()
            calls += "unload done"
        },
        metered = { metered },
        scope = backgroundScope,
    ).also { runCurrent() }

    @Test
    fun modelRowFollowsTheDownload() = runTest {
        val s = settings()
        assertEquals(ModelRow.NotDownloaded, s.row.value)

        model.value = ModelState.Downloading(bytes = 250, total = 1_000); runCurrent()
        assertEquals(ModelRow.Downloading(25), s.row.value)

        model.value = ModelState.Downloading(bytes = 0, total = 0); runCurrent()
        assertEquals(ModelRow.Downloading(0), s.row.value)

        model.value = ModelState.Extracting; runCurrent()
        assertEquals(ModelRow.Downloading(100), s.row.value)

        model.value = ModelState.Ready(File("/m")); runCurrent()
        assertEquals(ModelRow.Ready, s.row.value)

        model.value = ModelState.Failed("SHA-256 mismatch", retryable = true); runCurrent()
        assertEquals(ModelRow.Error("SHA-256 mismatch"), s.row.value)
    }

    @Test
    fun downloadOnWifiStartsRightAway() = runTest {
        val s = settings()
        s.onDownload(); runCurrent()
        assertEquals(listOf("download"), calls)
        assertNull(s.prompt.value)
    }

    @Test
    fun downloadOnMobileDataAsksFirst() = runTest {
        metered = true
        val s = settings()
        s.onDownload(); runCurrent()
        assertEquals(PhoneBrainPrompt.MeteredWarning, s.prompt.value)
        assertEquals(emptyList<String>(), calls)

        s.onConfirmMetered(); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(listOf("download"), calls)
    }

    @Test
    fun dismissingTheMobileDataWarningDoesNotDownload() = runTest {
        metered = true
        val s = settings()
        s.onDownload(); runCurrent()
        s.onDismissPrompt(); runCurrent()
        assertNull(s.prompt.value)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun lowSpaceShowsAClearMessageAndDoesNotDownload() = runTest {
        spaceOk = false
        metered = true // space is checked first: no point warning about data for a download that can't fit
        val s = settings()
        s.onDownload(); runCurrent()
        assertEquals(PhoneBrainPrompt.LowSpace, s.prompt.value)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun cancelStopsTheDownload() = runTest {
        downloadGate = CompletableDeferred()
        val s = settings()
        s.onDownload(); runCurrent()
        model.value = ModelState.Downloading(10, 100); runCurrent()

        s.onCancel(); runCurrent()
        model.value = ModelState.Missing; runCurrent()

        assertEquals(listOf("download", "cancel"), calls)
        assertEquals(ModelRow.NotDownloaded, s.row.value)
    }

    @Test
    fun retryAfterAnErrorDownloadsAgain() = runTest {
        model.value = ModelState.Failed("HTTP 503", retryable = true)
        val s = settings()
        assertEquals(ModelRow.Error("HTTP 503"), s.row.value)

        s.onDownload(); runCurrent()
        assertEquals(listOf("download"), calls)
    }

    @Test
    fun deleteUnloadsTheModelBeforeDeletingIt() = runTest {
        model.value = ModelState.Ready(File("/m"))
        slot.value = SlotState.Ready("GPU")
        val s = settings()
        s.onDelete(); runCurrent()
        assertEquals(listOf("unload", "delete", "unload done"), calls)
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
        val s = PhoneBrainSettings(
            modelState = model,
            slotState = slot,
            freeSpaceOk = { throw IllegalStateException("storage check failed") },
            download = {},
            cancelDownload = {},
            deleteModel = {},
            evict = { it() },
            metered = { false },
            scope = backgroundScope,
        ).also { runCurrent() }

        s.onDownload(); runCurrent()

        assertEquals(ModelRow.Error("storage check failed"), s.row.value)

        // Subsequent modelState updates clear the transient action error.
        model.value = ModelState.Downloading(10, 100); runCurrent()
        assertEquals(ModelRow.Downloading(10), s.row.value)
    }

    @Test
    fun exceptionsInOtherActionsDoNotCrashAndSurfaceError() = runTest {
        val s = PhoneBrainSettings(
            modelState = model,
            slotState = slot,
            freeSpaceOk = { true },
            download = { throw RuntimeException("download failed") },
            cancelDownload = { throw RuntimeException("cancel failed") },
            deleteModel = { throw RuntimeException("delete failed") },
            evict = { it() },
            metered = { false },
            scope = backgroundScope,
        ).also { runCurrent() }

        s.onDownload(); runCurrent()
        assertEquals(ModelRow.Error("download failed"), s.row.value)

        s.onCancel(); runCurrent()
        assertEquals(ModelRow.Error("cancel failed"), s.row.value)

        s.onDelete(); runCurrent()
        assertEquals(ModelRow.Error("delete failed"), s.row.value)
    }
}
