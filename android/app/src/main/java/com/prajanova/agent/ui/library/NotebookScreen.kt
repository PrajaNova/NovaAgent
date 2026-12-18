package com.prajanova.agent.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.AskNovaBarButton
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.settings.HeaderIconButton
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

internal enum class NotebookSourceType { Pdf, Link, Document }

internal data class NotebookSource(
    val name: String,
    val type: NotebookSourceType,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NotebookScreen(
    title: String,
    onBack: () -> Unit,
    sources: List<NotebookSource> = emptyList(),
    summary: String? = null,
    questions: List<String> = emptyList(),
) {
    ModelsScaffold {
        ModelsHeader(
            title = title,
            onBack = onBack,
            trailing = {
                HeaderIconButton(
                    icon = GlassIcons.MoreVert,
                    contentDescription = "Notebook options",
                    enabled = false,
                    onClick = {},
                )
            },
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (source in sources) {
                    NotebookChip(
                        icon = source.type.icon(),
                        iconTint = NovaColors.onSurfaceVariant,
                        label = source.name,
                        background = NovaColors.surfaceContainer,
                    )
                }
                NotebookChip(
                    icon = GlassIcons.Plus,
                    iconTint = NovaColors.onSurface,
                    label = "Add source",
                    background = NovaColors.surfaceContainerHigh,
                    modifier = Modifier.clickable(enabled = false, role = Role.Button, onClick = {}),
                )
            }

            if (sources.isEmpty()) {
                Text(
                    text = "Add sources to ask questions about them.",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
                )
            } else if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurface,
                )
            }

            if (questions.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (question in questions) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(CardCornerShape)
                                .background(NovaColors.surfaceContainer)
                                .clickable(enabled = false, role = Role.Button, onClick = {})
                                .padding(horizontal = 24.dp, vertical = 16.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = question,
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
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
            AskNovaBarButton(
                text = "Ask about this",
                enabled = false,
                onClick = {},
            )
        }
    }
}

@Composable
private fun NotebookChip(
    icon: ImageVector,
    iconTint: Color,
    label: String,
    background: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(background)
            .then(modifier)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = NovaType.labelLg,
            color = NovaColors.onSurface,
        )
    }
}

private fun NotebookSourceType.icon(): ImageVector = when (this) {
    NotebookSourceType.Pdf -> GlassIcons.PictureAsPdf
    NotebookSourceType.Link -> GlassIcons.Link
    NotebookSourceType.Document -> GlassIcons.Description
}
