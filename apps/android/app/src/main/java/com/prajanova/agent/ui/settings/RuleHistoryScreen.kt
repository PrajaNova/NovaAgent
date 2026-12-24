package com.prajanova.agent.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.prajanova.agent.platform.schedule.AskMePayload
import com.prajanova.agent.platform.schedule.TaskScheduler
import com.prajanova.agent.platform.schedule.sendAskMe
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.AskNovaBarButton
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaPillButton
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import kotlinx.coroutines.launch

/** A rule's past runs (Stitch 70): when, how it went, and what was sent. The tune button opens the rule (Stitch 55). */
@Composable
internal fun RuleHistoryScreen(
    taskId: Long,
    tasks: TaskScheduler,
    onBack: () -> Unit,
    onEdit: (Long) -> Unit,
    onAskNova: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allTasks by remember(tasks) { tasks.tasks }.collectAsState(initial = null)
    val task = allTasks?.firstOrNull { it.id == taskId }
    val runs by remember(tasks, taskId) { tasks.runs(taskId) }.collectAsState(initial = null)
    var sending by remember { mutableStateOf(false) }

    LaunchedEffect(allTasks, task) {
        if (allTasks != null && task == null) onBack()
    }
    if (task == null) return

    val entries = historyEntries(runs.orEmpty(), task, System.currentTimeMillis())
    val listState = rememberLazyListState()
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) listState.scrollToItem(entries.lastIndex)
    }

    fun send(entry: HistoryEntry) {
        val key = task.actionKey ?: return
        sending = true
        scope.launch {
            try {
                val result = sendAskMe(
                    context,
                    AskMePayload(task.id, key, task.contact, entry.text, noticeId = null, createdMs = entry.atMs),
                )
                val shown = if (result == "sent") "Sent" else result.removePrefix("failed: ")
                Toast.makeText(context, shown, Toast.LENGTH_SHORT).show()
            } finally {
                sending = false
            }
        }
    }

    ModelsScaffold {
        Column(Modifier.fillMaxSize()) {
            ModelsHeader(
                title = RuleText.title(task),
                subtitle = RuleText.subtitle(task),
                onBack = onBack,
                titleMaxLines = 1,
                trailing = {
                    HeaderIconButton(icon = GlassIcons.Tune, contentDescription = "Edit rule", onClick = { onEdit(task.id) })
                },
            )

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (runs != null && entries.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = if (task.isTimed) "No runs yet. It runs ${task.copy(enabled = true).whenText.replaceFirstChar { it.lowercase() }}." else "No runs yet. It runs when ${task.contact} messages.",
                            style = NovaType.bodyMd,
                            color = NovaColors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 16.dp),
                        )
                    }
                }
                items(entries, key = { it.atMs }) { entry ->
                    RunCard(
                        entry = entry,
                        fromNotification = !task.isTimed,
                        sending = sending,
                        onCopy = {
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Run", entry.text))
                            Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                        },
                        onSend = { send(entry) },
                    )
                }
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            ) {
                AskNovaBarButton(text = "Ask about this rule, or change it", onClick = onAskNova)
            }
        }
    }
}

@Composable
private fun RunCard(entry: HistoryEntry, fromNotification: Boolean, sending: Boolean, onCopy: () -> Unit, onSend: () -> Unit) {
    val waiting = entry.status == RunStatus.Waiting
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(if (waiting) NovaColors.surfaceContainerHigh else NovaColors.surfaceContainer)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = RuleText.runHeader(entry.atMs),
                    style = NovaType.labelLg.copy(fontFeatureSettings = "tnum"),
                    color = NovaColors.onSurface,
                )
                RunStatusLine(entry.status, entry.label)
            }
            if (!waiting && entry.text.isNotEmpty()) {
                HeaderIconButton(icon = GlassIcons.Copy, contentDescription = "Copy", onClick = onCopy)
            }
        }
        if (entry.text.isNotEmpty()) {
            Text(
                text = if (waiting) "“${entry.text}”" else entry.text,
                style = NovaType.bodyMd,
                color = if (waiting) NovaColors.onSurface else NovaColors.onSurfaceVariant,
            )
        }
        if (waiting) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when {
                        fromNotification -> "Send it from its notification"
                        entry.canSend -> "Expires after 12 hours"
                        else -> "Expired"
                    },
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                )
                if (entry.canSend) {
                    NovaPillButton(
                        text = "Send",
                        onClick = onSend,
                        style = NovaButtonStyle.Primary,
                        enabled = !sending,
                        horizontalPadding = 24.dp,
                    )
                }
            }
        }
    }
}
