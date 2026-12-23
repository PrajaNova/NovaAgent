package com.prajanova.agent.ui.models

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.AddResult
import com.prajanova.agent.core.HfCatalogEntry
import com.prajanova.agent.core.HfCatalogRepository
import com.prajanova.agent.core.HfQuery
import com.prajanova.agent.core.HfSort
import com.prajanova.agent.core.HfTagGroup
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
import com.prajanova.agent.ui.settings.LlmInputField
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelActions
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModels
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal enum class MarketplaceTab { Models, Mcp }

/** Pages loaded in a row without a visible new row before paging waits for "Load more". */
private const val AUTO_PAGES_WITHOUT_ROWS = 3

private enum class StatusFilter(val label: String) {
    All("All"),
    Downloaded("Downloaded"),
    Available("Available"),
}

private data class FeatureChip(val label: String, val icon: ImageVector) {
    companion object {
        val Text = FeatureChip("Text", GlassIcons.Article)
        val Vision = FeatureChip("Vision", GlassIcons.Visibility)
        val Reasoning = FeatureChip("Reasoning", GlassIcons.Psychology)
        val Voice = FeatureChip("Voice", GlassIcons.Mic)
        val Tools = FeatureChip("Tools", GlassIcons.Build)
        fun quantization(label: String) = FeatureChip(label, GlassIcons.Tune)
    }
}

private sealed interface MarketplaceRowAction {
    data class Chat(val row: ModelRowUi) : MarketplaceRowAction
    data class Curated(val entry: MarketplaceEntry) : MarketplaceRowAction
    data class Hf(val entry: HfCatalogEntry) : MarketplaceRowAction
    data class Voice(val row: VoiceModelRow) : MarketplaceRowAction
}

/** The filters that are about this phone, not Hugging Face: they filter the list locally. */
private data class MarketFilters(
    val status: StatusFilter = StatusFilter.All,
    val fitsPhone: Boolean = true,
)

/** What the filter drawer edits: this phone's filters plus the Hugging Face part of the search. */
private data class FilterDraft(
    val local: MarketFilters = MarketFilters(),
    val author: String? = null,
    val pipelineTag: String? = null,
    val tags: List<String> = emptyList(),
)

/** Heading for one group of the Hub's filter list; a group the Hub adds later shows its own name. */
private fun tagGroupTitle(kind: String): String = when (kind) {
    "pipeline_tag" -> "Tasks"
    "library" -> "Libraries"
    "other" -> "Other"
    "license" -> "Licenses"
    "language" -> "Languages"
    "region" -> "Regions"
    "deploy" -> "Deploy"
    "dataset" -> "Datasets"
    "bucket" -> "Buckets"
    else -> kind.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** Tags shown at once in a group; the group's own search box finds the rest. */
private const val TAGS_SHOWN = 40

/** Load button of a downloaded chat model. */
private enum class LoadState { Load, Loading, Loaded }

private data class MarketplaceRowItem(
    val key: String,
    val name: String,
    val description: String,
    val chips: List<FeatureChip>,
    val storageLine: String?,
    val tooBig: Boolean,
    val installed: Boolean,
    val isVoice: Boolean,
    val downloadingPercent: Int?,
    val isDownloading: Boolean,
    val isExtracting: Boolean,
    val errorText: String?,
    val hfId: String? = null,
    val hfSizeMissing: Boolean = false,
    val loadState: LoadState? = null,
    /** "Tested" / "Untested" for Hugging Face rows. */
    val badge: String? = null,
    val gated: Boolean = false,
    /** Gated and no Hugging Face token is set: the button opens the token screen. */
    val needsToken: Boolean = false,
    /** More than one GGUF file: the quant chip opens the file picker. */
    val pickableQuant: Boolean = false,
    val action: MarketplaceRowAction,
)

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
    val tokenSet by hfTokenSet.collectAsState()
    val rows by phoneBrain.rows.collectAsState()
    val slot by phoneBrain.slot.collectAsState()
    val notice by phoneBrain.notice.collectAsState()
    val catalogState by hfCatalog.state.collectAsState()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val voiceCatalog = VoiceModels.all.filter { it.id !in VoiceModels.pack && it.id != VoiceModelId.KWS_EN }
    val voiceStates = voiceCatalog.associate { spec ->
        val state by voiceModels.state(spec.id).collectAsState()
        spec.id to state
    }
    val voiceRows = VoiceSettings.modelRows(voiceCatalog, voiceStates)

    var selectedTab by remember { mutableStateOf(MarketplaceTab.Models) }
    var filterOpen by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf(MarketFilters()) }
    val tagGroups by hfCatalog.tagGroups.collectAsState()
    val loadingIds by phoneBrain.loadingIds.collectAsState()
    val latestCatalog by rememberUpdatedState(catalogState)
    var autoLoadsWithoutRows by remember { mutableStateOf(0) }
    var searchText by remember { mutableStateOf(hfCatalog.state.value.query.text) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var quantPickerFor by remember { mutableStateOf<HfCatalogEntry?>(null) }

    var loadingInfoIds by remember { mutableStateOf(emptySet<String>()) }
    var addingIds by remember { mutableStateOf(emptySet<String>()) }
    var confirmDeleteChat by remember { mutableStateOf<ModelRowUi?>(null) }
    var confirmDeleteVoice by remember { mutableStateOf<VoiceModelRow?>(null) }

    LaunchedEffect(Unit) {
        hfCatalog.ensureLoaded()
        hfCatalog.ensureTags()
    }

    val allItems = remember(
        rows,
        slot,
        loadingIds,
        tokenSet,
        catalogState.query,
        catalogState.entries,
        voiceRows,
        loadingInfoIds,
        totalRamBytes,
    ) {
        buildMarketplaceItems(
            chatRows = rows,
            slot = slot,
            loadingIds = loadingIds,
            query = catalogState.query,
            tokenSet = tokenSet,
            curated = ModelMarketplace.all,
            hfEntries = catalogState.entries,
            voiceRows = voiceRows,
            loadingInfoIds = loadingInfoIds,
            memoryGate = memoryGate,
            totalRamBytes = totalRamBytes,
        )
    }

    val filteredItems = remember(allItems, filters) {
        allItems.filter { item ->
            val statusOk = when (filters.status) {
                StatusFilter.All -> true
                StatusFilter.Downloaded -> item.installed
                StatusFilter.Available -> !item.installed
            }
            val fitsOk = !filters.fitsPhone || item.hfId == null || !item.tooBig
            statusOk && fitsOk
        }
    }

    val currentFiltered by rememberUpdatedState(filteredItems)

    // A new search or filter starts the automatic page count again.
    LaunchedEffect(catalogState.query, filters) { autoLoadsWithoutRows = 0 }

    // Next Hugging Face page near the end of the list. When filters hide whole pages, it stops after
    // AUTO_PAGES_WITHOUT_ROWS pages that added no visible row and shows "Load more" instead of paging all of HF.
    LaunchedEffect(Unit) {
        var lastShown = -1
        snapshotFlow {
            val s = latestCatalog
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val total = listState.layoutInfo.totalItemsCount
            val hfShown = currentFiltered.count { it.hfId != null }
            val ready = s.nextCursor != null && !s.loading && !s.loadingMore && s.error == null
            Triple(ready && lastVisible >= total - 5, hfShown, s.entries.size)
        }.collect { (nearEnd, hfShown, _) ->
            if (hfShown > lastShown) autoLoadsWithoutRows = 0
            lastShown = hfShown
            if (nearEnd && autoLoadsWithoutRows < AUTO_PAGES_WITHOUT_ROWS) {
                autoLoadsWithoutRows++
                hfCatalog.loadMore()
            }
        }
    }

    // Lazily fetch file size & RAM info for visible Hugging Face rows (3 at a time).
    LaunchedEffect(Unit) {
        val failedIds = mutableSetOf<String>()
        val inFlight = mutableSetOf<String>()
        val semaphore = Semaphore(3)
        snapshotFlow {
            val visibleKeys = listState.layoutInfo.visibleItemsInfo
                .mapNotNullTo(HashSet()) { it.key as? String }
            currentFiltered.filter { it.key in visibleKeys && it.hfId != null && it.hfSizeMissing }
        }.collect { visibleUnknown ->
            for (item in visibleUnknown) {
                val id = item.hfId ?: continue
                if (id in failedIds || id in inFlight || id in loadingInfoIds) continue
                inFlight += id
                launch {
                    semaphore.withPermit {
                        loadingInfoIds = loadingInfoIds + id
                        try {
                            val updated = hfCatalog.fetchFileInfo(id)
                            if (updated?.sizeBytes == null) {
                                failedIds += id
                            }
                        } finally {
                            loadingInfoIds = loadingInfoIds - id
                            inFlight -= id
                        }
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        ModelsScaffold {
            ModelsHeader(
                title = "Marketplace",
                onBack = onBack,
                trailing = {
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = { filterOpen = true }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Tune,
                            contentDescription = "Filter models",
                            tint = NovaColors.onSurface,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                },
            )

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                MarketplaceTabs(
                    selected = selectedTab,
                    onSelect = { selectedTab = it },
                )

                if (selectedTab == MarketplaceTab.Models) {
                    MarketplaceSearchField(
                        value = searchText,
                        onValueChange = {
                            searchText = it
                            hfCatalog.search(hfCatalog.state.value.query.copy(text = it))
                        },
                    )
                    Box {
                        Row(
                            Modifier
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = { sortMenuOpen = true })
                                .padding(horizontal = 4.dp, vertical = 4.dp),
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
                                        hfCatalog.search(hfCatalog.state.value.query.copy(sort = sort))
                                    },
                                )
                            }
                        }
                    }
                }

                when (selectedTab) {
                    MarketplaceTab.Models -> {
                        LazyColumn(
                            Modifier.weight(1f).fillMaxWidth(),
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 8.dp),
                        ) {
                            // At the top, so a failed Load or Use is seen however long the list is.
                            notice?.let { message ->
                                item(key = "notice") {
                                    Text(
                                        text = message,
                                        style = NovaType.bodySm,
                                        color = NovaColors.destructive,
                                        modifier = Modifier.padding(bottom = 4.dp),
                                    )
                                }
                            }

                            items(filteredItems, key = { it.key }) { item ->
                                MarketplaceItemCard(
                                    item = item,
                                    busy = item.hfId in addingIds || item.key in addingIds,
                                    onLoad = (item.action as? MarketplaceRowAction.Chat)?.let { chat ->
                                        { phoneBrain.onLoad(chat.row.model.id) }
                                    },
                                    onPickQuant = (item.action as? MarketplaceRowAction.Hf)
                                        ?.takeIf { item.pickableQuant }
                                        ?.let { hf -> { quantPickerFor = hf.entry } },
                                    onAction = {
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
                                                if (item.key in addingIds || item.tooBig) return@MarketplaceItemCard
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
                                                    return@MarketplaceItemCard
                                                }
                                                if (entry.id in addingIds || item.tooBig) return@MarketplaceItemCard
                                                scope.launch {
                                                    addingIds = addingIds + entry.id
                                                    try {
                                                        val resolved = if (entry.sizeBytes == null) {
                                                            loadingInfoIds = loadingInfoIds + entry.id
                                                            try {
                                                                hfCatalog.fetchFileInfo(entry.id) ?: entry
                                                            } finally {
                                                                loadingInfoIds = loadingInfoIds - entry.id
                                                            }
                                                        } else {
                                                            entry
                                                        }
                                                        val isTooBig = resolved.sizeBytes != null &&
                                                            memoryGate.likelyTooBig(resolved.toLlmModel(), resolved.sizeBytes)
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
                                    },
                                )
                            }

                            if (catalogState.error != null && catalogState.entries.isEmpty()) {
                                item(key = "catalog-error") {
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
                                item(key = "catalog-loading") {
                                    Text(
                                        text = "Loading models…",
                                        style = NovaType.bodyMd,
                                        color = NovaColors.onSurfaceVariant,
                                        modifier = Modifier.padding(vertical = 8.dp),
                                    )
                                }
                            } else if (catalogState.error != null) {
                                item(key = "catalog-error-more") {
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
                                item(key = "catalog-loading-more") {
                                    Text(
                                        text = "Loading more…",
                                        style = NovaType.bodyMd,
                                        color = NovaColors.onSurfaceVariant,
                                        modifier = Modifier.padding(vertical = 8.dp),
                                    )
                                }
                            } else if (catalogState.nextCursor != null && autoLoadsWithoutRows >= AUTO_PAGES_WITHOUT_ROWS) {
                                item(key = "catalog-load-more") {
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
                            } else if (filteredItems.isEmpty() && !catalogState.loading && catalogState.nextCursor == null) {
                                item(key = "catalog-empty") {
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

                    MarketplaceTab.Mcp -> {
                        Box(
                            Modifier.weight(1f).fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Coming soon",
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (filterOpen) {
            BackHandler { filterOpen = false }
            val q = catalogState.query
            FilterDrawerSheet(
                initial = FilterDraft(filters, q.author, q.pipelineTag, q.tags),
                groups = tagGroups,
                onDismiss = { filterOpen = false },
                onApply = { d ->
                    filters = d.local
                    filterOpen = false
                    hfCatalog.search(
                        hfCatalog.state.value.query.copy(author = d.author, pipelineTag = d.pipelineTag, tags = d.tags),
                    )
                },
            )
        }
    }

    PhoneBrainPromptDialog(phoneBrain)

    quantPickerFor?.let { entry ->
        val current = catalogState.entries.firstOrNull { it.id == entry.id } ?: entry
        NovaDialog(
            title = "Choose a file",
            message = current.name,
            onDismiss = { quantPickerFor = null },
            confirmText = "Done",
            onConfirm = { quantPickerFor = null },
            body = {
                Column(
                    Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    current.files.forEach { file ->
                        val selected = file == current.fileName
                        Text(
                            text = file,
                            style = NovaType.bodyMd,
                            color = if (selected) NovaColors.accent else NovaColors.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) NovaColors.surfaceContainerHigh else Color.Transparent)
                                .selectable(selected = selected, role = Role.RadioButton, onClick = {
                                    hfCatalog.chooseFile(current.id, file)
                                })
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            },
        )
    }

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
private fun MarketplaceTabs(
    selected: MarketplaceTab,
    onSelect: (MarketplaceTab) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            NovaTabChip(
                label = "Models",
                selected = selected == MarketplaceTab.Models,
                onClick = { onSelect(MarketplaceTab.Models) },
            )
        }
        Box(Modifier.weight(1f)) {
            NovaTabChip(
                label = "MCP",
                selected = selected == MarketplaceTab.Mcp,
                onClick = { onSelect(MarketplaceTab.Mcp) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MarketplaceItemCard(
    item: MarketplaceRowItem,
    busy: Boolean,
    onAction: () -> Unit,
    onLoad: (() -> Unit)? = null,
    onPickQuant: (() -> Unit)? = null,
) {
    val cardBg = if (item.tooBig && !item.installed && !item.isDownloading) {
        NovaColors.surfaceContainerLow
    } else {
        NovaColors.surfaceContainer
    }
    val titleColor = if (item.tooBig && !item.installed && !item.isDownloading) {
        NovaColors.onSurfaceVariant
    } else {
        NovaColors.onSurface
    }
    val chipBg = if (item.tooBig && !item.installed && !item.isDownloading) {
        NovaColors.surfaceContainer
    } else {
        NovaColors.surfaceContainerHigh
    }
    val chipFg = if (item.tooBig && !item.installed && !item.isDownloading) {
        NovaColors.onSurfaceVariant
    } else {
        NovaColors.onSurface
    }
    val chipIconTint = if (item.tooBig && !item.installed && !item.isDownloading) {
        NovaColors.onSurfaceVariant
    } else {
        NovaColors.accent
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(cardBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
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
                    text = item.name,
                    style = NovaType.bodyLg,
                    color = titleColor,
                )
                if (item.badge != null || item.gated) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item.badge?.let { badge ->
                            MarketplaceBadge(text = badge, highlighted = badge == "Tested")
                        }
                        if (item.gated) MarketplaceBadge(text = "Gated", highlighted = false)
                    }
                }
                Text(
                    text = item.description,
                    style = NovaType.bodySm,
                    color = NovaColors.onSurfaceVariant,
                )
            }
            if (item.installed) {
                Spacer(Modifier.width(12.dp))
                Row(
                    Modifier.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        GlassIcons.CheckCircle,
                        contentDescription = null,
                        tint = NovaColors.accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Installed",
                        style = NovaType.labelSm,
                        color = NovaColors.accent,
                    )
                }
            }
        }

        if (item.chips.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item.chips.forEach { chip ->
                    val picker = onPickQuant?.takeIf { chip.icon == GlassIcons.Tune }
                    Row(
                        Modifier
                            .clip(CircleShape)
                            .background(chipBg)
                            .then(
                                if (picker != null) {
                                    Modifier.clickable(role = Role.Button, onClickLabel = "Choose file", onClick = picker)
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            chip.icon,
                            contentDescription = null,
                            tint = chipIconTint,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = chip.label,
                            style = NovaType.labelSm,
                            color = chipFg,
                        )
                        if (picker != null) {
                            Icon(
                                GlassIcons.ExpandMore,
                                contentDescription = null,
                                tint = chipIconTint,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (item.storageLine != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            GlassIcons.HardDrive,
                            contentDescription = null,
                            tint = NovaColors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = item.storageLine,
                            style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                            color = NovaColors.onSurfaceVariant,
                        )
                    }
                }
                if (item.errorText != null) {
                    Text(
                        text = if (item.errorText.startsWith("HTTP 401") || item.errorText.startsWith("HTTP 403")) {
                            "No access: accept the model's terms on huggingface.co"
                        } else {
                            item.errorText
                        },
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
                } else if (item.tooBig && !item.installed && !item.isDownloading) {
                    Text(
                        text = "Too large for device storage & RAM",
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            when {
                item.installed -> Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (item.loadState != null && onLoad != null) {
                        NovaPillButton(
                            text = when (item.loadState) {
                                LoadState.Load -> "Load"
                                LoadState.Loading -> "Loading…"
                                LoadState.Loaded -> "Loaded"
                            },
                            onClick = onLoad,
                            enabled = item.loadState == LoadState.Load,
                            style = NovaButtonStyle.Primary,
                        )
                    }
                    NovaPillButton(
                        text = "Delete",
                        onClick = onAction,
                        style = NovaButtonStyle.DestructiveInCard,
                        leadingIcon = GlassIcons.Delete,
                    )
                }
                item.isExtracting -> Text(
                    text = "Extracting…",
                    style = NovaType.labelLg,
                    color = NovaColors.onSurfaceVariant,
                )
                item.isDownloading -> NovaPillButton(
                    text = "Cancel",
                    onClick = onAction,
                    style = NovaButtonStyle.Outlined,
                )
                item.errorText != null -> NovaPillButton(
                    text = "Retry",
                    onClick = onAction,
                    style = NovaButtonStyle.Outlined,
                )
                item.tooBig -> DisabledTooBigDownloadButton()
                item.needsToken -> NovaPillButton(
                    text = "Add HF token",
                    onClick = onAction,
                    style = NovaButtonStyle.Outlined,
                    leadingIcon = GlassIcons.Key,
                )
                else -> NovaPillButton(
                    text = if (busy) "Adding…" else "Download",
                    onClick = onAction,
                    enabled = !busy,
                    style = NovaButtonStyle.Primary,
                    leadingIcon = GlassIcons.Download,
                )
            }
        }

        if (item.isDownloading || item.isExtracting) {
            ModelDownloadProgress(percent = if (item.isExtracting) 100 else item.downloadingPercent)
        }
    }
}

@Composable
private fun DisabledTooBigDownloadButton() {
    Row(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainerHigh)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            GlassIcons.Block,
            contentDescription = null,
            tint = NovaColors.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "Download",
            style = NovaType.labelLg,
            color = NovaColors.onSurfaceVariant,
        )
    }
}

@Composable
private fun FilterDrawerSheet(
    initial: FilterDraft,
    groups: List<HfTagGroup>,
    onDismiss: () -> Unit,
    onApply: (FilterDraft) -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(NovaColors.surface.copy(alpha = 0.75f))
                .clickable(role = Role.Button, onClick = onDismiss),
        )
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(0.85f)
                .widthIn(max = 304.dp)
                .clip(RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp))
                .background(NovaColors.surfaceContainer)
                .systemBarsPadding()
                .padding(24.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Filter",
                        style = NovaType.titleLg,
                        color = NovaColors.onSurface,
                    )
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Close,
                            contentDescription = "Close filters",
                            tint = NovaColors.onSurface,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                FilterGroup(
                    title = "Fits my phone",
                    options = listOf(true, false),
                    selected = draft.local.fitsPhone,
                    label = { if (it) "Only models that fit" else "Show all" },
                    icon = { null },
                    onSelect = { draft = draft.copy(local = draft.local.copy(fitsPhone = it)) },
                )

                FilterGroup(
                    title = "Status",
                    options = StatusFilter.entries,
                    selected = draft.local.status,
                    label = { it.label },
                    icon = { null },
                    onSelect = { draft = draft.copy(local = draft.local.copy(status = it)) },
                )

                LlmInputField(
                    label = "Author",
                    helper = "A Hugging Face user or organisation.",
                    value = draft.author.orEmpty(),
                    placeholder = "e.g. unsloth",
                    keyboardType = KeyboardType.Text,
                    onValueChange = { draft = draft.copy(author = it.ifBlank { null }) },
                )

                if (groups.isEmpty()) {
                    Text(
                        text = "Loading Hugging Face filters…",
                        style = NovaType.labelSm,
                        color = NovaColors.onSurfaceVariant,
                    )
                }
                groups.forEach { group ->
                    val single = group.kind == "pipeline_tag"
                    val selected = if (single) listOfNotNull(draft.pipelineTag) else draft.tags
                    HfTagSection(
                        group = group,
                        selected = selected,
                        onToggle = { id ->
                            draft = if (single) {
                                draft.copy(pipelineTag = if (draft.pipelineTag == id) null else id)
                            } else {
                                draft.copy(tags = if (id in draft.tags) draft.tags - id else draft.tags + id)
                            }
                        },
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NovaPillButton(
                    text = "Reset",
                    onClick = { draft = FilterDraft() },
                    style = NovaButtonStyle.Outlined,
                    modifier = Modifier.weight(1f),
                )
                NovaPillButton(
                    text = "Apply",
                    onClick = { onApply(draft) },
                    style = NovaButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** One group of the Hub's filter list: tap the heading to open it; big groups get their own search box. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HfTagSection(
    group: HfTagGroup,
    selected: List<String>,
    onToggle: (String) -> Unit,
) {
    var open by remember(group.kind) { mutableStateOf(false) }
    var find by remember(group.kind) { mutableStateOf("") }
    val chosen = selected.count { id -> group.tags.any { it.id == id } }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clickable(role = Role.Button, onClick = { open = !open }),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = tagGroupTitle(group.kind) + if (chosen > 0) " ($chosen)" else "",
                style = NovaType.labelLg,
                color = if (chosen > 0) NovaColors.accent else NovaColors.onSurfaceVariant,
            )
            Icon(
                if (open) GlassIcons.ExpandLess else GlassIcons.ExpandMore,
                contentDescription = if (open) "Close ${tagGroupTitle(group.kind)}" else "Open ${tagGroupTitle(group.kind)}",
                tint = NovaColors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        if (!open) return@Column
        if (group.tags.size > TAGS_SHOWN) {
            LlmInputField(
                label = "Find",
                helper = "${group.tags.size} on Hugging Face",
                value = find,
                placeholder = "Type to find",
                keyboardType = KeyboardType.Text,
                onValueChange = { find = it },
            )
        }
        val needle = find.trim()
        val shown = group.tags
            .filter { needle.isEmpty() || it.label.contains(needle, true) || it.id.contains(needle, true) }
            .sortedByDescending { it.id in selected }
            .take(TAGS_SHOWN)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            shown.forEach { tag ->
                val on = tag.id in selected
                Text(
                    text = tag.label,
                    style = NovaType.labelSm,
                    color = if (on) NovaColors.onPrimary else NovaColors.onSurface,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (on) NovaColors.accent else NovaColors.surfaceContainerHigh)
                        .selectable(selected = on, role = Role.Checkbox, onClick = { onToggle(tag.id) })
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun <T> FilterGroup(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    icon: (T) -> ImageVector?,
    onSelect: (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = NovaType.labelLg,
            color = NovaColors.onSurfaceVariant,
        )
        Column(Modifier.selectableGroup()) {
            options.forEachIndexed { idx, option ->
                val isSelected = option == selected
                val leadingIcon = icon(option)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { onSelect(option) },
                        ),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (leadingIcon != null) {
                            Icon(
                                leadingIcon,
                                contentDescription = null,
                                tint = NovaColors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = label(option),
                            style = NovaType.bodyMd,
                            color = NovaColors.onSurface,
                        )
                    }
                    Icon(
                        imageVector = if (isSelected) GlassIcons.RadioButtonChecked else GlassIcons.RadioButtonUnchecked,
                        contentDescription = null,
                        tint = if (isSelected) NovaColors.accent else NovaColors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (idx < options.lastIndex) {
                    NovaDivider()
                }
            }
        }
    }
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
    loadingInfoIds: Set<String>,
    memoryGate: MemoryGate,
    totalRamBytes: Long,
): List<MarketplaceRowItem> {
    val curatedByUrl = curated.associateBy { it.model.url }
    val hfByUrl = hfEntries.associateBy { it.downloadUrl }
    val seenUrls = HashSet<String>()

    // A search (text, sort or filters) shows Hugging Face results in place of the curated and voice rows.
    val searching = !query.isDefault
    val text = query.text.trim()

    return buildList {
        // 1. Chat models the user has (built-ins + registry rows).
        val hfUrls = hfEntries.mapTo(HashSet()) { it.downloadUrl }
        for (row in chatRows) {
            // Own models (with their Load button) always show, except when typed text matches neither their name nor
            // a result. Sort and Hugging Face filters can't be checked against a model on the phone, so they never hide it.
            if (text.isNotEmpty() && row.model.url !in hfUrls && !row.model.name.contains(text, ignoreCase = true)) {
                continue
            }
            seenUrls += row.model.url
            val matchedHf = hfByUrl[row.model.url]
            val matchedCurated = curatedByUrl[row.model.url]
            val description = row.model.summary
                ?: matchedCurated?.summary
                ?: matchedHf?.let(::buildHfDescription)
                ?: "On-device language model."
            val effectiveModel = if (matchedCurated != null) {
                row.model.copy(
                    vision = row.model.vision || matchedCurated.model.vision,
                    tools = row.model.tools || matchedCurated.model.tools,
                )
            } else {
                row.model
            }
            val chips = chatChipsFor(effectiveModel, matchedHf)
            val sizeBytes = row.model.sizeBytes
            val ramGb = row.model.minTotalRamGb
            val storageLine = when {
                sizeBytes != null && row.maybeTooBig && ramGb != null ->
                    "${formatModelSize(sizeBytes)} · Needs $ramGb GB RAM"
                sizeBytes != null && row.maybeTooBig && row.memoryNeedBytes != null ->
                    "${formatModelSize(sizeBytes)} · Needs ${formatGb(row.memoryNeedBytes)} GB RAM"
                sizeBytes != null -> "${formatModelSize(sizeBytes)} storage"
                else -> null
            }
            add(
                MarketplaceRowItem(
                    key = "chat:${row.model.id}",
                    name = row.model.name,
                    description = description,
                    chips = chips,
                    storageLine = storageLine,
                    tooBig = row.maybeTooBig,
                    installed = row.row == ModelRow.Ready,
                    isVoice = false,
                    downloadingPercent = (row.row as? ModelRow.Downloading)?.percent,
                    isDownloading = row.row is ModelRow.Downloading,
                    isExtracting = false,
                    errorText = (row.row as? ModelRow.Error)?.message,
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
                    action = MarketplaceRowAction.Chat(row),
                ),
            )
        }

        // 2. Curated ModelMarketplace.all entries not already added.
        for (entry in curated) {
            if (searching) break
            if (!seenUrls.add(entry.model.url)) continue
            val matchedHf = hfByUrl[entry.model.url]
            val sizeBytes = entry.model.sizeBytes
            val tooBig = sizeBytes != null && memoryGate.likelyTooBig(entry.model, sizeBytes)
            val ramGb = entry.model.minTotalRamGb
            val storageLine = when {
                sizeBytes != null && tooBig && ramGb != null ->
                    "${formatModelSize(sizeBytes)} · Needs $ramGb GB RAM"
                sizeBytes != null -> "${formatModelSize(sizeBytes)} storage"
                else -> null
            }
            add(
                MarketplaceRowItem(
                    key = "curated:${entry.model.id}",
                    name = entry.model.name,
                    description = entry.summary,
                    chips = chatChipsFor(entry.model, matchedHf),
                    storageLine = storageLine,
                    tooBig = tooBig,
                    installed = false,
                    isVoice = false,
                    downloadingPercent = null,
                    isDownloading = false,
                    isExtracting = false,
                    errorText = null,
                    action = MarketplaceRowAction.Curated(entry),
                ),
            )
        }

        // 3. Hugging Face GGUF catalog, minus already shown, minus needsSignIn.
        for (entry in hfEntries) {
            if (!seenUrls.add(entry.downloadUrl)) continue
            val sizeBytes = entry.sizeBytes
            val model = entry.toLlmModel()
            val needBytes = sizeBytes?.let { memoryGate.need(model, it) }
            val tooBig = sizeBytes != null && totalRamBytes > 0L && memoryGate.likelyTooBig(model, sizeBytes)
            val ramGb = model.minTotalRamGb
            val loadingInfo = entry.id in loadingInfoIds
            val storageLine = when {
                loadingInfo -> "Checking size…"
                sizeBytes != null && tooBig && ramGb != null ->
                    "${formatModelSize(sizeBytes)} · Needs $ramGb GB RAM"
                sizeBytes != null && tooBig && needBytes != null ->
                    "${formatModelSize(sizeBytes)} · Needs ${formatGb(needBytes)} GB RAM"
                sizeBytes != null -> "${formatModelSize(sizeBytes)} storage"
                else -> null
            }
            add(
                MarketplaceRowItem(
                    key = "hf:${entry.id}",
                    name = entry.name,
                    description = buildHfDescription(entry),
                    chips = hfChipsFor(entry),
                    storageLine = storageLine,
                    tooBig = tooBig,
                    installed = false,
                    isVoice = false,
                    downloadingPercent = null,
                    isDownloading = false,
                    isExtracting = false,
                    errorText = null,
                    hfId = entry.id,
                    hfSizeMissing = sizeBytes == null,
                    badge = if (entry.tested) "Tested" else "Untested",
                    gated = entry.needsSignIn,
                    needsToken = entry.needsSignIn && !tokenSet,
                    pickableQuant = entry.files.size > 1,
                    action = MarketplaceRowAction.Hf(entry),
                ),
            )
        }

        // 4. Optional non-voice helper models; voice pack is managed in Voice settings.
        for (row in voiceRows) {
            if (searching) break
            val modelName = row.subtitle.substringBefore(" · ")
            val dlPct = VoiceSettings.progressFor(row.state)?.let { (it * 100).toInt().coerceIn(0, 100) }
            add(
                MarketplaceRowItem(
                    key = "voice:${row.id.name}",
                    name = modelName,
                    description = row.title,
                    chips = listOf(FeatureChip.Text),
                    storageLine = "${row.sizeLabel} storage",
                    tooBig = false,
                    installed = row.state is ModelState.Ready,
                    isVoice = false,
                    downloadingPercent = dlPct,
                    isDownloading = row.state is ModelState.Downloading,
                    isExtracting = row.state is ModelState.Extracting,
                    errorText = (row.state as? ModelState.Failed)?.reason,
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
            quantization = hf.quantization,
        )
    }

private fun hfChipsFor(entry: HfCatalogEntry): List<FeatureChip> = featureChips(
    vision = entry.vision || entry.tags.any { it.lowercase(Locale.ROOT) in VISION_TAGS },
    reasoning = entry.reasoning,
    audioInput = entry.audioInput,
    tools = entry.tools,
    quantization = entry.quantization,
)

private fun featureChips(
    vision: Boolean = false,
    reasoning: Boolean = false,
    audioInput: Boolean = false,
    tools: Boolean = false,
    quantization: String? = null,
): List<FeatureChip> = buildList {
    add(FeatureChip.Text)
    if (vision) add(FeatureChip.Vision)
    if (reasoning) add(FeatureChip.Reasoning)
    if (audioInput) add(FeatureChip.Voice)
    if (tools) add(FeatureChip.Tools)
    quantization?.let { add(FeatureChip.quantization(it)) }
}

private fun buildHfDescription(entry: HfCatalogEntry): String {
    val parts = buildList {
        if (entry.vision) add("Vision")
        if (entry.audioInput) add("audio")
        if (entry.reasoning) add("reasoning")
        if (entry.tools) add("tools")
        entry.contextWindow?.let { add("$it-token context") }
    }
    return if (parts.isEmpty()) "On-device language model" else parts.joinToString(" · ")
}

@Composable
private fun MarketplaceBadge(text: String, highlighted: Boolean) {
    Text(
        text = text,
        style = NovaType.labelSm,
        color = if (highlighted) NovaColors.accent else NovaColors.onSurfaceVariant,
        modifier = Modifier
            .clip(CircleShape)
            .background(NovaColors.surfaceContainerHigh)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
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
