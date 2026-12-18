package com.prajanova.agent.ui.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.core.MarketplaceEntry
import com.prajanova.agent.core.ModelMarketplace
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.ModelRowUi
import com.prajanova.agent.core.PhoneBrainSettings
import com.prajanova.agent.ui.chat.VoiceModelRow
import com.prajanova.agent.ui.chat.VoiceSettings
import com.prajanova.agent.core.formatGb
import com.prajanova.agent.core.formatModelSize
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelActions
import com.prajanova.agent.voice.models.VoiceModels
import kotlinx.coroutines.launch

enum class ModelsTab { Chat, Marketplace, VoiceAndSearch }

@Composable
internal fun ModelsScreen(
    selectedTab: ModelsTab,
    onSelectTab: (ModelsTab) -> Unit,
    phoneBrain: PhoneBrainSettings,
    voiceModels: VoiceModelActions,
    onBack: () -> Unit,
    onModelClick: (String) -> Unit,
    onAddModel: () -> Unit,
) {
    val rows by phoneBrain.rows.collectAsState()
    val notice by phoneBrain.notice.collectAsState()
    val scope = rememberCoroutineScope()
    val catalog = VoiceModels.all
    val voiceStates = catalog.associate { spec ->
        val state by voiceModels.state(spec.id).collectAsState()
        spec.id to state
    }
    val voiceRows = VoiceSettings.modelRows(catalog, voiceStates)
    var confirmDeleteVoice by remember { mutableStateOf<VoiceModelRow?>(null) }

    ModelsScaffold {
        ModelsHeader(title = "Models", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ModelsTabs(
                selected = selectedTab,
                onSelect = onSelectTab,
            )

            val addedUrls = remember(rows) { rows.mapTo(mutableSetOf()) { it.model.url } }

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                when (selectedTab) {
                    ModelsTab.Chat -> {
                        items(rows, key = { it.model.id }) { row ->
                            ChatModelRow(
                                row = row,
                                onClick = { onModelClick(row.model.id) },
                                onDownload = { phoneBrain.onDownload(row.model.id) },
                                onCancel = { phoneBrain.onCancel(row.model.id) },
                            )
                        }
                        notice?.let { message ->
                            item(key = "notice") {
                                Text(
                                    text = message,
                                    style = NovaType.bodySm,
                                    color = NovaColors.destructive,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                    ModelsTab.Marketplace -> {
                        items(ModelMarketplace.all, key = { it.model.id }) { entry ->
                            MarketplaceModelRow(
                                entry = entry,
                                added = entry.model.url in addedUrls,
                                onAdd = {
                                    scope.launch {
                                        phoneBrain.onAdd(
                                            url = entry.model.url,
                                            name = entry.model.name,
                                            token = null,
                                            minRamGb = entry.model.minTotalRamGb,
                                            sizeBytes = entry.model.sizeBytes,
                                            sha256 = entry.model.sha256,
                                            maxContextTokens = entry.model.maxContextTokens,
                                        )
                                    }
                                },
                            )
                        }
                    }
                    ModelsTab.VoiceAndSearch -> {
                        items(voiceRows, key = { it.id.name }) { row ->
                            VoiceAndSearchModelRow(
                                row = row,
                                onClick = if (row.state is ModelState.Ready) {
                                    { confirmDeleteVoice = row }
                                } else {
                                    null
                                },
                                onAction = {
                                    scope.launch {
                                        VoiceSettings.triggerModelAction(voiceModels, row.id, row.state)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        ) {
            NovaPillButton(
                text = "Add a model",
                onClick = onAddModel,
                style = NovaButtonStyle.Outlined,
                leadingIcon = GlassIcons.Plus,
                horizontalPadding = 24.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    PhoneBrainPromptDialog(phoneBrain)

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
private fun ModelsTabs(
    selected: ModelsTab,
    onSelect: (ModelsTab) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NovaTabChip(
            label = "Chat",
            selected = selected == ModelsTab.Chat,
            onClick = { onSelect(ModelsTab.Chat) },
        )
        NovaTabChip(
            label = "Marketplace",
            selected = selected == ModelsTab.Marketplace,
            onClick = { onSelect(ModelsTab.Marketplace) },
        )
        NovaTabChip(
            label = "Voice and search",
            selected = selected == ModelsTab.VoiceAndSearch,
            onClick = { onSelect(ModelsTab.VoiceAndSearch) },
        )
    }
}

@Composable
private fun MarketplaceModelRow(
    entry: MarketplaceEntry,
    added: Boolean,
    onAdd: () -> Unit,
) {
    val model = entry.model
    val sizeText = model.sizeBytes?.let(::formatModelSize)
    val memoryText = model.minTotalRamGb?.let { "Needs $it GB RAM" }
    val detailLine = listOfNotNull(sizeText, memoryText).joinToString(" · ")

    ModelRowCard(onClick = null) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = model.name,
                    style = NovaType.bodyLg,
                    color = NovaColors.onSurface,
                )
                if (detailLine.isNotEmpty()) {
                    Text(
                        text = detailLine,
                        style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                        color = NovaColors.onSurfaceVariant,
                    )
                }
                Text(
                    text = entry.summary,
                    style = NovaType.bodySm,
                    color = NovaColors.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(16.dp))
            if (added) {
                Text(
                    text = "Added",
                    style = NovaType.labelLg,
                    color = NovaColors.onSurfaceVariant,
                )
            } else {
                NovaPillButton(
                    text = "Add",
                    onClick = onAdd,
                    style = NovaButtonStyle.Primary,
                )
            }
        }
    }
}

@Composable
private fun ChatModelRow(
    row: ModelRowUi,
    onClick: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
) {
    val model = row.model
    val sizeText = model.sizeBytes?.let(::formatModelSize)
    val memoryText = model.minTotalRamGb?.let { "Needs $it GB RAM" }
        ?: row.memoryNeedBytes?.let { "Needs about ${formatGb(it)} GB free" }
    val detailLine = listOfNotNull(sizeText, memoryText).joinToString(" · ")

    ModelRowCard(onClick = onClick) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = model.name,
                    style = NovaType.bodyLg,
                    color = NovaColors.onSurface,
                )
                if (detailLine.isNotEmpty()) {
                    Text(
                        text = detailLine,
                        style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                        color = NovaColors.onSurfaceVariant,
                    )
                }
                if (row.row is ModelRow.Error) {
                    Text(
                        text = row.row.message,
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
                } else if (row.maybeTooBig) {
                    Text(
                        text = "May not fit this phone",
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
                }
            }
            Spacer(Modifier.width(16.dp))
            when (row.row) {
                ModelRow.Ready -> if (row.active) {
                    ModelInUseBadge()
                } else {
                    Text(
                        text = "Downloaded",
                        style = NovaType.labelLg,
                        color = NovaColors.onSurfaceVariant,
                    )
                }
                is ModelRow.Downloading -> NovaPillButton(
                    text = "Cancel",
                    onClick = onCancel,
                    style = NovaButtonStyle.Outlined,
                )
                ModelRow.NotDownloaded -> NovaPillButton(
                    text = "Download",
                    onClick = onDownload,
                    style = if (row.maybeTooBig) NovaButtonStyle.Tonal else NovaButtonStyle.Primary,
                )
                is ModelRow.Error -> NovaPillButton(
                    text = "Retry",
                    onClick = onDownload,
                    style = NovaButtonStyle.Outlined,
                )
            }
        }
        if (row.row is ModelRow.Downloading) {
            ModelDownloadProgress(percent = row.row.percent)
        }
    }
}

@Composable
private fun VoiceAndSearchModelRow(
    row: VoiceModelRow,
    onClick: (() -> Unit)?,
    onAction: () -> Unit,
) {
    val modelName = row.subtitle.substringBefore(" · ")
    ModelRowCard(onClick = onClick) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = modelName,
                    style = NovaType.bodyLg,
                    color = NovaColors.onSurface,
                )
                Text(
                    text = row.title,
                    style = NovaType.bodySm,
                    color = NovaColors.onSurfaceVariant,
                )
                Text(
                    text = row.sizeLabel,
                    style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                    color = NovaColors.onSurfaceVariant,
                )
                if (row.state is ModelState.Failed) {
                    Text(
                        text = row.state.reason,
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
                }
            }
            Spacer(Modifier.width(16.dp))
            when (row.state) {
                is ModelState.Ready -> if (row.isDefault) {
                    ModelInUseBadge()
                } else {
                    Text(
                        text = "Downloaded",
                        style = NovaType.labelLg,
                        color = NovaColors.onSurfaceVariant,
                    )
                }
                ModelState.Missing -> NovaPillButton(
                    text = "Download",
                    onClick = onAction,
                    style = NovaButtonStyle.Primary,
                )
                is ModelState.Downloading -> NovaPillButton(
                    text = "Cancel",
                    onClick = onAction,
                    style = NovaButtonStyle.Outlined,
                )
                ModelState.Extracting -> Text(
                    text = "Extracting…",
                    style = NovaType.labelLg,
                    color = NovaColors.onSurfaceVariant,
                )
                is ModelState.Failed -> NovaPillButton(
                    text = "Retry",
                    onClick = onAction,
                    style = NovaButtonStyle.Outlined,
                )
            }
        }
        if (row.state is ModelState.Downloading) {
            val pct = VoiceSettings.progressFor(row.state)?.let { (it * 100).toInt().coerceIn(0, 100) }
            ModelDownloadProgress(percent = pct)
        } else if (row.state is ModelState.Extracting) {
            ModelDownloadProgress(percent = 100)
        }
    }
}
