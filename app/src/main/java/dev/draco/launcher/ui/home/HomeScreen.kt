package dev.draco.launcher.ui.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import dev.draco.launcher.ui.glass.AppIcon
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.Tag
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import dev.draco.launcher.agent.exec.SystemActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppIconLoader
import dev.draco.launcher.settings.MAX_FAVORITES
import dev.draco.launcher.ui.glass.AppTile
import dev.draco.launcher.ui.glass.Backdrop
import dev.draco.launcher.ui.glass.LocalAppIconLoader
import dev.draco.launcher.ui.glass.LocalHazeState
import dev.draco.launcher.ui.theme.LocalGlass
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    vm: HomeViewModel,
    systemActions: SystemActions,
    iconLoader: AppIconLoader?,
    onOpenSettings: () -> Unit,
) {
    val state by vm.state.collectAsState()
    val resets by vm.inputResets.collectAsState()
    val input = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val haze = rememberHazeState()

    // The text field is owned here so typing never waits on a VM round-trip.
    LaunchedEffect(input) { snapshotFlow { input.text.toString() }.collect { vm.onQueryChange(it) } }
    // Only clear on a reset that happens after this composition started, so text restored after the
    // activity is recreated survives (the VM's counter outlives the activity).
    var seenResets by remember { mutableIntStateOf(resets) }
    LaunchedEffect(resets) {
        if (resets != seenResets) {
            seenResets = resets
            input.clearText()
        }
    }
    val menuOpen = state.menuFor != null
    LaunchedEffect(state.drawerOpen, state.composerOpen, menuOpen) {
        when {
            // The menu sits at the bottom; drop the keyboard so it isn't hidden behind it.
            menuOpen -> {
                keyboard?.hide()
                focusManager.clearFocus()
            }
            // Drawer or composer (again, after the menu closed): field focused, keyboard up.
            state.drawerOpen || state.composerOpen -> {
                try { focusRequester.requestFocus() } catch (_: IllegalStateException) {}
                keyboard?.show()
            }
            else -> {
                keyboard?.hide()
                focusManager.clearFocus()
            }
        }
    }
    // Back while the keyboard is up is taken by the IME; treat the keyboard closing as leaving the composer.
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        // Not while the menu is open: the menu hid the keyboard itself, the composer stays underneath.
        if (imeWasVisible && !imeVisible && state.composerOpen && state.menuFor == null) vm.closeComposer()
        imeWasVisible = imeVisible
    }
    BackHandler(enabled = state.drawerOpen) { vm.closeDrawer() }
    BackHandler(enabled = state.composerOpen) { vm.closeComposer() }
    BackHandler(enabled = state.menuFor != null) { vm.dismissMenu() }

    CompositionLocalProvider(LocalHazeState provides haze, LocalAppIconLoader provides iconLoader) {
        Box(Modifier.fillMaxSize()) {
            Backdrop(state.settings.theme, state.settings.backgroundUri, Modifier.fillMaxSize().hazeSource(haze))
            Box(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                if (state.drawerOpen) {
                    AppListScreen(
                        state = state,
                        input = input,
                        focusRequester = focusRequester,
                        onSubmit = vm::onSubmit,
                        onSelectChip = vm::selectChip,
                        onOpen = vm::openApp,
                        onLongPress = vm::showMenu,
                    )
                } else {
                    HomeContent(
                        state = state,
                        input = input,
                        focusRequester = focusRequester,
                        onOpen = vm::openApp,
                        onLongPressApp = vm::showMenu,
                        onOpenComposer = vm::openComposer,
                        onCloseComposer = vm::closeComposer,
                        onSubmit = vm::onSubmit,
                        onOpenDrawer = vm::openDrawer,
                        onSwipeDown = {
                            vm.closeComposer()
                            systemActions.expandNotifications()
                        },
                        onLongPress = onOpenSettings,
                    )
                }
            }
            state.menuFor?.let { app ->
                val favorites = state.settings.favorites
                AppMenu(
                    app = app,
                    isFavorite = app.id in favorites,
                    canAddFavorite = favorites.size < MAX_FAVORITES,
                    isHidden = app.id in state.settings.hidden,
                    onDismiss = vm::dismissMenu,
                    onToggleFavorite = vm::toggleFavorite,
                    onToggleHidden = vm::toggleHidden,
                    onAppInfo = vm::openInfo,
                    onUninstall = vm::uninstall,
                )
            }
        }
    }
}

@Composable
private fun HomeContent(
    state: HomeUiState,
    input: TextFieldState,
    focusRequester: FocusRequester,
    onOpen: (AppEntry) -> Unit,
    onLongPressApp: (AppEntry) -> Unit,
    onOpenComposer: () -> Unit,
    onCloseComposer: () -> Unit,
    onSubmit: () -> Unit,
    onOpenDrawer: () -> Unit,
    onSwipeDown: () -> Unit,
    onLongPress: () -> Unit,
) {
    val up by rememberUpdatedState(onOpenDrawer)
    val down by rememberUpdatedState(onSwipeDown)
    val longPress by rememberUpdatedState(onLongPress)
    val composerOpen by rememberUpdatedState(state.composerOpen)
    val closeComposer by rememberUpdatedState(onCloseComposer)
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val g = LocalGlass.current

    Column(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { if (composerOpen) closeComposer() },
                    onLongPress = { longPress() },
                )
            }
            .pointerInput(Unit) {
                var total = 0f
                detectVerticalDragGestures(
                    onDragStart = { total = 0f },
                    onDragEnd = {
                        if (total < -threshold) up() else if (total > threshold) down()
                    },
                ) { change, dy ->
                    change.consume()
                    total += dy
                }
            }
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(40.dp))
        Clock(onTap = onCloseComposer, modifier = Modifier.padding(horizontal = 12.dp))
        // Reserved for agent cards (Task 14).
        Spacer(Modifier.weight(1f))
        if (state.composerOpen && state.query.isNotBlank()) {
            Suggestions(state, onOpen, onLongPressApp)
            Spacer(Modifier.height(8.dp))
        } else if (state.favorites.isEmpty()) {
            Text(
                "Swipe up for all apps.\nLong-press an app to add it to the dock.",
                fontSize = 14.sp,
                color = g.fgMuted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
            )
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (app in state.favorites) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        AppTile(app, { onOpen(app) }, { onLongPressApp(app) })
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        AgentBar(
            input = input,
            focusRequester = focusRequester,
            onFocused = onOpenComposer,
            onSubmit = onSubmit,
            onMic = { focusRequester.requestFocus() }, // voice input arrives with the agent wiring
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
}

/** Live app matches for the composer text, in a small glass list just above the bar. */
@Composable
private fun Suggestions(state: HomeUiState, onOpen: (AppEntry) -> Unit, onLongPress: (AppEntry) -> Unit) {
    val g = LocalGlass.current
    val hidden = state.settings.hidden
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 6.dp)) {
            if (state.matches.isEmpty()) {
                Text("No apps match", color = g.fgMuted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp))
            }
            for (m in state.matches.take(MAX_SUGGESTIONS)) {
                SuggestionRow(m.app, m.app.id in hidden, { onOpen(m.app) }, { onLongPress(m.app) })
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SuggestionRow(app: AppEntry, hidden: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val g = LocalGlass.current
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(g.circle), contentAlignment = Alignment.Center) {
            AppIcon(app, size = 22.dp)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            app.label,
            color = g.fg,
            fontSize = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (app.isWork) Tag("work", Modifier.padding(start = 8.dp))
        if (hidden) Tag("hidden", Modifier.padding(start = 8.dp))
    }
}

private const val MAX_SUGGESTIONS = 4

/** Large clock (tap → alarms) and date (tap → calendar). Refreshes on the minute while started. */
@Composable
private fun Clock(onTap: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = LocalDateTime.now()
                delay(60_000L - System.currentTimeMillis() % 60_000L)
            }
        }
    }
    val timeFmt = remember(now) {
        DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a", Locale.getDefault())
    }
    val dateFmt = remember { DateTimeFormatter.ofPattern("EEEE, MMM d", Locale.getDefault()) }
    val g = LocalGlass.current
    val noRipple = remember { MutableInteractionSource() }
    Column(modifier) {
        Text(
            now.format(timeFmt),
            fontSize = 52.sp,
            lineHeight = 56.sp,
            fontWeight = FontWeight.SemiBold,
            color = g.fg,
            modifier = Modifier.clickable(noRipple, indication = null) {
                onTap()
                context.tryStart(Intent(AlarmClock.ACTION_SHOW_ALARMS))
            },
        )
        Text(
            now.format(dateFmt),
            fontSize = 22.sp,
            fontWeight = FontWeight.Medium,
            color = g.fg.copy(alpha = 0.85f),
            modifier = Modifier.clickable(noRipple, indication = null) {
                onTap()
                val uri = CalendarContract.CONTENT_URI.buildUpon()
                    .appendPath("time").appendPath(System.currentTimeMillis().toString()).build()
                context.tryStart(Intent(Intent.ACTION_VIEW, uri))
            },
        )
    }
}

private fun Context.tryStart(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
}
