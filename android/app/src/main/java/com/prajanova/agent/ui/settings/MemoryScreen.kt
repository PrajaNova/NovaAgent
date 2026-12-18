package com.prajanova.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prajanova.agent.memory.ChatMemory
import com.prajanova.agent.memory.Memory
import com.prajanova.agent.ui.glass.GlassIcons
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.NovaDialog
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.theme.NovaColors
import com.prajanova.agent.ui.theme.NovaType
import kotlinx.coroutines.launch

@Composable
internal fun MemoryScreen(
    memory: ChatMemory,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val memories by remember(memory) { memory.memories }.collectAsState(initial = null)
    var pendingDelete by remember { mutableStateOf<Memory?>(null) }

    ModelsScaffold {
        ModelsHeader(title = "Memory", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    GlassIcons.Smartphone,
                    contentDescription = null,
                    tint = NovaColors.accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Kept on this phone",
                    style = NovaType.bodySm,
                    color = NovaColors.onSurfaceVariant,
                )
            }

            val loaded = memories
            if (loaded != null) {
                if (loaded.isEmpty()) {
                    MemoryEmptyState(Modifier.weight(1f).fillMaxWidth())
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 8.dp),
                    ) {
                        items(loaded, key = { it.key }) { item ->
                            MemoryRow(
                                item = item,
                                onDeleteClick = { pendingDelete = item },
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        NovaDialog(
            title = "Forget this?",
            message = target.text,
            onDismiss = { pendingDelete = null },
            dismissText = "Cancel",
            confirmText = "Delete",
            onConfirm = {
                pendingDelete = null
                scope.launch { memory.forget(target.key) }
            },
            destructiveConfirm = true,
        )
    }
}

@Composable
private fun MemoryRow(
    item: Memory,
    onDeleteClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CardCornerShape)
            .background(NovaColors.surfaceContainer)
            .padding(start = 24.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = item.text,
            style = NovaType.bodyMd,
            color = NovaColors.onSurface,
            modifier = Modifier.weight(1f),
        )
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onDeleteClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Delete,
                contentDescription = "Delete fact",
                tint = NovaColors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun MemoryEmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(NovaColors.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Psychology,
                contentDescription = null,
                tint = NovaColors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = "Nothing remembered yet",
            style = NovaType.titleMd,
            color = NovaColors.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = "Facts you ask NovaAgent to remember will appear here.",
            style = NovaType.bodyMd,
            color = NovaColors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
