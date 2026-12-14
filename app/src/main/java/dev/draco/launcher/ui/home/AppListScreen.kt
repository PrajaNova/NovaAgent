package dev.draco.launcher.ui.home

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.apps.AppCategory
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.ui.glass.AppTile
import dev.draco.launcher.ui.glass.CardShape
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassChip
import dev.draco.launcher.ui.glass.glass
import dev.draco.launcher.ui.theme.LocalGlass
import kotlinx.coroutines.launch

private const val COLUMNS = 4

/**
 * The app drawer (spec §6A): search pill, chips, then a Recent panel and the A–Z grid panel with a letter
 * index; while typing, one results grid. Long-press calls [onLongPress]; the menu itself is hoisted.
 */
@Composable
fun AppListScreen(
    state: HomeUiState,
    input: TextFieldState,
    focusRequester: FocusRequester,
    onSubmit: () -> Unit,
    onSelectChip: (DrawerChip) -> Unit,
    onOpen: (AppEntry) -> Unit,
    onLongPress: (AppEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val searching = state.query.isNotBlank()
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Column(modifier.fillMaxSize().padding(top = 12.dp)) {
        SearchPill(input, focusRequester, onSubmit, Modifier.padding(horizontal = 16.dp))
        Spacer(Modifier.height(12.dp))
        if (!searching) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.chips, key = { chipLabel(it) }) { chip ->
                    GlassChip(chipLabel(chip), selected = chip == state.selectedChip, onClick = { onSelectChip(chip) })
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (searching) {
                ResultsPanel(state, onOpen, onLongPress)
            } else {
                BrowsePanels(state, onOpen, onLongPress)
            }
        }
    }
}

@Composable
private fun ResultsPanel(state: HomeUiState, onOpen: (AppEntry) -> Unit, onLongPress: (AppEntry) -> Unit) {
    val g = LocalGlass.current
    val hidden = state.settings.hidden
    GlassCard(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).fillMaxWidth()) {
        if (state.matches.isEmpty()) {
            Text("No apps match", color = g.fgMuted, fontSize = 14.sp, modifier = Modifier.padding(20.dp))
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(COLUMNS),
                contentPadding = PaddingValues(8.dp),
            ) {
                items(state.matches, key = { it.app.id }) { m ->
                    AppTile(m.app, { onOpen(m.app) }, { onLongPress(m.app) }, hidden = m.app.id in hidden)
                }
            }
        }
    }
}

@Composable
private fun BrowsePanels(state: HomeUiState, onOpen: (AppEntry) -> Unit, onLongPress: (AppEntry) -> Unit) {
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    // Grid index of the first app per letter; index 0 is the panel title.
    val letters = remember(state.gridApps) {
        val out = LinkedHashMap<Char, Int>()
        state.gridApps.forEachIndexed { i, a -> out.putIfAbsent(indexLetter(a.label), i + 1) }
        out.toList()
    }
    LaunchedEffect(state.selectedChip) { gridState.scrollToItem(0) }
    val showRecent = state.selectedChip == DrawerChip.All && state.recent.isNotEmpty()

    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 6.dp, bottom = 12.dp)) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            if (showRecent) {
                RecentPanel(state.recent, onOpen, onLongPress)
                Spacer(Modifier.height(12.dp))
            }
            GlassCard(Modifier.weight(1f).fillMaxWidth()) {
                AppGrid(state.gridApps, panelTitle(state.selectedChip), gridState, onOpen, onLongPress)
            }
        }
        if (letters.size > 1) {
            LetterIndex(
                letters = letters,
                onLetter = { idx -> scope.launch { gridState.scrollToItem(idx) } },
                modifier = Modifier.padding(start = 6.dp).fillMaxHeight(),
            )
        } else {
            Spacer(Modifier.width(10.dp))
        }
    }
}

@Composable
private fun RecentPanel(recent: List<AppEntry>, onOpen: (AppEntry) -> Unit, onLongPress: (AppEntry) -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(top = 14.dp, bottom = 8.dp, start = 8.dp, end = 8.dp)) {
            PanelTitle("Recent", trailing = "on device")
            Row(Modifier.fillMaxWidth()) {
                for (app in recent) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        AppTile(app, { onOpen(app) }, { onLongPress(app) })
                    }
                }
                repeat(COLUMNS - recent.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun AppGrid(
    apps: List<AppEntry>,
    title: String,
    gridState: LazyGridState,
    onOpen: (AppEntry) -> Unit,
    onLongPress: (AppEntry) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(COLUMNS),
        state = gridState,
        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 14.dp, bottom = 8.dp),
    ) {
        item(key = "title", span = { GridItemSpan(maxLineSpan) }, contentType = "title") { PanelTitle(title) }
        items(apps, key = { it.id }, contentType = { "app" }) { app ->
            Box(contentAlignment = Alignment.Center) {
                AppTile(app, { onOpen(app) }, { onLongPress(app) })
            }
        }
    }
}

@Composable
private fun PanelTitle(text: String, trailing: String? = null) {
    val g = LocalGlass.current
    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = g.fg, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (trailing != null) {
            Text(trailing, color = g.fgMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

/**
 * Right-edge index in a glass capsule. Every letter gets an equal (weighted) row and the text size follows
 * the row height, so it always fits; tap or drag over a letter to jump to its first app.
 */
@Composable
private fun LetterIndex(letters: List<Pair<Char, Int>>, onLetter: (Int) -> Unit, modifier: Modifier = Modifier) {
    val g = LocalGlass.current
    var active by remember { mutableStateOf<Char?>(null) }
    BoxWithConstraints(
        modifier
            .width(24.dp)
            .glass(CardShape, g.card, g.cardBorder)
            .padding(vertical = 10.dp)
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
    ) {
        val rowHeight = maxHeight / letters.size
        val fontSize = with(LocalDensity.current) { (rowHeight * 0.8f).coerceAtMost(12.dp).toSp() }
        Column(Modifier.fillMaxSize()) {
            for ((c, _) in letters) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        c.toString(),
                        fontSize = fontSize,
                        lineHeight = fontSize,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = if (c == active) FontWeight.Bold else FontWeight.Normal,
                        color = if (c == active) g.fg else g.fgMuted,
                    )
                }
            }
        }
    }
}

private fun chipLabel(chip: DrawerChip): String = when (chip) {
    DrawerChip.All -> "All apps"
    DrawerChip.Work -> "Work"
    is DrawerChip.Category -> categoryLabel(chip.category)
}

private fun panelTitle(chip: DrawerChip): String = when (chip) {
    DrawerChip.All -> "A–Z"
    else -> chipLabel(chip)
}

private fun categoryLabel(c: AppCategory): String = when (c) {
    AppCategory.SOCIAL -> "Social"
    AppCategory.PRODUCTIVITY -> "Productivity"
    AppCategory.MEDIA -> "Media"
    AppCategory.GAMES -> "Games"
    AppCategory.MAPS -> "Maps"
    AppCategory.NEWS -> "News"
    AppCategory.OTHER -> "Other"
}

internal fun indexLetter(label: String): Char {
    val c = AppSearch.normalize(label).firstOrNull()?.uppercaseChar() ?: return '#'
    return if (c in 'A'..'Z') c else '#'
}
