package dev.draco.launcher.ui.home

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.agent.exec.SystemActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.apps.AppIconLoader
import dev.draco.launcher.settings.Brain
import dev.draco.launcher.settings.MAX_FAVORITES
import dev.draco.launcher.ui.glass.AppTile
import dev.draco.launcher.ui.glass.Backdrop
import dev.draco.launcher.ui.glass.GlassChip
import dev.draco.launcher.ui.glass.GlassPill
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.LocalAppIconLoader
import dev.draco.launcher.ui.glass.LocalHazeState
import dev.draco.launcher.ui.theme.LocalGlass
import dev.draco.launcher.voice.VoiceController
import dev.draco.launcher.voice.VoicePhase
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    vm: HomeViewModel,
    voiceProvider: () -> VoiceController,
    voiceIfCreated: () -> VoiceController? = { null },
    systemActions: SystemActions,
    iconLoader: AppIconLoader?,
    onOpenSettings: () -> Unit,
    onRequestPermission: (Long, String) -> Unit,
) {
    val state by vm.state.collectAsState()
    val resets by vm.inputResets.collectAsState()
    val input = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val haze = rememberHazeState()
    var barMenuOpen by remember { mutableStateOf(false) }
    var voice by remember { mutableStateOf(voiceIfCreated()) }
    val zeroLevel = remember { MutableStateFlow(0f) }
    val voicePhase = voice?.let { it.phase.collectAsState().value } ?: VoicePhase.Idle
    val voicePartial = voice?.let { it.partial.collectAsState().value } ?: ""
    val voiceLevelFlow = voice?.level ?: zeroLevel
    val voiceOutputLevelFlow = voice?.outputLevel ?: zeroLevel
    val talkMode = voice?.let { it.talkMode.collectAsState().value } ?: false
    val voiceMessage = voice?.let { it.message.collectAsState().value }
    val talkBaseLong = remember(talkMode) {
        if (talkMode) state.thread.lastOrNull()?.turnId ?: 0L else 0L
    }
    var showTalkHint by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.settingsLoaded, state.settings.talkHintShown) {
        if (state.settingsLoaded && !state.settings.talkHintShown) {
            showTalkHint = true
            vm.dismissTalkHint()
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        voice?.onMicPermissionResult(granted)
    }

    val requestMicPermission = remember(keyboard, focusManager, micPermLauncher) {
        {
            keyboard?.hide()
            focusManager.clearFocus()
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun ensureVoice(): VoiceController =
        voice ?: voiceProvider().also {
            it.attach(vm, requestMicPermission)
            voice = it
        }

    DisposableEffect(voice, vm) {
        val current = voice
        if (current != null) {
            current.attach(vm, requestMicPermission)
            onDispose { current.detach(vm) }
        } else {
            onDispose {}
        }
    }

    LaunchedEffect(state.settings.voiceAlwaysSpeak) {
        if (state.settings.voiceAlwaysSpeak) ensureVoice()
    }

    LaunchedEffect(voiceMessage) {
        if (voiceMessage != null) {
            delay(3_500)
            voice?.clearMessage()
        }
    }

    fun onMicTap() {
        keyboard?.hide()
        focusManager.clearFocus()
        ensureVoice().tapMic()
    }

    fun onTalkMode() {
        showTalkHint = false
        keyboard?.hide()
        focusManager.clearFocus()
        ensureVoice().startTalkMode()
    }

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
    val menuOpen = state.menuFor != null || barMenuOpen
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
        // Not while a menu is open: the menu hid the keyboard itself, the composer stays underneath.
        if (imeWasVisible && !imeVisible && state.composerOpen && !menuOpen) vm.closeComposer()
        imeWasVisible = imeVisible
    }
    BackHandler(enabled = state.thread.isNotEmpty() && !state.composerOpen) { vm.closeThread() }
    BackHandler(enabled = state.drawerOpen) { vm.closeDrawer() }
    BackHandler(enabled = state.composerOpen) { vm.closeComposer() }
    BackHandler(enabled = state.menuFor != null) { vm.dismissMenu() }
    BackHandler(enabled = barMenuOpen) { barMenuOpen = false }
    BackHandler(enabled = talkMode) { voice?.endTalkMode() }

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
                        voicePhase = voicePhase,
                        voicePartial = voicePartial,
                        voiceLevel = voiceLevelFlow,
                        voiceMessage = voiceMessage,
                        showTalkHint = showTalkHint,
                        onOpen = vm::openApp,
                        onLongPressApp = vm::showMenu,
                        onOpenComposer = vm::openComposer,
                        onCloseComposer = vm::closeComposer,
                        onSubmit = vm::onSubmit,
                        onMic = ::onMicTap,
                        onTalkMode = ::onTalkMode,
                        onBargeIn = { voice?.bargeIn() },
                        onLongPressBar = { barMenuOpen = true },
                        onCloseThread = {
                            voice?.stop()
                            vm.closeThread()
                        },
                        onSelectBrain = vm::selectBrain,
                        onPermissionChoice = vm::onPermissionChoice,
                        onRetry = vm::onRetry,
                        onAskCloud = vm::onAskCloud,
                        onConfirm = vm::onConfirm,
                        onCancelCard = vm::onCancelCard,
                        onPickContact = vm::onPickContact,
                        onRequestPermission = onRequestPermission,
                        onAskGemini = vm::onAskGemini,
                        onSendToClaude = vm::onSendToClaude,
                        onOpenDrawer = vm::openDrawer,
                        onSwipeDown = {
                            vm.closeComposer()
                            systemActions.expandNotifications()
                        },
                        onLongPress = onOpenSettings,
                        onFailureAction = vm::onFailureAction,
                        onOpenPhoneBrainSettings = vm::onOpenPhoneBrainSettings,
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
            if (barMenuOpen) {
                BarMenu(
                    onDismiss = { barMenuOpen = false },
                    onAskGemini = vm::onAskGemini,
                    onSendToClaude = { vm.onSendToClaude(state.query) },
                    onSettings = onOpenSettings,
                )
            }
            if (talkMode) {
                TalkScreen(
                    state = state,
                    baseTurnId = talkBaseLong,
                    voicePhase = voicePhase,
                    voicePartial = voicePartial,
                    voiceLevel = voiceLevelFlow,
                    voiceOutputLevel = voiceOutputLevelFlow,
                    voiceMessage = voiceMessage,
                    onClose = { voice?.endTalkMode() },
                    onBargeIn = { voice?.bargeIn() },
                    onTapOrb = { voice?.tapMic() },
                    onAskCloud = vm::onAskCloud,
                    onConfirm = vm::onConfirm,
                    onCancelCard = vm::onCancelCard,
                    onPickContact = vm::onPickContact,
                    onRequestPermission = onRequestPermission,
                    onAskGemini = vm::onAskGemini,
                    onSendToClaude = vm::onSendToClaude,
                    onPermissionChoice = vm::onPermissionChoice,
                    onRetry = vm::onRetry,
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
    voicePhase: VoicePhase,
    voicePartial: String,
    voiceLevel: StateFlow<Float>,
    voiceMessage: String?,
    showTalkHint: Boolean,
    onOpen: (AppEntry) -> Unit,
    onLongPressApp: (AppEntry) -> Unit,
    onOpenComposer: () -> Unit,
    onCloseComposer: () -> Unit,
    onSubmit: () -> Unit,
    onMic: () -> Unit,
    onTalkMode: () -> Unit,
    onBargeIn: () -> Unit,
    onLongPressBar: () -> Unit,
    onCloseThread: () -> Unit,
    onSelectBrain: (Brain) -> Unit,
    onPermissionChoice: (Long, PermissionChoice) -> Unit,
    onRetry: (Long) -> Unit,
    onAskCloud: (Long) -> Unit,
    onConfirm: (Long) -> Unit,
    onCancelCard: (Long) -> Unit,
    onPickContact: (Long, ContactOption) -> Unit,
    onRequestPermission: (Long, String) -> Unit,
    onAskGemini: () -> Unit,
    onSendToClaude: (String) -> Unit,
    onOpenDrawer: () -> Unit,
    onSwipeDown: () -> Unit,
    onLongPress: () -> Unit,
    onFailureAction: (TurnAction) -> Unit = {},
    onOpenPhoneBrainSettings: () -> Unit = {},
) {
    val up by rememberUpdatedState(onOpenDrawer)
    val down by rememberUpdatedState(onSwipeDown)
    val longPress by rememberUpdatedState(onLongPress)
    val composerOpen by rememberUpdatedState(state.composerOpen)
    val closeComposer by rememberUpdatedState(onCloseComposer)
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val g = LocalGlass.current
    val listState = rememberLazyListState()

    // Follow the bottom of the thread while a reply streams, unless the user dragged up to read.
    var followBottom by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        var dragged = false
        launch {
            listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) dragged = true }
        }
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && dragged) {
                dragged = false
                followBottom = !listState.canScrollForward
            }
        }
    }
    LaunchedEffect(state.thread.size) {
        followBottom = true
        if (state.thread.isNotEmpty()) listState.animateScrollToItem(state.thread.lastIndex)
    }
    LaunchedEffect(state.card, followBottom) {
        // A large offset is clamped by the list, which puts the end of the last item in view.
        if (followBottom && state.thread.isNotEmpty()) listState.scrollToItem(state.thread.lastIndex, Int.MAX_VALUE)
    }
    // A permission prompt is scrolled into view once, then the thread holds still until it's answered,
    // so streamed text can't slide the buttons under a finger.
    LaunchedEffect(state.permissionPending) {
        if (state.permissionPending) {
            if (state.thread.isNotEmpty()) listState.scrollToItem(state.thread.lastIndex, Int.MAX_VALUE)
            followBottom = false
        } else {
            followBottom = true
        }
    }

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
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Clock(onTap = onCloseComposer, modifier = Modifier.weight(1f))
            if (state.thread.isNotEmpty()) {
                Box(
                    Modifier
                        .padding(top = 6.dp)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(g.circle)
                        .border(1.dp, g.circleBorder, CircleShape)
                        .clickable(role = Role.Button, onClickLabel = "Close chat", onClick = onCloseThread),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(GlassIcons.Close, contentDescription = "Close chat", tint = g.fg, modifier = Modifier.size(16.dp))
                }
            }
        }
        if (state.thread.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            BrainChip(
                brain = state.settings.brain,
                choices = state.settings.brainChoices,
                health = state.relayHealth,
                onSelect = onSelectBrain,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(4.dp))
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                items(
                    items = state.thread,
                    key = { item ->
                        when (item) {
                            is ThreadItem.UserMsg -> "u:${item.turnId}"
                            is ThreadItem.AgentItem -> "a:${item.turnId}"
                        }
                    },
                ) { item ->
                    when (item) {
                        is ThreadItem.UserMsg -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                            UserBubble(item.text)
                        }
                        is ThreadItem.AgentItem -> AgentCardView(
                            card = item.card,
                            actionable = item.turnId == state.actionableTurnId,
                            onAskCloud = { onAskCloud(item.turnId) },
                            onConfirm = { onConfirm(item.turnId) },
                            onCancel = { onCancelCard(item.turnId) },
                            onPickContact = { onPickContact(item.turnId, it) },
                            onRequestPermission = { perm -> onRequestPermission(item.turnId, perm) },
                            onAskGemini = onAskGemini,
                            onSendToClaude = onSendToClaude,
                            onPermissionChoice = { onPermissionChoice(item.turnId, it) },
                            onRetry = { onRetry(item.turnId) },
                            onFailureAction = onFailureAction,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        } else {
            Spacer(Modifier.weight(1f))
            if (state.favorites.isEmpty()) {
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
        }
        if (voiceMessage != null) {
            GlassPill(
                modifier = Modifier.padding(bottom = 8.dp),
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Text(voiceMessage, color = g.fgMuted, fontSize = 13.sp)
            }
        }
        if (state.phoneBrainNudge) {
            GlassChip(
                text = PHONE_BRAIN_NUDGE,
                selected = false,
                onClick = onOpenPhoneBrainSettings,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
            )
        }
        AgentBar(
            input = input,
            focusRequester = focusRequester,
            composerOpen = state.composerOpen,
            onFocused = onOpenComposer,
            onSubmit = onSubmit,
            onMic = onMic,
            onLongPress = onLongPressBar,
            voicePhase = voicePhase,
            voicePartial = voicePartial,
            voiceLevel = voiceLevel,
            onTalkMode = onTalkMode,
            onBargeIn = onBargeIn,
            modifier = Modifier.padding(bottom = if (showTalkHint) 0.dp else 12.dp),
        )
        if (showTalkHint) {
            Text(
                "Long-press the mic to talk",
                color = g.fgMuted,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = 4.dp, bottom = 10.dp),
            )
        }
    }
}

/**
 * "Phone ▾" at the top of an open thread: tap to pick Phone, or Cloud agent (agy) when enabled. The dot shows relay
 * health: green READY, amber STARTING, grey otherwise.
 */
@Composable
private fun BrainChip(
    brain: Brain,
    choices: List<Brain>,
    health: RelayHealth,
    onSelect: (Brain) -> Unit,
    modifier: Modifier = Modifier,
) {
    val g = LocalGlass.current
    var open by remember { mutableStateOf(false) }
    val dot = when (health) {
        RelayHealth.READY -> Color(0xFF3DD68C)
        RelayHealth.STARTING -> Color(0xFFF5A524)
        else -> g.fgMuted.copy(alpha = 0.6f)
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GlassPill(
            onClick = { open = !open },
            contentPadding = PaddingValues(horizontal = 14.dp),
            modifier = Modifier.semantics { contentDescription = "Brain: ${brainLabel(brain)}, agy relay ${health.name.lowercase()}" },
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(8.dp))
            Text(brainLabel(brain), color = g.fg, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(4.dp))
            Text(if (open) "▴" else "▾", color = g.fgMuted, fontSize = 11.sp)
        }
        if (open) {
            for (b in choices) {
                GlassChip(
                    text = brainLabel(b),
                    selected = b == brain,
                    onClick = {
                        onSelect(b)
                        open = false
                    },
                )
            }
        }
    }
}

internal fun brainLabel(brain: Brain): String = when (brain) {
    Brain.PHONE -> "Phone"
    Brain.AGY -> "Cloud agent (agy)"
}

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
