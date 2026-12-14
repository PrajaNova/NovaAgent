package dev.draco.launcher.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.settings.MAX_FAVORITES
import kotlinx.coroutines.launch

private data class ListRow(val app: AppEntry, val hidden: Boolean)

/** A–Z list (blank query) or ranked search results (non-blank query). Text only. */
@Composable
fun AppListScreen(
    state: HomeUiState,
    onOpen: (AppEntry) -> Unit,
    onToggleFavorite: (AppEntry) -> Unit,
    onToggleHidden: (AppEntry) -> Unit,
    onAppInfo: (AppEntry) -> Unit,
    onUninstall: (AppEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val searching = state.query.isNotBlank()
    val hidden = state.settings.hidden
    val rows = remember(searching, state.matches, state.listApps, hidden) {
        if (searching) state.matches.map { ListRow(it.app, it.app.id in hidden) }
        else state.listApps.map { ListRow(it, false) }
    }
    // First row index for each index letter, in list order.
    val letterIndex = remember(searching, rows) {
        if (searching) emptyList() else {
            val out = LinkedHashMap<Char, Int>()
            rows.forEachIndexed { i, r -> out.putIfAbsent(indexLetter(r.app.label), i) }
            out.toList()
        }
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var menuFor by remember { mutableStateOf<String?>(null) }
    val favorites = state.settings.favorites

    Row(modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            contentPadding = PaddingValues(start = 24.dp, end = 8.dp, top = 16.dp, bottom = 16.dp),
        ) {
            if (searching && rows.isEmpty()) {
                item(key = "empty") { Dim("No apps match", Modifier.padding(vertical = 12.dp)) }
            }
            items(rows, key = { it.app.id }) { row ->
                Box {
                    AppRow(
                        row = row,
                        onClick = { onOpen(row.app) },
                        onLongClick = { menuFor = row.app.id },
                    )
                    AppMenu(
                        app = row.app,
                        expanded = menuFor == row.app.id,
                        isFavorite = row.app.id in favorites,
                        canAddFavorite = favorites.size < MAX_FAVORITES,
                        isHidden = row.app.id in hidden,
                        onDismiss = { menuFor = null },
                        onToggleFavorite = onToggleFavorite,
                        onToggleHidden = onToggleHidden,
                        onAppInfo = onAppInfo,
                        onUninstall = onUninstall,
                    )
                }
            }
        }
        if (letterIndex.isNotEmpty()) {
            LetterIndex(
                letters = letterIndex,
                onLetter = { idx -> scope.launch { listState.scrollToItem(idx) } },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppRow(row: ListRow, onClick: () -> Unit, onLongClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            row.app.label,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (row.app.isWork) Dim("work", Modifier.padding(start = 10.dp))
        if (row.hidden) Dim("hidden", Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun Dim(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f),
        modifier = modifier,
    )
}

/** Right-edge index; tap or drag over a letter to jump to its first app. */
@Composable
private fun LetterIndex(letters: List<Pair<Char, Int>>, onLetter: (Int) -> Unit) {
    var active by remember { mutableStateOf<Char?>(null) }
    Column(
        modifier = Modifier
            .width(32.dp)
            .fillMaxHeight()
            .padding(vertical = 16.dp)
            .pointerInput(letters) {
                fun pick(y: Float) {
                    val i = (y / size.height * letters.size).toInt().coerceIn(0, letters.lastIndex)
                    val (c, idx) = letters[i]
                    if (c != active) { active = c; onLetter(idx) }
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    pick(down.position.y)
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        ch.consume()
                        pick(ch.position.y)
                    }
                    active = null
                }
            },
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val fg = MaterialTheme.colorScheme.onBackground
        for ((c, _) in letters) {
            Text(
                c.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (c == active) fg else fg.copy(alpha = 0.5f),
            )
        }
    }
}

internal fun indexLetter(label: String): Char {
    val c = AppSearch.normalize(label).firstOrNull()?.uppercaseChar() ?: return '#'
    return if (c in 'A'..'Z') c else '#'
}
