package com.prajanova.agent.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prajanova.agent.R
import com.prajanova.agent.core.BuiltInModels
import com.prajanova.agent.core.LlmModel
import com.prajanova.agent.core.downloadBytes
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.ModelRowUi
import com.prajanova.agent.core.PhoneBrainSettings
import com.prajanova.agent.core.formatModelSize
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.ModelDownloadProgress
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaPillButton
import com.prajanova.agent.ui.models.PhoneBrainPromptDialog
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

@Composable
internal fun OnboardingScreen(
    phoneBrain: PhoneBrainSettings,
    onFinish: () -> Unit,
) {
    var step by rememberSaveable { mutableIntStateOf(1) }
    var selectedModelId by rememberSaveable { mutableStateOf<String?>(null) }

    BackHandler(enabled = step == 2) {
        step = 1
    }

    ModelsScaffold {
        if (step == 1) {
            OnboardingWelcomeStep(
                onGetStarted = { step = 2 },
                modifier = Modifier.weight(1f),
            )
        } else {
            val allRows by phoneBrain.rows.collectAsState()
            val builtInRows = remember(allRows) { allRows.filter { it.model.builtIn } }
            val recommendedId = remember(builtInRows) {
                builtInRows.firstOrNull { !it.maybeTooBig }?.model?.id
                    ?: builtInRows.minByOrNull { it.model.downloadBytes ?: Long.MAX_VALUE }?.model?.id
            }

            LaunchedEffect(recommendedId, builtInRows) {
                if (selectedModelId == null || builtInRows.none { it.model.id == selectedModelId }) {
                    if (recommendedId != null) selectedModelId = recommendedId
                }
            }

            val selectedRow = builtInRows.firstOrNull { it.model.id == selectedModelId }
                ?: builtInRows.firstOrNull { it.model.id == recommendedId }

            ModelsHeader(title = "", onBack = { step = 1 })

            OnboardingModelStep(
                rows = builtInRows,
                recommendedId = recommendedId,
                selectedId = selectedRow?.model?.id,
                onSelect = { selectedModelId = it },
                selectedRow = selectedRow,
                onUseAndDownload = { id ->
                    phoneBrain.onUse(id)
                    phoneBrain.onDownload(id)
                },
                onUseAndFinish = { id ->
                    phoneBrain.onUse(id)
                    onFinish()
                },
                onChooseLater = onFinish,
                modifier = Modifier.weight(1f),
            )
        }
    }

    PhoneBrainPromptDialog(phoneBrain)
}

@Composable
private fun OnboardingWelcomeStep(
    onGetStarted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterVertically),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                Image(
                    painter = painterResource(R.drawable.nova_logo),
                    contentDescription = "NovaAgent emblem",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CardCornerShape),
                )
                StepDots(step = 1)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Meet NovaAgent",
                        style = NovaType.headlineLg,
                        color = NovaColors.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "Your private, on-device AI assistant.",
                        style = NovaType.bodyMd,
                        color = NovaColors.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                FeatureRow(GlassIcons.ChatBubble, "Ask anything, even offline")
                FeatureRow(GlassIcons.EditNote, "Make notes, reminders and plans")
                FeatureRow(GlassIcons.Spark, "Run scheduled and phone tasks")
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            NovaPillButton(
                text = "Get started",
                onClick = onGetStarted,
                style = NovaButtonStyle.Primary,
                horizontalPadding = 24.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "Chats run and stay on this phone. Web searches use the internet.",
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun OnboardingModelStep(
    rows: List<ModelRowUi>,
    recommendedId: String?,
    selectedId: String?,
    onSelect: (String) -> Unit,
    selectedRow: ModelRowUi?,
    onUseAndDownload: (String) -> Unit,
    onUseAndFinish: (String) -> Unit,
    onChooseLater: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StepDots(step = 2)
                Text(
                    text = "Choose your first model",
                    style = NovaType.headlineLg,
                    color = NovaColors.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = "Download a model to run NovaAgent on your phone.",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
                )
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .semantics { contentDescription = "Starter models" },
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                rows.forEach { rowUi ->
                    StarterModelCard(
                        rowUi = rowUi,
                        selected = rowUi.model.id == selectedId,
                        recommended = rowUi.model.id == recommendedId,
                        onSelect = { onSelect(rowUi.model.id) },
                    )
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (selectedRow != null) {
                val id = selectedRow.model.id
                val (primaryLabel, primaryAction) = when (selectedRow.row) {
                    ModelRow.NotDownloaded -> "Download" to { onUseAndDownload(id) }
                    is ModelRow.Error -> "Try again" to { onUseAndDownload(id) }
                    is ModelRow.Downloading -> "Continue" to { onUseAndFinish(id) }
                    ModelRow.Ready -> "Start chatting" to { onUseAndFinish(id) }
                }
                NovaPillButton(
                    text = primaryLabel,
                    onClick = primaryAction,
                    style = NovaButtonStyle.Primary,
                    horizontalPadding = 24.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (selectedRow.row is ModelRow.NotDownloaded || selectedRow.row is ModelRow.Error) {
                    NovaPillButton(
                        text = "Choose later",
                        onClick = onChooseLater,
                        style = NovaButtonStyle.Outlined,
                        horizontalPadding = 24.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun StepDots(step: Int) {
    Row(
        Modifier.semantics { contentDescription = "Step $step of 2" },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 1..2) {
            val active = i == step
            Box(
                Modifier
                    .width(if (active) 24.dp else 6.dp)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(if (active) NovaColors.accent else NovaColors.surfaceContainerHigh),
            )
        }
    }
}

@Composable
private fun FeatureRow(icon: ImageVector, text: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CardCornerShape)
                .background(NovaColors.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = NovaColors.accent,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = text,
            style = NovaType.bodyLg,
            color = NovaColors.onSurface,
        )
    }
}

@Composable
private fun StarterModelCard(
    rowUi: ModelRowUi,
    selected: Boolean,
    recommended: Boolean,
    onSelect: () -> Unit,
) {
    val bg = if (selected) NovaColors.surfaceContainerHigh else NovaColors.surfaceContainer
    val borderMod = if (selected) Modifier.border(1.dp, NovaColors.accent, CardCornerShape) else Modifier
    val sizeText = rowUi.model.downloadBytes?.let(::formatModelSize)

    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(bg)
            .then(borderMod)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = rowUi.model.name,
                style = NovaType.titleMd,
                color = NovaColors.onSurface,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            if (recommended) {
                Box(
                    Modifier
                        .clip(CircleShape)
                        .background(NovaColors.primary)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "Recommended",
                        style = NovaType.labelSm,
                        color = NovaColors.onPrimary,
                    )
                }
            }
        }

        val description = starterDescription(rowUi.model)
        if (description.isNotEmpty()) {
            Text(
                text = description,
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
            )
        }

        if (sizeText != null) {
            Text(
                text = sizeText,
                style = NovaType.labelLg.copy(fontFeatureSettings = "tnum"),
                color = if (selected) NovaColors.onSurface else NovaColors.onSurfaceVariant,
            )
        }

        if (rowUi.maybeTooBig) {
            Text(
                text = "May not fit this phone",
                style = NovaType.labelSm,
                color = NovaColors.destructive,
            )
        }

        when (val state = rowUi.row) {
            ModelRow.NotDownloaded -> Unit
            is ModelRow.Downloading -> ModelDownloadProgress(state.percent)
            is ModelRow.Error -> Text(
                text = state.message,
                style = NovaType.labelSm,
                color = NovaColors.destructive,
            )
            ModelRow.Ready -> Text(
                text = "Downloaded",
                style = NovaType.labelSm,
                color = NovaColors.accent,
            )
        }
    }
}

private fun starterDescription(model: LlmModel): String {
    val lead = when (model.id) {
        BuiltInModels.LFM3_OMNI_2B.id -> "Talks, listens and reads pictures, all on your phone."
        BuiltInModels.LFM3_1_7B.id, BuiltInModels.QWEN35_2B.id -> "Fast replies for everyday chats and phone actions."
        BuiltInModels.QWEN35_4B.id -> "Balanced speed and quality for everyday chats."
        else -> null
    }
    val ram = model.minTotalRamGb?.let { "Needs $it GB of RAM." }
    return listOfNotNull(lead, ram).joinToString(" ")
}
