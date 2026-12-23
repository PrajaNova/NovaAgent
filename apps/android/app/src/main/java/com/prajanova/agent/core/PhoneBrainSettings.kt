package com.prajanova.agent.core

import com.prajanova.agent.core.MemoryGate
import com.prajanova.agent.core.SlotState
import com.prajanova.agent.core.AddResult
import com.prajanova.agent.core.BuiltInModels
import com.prajanova.agent.core.LlmModel
import com.prajanova.agent.core.ModelRegistry
import com.prajanova.agent.core.TokenChange
import com.prajanova.agent.voice.models.ModelState
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val PHONE_BRAIN_NUDGE = "Download the phone brain"

/** The download/install state of a model row in Settings → Phone brain. */
sealed interface ModelRow {
    data object NotDownloaded : ModelRow
    data class Downloading(val percent: Int) : ModelRow
    data object Ready : ModelRow
    data class Error(val message: String) : ModelRow
}

/** One row in Settings → Phone brain's model list. */
data class ModelRowUi(
    val model: LlmModel,
    val row: ModelRow,
    val active: Boolean,
    val maybeTooBig: Boolean,
    val hasToken: Boolean = false,
    val memoryNeedBytes: Long? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

/** An in-app confirmation or warning dialog for a phone-brain model action. */
sealed interface PhoneBrainPrompt {
    data object LowSpace : PhoneBrainPrompt
    data class MaybeTooBig(val id: String) : PhoneBrainPrompt
    data class MeteredWarning(val id: String) : PhoneBrainPrompt
    data class ConfirmRemove(val id: String) : PhoneBrainPrompt
}

/**
 * Settings → Phone brain: the model registry (built-ins plus models added by link), per-model
 * downloads and deletions, active-model switching through [useModel], and the active slot status.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBrainSettings(
    private val registry: ModelRegistry,
    private val modelState: (String) -> Flow<ModelState>,
    slotState: Flow<SlotState>,
    private val freeSpaceOk: suspend (String) -> Boolean,
    private val download: suspend (String) -> Unit,
    private val cancelDownload: suspend (String) -> Unit,
    private val deleteModel: suspend (String) -> Unit,
    private val clearBrain: suspend (String) -> Unit = {},
    private val evict: suspend (suspend () -> Unit) -> Unit,
    private val useModel: suspend (String) -> Unit,
    /** Loads the active model now. Throws [LlmError]. */
    private val warmUp: suspend () -> Unit = {},
    /** Known size, or asked of the server and recorded; null when unknown. */
    private val probeSize: suspend (String) -> Long?,
    private val memoryNeed: (LlmModel, Long) -> Long,
    private val likelyTooBig: (LlmModel, Long) -> Boolean,
    private val metered: () -> Boolean,
    /** Added to every row's memory figure: the free memory the launcher itself keeps, as the load check does. */
    private val reserveBytes: Long = MemoryGate.RESERVE_BYTES,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val actionErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    private val tokenTick = MutableStateFlow(0)

    // Keystore reads only when the set of models changes or a token was edited, not on every registry write.
    private val tokens: Flow<Map<String, Boolean>> =
        combine(registry.models.map { models -> models.map { it.id } }.distinctUntilChanged(), tokenTick) { ids, _ -> ids }
            .map { ids -> withContext(io) { ids.associateWith { registry.token(it) != null } } }

    private val modelStates: Flow<Map<String, ModelState>> = registry.models.flatMapLatest { models ->
        if (models.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(
                models.map { m ->
                    var initial = true
                    modelState(m.id)
                        .onEach {
                            if (initial) initial = false else clearActionError(m.id)
                        }
                        .map { m.id to it }
                },
            ) { pairs -> pairs.toMap() }
        }
    }

    val rows: StateFlow<List<ModelRowUi>> = combine(
        registry.models,
        registry.active,
        modelStates,
        actionErrors,
        tokens,
    ) { models, active, states, errors, hasTokens ->
        models.map { model ->
            val err = errors[model.id]
            val modelState = states[model.id] ?: ModelState.Missing
            val row = if (err != null) ModelRow.Error(err) else modelState.toModelRow()
            val dl = modelState as? ModelState.Downloading
            val knownSize = model.sizeBytes
            val known = model.measuredPeakBytes != null || model.memoryBytes != null || knownSize != null
            val need = if (known) memoryNeed(model, knownSize ?: 0L) + reserveBytes else null
            ModelRowUi(
                model = model,
                row = row,
                active = model.id == active.id,
                maybeTooBig = (knownSize != null || model.minTotalRamGb != null) && likelyTooBig(model, knownSize ?: 0L),
                hasToken = hasTokens[model.id] == true,
                memoryNeedBytes = need,
                downloadedBytes = dl?.bytes ?: 0L,
                totalBytes = dl?.total ?: knownSize ?: 0L,
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The phone brain's slot: which state the active model is in (for the Load button). */
    val slot: StateFlow<SlotState> = slotState.stateIn(scope, SharingStarted.Eagerly, SlotState.Unloaded)

    val status: StateFlow<String> = slotState.map { s ->
        when (s) {
            SlotState.Unloaded -> "Not loaded"
            SlotState.Loading -> "Loading…"
            is SlotState.Ready -> "Ready on ${s.backend}"
            is SlotState.Failed -> "Error: ${s.error.message}"
        }
    }.stateIn(scope, SharingStarted.Eagerly, "Not loaded")

    private val _notice = MutableStateFlow<String?>(null)
    /** A failed Use or Edit (or one-time migration notice): shown under the list, so the row keeps its state and buttons. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun showNotice(message: String) {
        _notice.value = message
    }

    private val _prompt = MutableStateFlow<PhoneBrainPrompt?>(null)
    val prompt: StateFlow<PhoneBrainPrompt?> = _prompt.asStateFlow()

    /** Download and Retry: size asked for if unknown, then space, the big-model warning, the mobile-data warning. */
    fun onDownload(id: String) = launchAction(id) {
        val model = registry.models.first().firstOrNull { it.id == id } ?: return@launchAction
        // An added model's size is only known once the server says, so ask before warning (and space check).
        val size = model.sizeBytes ?: probeSize(id)
        val tooBig = (size != null || model.minTotalRamGb != null) && likelyTooBig(model, size ?: 0L)
        _prompt.value = when {
            !freeSpaceOk(id) -> PhoneBrainPrompt.LowSpace
            tooBig -> PhoneBrainPrompt.MaybeTooBig(id)
            metered() -> PhoneBrainPrompt.MeteredWarning(id)
            else -> return@launchAction download(id)
        }
    }

    fun onConfirmDownload() {
        when (val p = _prompt.value) {
            is PhoneBrainPrompt.MaybeTooBig -> {
                if (metered()) {
                    _prompt.value = PhoneBrainPrompt.MeteredWarning(p.id)
                } else {
                    _prompt.value = null
                    launchAction(p.id) { download(p.id) }
                }
            }
            is PhoneBrainPrompt.MeteredWarning -> {
                _prompt.value = null
                launchAction(p.id) { download(p.id) }
            }
            else -> Unit
        }
    }

    fun onDismissPrompt() {
        _prompt.value = null
    }

    fun onCancel(id: String) = launchAction(id) {
        cancelDownload(id)
    }

    fun onDelete(id: String) = launchAction(id) {
        if (registry.active.first().id == id) evict { deleteModel(id) } else deleteModel(id)
    }

    fun onUse(id: String) = launchAction(id, asRowError = false) {
        if (registry.active.first().id != id) useModel(id)
    }

    private val _loadingIds = MutableStateFlow<Set<String>>(emptySet())

    /** Models whose Load is running (switch, then load), so a second tap does nothing. */
    val loadingIds: StateFlow<Set<String>> = _loadingIds.asStateFlow()

    /** Load button: unloads the current model, makes [id] active and loads it now. A failure shows in [notice]. */
    fun onLoad(id: String) {
        if (id in _loadingIds.value) return
        _loadingIds.update { it + id }
        launchAction(id, asRowError = false) {
            try {
                if (registry.active.first().id != id) useModel(id)
                warmUp()
            } finally {
                _loadingIds.update { it - id }
            }
        }
    }

    /** Never throws (a failed save comes back as [AddResult.Invalid]); cancellation still propagates. */
    suspend fun onAdd(
        url: String,
        name: String?,
        token: String?,
        minRamGb: Int? = null,
        sizeBytes: Long? = null,
        sha256: String? = null,
        maxContextTokens: Int? = null,
    ): AddResult {
        val result = try {
            registry.add(url, name, token, minRamGb, sizeBytes, sha256, maxContextTokens)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AddResult.Invalid(t.message?.takeIf { it.isNotBlank() } ?: "Couldn't save the model")
        }
        if (result is AddResult.Added) tokenTick.value++
        return result
    }

    fun onEdit(id: String, name: String, token: TokenChange) = launchAction(id, asRowError = false) {
        registry.update(id, name, token)
        tokenTick.value++
    }

    fun onRemove(id: String) {
        val model = rows.value.firstOrNull { it.model.id == id }?.model ?: return
        if (model.builtIn) return
        _prompt.value = PhoneBrainPrompt.ConfirmRemove(id)
    }

    fun onConfirmRemove() {
        val id = (_prompt.value as? PhoneBrainPrompt.ConfirmRemove)?.id ?: return
        _prompt.value = null
        launchAction(id) {
            if (registry.active.first().id == id) useModel(BuiltInModels.DEFAULT.id)
            deleteModel(id)
            registry.remove(id)
            clearBrain(id)
        }
    }

    private fun clearActionError(id: String) {
        if (id in actionErrors.value) {
            actionErrors.update { it - id }
        }
    }

    private fun launchAction(id: String, asRowError: Boolean = true, block: suspend () -> Unit) {
        scope.launch {
            clearActionError(id)
            _notice.value = null
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val message = t.message?.takeIf { m -> m.isNotBlank() } ?: "Something went wrong"
                if (asRowError) actionErrors.update { it + (id to message) } else _notice.value = message
            }
        }
    }

    private fun ModelState.toModelRow(): ModelRow = when (this) {
        ModelState.Missing -> ModelRow.NotDownloaded
        is ModelState.Downloading ->
            ModelRow.Downloading(if (total > 0) (bytes * 100 / total).toInt().coerceIn(0, 100) else 0)
        ModelState.Extracting -> ModelRow.Downloading(100)
        is ModelState.Ready -> ModelRow.Ready
        is ModelState.Failed -> ModelRow.Error(reason)
    }
}

internal fun formatGb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / 1_000_000_000.0)

internal fun formatModelSize(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "${formatGb(bytes)} GB" else "${bytes / 1_000_000L} MB"
