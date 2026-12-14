package dev.draco.launcher.ui.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import dev.draco.launcher.agent.exec.SystemActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.settings.MAX_FAVORITES
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun HomeScreen(
    vm: HomeViewModel,
    systemActions: SystemActions,
    onOpenSettings: () -> Unit,
) {
    val state by vm.state.collectAsState()
    val resets by vm.inputResets.collectAsState()
    val input = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // The text field is owned here so typing never waits on a VM round-trip.
    LaunchedEffect(input) { snapshotFlow { input.text.toString() }.collect { vm.onQueryChange(it) } }
    LaunchedEffect(resets) { if (resets > 0) input.clearText() }
    LaunchedEffect(state.drawerOpen) {
        if (!state.drawerOpen) {
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }
    BackHandler(enabled = state.drawerOpen) { vm.closeDrawer() }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding()
            .imePadding(),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.drawerOpen) {
                AppListScreen(
                    state = state,
                    onOpen = vm::openApp,
                    onToggleFavorite = vm::toggleFavorite,
                    onToggleHidden = vm::toggleHidden,
                    onAppInfo = vm::openInfo,
                    onUninstall = vm::uninstall,
                )
            } else {
                HomeContent(
                    state = state,
                    onOpen = vm::openApp,
                    onToggleFavorite = vm::toggleFavorite,
                    onToggleHidden = vm::toggleHidden,
                    onAppInfo = vm::openInfo,
                    onUninstall = vm::uninstall,
                    onSwipeUp = {
                        vm.openDrawer()
                        focusRequester.requestFocus()
                        keyboard?.show()
                    },
                    onSwipeDown = { systemActions.expandNotifications() },
                    onLongPress = onOpenSettings,
                )
            }
        }
        AgentBar(
            input = input,
            focusRequester = focusRequester,
            onFocused = vm::openDrawer,
            onSubmit = vm::onSubmit,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeContent(
    state: HomeUiState,
    onOpen: (AppEntry) -> Unit,
    onToggleFavorite: (AppEntry) -> Unit,
    onToggleHidden: (AppEntry) -> Unit,
    onAppInfo: (AppEntry) -> Unit,
    onUninstall: (AppEntry) -> Unit,
    onSwipeUp: () -> Unit,
    onSwipeDown: () -> Unit,
    onLongPress: () -> Unit,
) {
    val up by rememberUpdatedState(onSwipeUp)
    val down by rememberUpdatedState(onSwipeDown)
    val longPress by rememberUpdatedState(onLongPress)
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val fg = MaterialTheme.colorScheme.onBackground
    var menuFor by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) { detectTapGestures(onLongPress = { longPress() }) }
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
            .padding(horizontal = 28.dp),
    ) {
        Spacer(Modifier.height(56.dp))
        Clock()
        Spacer(Modifier.height(48.dp))
        if (state.favorites.isEmpty()) {
            Text(
                "Swipe up for all apps.\nLong-press an app to add it here.",
                style = MaterialTheme.typography.bodyMedium,
                color = fg.copy(alpha = 0.4f),
            )
        }
        for (app in state.favorites) {
            Box {
                Text(
                    app.label,
                    style = MaterialTheme.typography.headlineSmall,
                    color = fg,
                    maxLines = 1,
                    modifier = Modifier
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onOpen(app) },
                            onLongClick = { menuFor = app.id },
                        )
                        .padding(vertical = 10.dp),
                )
                AppMenu(
                    app = app,
                    expanded = menuFor == app.id,
                    isFavorite = true,
                    canAddFavorite = state.favorites.size < MAX_FAVORITES,
                    isHidden = app.id in state.settings.hidden,
                    onDismiss = { menuFor = null },
                    onToggleFavorite = onToggleFavorite,
                    onToggleHidden = onToggleHidden,
                    onAppInfo = onAppInfo,
                    onUninstall = onUninstall,
                )
            }
        }
    }
}

/** Large clock (tap → alarms) and date (tap → calendar). Refreshes on the minute while started. */
@Composable
private fun Clock() {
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
        DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm", Locale.getDefault())
    }
    val dateFmt = remember { DateTimeFormatter.ofPattern("EEE, d MMM", Locale.getDefault()) }
    val fg = MaterialTheme.colorScheme.onBackground
    val noRipple = remember { MutableInteractionSource() }
    Text(
        now.format(timeFmt),
        fontSize = 72.sp,
        fontWeight = FontWeight.Light,
        color = fg,
        modifier = Modifier.clickable(noRipple, indication = null) {
            context.tryStart(Intent(AlarmClock.ACTION_SHOW_ALARMS))
        },
    )
    Text(
        now.format(dateFmt),
        style = MaterialTheme.typography.titleMedium,
        color = fg.copy(alpha = 0.7f),
        modifier = Modifier.clickable(noRipple, indication = null) {
            val uri = CalendarContract.CONTENT_URI.buildUpon()
                .appendPath("time").appendPath(System.currentTimeMillis().toString()).build()
            context.tryStart(Intent(Intent.ACTION_VIEW, uri))
        },
    )
}

private fun Context.tryStart(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
}
