package dev.draco.launcher.ui.home

import dev.draco.launcher.brain.llm.SlotState
import dev.draco.launcher.voice.models.ModelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val PHONE_BRAIN_MODEL_LABEL = "Qwen3 1.7B · 977 MB"
const val PHONE_BRAIN_NUDGE = "Download the phone brain (977 MB)"

/** The model row in Settings → Phone brain. */
sealed interface ModelRow {
    data object NotDownloaded : ModelRow
    data class Downloading(val percent: Int) : ModelRow
    data object Ready : ModelRow
    data class Error(val message: String) : ModelRow
}

/** An in-app dialog shown before a download. */
enum class PhoneBrainPrompt(val title: String, val message: String) {
    MeteredWarning(
        "Download on mobile data?",
        "The phone brain is 977 MB. You're on mobile data, which may cost you. Wi-Fi is better.",
    ),
    LowSpace(
        "Not enough space",
        "The phone brain needs about 1.1 GB free. Free up some space, then try again.",
    ),
}

/**
 * Settings → Phone brain: the Qwen download (via ModelManager: resumable, pinned SHA-256) and the
 * model slot's status. Delete unloads the model first ([evict]), so a running answer stops cleanly.
 */
class PhoneBrainSettings(
    modelState: Flow<ModelState>,
    slotState: Flow<SlotState>,
    private val freeSpaceOk: suspend () -> Boolean,
    private val download: suspend () -> Unit,
    private val cancelDownload: suspend () -> Unit,
    private val deleteModel: suspend () -> Unit,
    private val evict: suspend (suspend () -> Unit) -> Unit,
    private val metered: () -> Boolean,
    private val scope: CoroutineScope,
) {
    private val actionError = MutableStateFlow<String?>(null)

    val row: StateFlow<ModelRow> = combine(
        modelState.onEach { actionError.value = null },
        actionError,
    ) { s, err ->
        if (err != null) {
            ModelRow.Error(err)
        } else {
            when (s) {
                ModelState.Missing -> ModelRow.NotDownloaded
                is ModelState.Downloading ->
                    ModelRow.Downloading(if (s.total > 0) (s.bytes * 100 / s.total).toInt().coerceIn(0, 100) else 0)
                ModelState.Extracting -> ModelRow.Downloading(100)
                is ModelState.Ready -> ModelRow.Ready
                is ModelState.Failed -> ModelRow.Error(s.reason)
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, ModelRow.NotDownloaded)

    val status: StateFlow<String> = slotState.map { s ->
        when (s) {
            SlotState.Unloaded -> "Not loaded"
            SlotState.Loading -> "Loading…"
            is SlotState.Ready -> "Ready on ${s.backend}"
            is SlotState.Failed -> "Error: ${s.error.message}"
        }
    }.stateIn(scope, SharingStarted.Eagerly, "Not loaded")

    private val _prompt = MutableStateFlow<PhoneBrainPrompt?>(null)
    val prompt: StateFlow<PhoneBrainPrompt?> = _prompt.asStateFlow()

    /** Download and Retry: space first, then a mobile-data warning. */
    fun onDownload() = launchAction {
        _prompt.value = when {
            !freeSpaceOk() -> PhoneBrainPrompt.LowSpace
            metered() -> PhoneBrainPrompt.MeteredWarning
            else -> return@launchAction download()
        }
    }

    fun onConfirmMetered() {
        _prompt.value = null
        launchAction { download() }
    }

    fun onDismissPrompt() {
        _prompt.value = null
    }

    fun onCancel() = launchAction {
        cancelDownload()
    }

    fun onDelete() = launchAction {
        evict { deleteModel() }
    }

    private fun launchAction(block: suspend () -> Unit) {
        scope.launch {
            actionError.value = null
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                actionError.value = t.message?.takeIf { it.isNotBlank() } ?: "Something went wrong"
            }
        }
    }
}
