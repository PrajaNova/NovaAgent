package com.prajanova.agent.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaPillButton
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

private data class AssistantRole(
    val title: String,
    val description: String,
    val icon: ImageVector,
)

private val BUILT_IN_ASSISTANTS = listOf(
    AssistantRole(
        title = "Study coach",
        description = "Breaks down tough concepts and quizzes you step by step.",
        icon = GlassIcons.School,
    ),
    AssistantRole(
        title = "Recipe helper",
        description = "Adapts meals to what is already in your kitchen.",
        icon = GlassIcons.Restaurant,
    ),
    AssistantRole(
        title = "Writing editor",
        description = "Tightens drafts and emails while keeping your voice.",
        icon = GlassIcons.EditNote,
    ),
)

@Composable
internal fun AssistantsScreen(
    onMenu: () -> Unit,
) {
    ModelsScaffold {
        ModelsHeader(
            title = "Assistants",
            onBack = onMenu,
            navigationIcon = GlassIcons.Menu,
            navigationDescription = "Open menu",
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Give NovaAgent a role you use often.",
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
            )

            for (role in BUILT_IN_ASSISTANTS) {
                AssistantCard(role)
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        ) {
            NovaPillButton(
                text = "New assistant",
                onClick = {},
                style = NovaButtonStyle.Primary,
                enabled = false,
                dimWhenDisabled = false,
                leadingIcon = GlassIcons.Plus,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AssistantCard(role: AssistantRole) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CardCornerShape)
            .background(NovaColors.surfaceContainer)
            .clickable(enabled = false, role = Role.Button, onClick = {})
            .padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            role.icon,
            contentDescription = null,
            tint = NovaColors.accent,
            modifier = Modifier.size(20.dp),
        )
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = role.title,
                style = NovaType.titleMd,
                color = NovaColors.onSurface,
            )
            Text(
                text = role.description,
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
            )
        }
        Icon(
            GlassIcons.ChevronRight,
            contentDescription = null,
            tint = NovaColors.onSurfaceVariant,
            modifier = Modifier
                .size(18.dp)
                .align(Alignment.CenterVertically),
        )
    }
}
