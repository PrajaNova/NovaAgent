package dev.draco.launcher.ui.models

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
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.home.ModelRow
import dev.draco.launcher.ui.home.ModelRowUi
import dev.draco.launcher.ui.home.PhoneBrainSettings
import dev.draco.launcher.ui.home.VoiceModelRow
import dev.draco.launcher.ui.home.VoiceSettings
import dev.draco.launcher.ui.home.formatGb
import dev.draco.launcher.ui.home.formatModelSize
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelActions
import dev.draco.launcher.voice.models.VoiceModels
import kotlinx.coroutines.launch

enum class ModelsTab { Chat, VoiceAndSearch }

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

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                if (selectedTab == ModelsTab.Chat) {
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
                                style = DracoType.bodySm,
                                color = DracoColors.destructive,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                } else {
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

        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        ) {
            DracoPillButton(
                text = "Add a model",
                onClick = onAddModel,
                style = DracoButtonStyle.Outlined,
                leadingIcon = GlassIcons.Plus,
                horizontalPadding = 24.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    PhoneBrainPromptDialog(phoneBrain)

    confirmDeleteVoice?.let { target ->
        val modelName = target.subtitle.substringBefore(" · ")
        DracoDialog(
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
        DracoTabChip(
            label = "Chat",
            selected = selected == ModelsTab.Chat,
            onClick = { onSelect(ModelsTab.Chat) },
        )
        DracoTabChip(
            label = "Voice and search",
            selected = selected == ModelsTab.VoiceAndSearch,
            onClick = { onSelect(ModelsTab.VoiceAndSearch) },
        )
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
                    style = DracoType.bodyLg,
                    color = DracoColors.onSurface,
                )
                if (detailLine.isNotEmpty()) {
                    Text(
                        text = detailLine,
                        style = DracoType.labelSm.copy(fontFeatureSettings = "tnum"),
                        color = DracoColors.onSurfaceVariant,
                    )
                }
                if (row.row is ModelRow.Error) {
                    Text(
                        text = row.row.message,
                        style = DracoType.labelSm,
                        color = DracoColors.destructive,
                    )
                } else if (row.maybeTooBig) {
                    Text(
                        text = "May not fit this phone",
                        style = DracoType.labelSm,
                        color = DracoColors.destructive,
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
                        style = DracoType.labelLg,
                        color = DracoColors.onSurfaceVariant,
                    )
                }
                is ModelRow.Downloading -> DracoPillButton(
                    text = "Cancel",
                    onClick = onCancel,
                    style = DracoButtonStyle.Outlined,
                )
                ModelRow.NotDownloaded -> DracoPillButton(
                    text = "Download",
                    onClick = onDownload,
                    style = if (row.maybeTooBig) DracoButtonStyle.Tonal else DracoButtonStyle.Primary,
                )
                is ModelRow.Error -> DracoPillButton(
                    text = "Retry",
                    onClick = onDownload,
                    style = DracoButtonStyle.Outlined,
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
                    style = DracoType.bodyLg,
                    color = DracoColors.onSurface,
                )
                Text(
                    text = row.title,
                    style = DracoType.bodySm,
                    color = DracoColors.onSurfaceVariant,
                )
                Text(
                    text = row.sizeLabel,
                    style = DracoType.labelSm.copy(fontFeatureSettings = "tnum"),
                    color = DracoColors.onSurfaceVariant,
                )
                if (row.state is ModelState.Failed) {
                    Text(
                        text = row.state.reason,
                        style = DracoType.labelSm,
                        color = DracoColors.destructive,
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
                        style = DracoType.labelLg,
                        color = DracoColors.onSurfaceVariant,
                    )
                }
                ModelState.Missing -> DracoPillButton(
                    text = "Download",
                    onClick = onAction,
                    style = DracoButtonStyle.Primary,
                )
                is ModelState.Downloading -> DracoPillButton(
                    text = "Cancel",
                    onClick = onAction,
                    style = DracoButtonStyle.Outlined,
                )
                ModelState.Extracting -> Text(
                    text = "Extracting…",
                    style = DracoType.labelLg,
                    color = DracoColors.onSurfaceVariant,
                )
                is ModelState.Failed -> DracoPillButton(
                    text = "Retry",
                    onClick = onAction,
                    style = DracoButtonStyle.Outlined,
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
