package com.prajanova.agent.ui.models

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.core.AddResult
import com.prajanova.agent.core.HfCatalogEntry
import com.prajanova.agent.core.HfCatalogRepository
import com.prajanova.agent.core.HfFileInfoUpdate
import com.prajanova.agent.core.HfQuery
import com.prajanova.agent.core.HfSort
import com.prajanova.agent.core.LlmModel
import com.prajanova.agent.core.MarketplaceEntry
import com.prajanova.agent.core.MemoryGate
import com.prajanova.agent.core.ModelMarketplace
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.ModelRowUi
import com.prajanova.agent.core.PhoneBrainSettings
import com.prajanova.agent.core.SlotState
import com.prajanova.agent.core.formatGb
import com.prajanova.agent.core.formatModelSize
import com.prajanova.agent.core.minTotalRamGbForSize
import com.prajanova.agent.ui.chat.VoiceModelRow
import com.prajanova.agent.ui.chat.VoiceSettings
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.settings.SettingsCard
import com.prajanova.agent.ui.settings.SettingsRow
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelActions
import com.prajanova.agent.voice.models.VoiceModels
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Pages loaded in a row without a visible new row before paging waits for "Load more". */
private const val AUTO_PAGES_WITHOUT_ROWS = 3

/** Pages of 10 rarely hold a recommended model, so Recommended keeps paging longer (100 repos) before "Load more". */
private const val AUTO_PAGES_WITHOUT_ROWS_RECOMMENDED = 10

private fun autoPageLimit(query: HfQuery): Int =
    if (query.recommendedOnly) AUTO_PAGES_WITHOUT_ROWS_RECOMMENDED else AUTO_PAGES_WITHOUT_ROWS

/** Debounce before firing visible-row size lookups after scrolling. */
private const val SIZE_LOOKUP_DEBOUNCE_MS = 250L

/** Minimum interval between batched size updates applied to the catalog state. */
private const val SIZE_BATCH_INTERVAL_MS = 400L

private val CompactCardShape = RoundedCornerShape(12.dp)
private val COMPACT_CARD_HEIGHT = 40.dp
private val CompactNameStyle = NovaType.bodyMd.copy(
    lineHeight = 18.sp,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)
private val CompactSizeStyle = NovaType.labelSm.copy(
    lineHeight = 14.sp,
    fontFeatureSettings = "tnum",
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

private data class FeatureChip(val label: String, val icon: ImageVector) {
    companion object {
        val Text = FeatureChip("Text", GlassIcons.Article)
        val Vision = FeatureChip("Vision", GlassIcons.Visibility)
        val Reasoning = FeatureChip("Reasoning", GlassIcons.Psychology)
        val Voice = FeatureChip("Voice", GlassIcons.Mic)
        val Tools = FeatureChip("Tools", GlassIcons.Build)
    }
}

private sealed interface MarketplaceRowAction {
    data class Chat(val row: ModelRowUi) : MarketplaceRowAction
    data class Curated(val entry: MarketplaceEntry) : MarketplaceRowAction
    data class Hf(val entry: HfCatalogEntry) : MarketplaceRowAction
    data class Voice(val row: VoiceModelRow) : MarketplaceRowAction
}

/** Tracks which model detail sheet is open across transitions (e.g. HF -> Chat once added). */
private data class DetailTarget(
    val key: String,
    val url: String?,
    val hfId: String?,
)

/** Load button of a downloaded chat model. */
private enum class LoadState { Load, Loading, Loaded }

/**
 * Memoizes Rust/JNA results for the Marketplace so each entry/file is checked once instead of on every list rebuild.
 * Thread-safe for calls from [Dispatchers.Default].
 */
internal class MarketplaceFfiCache(
    private val likelyTooBigFn: (LlmModel, Long) -> Boolean,
    private val recommendedFileFn: (architecture: String?, parameterCount: Long?, files: List<String>) -> String?,
    private val quantLabelFn: (String) -> String?,
) {
    constructor(
        memoryGate: MemoryGate,
        hfCatalog: HfCatalogRepository,
        totalRamBytes: Long,
    ) : this(
        likelyTooBigFn = memoryGate::likelyTooBig,
        recommendedFileFn = { arch, params, files ->
            memoryGate.recommendedFile(arch, params, files, totalRamBytes)
        },
        quantLabelFn = hfCatalog::quantLabel,
    )

    private data class TooBigKey(val entryId: String, val fileName: String?, val sizeBytes: Long)
    private data class RecommendedKey(val entryId: String, val sha: String)
    private class CachedString(val value: String?)

    private val tooBigCache = ConcurrentHashMap<TooBigKey, Boolean>()
    private val recommendedCache = ConcurrentHashMap<RecommendedKey, CachedString>()
    private val quantCache = ConcurrentHashMap<String, CachedString>()

    fun likelyTooBig(entryId: String, fileName: String?, sizeBytes: Long, model: () -> LlmModel): Boolean {
        val key = TooBigKey(entryId, fileName, sizeBytes)
        tooBigCache[key]?.let { return it }
        return likelyTooBigFn(model(), sizeBytes).also { tooBigCache[key] = it }
    }

    fun recommendedFile(
        entryId: String,
        sha: String,
        architecture: String?,
        parameterCount: Long?,
        files: List<String>,
    ): String? {
        val key = RecommendedKey(entryId, sha)
        recommendedCache[key]?.let { return it.value }
        return recommendedFileFn(architecture, parameterCount, files).also {
            recommendedCache[key] = CachedString(it)
        }
    }

    fun peekRecommended(entryId: String, sha: String): String? =
        recommendedCache[RecommendedKey(entryId, sha)]?.value

    fun quantLabel(fileName: String): String? {
        quantCache[fileName]?.let { return it.value }
        return quantLabelFn(fileName).also { quantCache[fileName] = CachedString(it) }
    }
}

private data class MarketplaceListInputs(
    val chatRows: List<ModelRowUi>,
    val slot: SlotState,
    val loadingIds: Set<String>,
    val query: HfQuery,
    val hfEntries: List<HfCatalogEntry>,
    val tokenSet: Boolean,
    val voiceRows: List<VoiceModelRow>,
)

private data class MarketplaceListSnapshot(
    val items: List<MarketplaceRowItem> = emptyList(),
    val hfShownCount: Int = 0,
    val missingSizeEntries: Map<String, HfCatalogEntry> = emptyMap(),
    val built: Boolean = false,
)

private data class SheetVersionRowUi(
    val file: String,
    val label: String,
    val hint: String?,
    val sizeText: String?,
    val isTooBig: Boolean,
)

private data class MarketplaceRowItem(
    val key: String,
    val name: String,
    val source: String,
    val url: String?,
    val description: String?,
    val chips: List<FeatureChip>,
    val sizeText: String?,
    val sizeLabel: String,
    val tooBig: Boolean,
    val installed: Boolean,
    val downloadingPercent: Int?,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val isDownloading: Boolean,
    val isExtracting: Boolean,
    val progressDescription: String?,
    val errorText: String?,
    val hfId: String? = null,
    val hfSizeMissing: Boolean = false,
    val detailTarget: DetailTarget,
    val loadState: LoadState? = null,
    val contextTokens: Int? = null,
    val downloads: Long? = null,
    val likes: Long? = null,
    val lastModified: String? = null,
    val quantization: String? = null,
    /** "Tested" / "Untested" for Hugging Face rows. */
    val badge: String? = null,
    val gated: Boolean = false,
    /** Gated and no Hugging Face token is set: the button opens the token screen. */
    val needsToken: Boolean = false,
    val action: MarketplaceRowAction,
)

/** Screen 80: Marketplace home linking to Models and MCP servers. */
@Composable
internal fun MarketplaceHomeScreen(
    phoneBrain: PhoneBrainSettings,
    voiceModels: VoiceModelActions,
    onOpenModels: () -> Unit,
    onOpenMcp: () -> Unit,
    onBack: () -> Unit,
) {
    val rows by phoneBrain.rows.collectAsState()
    val voiceInstalled by remember(voiceModels) {
        if (VoiceModels.all.isEmpty()) {
            flowOf(0)
        } else {
            combine(VoiceModels.all.map { spec -> voiceModels.state(spec.id) }) { states ->
                states.count { it is ModelState.Ready }
            }
        }
    }.collectAsState(initial = 0)
    val downloadedCount = rows.count { it.row == ModelRow.Ready } + voiceInstalled

    ModelsScaffold {
        ModelsHeader(title = "Marketplace", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard {
                SettingsRow(
                    label = "Models",
                    subtitle = "Download AI models to run on this phone",
                    leadingIcon = GlassIcons.Psychology,
                    valueText = "$downloadedCount downloaded",
                    valueStyle = NovaType.labelSm,
                    subtitleMaxLines = 2,
                    onClick = onOpenModels,
                )
                NovaDivider()
                SettingsRow(
                    label = "MCP servers",
                    subtitle = "Connect tools from MCP servers",
                    leadingIcon = GlassIcons.Dns,
                    valueText = "Coming soon",
                    valueStyle = NovaType.labelSm,
                    subtitleMaxLines = 2,
                    onClick = onOpenMcp,
                )
            }
        }
    }
}

/** Screen 84: MCP servers list (empty state until MCP is built). */
@Composable
internal fun McpServersScreen(onBack: () -> Unit) {
    ModelsScaffold {
        ModelsHeader(
            title = "MCP servers",
            onBack = onBack,
            trailing = {
                NovaPillButton(
                    text = "Add server",
                    onClick = {},
                    enabled = false,
                    leadingIcon = GlassIcons.Plus,
                )
            },
        )

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    GlassIcons.Dns,
                    contentDescription = null,
                    tint = NovaColors.onSurfaceVariant,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    text = "No MCP servers yet",
                    style = NovaType.titleMd,
                    color = NovaColors.onSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "Connecting tools from MCP servers is coming soon.",
                    style = NovaType.bodySm,
                    color = NovaColors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Screens 81–83: Models list with compact cards and detail bottom sheet. */
@OptIn(FlowPreview::class)
@Composable
internal fun MarketplaceScreen(
    phoneBrain: PhoneBrainSettings,
    voiceModels: VoiceModelActions,
    hfCatalog: HfCatalogRepository,
    memoryGate: MemoryGate,
    totalRamBytes: Long,
    hfTokenSet: StateFlow<Boolean>,
    onOpenHfToken: () -> Unit,
    onBack: () -> Unit,
) {
    val notice by phoneBrain.notice.collectAsState()
    val catalogState by hfCatalog.state.collectAsState()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val voiceCatalog = remember { VoiceModels.all.filter { it.id !in VoiceModels.pack } }
    val voiceRowsFlow = remember(voiceModels, voiceCatalog) {
        if (voiceCatalog.isEmpty()) {
            flowOf(emptyList())
        } else {
            combine(voiceCatalog.map { spec -> voiceModels.state(spec.id).map { spec.id to it } }) { pairs ->
                VoiceSettings.modelRows(voiceCatalog, pairs.toMap())
            }
        }
    }

    val ffiCache = remember(memoryGate, hfCatalog, totalRamBytes) {
        MarketplaceFfiCache(
            memoryGate = memoryGate,
            hfCatalog = hfCatalog,
            totalRamBytes = totalRamBytes,
        )
    }

    val latestCatalog by rememberUpdatedState(catalogState)
    var autoLoadsWithoutRows by remember { mutableStateOf(0) }
    var searchText by remember { mutableStateOf(hfCatalog.state.value.query.text) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var detailTarget by remember { mutableStateOf<DetailTarget?>(null) }

    var addingIds by remember { mutableStateOf(emptySet<String>()) }
    var lookedUpEntries by remember { mutableStateOf<Map<String, HfCatalogEntry>>(emptyMap()) }
    var triedLookups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDeleteChat by remember { mutableStateOf<ModelRowUi?>(null) }
    var confirmDeleteVoice by remember { mutableStateOf<VoiceModelRow?>(null) }

    LaunchedEffect(Unit) {
        hfCatalog.ensureLoaded()
    }

    // Build rows, counts, and missing-size index off the main thread. conflate() keeps only the newest inputs
    // while a build runs, and the previous snapshot stays on screen until the next one is ready.
    val listSnapshot by produceState(
        initialValue = MarketplaceListSnapshot(),
        phoneBrain,
        voiceRowsFlow,
        hfCatalog,
        hfTokenSet,
        ffiCache,
        totalRamBytes,
    ) {
        val catalogListFlow = hfCatalog.state
            .map { it.query to it.entries }
            .distinctUntilChanged()
        combine(
            combine(
                phoneBrain.rows,
                phoneBrain.slot,
                phoneBrain.loadingIds,
            ) { rows, slot, loadingIds -> Triple(rows, slot, loadingIds) },
            catalogListFlow,
            hfTokenSet,
            voiceRowsFlow,
        ) { (rows, slot, loadingIds), (query, hfEntries), tokenSet, voiceRows ->
            MarketplaceListInputs(
                chatRows = rows,
                slot = slot,
                loadingIds = loadingIds,
                query = query,
                hfEntries = hfEntries,
                tokenSet = tokenSet,
                voiceRows = voiceRows,
            )
        }
            .conflate()
            .map { inputs ->
                buildMarketplaceSnapshot(
                    inputs = inputs,
                    curated = ModelMarketplace.all,
                    ffiCache = ffiCache,
                    totalRamBytes = totalRamBytes,
                    cachedHf = hfCatalog::cachedEntry,
                )
            }
            .flowOn(Dispatchers.Default)
            .collect { value = it }
    }

    val allItems = listSnapshot.items
    val currentHfShown by rememberUpdatedState(listSnapshot.hfShownCount)
    val currentMissingEntries by rememberUpdatedState(listSnapshot.missingSizeEntries)

    // A new search or Recommended toggle starts the automatic page count again.
    LaunchedEffect(catalogState.query) { autoLoadsWithoutRows = 0 }

    // Next Hugging Face page near the end of the list. When filters hide whole pages, it stops after
    // AUTO_PAGES_WITHOUT_ROWS pages that added no visible row and shows "Load more" instead of paging all of HF.
    LaunchedEffect(Unit) {
        var lastShown = -1
        snapshotFlow {
            val s = latestCatalog
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val total = listState.layoutInfo.totalItemsCount
            val ready = s.nextCursor != null && !s.loading && !s.loadingMore && s.error == null
            Triple(ready && lastVisible >= total - 5, currentHfShown, s.entries.size)
        }.distinctUntilChanged().collect { (nearEnd, hfShown, _) ->
            if (hfShown > lastShown) autoLoadsWithoutRows = 0
            lastShown = hfShown
            if (nearEnd && autoLoadsWithoutRows < autoPageLimit(latestCatalog.query)) {
                autoLoadsWithoutRows++
                hfCatalog.loadMore()
            }
        }
    }

    // Lazily fetch file size for visible Hugging Face rows (max 3 concurrent), debounced on scroll
    // and batched into at most one state update per SIZE_BATCH_INTERVAL_MS.
    LaunchedEffect(Unit) {
        val failedIds = mutableSetOf<String>()
        val inFlight = mutableSetOf<String>()
        val semaphore = Semaphore(3)
        val results = Channel<HfFileInfoUpdate>(Channel.UNLIMITED)

        val flusher = launch {
            while (true) {
                val first = results.receive()
                delay(SIZE_BATCH_INTERVAL_MS)
                val batch = mutableListOf(first)
                while (true) {
                    val next = results.tryReceive().getOrNull() ?: break
                    batch += next
                }
                hfCatalog.applyFileInfos(batch)
            }
        }

        try {
            snapshotFlow {
                val missing = currentMissingEntries
                if (missing.isEmpty()) {
                    emptyList()
                } else {
                    listState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                        val key = info.key as? String ?: return@mapNotNull null
                        missing[key]
                    }
                }
            }.distinctUntilChanged { old, new ->
                old.size == new.size && old.indices.all { i ->
                    old[i].id == new[i].id && old[i].fileName == new[i].fileName
                }
            }.debounce(SIZE_LOOKUP_DEBOUNCE_MS).collect { visibleUnknown ->
                for (entry in visibleUnknown) {
                    val requestKey = "${entry.id}:${entry.fileName}"
                    if (requestKey in failedIds || requestKey in inFlight) continue
                    inFlight += requestKey
                    launch {
                        try {
                            val update = semaphore.withPermit {
                                hfCatalog.loadFileInfo(entry.id, entry.sha, entry.fileName)
                            }
                            if (update?.sizeBytes != null) {
                                results.send(update)
                            } else {
                                failedIds += requestKey
                            }
                        } finally {
                            inFlight -= requestKey
                        }
                    }
                }
            }
        } finally {
            flusher.cancel()
            results.close()
        }
    }

    fun triggerPrimaryAction(item: MarketplaceRowItem) {
        when (val action = item.action) {
            is MarketplaceRowAction.Chat -> {
                val row = action.row
                when (row.row) {
                    ModelRow.Ready -> confirmDeleteChat = row
                    is ModelRow.Downloading -> phoneBrain.onCancel(row.model.id)
                    ModelRow.NotDownloaded, is ModelRow.Error -> {
                        if (!row.maybeTooBig) phoneBrain.onDownload(row.model.id)
                    }
                }
            }
            is MarketplaceRowAction.Curated -> {
                val entry = action.entry
                if (item.key in addingIds || item.tooBig) return
                scope.launch {
                    addingIds = addingIds + item.key
                    try {
                        val res = phoneBrain.onAdd(
                            url = entry.model.url,
                            name = entry.model.name,
                            token = null,
                            minRamGb = entry.model.minTotalRamGb,
                            sizeBytes = entry.model.sizeBytes,
                            sha256 = entry.model.sha256,
                            maxContextTokens = entry.model.maxContextTokens,
                        )
                        if (res is AddResult.Added) {
                            phoneBrain.onDownload(res.model.id)
                        }
                    } finally {
                        addingIds = addingIds - item.key
                    }
                }
            }
            is MarketplaceRowAction.Hf -> {
                val entry = action.entry
                if (item.needsToken) {
                    onOpenHfToken()
                    return
                }
                if (entry.id in addingIds || item.tooBig) return
                scope.launch {
                    addingIds = addingIds + entry.id
                    try {
                        val resolved = if (entry.sizeBytes == null) {
                            hfCatalog.fetchFileInfo(entry.id) ?: entry
                        } else {
                            entry
                        }
                        val isTooBig = resolved.sizeBytes != null &&
                            totalRamBytes > 0L &&
                            ffiCache.likelyTooBig(
                                entryId = resolved.id,
                                fileName = resolved.fileName,
                                sizeBytes = resolved.sizeBytes,
                                model = resolved::toLlmModel,
                            )
                        if (isTooBig) return@launch
                        val res = phoneBrain.onAdd(
                            url = resolved.downloadUrl,
                            name = resolved.name,
                            token = null,
                            minRamGb = minTotalRamGbForSize(resolved.sizeBytes),
                            sizeBytes = resolved.sizeBytes,
                            sha256 = resolved.sha256,
                            maxContextTokens = resolved.contextWindow,
                        )
                        if (res is AddResult.Added) {
                            phoneBrain.onDownload(res.model.id)
                        }
                    } finally {
                        addingIds = addingIds - entry.id
                    }
                }
            }
            is MarketplaceRowAction.Voice -> {
                val row = action.row
                if (row.state is ModelState.Ready) {
                    confirmDeleteVoice = row
                } else {
                    scope.launch {
                        VoiceSettings.triggerModelAction(voiceModels, row.id, row.state)
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        ModelsScaffold {
            ModelsHeader(
                title = "Models",
                onBack = onBack,
            )

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 0.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MarketplaceSearchField(
                    value = searchText,
                    onValueChange = {
                        searchText = it
                        hfCatalog.search(hfCatalog.state.value.query.copy(text = it))
                    },
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RecommendedChip(
                        selected = catalogState.query.recommendedOnly,
                        onToggle = {
                            val next = !catalogState.query.recommendedOnly
                            val maxParams = memoryGate.maxRecommendedParametersForRam(totalRamBytes).takeIf { it > 0L }
                            hfCatalog.search(
                                hfCatalog.state.value.query.copy(
                                    recommendedOnly = next,
                                    maxParameters = if (next) maxParams else null,
                                ),
                                debounce = false,
                            )
                        },
                    )
                    Box {
                        Row(
                            Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = { sortMenuOpen = true })
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "Sort: ${catalogState.query.sort.label}",
                                style = NovaType.labelLg,
                                color = NovaColors.onSurface,
                            )
                            Icon(
                                GlassIcons.ExpandMore,
                                contentDescription = null,
                                tint = NovaColors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = sortMenuOpen,
                            onDismissRequest = { sortMenuOpen = false },
                            containerColor = NovaColors.surfaceContainerHigh,
                        ) {
                            HfSort.entries.forEach { sort ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = sort.label,
                                            style = NovaType.bodyMd,
                                            color = if (sort == catalogState.query.sort) NovaColors.accent else NovaColors.onSurface,
                                        )
                                    },
                                    onClick = {
                                        sortMenuOpen = false
                                        hfCatalog.search(
                                            hfCatalog.state.value.query.copy(sort = sort),
                                            debounce = false,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    // At the top, so a failed Load or Use is seen however long the list is.
                    notice?.let { message ->
                        item(key = "notice", contentType = "notice") {
                            Text(
                                text = message,
                                style = NovaType.bodySm,
                                color = NovaColors.destructive,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }
                    }

                    items(
                        items = allItems,
                        key = { it.key },
                        contentType = { "model_card" },
                    ) { item ->
                        val onClick = remember(item.detailTarget) {
                            { detailTarget = item.detailTarget }
                        }
                        CompactModelCard(
                            name = item.name,
                            sizeLabel = item.sizeLabel,
                            installed = item.installed,
                            isDownloading = item.isDownloading,
                            isExtracting = item.isExtracting,
                            downloadingPercent = item.downloadingPercent,
                            progressDescription = item.progressDescription,
                            hasError = item.errorText != null,
                            onClick = onClick,
                        )
                    }

                    if (catalogState.error != null && catalogState.entries.isEmpty()) {
                        item(key = "catalog-error", contentType = "error") {
                            ModelRowCard {
                                Text(
                                    text = catalogState.error.orEmpty(),
                                    style = NovaType.bodyMd,
                                    color = NovaColors.onSurfaceVariant,
                                )
                                NovaPillButton(
                                    text = "Retry",
                                    onClick = { hfCatalog.refresh() },
                                    style = NovaButtonStyle.Primary,
                                )
                            }
                        }
                    } else if (catalogState.loading && catalogState.entries.isEmpty()) {
                        item(key = "catalog-loading", contentType = "loading") {
                            LoadingMoreRow("Loading models…")
                        }
                    } else if (catalogState.error != null) {
                        item(key = "catalog-error-more", contentType = "error") {
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = catalogState.error.orEmpty(),
                                    style = NovaType.labelSm,
                                    color = NovaColors.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                NovaPillButton(
                                    text = "Retry",
                                    onClick = {
                                        if (catalogState.nextCursor != null) hfCatalog.loadMore() else hfCatalog.refresh()
                                    },
                                    style = NovaButtonStyle.Outlined,
                                )
                            }
                        }
                    } else if (catalogState.loadingMore) {
                        item(key = "catalog-loading-more", contentType = "loading") {
                            LoadingMoreRow("Loading more models…")
                        }
                    } else if (catalogState.nextCursor != null && autoLoadsWithoutRows >= autoPageLimit(catalogState.query)) {
                        item(key = "catalog-load-more", contentType = "load_more") {
                            NovaPillButton(
                                text = "Load more",
                                onClick = {
                                    autoLoadsWithoutRows = 0
                                    hfCatalog.loadMore()
                                },
                                style = NovaButtonStyle.Outlined,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else if (listSnapshot.built && allItems.isEmpty() && !catalogState.loading && catalogState.nextCursor == null) {
                        item(key = "catalog-empty", contentType = "empty") {
                            Text(
                                text = "No models found",
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }

        // Model detail bottom sheet (screens 82 & 83).
        detailTarget?.let { target ->
            val activeItem = allItems.firstOrNull { it.key == target.key }
                ?: target.hfId?.let { id -> allItems.firstOrNull { it.hfId == id } }
                ?: target.url?.let { u -> allItems.firstOrNull { it.url == u } }
            if (activeItem == null) {
                LaunchedEffect(target) { detailTarget = null }
            } else {
                val repoId = target.hfId ?: activeItem.url?.let(::hfRepoIdFromUrl)
                val hfEntry = catalogState.entries.firstOrNull { entry ->
                    (repoId != null && entry.id.equals(repoId, ignoreCase = true)) ||
                        (activeItem.url != null && entry.downloadUrl == activeItem.url)
                }
                val factsHfEntry = hfEntry ?: repoId?.let { id -> lookedUpEntries[id] ?: hfCatalog.cachedEntry(id) }
                LaunchedEffect(hfEntry?.id, hfEntry?.fileName) {
                    val entry = hfEntry ?: return@LaunchedEffect
                    if (entry.sizeBytes == null) {
                        hfCatalog.fetchFileInfo(entry.id)
                    }
                }
                LaunchedEffect(repoId, factsHfEntry == null) {
                    if (repoId != null && factsHfEntry == null && repoId !in triedLookups) {
                        triedLookups = triedLookups + repoId
                        hfCatalog.lookupRepo(repoId)?.let { found ->
                            lookedUpEntries = lookedUpEntries + (repoId to found)
                        }
                    }
                }
                BackHandler { detailTarget = null }
                ModelDetailSheet(
                    item = activeItem,
                    hfEntry = hfEntry,
                    factsHfEntry = factsHfEntry,
                    ffiCache = ffiCache,
                    totalRamBytes = totalRamBytes,
                    busy = (activeItem.hfId != null && activeItem.hfId in addingIds) || activeItem.key in addingIds,
                    onChooseFile = { fileName ->
                        hfEntry?.let { entry ->
                            hfCatalog.chooseFile(entry.id, fileName)
                        }
                    },
                    onAction = { triggerPrimaryAction(activeItem) },
                    onLoad = (activeItem.action as? MarketplaceRowAction.Chat)?.let { chat ->
                        { phoneBrain.onLoad(chat.row.model.id) }
                    },
                    onDismiss = { detailTarget = null },
                )
            }
        }
    }

    PhoneBrainPromptDialog(phoneBrain)

    confirmDeleteChat?.let { target ->
        NovaDialog(
            title = "Delete ${target.model.name}?",
            message = "You can download it again later.",
            onDismiss = { confirmDeleteChat = null },
            dismissText = "Cancel",
            confirmText = "Delete",
            onConfirm = {
                confirmDeleteChat = null
                phoneBrain.onDelete(target.model.id)
            },
            destructiveConfirm = true,
        )
    }

    confirmDeleteVoice?.let { target ->
        val modelName = target.subtitle.substringBefore(" · ")
        NovaDialog(
            title = "Delete $modelName?",
            message = "You can download it again later.",
            onDismiss = { confirmDeleteVoice = null },
            dismissText = "Cancel",
            confirmText = "Delete",
            onConfirm = {
                confirmDeleteVoice = null
                scope.launch { voiceModels.delete(target.id) }
            },
            destructiveConfirm = true,
        )
    }
}

@Composable
private fun CompactModelCard(
    name: String,
    sizeLabel: String,
    installed: Boolean,
    isDownloading: Boolean,
    isExtracting: Boolean,
    downloadingPercent: Int?,
    progressDescription: String?,
    hasError: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(COMPACT_CARD_HEIGHT)
            .clip(CompactCardShape)
            .background(NovaColors.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = name,
                style = CompactNameStyle,
                color = NovaColors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = sizeLabel,
                style = CompactSizeStyle,
                color = NovaColors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        when {
            installed -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Downloaded",
                    style = NovaType.labelSm,
                    color = NovaColors.accent,
                )
                Icon(
                    GlassIcons.CheckCircle,
                    contentDescription = null,
                    tint = NovaColors.accent,
                    modifier = Modifier.size(16.dp),
                )
            }
            isDownloading || isExtracting -> {
                val pct = if (isExtracting) null else downloadingPercent
                val desc = progressDescription ?: if (isExtracting) "Extracting" else "Downloading"
                if (pct != null && pct > 0) {
                    CircularProgressIndicator(
                        progress = { (pct / 100f).coerceIn(0f, 1f) },
                        color = NovaColors.accent,
                        trackColor = NovaColors.surfaceContainerHigh,
                        strokeWidth = 2.dp,
                        modifier = Modifier
                            .size(18.dp)
                            .semantics { contentDescription = desc },
                    )
                } else {
                    CircularProgressIndicator(
                        color = NovaColors.accent,
                        trackColor = NovaColors.surfaceContainerHigh,
                        strokeWidth = 2.dp,
                        modifier = Modifier
                            .size(18.dp)
                            .semantics { contentDescription = desc },
                    )
                }
            }
            hasError -> Icon(
                GlassIcons.Error,
                contentDescription = "Download failed",
                tint = NovaColors.destructive,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun LoadingMoreRow(text: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            color = NovaColors.accent,
            trackColor = NovaColors.surfaceContainerHigh,
            strokeWidth = 2.dp,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = NovaType.labelSm,
            color = NovaColors.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelDetailSheet(
    item: MarketplaceRowItem,
    hfEntry: HfCatalogEntry?,
    factsHfEntry: HfCatalogEntry?,
    ffiCache: MarketplaceFfiCache,
    totalRamBytes: Long,
    busy: Boolean,
    onChooseFile: (String) -> Unit,
    onAction: () -> Unit,
    onLoad: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var descriptionExpanded by remember(item.key) { mutableStateOf(false) }
    var descriptionOverflows by remember(item.key) { mutableStateOf(false) }
    val displayName = remember(item.name) { wrapBreakableName(item.name) }
    val facts = remember(item, factsHfEntry) { buildFacts(item, factsHfEntry) }
    val recommendedFile by produceState(
        initialValue = hfEntry?.let { it.recommendedFileName ?: ffiCache.peekRecommended(it.id, it.sha) },
        hfEntry?.id,
        hfEntry?.sha,
        hfEntry?.recommendedFileName,
        hfEntry?.architecture,
        hfEntry?.parameterCount,
        hfEntry?.files,
        ffiCache,
    ) {
        val entry = hfEntry ?: return@produceState
        value = entry.recommendedFileName ?: withContext(Dispatchers.Default) {
            ffiCache.recommendedFile(
                entryId = entry.id,
                sha = entry.sha,
                architecture = entry.architecture,
                parameterCount = entry.parameterCount,
                files = entry.files,
            )
        }
    }
    val activeVersionFile = hfEntry?.fileName
    var versionRows by remember(hfEntry?.id, hfEntry?.sha) {
        mutableStateOf<List<SheetVersionRowUi>>(emptyList())
    }
    LaunchedEffect(
        item.installed,
        hfEntry?.id,
        hfEntry?.sha,
        hfEntry?.fileName,
        hfEntry?.sizeBytes,
        hfEntry?.fileSizes,
        hfEntry?.files,
        ffiCache,
        totalRamBytes,
    ) {
        val entry = hfEntry
        if (item.installed || entry == null || entry.files.size <= 1) {
            versionRows = emptyList()
            return@LaunchedEffect
        }
        versionRows = withContext(Dispatchers.Default) {
            val model = entry.toLlmModel()
            entry.files.map { file ->
                val quant = ffiCache.quantLabel(file)
                val fileSize = if (file == entry.fileName) {
                    entry.sizeBytes ?: entry.fileSizes[file]
                } else {
                    entry.fileSizes[file]
                }
                val fileTooBig = fileSize != null && totalRamBytes > 0L &&
                    ffiCache.likelyTooBig(entry.id, file, fileSize) { model }
                SheetVersionRowUi(
                    file = file,
                    label = quant ?: file,
                    hint = quant?.let(::quantHint),
                    sizeText = fileSize?.let(::formatModelSize),
                    isTooBig = fileTooBig,
                )
            }
        }
    }
    val isDownloadingOrExtracting = item.isDownloading || item.isExtracting

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sheetMaxHeight = maxHeight * 0.88f

        Box(
            Modifier
                .fillMaxSize()
                .background(NovaColors.surface.copy(alpha = 0.72f))
                .clickable(role = Role.Button, onClick = onDismiss),
        )

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .heightIn(max = sheetMaxHeight)
                .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                .background(NovaColors.surfaceContainer)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Drag handle
            Box(
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(NovaColors.outline),
            )

            // Scrollable body above fixed bottom action
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Header
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = displayName,
                            style = NovaType.titleLg,
                            color = NovaColors.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clearAndSetSemantics {
                                text = AnnotatedString(item.name)
                            },
                        )
                        Text(
                            text = item.source,
                            style = NovaType.bodySm,
                            color = NovaColors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (item.sizeText != null) {
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = item.sizeText,
                            style = NovaType.labelLg.copy(fontFeatureSettings = "tnum"),
                            color = if (item.tooBig && !item.installed && !item.isDownloading) {
                                NovaColors.warning
                            } else {
                                NovaColors.onSurface
                            },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                // Feature chips (only what the model has)
                if (item.chips.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        item.chips.forEach { chip ->
                            Row(
                                Modifier
                                    .clip(CircleShape)
                                    .background(NovaColors.surfaceContainerHigh)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    chip.icon,
                                    contentDescription = null,
                                    tint = NovaColors.accent,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = chip.label,
                                    style = NovaType.labelSm,
                                    color = NovaColors.onSurface,
                                )
                            }
                        }
                    }
                }

                // Description (3 lines, expandable when overflowing)
                if (!item.description.isNullOrBlank()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = item.description,
                            style = NovaType.bodySm,
                            color = NovaColors.onSurfaceVariant,
                            maxLines = if (descriptionExpanded) Int.MAX_VALUE else 3,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { result ->
                                if (!descriptionExpanded) descriptionOverflows = result.hasVisualOverflow
                            },
                        )
                        if (descriptionOverflows || descriptionExpanded) {
                            Text(
                                text = if (descriptionExpanded) "Show less" else "Show more",
                                style = NovaType.bodySm,
                                color = NovaColors.accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable(role = Role.Button) {
                                        descriptionExpanded = !descriptionExpanded
                                    },
                            )
                        }
                    }
                }

                // Key facts 2-column grid (real data only; hidden if empty)
                if (facts.isNotEmpty()) {
                    KeyFactsGrid(facts)
                }

                // Choose version (GGUF files) — only for models not yet downloaded
                if (!item.installed && versionRows.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Choose version",
                            style = NovaType.labelLg,
                            color = NovaColors.onSurface,
                        )
                        versionRows.forEach { row ->
                            val isSelected = row.file == activeVersionFile
                            val isDownloadingThis = isDownloadingOrExtracting && isSelected
                            val isRecommended = recommendedFile != null && row.file == recommendedFile
                            val selectable = !isDownloadingOrExtracting && !row.isTooBig

                            VersionRow(
                                label = row.label,
                                hint = row.hint,
                                sizeText = row.sizeText,
                                isSelected = isSelected,
                                isRecommended = isRecommended,
                                isTooBig = row.isTooBig,
                                isDownloading = isDownloadingThis,
                                muted = (isDownloadingOrExtracting && !isSelected) || (row.isTooBig && !isDownloadingThis),
                                enabled = selectable,
                                onClick = { onChooseFile(row.file) },
                            )
                        }
                    }
                }
            }

            // Fixed bottom action area
            ModelSheetActionBar(
                item = item,
                busy = busy,
                onAction = onAction,
                onLoad = onLoad,
            )
        }
    }
}

private sealed interface FactValue {
    data class Plain(val text: String) : FactValue
    data class Badge(val text: String, val highlighted: Boolean) : FactValue
}

private data class ModelFact(val label: String, val value: FactValue)

private fun buildFacts(item: MarketplaceRowItem, hfEntry: HfCatalogEntry?): List<ModelFact> = buildList {
    val contextTokens = item.contextTokens ?: hfEntry?.contextWindow
    val downloads = item.downloads ?: hfEntry?.downloads
    val likes = item.likes ?: hfEntry?.likes
    val lastModified = item.lastModified?.takeIf { it.isNotBlank() } ?: hfEntry?.lastModified?.takeIf { it.isNotBlank() }
    val quantization = item.quantization ?: if (!item.installed) hfEntry?.quantization else null
    val badge = item.badge ?: hfEntry?.let { if (it.tested) "Tested" else "Untested" }
    val gated = item.gated || hfEntry?.needsSignIn == true

    contextTokens?.let { ctx ->
        add(ModelFact("Context length", FactValue.Plain(String.format(Locale.US, "%,d", ctx))))
    }
    if (downloads != null && likes != null) {
        val text = "${formatCompactCount(downloads)} · ${formatCompactCount(likes)}"
        add(ModelFact("Downloads · Likes", FactValue.Plain(text)))
    }
    lastModified?.let(::formatLastUpdated)?.let { updated ->
        add(ModelFact("Last updated", FactValue.Plain(updated)))
    }
    quantization?.let { quant ->
        add(ModelFact("Quantization", FactValue.Plain(quant)))
    }
    badge?.let { status ->
        add(ModelFact("Status", FactValue.Badge(status, highlighted = status == "Tested")))
    }
    if (gated) {
        add(ModelFact("Access", FactValue.Plain("Gated")))
    }
}

@Composable
private fun KeyFactsGrid(facts: List<ModelFact>) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(NovaColors.surfaceContainerLow)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        facts.chunked(2).forEach { rowFacts ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                rowFacts.forEach { fact ->
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = fact.label,
                            style = NovaType.labelSm,
                            color = NovaColors.onSurfaceVariant,
                        )
                        when (val value = fact.value) {
                            is FactValue.Plain -> Text(
                                text = value.text,
                                style = NovaType.bodyMd.copy(fontFeatureSettings = "tnum"),
                                color = NovaColors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            is FactValue.Badge -> Text(
                                text = value.text,
                                style = NovaType.labelSm,
                                color = if (value.highlighted) NovaColors.accent else NovaColors.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .clip(CircleShape)
                                    .background(NovaColors.surfaceContainerHigh)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (rowFacts.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun VersionRow(
    label: String,
    hint: String?,
    sizeText: String?,
    isSelected: Boolean,
    isRecommended: Boolean,
    isTooBig: Boolean,
    isDownloading: Boolean,
    muted: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val bg = when {
        isSelected -> NovaColors.surfaceContainerHigh
        muted -> NovaColors.surfaceContainerLow.copy(alpha = 0.6f)
        else -> NovaColors.surfaceContainerLow
    }
    val borderMod = when {
        isDownloading -> Modifier.border(1.dp, NovaColors.accent.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
        isSelected && !muted -> Modifier.border(1.dp, NovaColors.primary, RoundedCornerShape(16.dp))
        else -> Modifier
    }
    val labelColor = if (muted) NovaColors.onSurfaceVariant else NovaColors.onSurface

    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .then(borderMod)
            .selectable(
                selected = isSelected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                style = NovaType.bodyMd,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                isDownloading -> Text(
                    text = "Downloading…",
                    style = NovaType.labelSm,
                    color = NovaColors.accent,
                    maxLines = 1,
                )
                isTooBig -> Text(
                    text = "Too big for this phone",
                    style = NovaType.labelSm,
                    color = NovaColors.warning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                else -> {
                    if (hint != null) {
                        Text(
                            text = hint,
                            style = NovaType.labelSm,
                            color = NovaColors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    if (isRecommended) {
                        Text(
                            text = "Recommended",
                            style = NovaType.labelSm,
                            color = NovaColors.onPrimary,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(NovaColors.primary)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        if (sizeText != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = sizeText,
                style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                color = if (isSelected && !muted) NovaColors.onSurface else NovaColors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModelSheetActionBar(
    item: MarketplaceRowItem,
    busy: Boolean,
    onAction: () -> Unit,
    onLoad: (() -> Unit)?,
) {
    when {
        item.installed -> Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (item.loadState != null && onLoad != null) {
                NovaPillButton(
                    text = when (item.loadState) {
                        LoadState.Load -> "Use this model"
                        LoadState.Loading -> "Loading…"
                        LoadState.Loaded -> "Loaded"
                    },
                    onClick = onLoad,
                    enabled = item.loadState == LoadState.Load,
                    style = NovaButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                )
                NovaPillButton(
                    text = "Delete",
                    onClick = onAction,
                    style = NovaButtonStyle.DestructiveInCard,
                    leadingIcon = GlassIcons.Delete,
                )
            } else {
                NovaPillButton(
                    text = "Delete",
                    onClick = onAction,
                    style = NovaButtonStyle.DestructiveInCard,
                    leadingIcon = GlassIcons.Delete,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item.isDownloading || item.isExtracting -> Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = formatProgressText(
                        percent = item.downloadingPercent,
                        downloadedBytes = item.downloadedBytes,
                        totalBytes = item.totalBytes,
                        isExtracting = item.isExtracting,
                    ),
                    style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                    color = NovaColors.onSurface,
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                        .background(NovaColors.surfaceContainerHigh),
                ) {
                    val pct = if (item.isExtracting) 100 else (item.downloadingPercent ?: 0)
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth((pct.coerceIn(0, 100)) / 100f)
                            .clip(CircleShape)
                            .background(NovaColors.accent),
                    )
                }
            }
            if (!item.isExtracting) {
                Box(
                    Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onAction)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Cancel",
                        style = NovaType.labelLg,
                        color = NovaColors.destructive,
                    )
                }
            }
        }

        item.errorText != null -> Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val message = if (item.errorText.startsWith("HTTP 401") || item.errorText.startsWith("HTTP 403")) {
                "No access: accept the model's terms on huggingface.co"
            } else {
                item.errorText
            }
            Text(
                text = message,
                style = NovaType.labelSm,
                color = NovaColors.destructive,
            )
            NovaPillButton(
                text = "Retry",
                onClick = onAction,
                style = NovaButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item.tooBig -> Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Too big for this phone",
                style = NovaType.labelSm,
                color = NovaColors.warning,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            NovaPillButton(
                text = "Download",
                onClick = {},
                enabled = false,
                style = NovaButtonStyle.Tonal,
                leadingIcon = GlassIcons.Block,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item.needsToken -> NovaPillButton(
            text = "Add HF token",
            onClick = onAction,
            style = NovaButtonStyle.Outlined,
            leadingIcon = GlassIcons.Key,
            modifier = Modifier.fillMaxWidth(),
        )

        else -> {
            val sizeSuffix = item.sizeText?.let { " · $it" }.orEmpty()
            NovaPillButton(
                text = if (busy) "Adding…" else "Download$sizeSuffix",
                onClick = onAction,
                enabled = !busy,
                style = NovaButtonStyle.Primary,
                leadingIcon = GlassIcons.Download,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun RecommendedChip(
    selected: Boolean,
    onToggle: () -> Unit,
) {
    Box(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .toggleable(
                value = selected,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier
                .clip(CircleShape)
                .background(if (selected) NovaColors.onSurface else NovaColors.surfaceContainer)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Recommended",
                style = NovaType.labelLg,
                color = if (selected) NovaColors.surface else NovaColors.onSurface,
            )
        }
    }
}

private fun buildMarketplaceSnapshot(
    inputs: MarketplaceListInputs,
    curated: List<MarketplaceEntry>,
    ffiCache: MarketplaceFfiCache,
    totalRamBytes: Long,
    cachedHf: (String) -> HfCatalogEntry?,
): MarketplaceListSnapshot {
    val items = buildMarketplaceItems(
        chatRows = inputs.chatRows,
        slot = inputs.slot,
        loadingIds = inputs.loadingIds,
        query = inputs.query,
        tokenSet = inputs.tokenSet,
        curated = curated,
        hfEntries = inputs.hfEntries,
        voiceRows = inputs.voiceRows,
        ffiCache = ffiCache,
        totalRamBytes = totalRamBytes,
        cachedHf = cachedHf,
    )
    var hfShownCount = 0
    val missingSizeEntries = HashMap<String, HfCatalogEntry>()
    for (item in items) {
        if (item.hfId != null) hfShownCount++
        if (item.hfSizeMissing && item.action is MarketplaceRowAction.Hf) {
            missingSizeEntries[item.key] = item.action.entry
        }
    }
    return MarketplaceListSnapshot(
        items = items,
        hfShownCount = hfShownCount,
        missingSizeEntries = missingSizeEntries,
        built = true,
    )
}

private fun progressContentDescription(percent: Int?, isDownloading: Boolean, isExtracting: Boolean): String? = when {
    isExtracting -> "Extracting"
    isDownloading && percent != null && percent > 0 -> "Downloading $percent%"
    isDownloading -> "Downloading"
    else -> null
}

private fun buildMarketplaceItems(
    chatRows: List<ModelRowUi>,
    slot: SlotState,
    loadingIds: Set<String>,
    query: HfQuery,
    tokenSet: Boolean,
    curated: List<MarketplaceEntry>,
    hfEntries: List<HfCatalogEntry>,
    voiceRows: List<VoiceModelRow>,
    ffiCache: MarketplaceFfiCache,
    totalRamBytes: Long,
    cachedHf: (String) -> HfCatalogEntry?,
): List<MarketplaceRowItem> {
    val curatedByUrl = curated.associateBy { it.model.url }
    val hfByUrl = hfEntries.associateBy { it.downloadUrl }
    val hfByRepo = HashMap<String, HfCatalogEntry>(hfEntries.size)
    for (entry in hfEntries) {
        hfByRepo[entry.id.lowercase(Locale.ROOT)] = entry
    }
    val seenUrls = HashSet<String>()

    // A text search, sort change or author lookup shows Hugging Face results in place of curated and voice rows.
    val recommendedOnly = query.recommendedOnly
    val searching = query.text.isNotBlank() || query.sort != HfSort.Trending || !query.author.isNullOrBlank()
    val text = query.text.trim()

    return buildList {
        // 1. Chat models the user has (built-ins + registry rows).
        val hfUrls = hfEntries.mapTo(HashSet()) { it.downloadUrl }
        for (row in chatRows) {
            // Own models (with their Load button) always show, except when typed text matches neither their name nor
            // a result. Sort can't be checked against a model on the phone, so it never hides it.
            if (text.isNotEmpty() && row.model.url !in hfUrls && !row.model.name.contains(text, ignoreCase = true)) {
                continue
            }
            seenUrls += row.model.url
            val repoId = hfRepoIdFromUrl(row.model.url)
            val matchedHf = hfByUrl[row.model.url]
                ?: repoId?.let { id -> hfByRepo[id.lowercase(Locale.ROOT)] ?: cachedHf(id) }
            val installedFile = urlFileName(row.model.url)
            // Downloaded models always show (already on the phone); others must pass the Rust recommendation rule.
            if (recommendedOnly && row.row != ModelRow.Ready) {
                val alreadyRecommended = matchedHf?.recommendedFileName != null
                if (!alreadyRecommended) {
                    val arch = matchedHf?.architecture ?: row.model.architecture
                    val params = matchedHf?.parameterCount ?: row.model.parameterCount
                    val files = matchedHf?.files ?: listOfNotNull(installedFile)
                    val recId = matchedHf?.id ?: "chat:${row.model.id}"
                    val recSha = matchedHf?.sha ?: row.model.url
                    if (ffiCache.recommendedFile(recId, recSha, arch, params, files) == null) continue
                }
            }
            val matchedCurated = curatedByUrl[row.model.url]
            val effectiveModel = if (matchedCurated != null) {
                row.model.copy(
                    vision = row.model.vision || matchedCurated.model.vision,
                    tools = row.model.tools || matchedCurated.model.tools,
                )
            } else {
                row.model
            }
            val sizeBytes = row.model.sizeBytes
            val sizeText = sizeBytes?.let(::formatModelSize)
            val installedQuant = installedFile?.let(ffiCache::quantLabel)
            val key = "chat:${row.model.id}"
            val hfId = matchedHf?.id ?: repoId
            val dlPct = (row.row as? ModelRow.Downloading)?.percent
            val isDownloading = row.row is ModelRow.Downloading
            add(
                MarketplaceRowItem(
                    key = key,
                    name = row.model.name,
                    source = when {
                        matchedHf != null -> hfSourceLine(matchedHf.id)
                        row.model.builtIn -> "NovaAgent"
                        else -> urlSourceLine(row.model.url)
                    },
                    url = row.model.url,
                    description = row.model.summary ?: matchedCurated?.summary,
                    chips = chatChipsFor(effectiveModel, matchedHf),
                    sizeText = sizeText,
                    sizeLabel = sizeText ?: "—",
                    tooBig = row.maybeTooBig,
                    installed = row.row == ModelRow.Ready,
                    downloadingPercent = dlPct,
                    downloadedBytes = row.downloadedBytes,
                    totalBytes = row.totalBytes,
                    isDownloading = isDownloading,
                    isExtracting = false,
                    progressDescription = progressContentDescription(dlPct, isDownloading, isExtracting = false),
                    errorText = (row.row as? ModelRow.Error)?.message,
                    hfId = hfId,
                    detailTarget = DetailTarget(key = key, url = row.model.url, hfId = hfId),
                    loadState = if (row.row != ModelRow.Ready) {
                        null
                    } else {
                        when {
                            row.active && slot is SlotState.Ready -> LoadState.Loaded
                            row.model.id in loadingIds -> LoadState.Loading
                            row.active && slot is SlotState.Loading -> LoadState.Loading
                            else -> LoadState.Load
                        }
                    },
                    contextTokens = row.model.maxContextTokens ?: matchedHf?.contextWindow,
                    downloads = matchedHf?.downloads,
                    likes = matchedHf?.likes,
                    lastModified = matchedHf?.lastModified?.takeIf { it.isNotBlank() },
                    quantization = installedQuant ?: matchedHf?.quantization,
                    badge = matchedHf?.let { if (it.tested) "Tested" else "Untested" },
                    gated = matchedHf?.needsSignIn == true,
                    action = MarketplaceRowAction.Chat(row),
                ),
            )
        }

        // 2. Curated ModelMarketplace.all entries not already added.
        for (entry in curated) {
            if (searching) break
            if (!seenUrls.add(entry.model.url)) continue
            val matchedHf = hfByUrl[entry.model.url]
            val curatedFile = urlFileName(entry.model.url)
            if (recommendedOnly && matchedHf?.recommendedFileName == null) {
                val arch = matchedHf?.architecture ?: entry.model.architecture
                val params = matchedHf?.parameterCount ?: entry.model.parameterCount
                val files = matchedHf?.files ?: listOfNotNull(curatedFile)
                val recId = matchedHf?.id ?: "curated:${entry.model.id}"
                val recSha = matchedHf?.sha ?: entry.model.url
                if (ffiCache.recommendedFile(recId, recSha, arch, params, files) == null) continue
            }
            val sizeBytes = entry.model.sizeBytes
            val sizeText = sizeBytes?.let(::formatModelSize)
            val tooBig = sizeBytes != null && ffiCache.likelyTooBig(
                entryId = "curated:${entry.model.id}",
                fileName = curatedFile,
                sizeBytes = sizeBytes,
                model = { entry.model },
            )
            val key = "curated:${entry.model.id}"
            add(
                MarketplaceRowItem(
                    key = key,
                    name = entry.model.name,
                    source = "NovaAgent",
                    url = entry.model.url,
                    description = entry.summary,
                    chips = chatChipsFor(entry.model, matchedHf),
                    sizeText = sizeText,
                    sizeLabel = sizeText ?: "—",
                    tooBig = tooBig,
                    installed = false,
                    downloadingPercent = null,
                    isDownloading = false,
                    isExtracting = false,
                    progressDescription = null,
                    errorText = null,
                    detailTarget = DetailTarget(key = key, url = entry.model.url, hfId = null),
                    contextTokens = entry.model.maxContextTokens ?: matchedHf?.contextWindow,
                    downloads = matchedHf?.downloads,
                    likes = matchedHf?.likes,
                    lastModified = matchedHf?.lastModified,
                    quantization = matchedHf?.quantization,
                    action = MarketplaceRowAction.Curated(entry),
                ),
            )
        }

        // 3. Hugging Face GGUF catalog, minus already shown.
        // Recommended filtering and file selection already ran once in HfCatalogRepository when the page arrived.
        for (entry in hfEntries) {
            if (!seenUrls.add(entry.downloadUrl)) continue
            val sizeBytes = entry.sizeBytes
            val tooBig = sizeBytes != null && totalRamBytes > 0L && ffiCache.likelyTooBig(
                entryId = entry.id,
                fileName = entry.fileName,
                sizeBytes = sizeBytes,
                model = entry::toLlmModel,
            )
            val sizeText = sizeBytes?.let(::formatModelSize)
            val key = "hf:${entry.id}"
            add(
                MarketplaceRowItem(
                    key = key,
                    name = entry.name,
                    source = hfSourceLine(entry.id),
                    url = entry.downloadUrl,
                    description = null,
                    chips = hfChipsFor(entry),
                    sizeText = sizeText,
                    sizeLabel = sizeText ?: "—",
                    tooBig = tooBig,
                    installed = false,
                    downloadingPercent = null,
                    isDownloading = false,
                    isExtracting = false,
                    progressDescription = null,
                    errorText = null,
                    hfId = entry.id,
                    hfSizeMissing = sizeBytes == null,
                    detailTarget = DetailTarget(key = key, url = entry.downloadUrl, hfId = entry.id),
                    contextTokens = entry.contextWindow,
                    downloads = entry.downloads,
                    likes = entry.likes,
                    lastModified = entry.lastModified.takeIf { it.isNotBlank() },
                    quantization = entry.quantization,
                    badge = if (entry.tested) "Tested" else "Untested",
                    gated = entry.needsSignIn,
                    needsToken = entry.needsSignIn && !tokenSet,
                    action = MarketplaceRowAction.Hf(entry),
                ),
            )
        }

        // 4. Optional non-voice helper models; voice pack is managed in Voice settings.
        for (row in voiceRows) {
            if (searching) break
            val installed = row.state is ModelState.Ready
            if (recommendedOnly && !installed && ffiCache.recommendedFile("voice:none", "", null, null, emptyList()) == null) {
                continue
            }
            val modelName = row.subtitle.substringBefore(" · ")
            val dl = row.state as? ModelState.Downloading
            val dlPct = VoiceSettings.progressFor(row.state)?.let { (it * 100).toInt().coerceIn(0, 100) }
            val isDownloading = row.state is ModelState.Downloading
            val isExtracting = row.state is ModelState.Extracting
            val key = "voice:${row.id.name}"
            add(
                MarketplaceRowItem(
                    key = key,
                    name = modelName,
                    source = "NovaAgent",
                    url = null,
                    description = row.title,
                    chips = listOf(FeatureChip.Voice),
                    sizeText = row.sizeLabel,
                    sizeLabel = row.sizeLabel,
                    tooBig = false,
                    installed = installed,
                    downloadingPercent = dlPct,
                    downloadedBytes = dl?.bytes ?: 0L,
                    totalBytes = dl?.total ?: 0L,
                    isDownloading = isDownloading,
                    isExtracting = isExtracting,
                    progressDescription = progressContentDescription(dlPct, isDownloading, isExtracting),
                    errorText = (row.state as? ModelState.Failed)?.reason,
                    detailTarget = DetailTarget(key = key, url = null, hfId = null),
                    action = MarketplaceRowAction.Voice(row),
                ),
            )
        }
    }
}

private val VISION_TAGS = setOf("vlm", "vision-language", "ocr")

private fun chatChipsFor(model: LlmModel, hf: HfCatalogEntry?): List<FeatureChip> =
    if (hf == null) {
        featureChips(vision = model.vision, tools = model.tools)
    } else {
        featureChips(
            vision = model.vision || hf.vision || hf.tags.any { it.lowercase(Locale.ROOT) in VISION_TAGS },
            reasoning = hf.reasoning,
            audioInput = hf.audioInput,
            tools = model.tools || hf.tools,
        )
    }

private fun hfChipsFor(entry: HfCatalogEntry): List<FeatureChip> = featureChips(
    vision = entry.vision || entry.tags.any { it.lowercase(Locale.ROOT) in VISION_TAGS },
    reasoning = entry.reasoning,
    audioInput = entry.audioInput,
    tools = entry.tools,
)

private fun featureChips(
    vision: Boolean = false,
    reasoning: Boolean = false,
    audioInput: Boolean = false,
    tools: Boolean = false,
): List<FeatureChip> = buildList {
    add(FeatureChip.Text)
    if (vision) add(FeatureChip.Vision)
    if (reasoning) add(FeatureChip.Reasoning)
    if (audioInput) add(FeatureChip.Voice)
    if (tools) add(FeatureChip.Tools)
}

/** Allows long model names to wrap after "-", "_" or "." instead of mid-word (display only). */
private fun wrapBreakableName(name: String): String =
    name.replace("-", "-\u200B").replace("_", "_\u200B").replace(".", ".\u200B")

private fun hfRepoIdFromUrl(url: String): String? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.host != "huggingface.co" && uri.host != "www.huggingface.co") return null
    val parts = uri.path.orEmpty().trimStart('/').split('/')
    return if (parts.size >= 3 && parts[2] == "resolve") "${parts[0]}/${parts[1]}" else null
}

private fun urlFileName(url: String): String? {
    val path = runCatching { URI(url).path }.getOrNull() ?: return null
    return path.substringAfterLast('/').takeIf { it.isNotBlank() }
}

private fun hfSourceLine(repoId: String): String {
    val author = repoId.substringBefore('/', missingDelimiterValue = "").trim()
    return if (author.isNotEmpty()) "$author · Hugging Face" else "Hugging Face"
}

private fun urlSourceLine(url: String): String {
    val uri = runCatching { URI(url) }.getOrNull() ?: return "NovaAgent"
    if (uri.host != "huggingface.co") return "NovaAgent"
    val author = uri.path.orEmpty().trimStart('/').substringBefore('/', missingDelimiterValue = "")
    return if (author.isNotEmpty()) "$author · Hugging Face" else "Hugging Face"
}

private fun quantHint(quant: String): String? {
    val upper = quant.uppercase(Locale.ROOT)
    return when {
        upper == "Q4_0" -> "Fastest"
        upper == "Q4_K_M" -> "Balanced"
        upper.startsWith("Q5") || upper.startsWith("Q6") || upper.startsWith("Q8") -> "Best quality"
        else -> null
    }
}

private fun formatCompactCount(count: Long): String = when {
    count >= 1_000_000L -> {
        val v = count / 1_000_000.0
        val s = if (v >= 10.0) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.1f", v)
        "${s.removeSuffix(".0")}M"
    }
    count >= 1_000L -> {
        val v = count / 1_000.0
        val s = if (v >= 10.0) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.1f", v)
        "${s.removeSuffix(".0")}K"
    }
    else -> count.toString()
}

private val DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).withZone(ZoneId.systemDefault())

private fun formatLastUpdated(iso: String): String? {
    if (iso.isBlank()) return null
    val instant = runCatching { Instant.parse(iso) }
        .getOrElse { runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull() }
        ?: return null
    val now = Instant.now()
    val days = Duration.between(instant, now).toDays()
    val hours = Duration.between(instant, now).toHours()
    return when {
        hours < 1 -> "Just now"
        hours < 24 -> "${hours}h ago"
        days == 1L -> "1 day ago"
        days < 30L -> "$days days ago"
        else -> DATE_FORMAT.format(instant)
    }
}

private fun formatProgressText(
    percent: Int?,
    downloadedBytes: Long,
    totalBytes: Long,
    isExtracting: Boolean,
): String {
    if (isExtracting) return "Extracting…"
    val pct = percent ?: if (totalBytes > 0L) (downloadedBytes * 100L / totalBytes).toInt().coerceIn(0, 100) else null
    if (totalBytes >= 1_000_000_000L) {
        val prefix = pct?.let { "$it% · " }.orEmpty()
        return "$prefix${formatGb(downloadedBytes)} / ${formatGb(totalBytes)} GB"
    }
    if (totalBytes > 0L) {
        val prefix = pct?.let { "$it% · " }.orEmpty()
        return "$prefix${formatModelSize(downloadedBytes)} / ${formatModelSize(totalBytes)}"
    }
    return pct?.let { "$it%" } ?: "Downloading…"
}

@Composable
private fun MarketplaceSearchField(value: String, onValueChange: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            GlassIcons.Search,
            contentDescription = null,
            tint = NovaColors.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(
                    text = "Search Hugging Face models…",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = NovaType.bodyMd.copy(color = NovaColors.onSurface),
                cursorBrush = SolidColor(NovaColors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = { onValueChange("") }),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    GlassIcons.Close,
                    contentDescription = "Clear search",
                    tint = NovaColors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }
    }
}
