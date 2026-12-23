package com.prajanova.agent.ui.chat

import com.prajanova.agent.core.PHONE_BRAIN_NUDGE

import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.PhoneBrainSettings

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.ui.design.GlassChip
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.GlassPill
import com.prajanova.agent.ui.models.NovaDialog
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaGlow
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.design.LocalGlass
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.VoicePhase
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.prajanova.agent.core.ChatEntity
import com.prajanova.agent.ui.talk.TalkScreen

private const val TEMPORARY_CHAT_PATH =
    "M5 4h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H8l-4 3V6a2 2 0 0 1 2-2z"

private val TemporaryChatStroke = Stroke(
    width = 1.5f,
    cap = StrokeCap.Round,
    join = StrokeJoin.Round,
    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.2f, 2.4f), 0f),
)

private enum class HomeOverlay { None, Sidebar, Search }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    vm: ChatViewModel,
    phoneBrain: PhoneBrainSettings,
    settings: LauncherSettings = LauncherSettings(),
    voiceProvider: () -> VoiceController,
    voiceIfCreated: () -> VoiceController? = { null },
    isVoicePackReady: () -> Boolean = { true },
    onNeedVoiceSetup: (() -> Unit)? = null,
    onOpenVoiceSettings: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenModelSettings: (String) -> Unit = {},
    onOpenLibrary: () -> Unit = {},
    onOpenAssistants: () -> Unit = {},
    onOpenScheduled: () -> Unit = {},
    onOpenCustomise: () -> Unit = {},
    onOpenNotebook: () -> Unit = {},
    openSidebarInitially: Boolean = false,
    onRequestPermission: (Long, String) -> Unit,
    newScan: () -> android.net.Uri,
) {
    val state by vm.state.collectAsState()
    val resets by vm.inputResets.collectAsState()
    val input = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var voice by remember { mutableStateOf(voiceIfCreated()) }
    var readingTurnId by remember { mutableStateOf<Long?>(null) }
    var overlay by rememberSaveable {
        mutableStateOf(if (openSidebarInitially) HomeOverlay.Sidebar else HomeOverlay.None)
    }
    var mode by rememberSaveable { mutableStateOf<ComposerMode?>(null) }
    var confirmDeleteChat by remember { mutableStateOf(false) }
    var confirmUseHosted by remember { mutableStateOf(false) }
    val savedChats by vm.chats.collectAsState()
    val chats = remember(savedChats) {
        savedChats.map { it.toChatEntry() }
    }
    val startNewChat: () -> Unit = {
        mode = null
        voice?.stop()
        vm.closeThread()
    }
    fun openOverlay(next: HomeOverlay) {
        if (next != HomeOverlay.Search) keyboard?.hide()
        focusManager.clearFocus()
        if (state.composerOpen) vm.closeComposer()
        overlay = next
    }
    fun closeSearchToSidebar() {
        keyboard?.hide()
        focusManager.clearFocus()
        overlay = HomeOverlay.Sidebar
    }
    fun closeOverlay() {
        keyboard?.hide()
        focusManager.clearFocus()
        overlay = HomeOverlay.None
    }
    fun selectChat(id: String) {
        closeOverlay()
        if (id != state.chatId) {
            mode = null
            voice?.stop()
        }
        vm.openChat(id)
    }
    val zeroLevel = remember { MutableStateFlow(0f) }
    val voicePhase = voice?.let { it.phase.collectAsState().value } ?: VoicePhase.Idle
    val voicePartial = voice?.let { it.partial.collectAsState().value } ?: ""
    val voiceLevelFlow = voice?.level ?: zeroLevel
    val voiceOutputLevelFlow = voice?.outputLevel ?: zeroLevel
    val talkMode = voice?.let { it.talkMode.collectAsState().value } ?: false
    val voiceMessage = voice?.let { it.message.collectAsState().value }
    val readingAloud = voice?.let { it.readingAloud.collectAsState().value } ?: false
    val talkBaseLong = remember(talkMode) {
        if (talkMode) state.thread.lastOrNull()?.turnId ?: 0L else 0L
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
        (voice ?: voiceProvider().also { voice = it }).also {
            it.attach(vm, requestMicPermission)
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

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val current = voice ?: voiceIfCreated()?.also { voice = it }
                current?.attach(vm, requestMicPermission)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
        if (!isVoicePackReady() && onNeedVoiceSetup != null) {
            onNeedVoiceSetup()
            return
        }
        ensureVoice().tapMic()
    }

    fun onTalkMode() {
        keyboard?.hide()
        focusManager.clearFocus()
        if (!isVoicePackReady() && onNeedVoiceSetup != null) {
            onNeedVoiceSetup()
            return
        }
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
    LaunchedEffect(state.composerOpen) {
        if (state.composerOpen) {
            try { focusRequester.requestFocus() } catch (_: IllegalStateException) {}
            keyboard?.show()
        } else if (overlay != HomeOverlay.Search) {
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }
    // Back while the keyboard is up is taken by the IME; treat the keyboard closing as leaving the composer.
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeWasVisible && !imeVisible && state.composerOpen) vm.closeComposer()
        imeWasVisible = imeVisible
    }
    BackHandler(enabled = state.thread.isNotEmpty() && !state.composerOpen) { vm.closeThread() }
    BackHandler(enabled = state.composerOpen) { vm.closeComposer() }
    BackHandler(enabled = overlay == HomeOverlay.Sidebar) { closeOverlay() }
    BackHandler(enabled = overlay == HomeOverlay.Search) { closeSearchToSidebar() }
    BackHandler(enabled = talkMode) { voice?.endTalkMode() }

    Box(Modifier.fillMaxSize().background(NovaColors.surface)) {
        NovaGlow(Modifier.align(Alignment.BottomCenter))

        val overlayOpen = overlay != HomeOverlay.None
        Box(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .focusProperties { canFocus = !overlayOpen }
                .then(if (overlayOpen) Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier),
        ) {
            HomeContent(
                state = state,
                phoneBrain = phoneBrain,
                settings = settings,
                onUsePhone = { vm.setChatBrain(ChatStore.BRAIN_PHONE) },
                onUseHosted = {
                    if (state.thread.isNotEmpty() && state.chatBrain != ChatStore.BRAIN_HOSTED) {
                        confirmUseHosted = true
                    } else {
                        vm.setChatBrain(ChatStore.BRAIN_HOSTED)
                    }
                },
                input = input,
                focusRequester = focusRequester,
                mode = mode,
                onModeChange = { mode = it },
                overlayOpen = overlayOpen,
                talkMode = talkMode,
                voicePhase = voicePhase,
                voicePartial = voicePartial,
                voiceLevel = voiceLevelFlow,
                voiceMessage = voiceMessage,
                onOpenMenu = { openOverlay(HomeOverlay.Sidebar) },
                onOpenSettings = onOpenSettings,
                onOpenModelSettings = onOpenModelSettings,
                onNewChat = startNewChat,
                onDeleteChat = { confirmDeleteChat = true },
                onOpenComposer = vm::openComposer,
                onCloseComposer = vm::closeComposer,
                onSubmit = vm::onSubmit,
                onMic = ::onMicTap,
                onTalkMode = ::onTalkMode,
                onBargeIn = { voice?.bargeIn() },
                onRetry = vm::onRetry,
                onConfirm = vm::onConfirm,
                onCancelCard = vm::onCancelCard,
                onPickContact = vm::onPickContact,
                onRequestPermission = onRequestPermission,
                onFailureAction = vm::onFailureAction,
                onOpenPhoneBrainSettings = vm::onOpenPhoneBrainSettings,
                onOpenVoiceSettings = onOpenVoiceSettings,
                readingTurnId = if (readingAloud) readingTurnId else null,
                onReadAloud = { turnId, text ->
                    readingTurnId = turnId
                    ensureVoice().readAloud(text)
                },
                onStopReading = {
                    voice?.stop()
                },
                attach = remember(vm) { AttachActions(newScan, vm::attach, vm::removeAttachment, vm::summariseAttachment) },
            )
        }

        AnimatedVisibility(
            visible = overlay == HomeOverlay.Sidebar,
            enter = slideInHorizontally(
                animationSpec = tween(durationMillis = 220, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)),
                initialOffsetX = { -it },
            ),
            exit = slideOutHorizontally(
                animationSpec = tween(durationMillis = 150, easing = CubicBezierEasing(0.3f, 0f, 1f, 1f)),
                targetOffsetX = { -it },
            ),
        ) {
            Sidebar(
                chats = chats,
                onClose = ::closeOverlay,
                onOpenSearch = { openOverlay(HomeOverlay.Search) },
                onSelectChat = ::selectChat,
                onOpenLibrary = {
                    closeOverlay()
                    onOpenLibrary()
                },
                onOpenAssistants = {
                    closeOverlay()
                    onOpenAssistants()
                },
                onOpenScheduled = {
                    closeOverlay()
                    onOpenScheduled()
                },
                onOpenCustomise = {
                    closeOverlay()
                    onOpenCustomise()
                },
                onOpenNotebook = {
                    closeOverlay()
                    onOpenNotebook()
                },
                onOpenSettings = {
                    closeOverlay()
                    onOpenSettings()
                },
                onNewChat = {
                    closeOverlay()
                    startNewChat()
                },
                modifier = if (overlay != HomeOverlay.Sidebar) {
                    Modifier.clearAndSetSemantics { hideFromAccessibility() }
                } else {
                    Modifier
                },
            )
        }

        if (overlay == HomeOverlay.Search) {
            SearchChats(
                chats = chats,
                onSearch = { q -> vm.searchChats(q).map { it.toChatEntry() } },
                onBack = ::closeSearchToSidebar,
                onSelectChat = ::selectChat,
            )
        }

        if (confirmDeleteChat) {
            NovaDialog(
                title = "Delete this chat?",
                message = "It will be removed from this phone.",
                onDismiss = { confirmDeleteChat = false },
                dismissText = "Cancel",
                confirmText = "Delete",
                onConfirm = {
                    confirmDeleteChat = false
                    mode = null
                    voice?.stop()
                    vm.deleteChat()
                },
                destructiveConfirm = true,
            )
        }

        if (confirmUseHosted) {
            NovaDialog(
                title = "Send this chat to ${settings.hostedModel}?",
                message = "Earlier messages in this chat, including what NovaAgent read for them, will be sent to ${settings.hostedModel}.",
                onDismiss = { confirmUseHosted = false },
                dismissText = "Cancel",
                confirmText = "Send to ${settings.hostedModel}",
                onConfirm = {
                    confirmUseHosted = false
                    vm.setChatBrain(ChatStore.BRAIN_HOSTED)
                },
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
                onConfirm = vm::onConfirm,
                onCancelCard = vm::onCancelCard,
                onPickContact = vm::onPickContact,
                onRequestPermission = onRequestPermission,
                onRetry = vm::onRetry,
                onFailureAction = vm::onFailureAction,
            )
        }
    }
}

@Composable
private fun HomeContent(
    state: HomeUiState,
    phoneBrain: PhoneBrainSettings,
    settings: LauncherSettings,
    onUsePhone: () -> Unit,
    onUseHosted: () -> Unit,
    input: TextFieldState,
    focusRequester: FocusRequester,
    mode: ComposerMode?,
    onModeChange: (ComposerMode?) -> Unit,
    overlayOpen: Boolean,
    talkMode: Boolean,
    voicePhase: VoicePhase,
    voicePartial: String,
    voiceLevel: StateFlow<Float>,
    voiceMessage: String?,
    onOpenMenu: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenModelSettings: (String) -> Unit = {},
    onNewChat: () -> Unit,
    onDeleteChat: () -> Unit = {},
    onOpenComposer: () -> Unit,
    onCloseComposer: () -> Unit,
    onSubmit: () -> Unit,
    onMic: () -> Unit,
    onTalkMode: () -> Unit,
    onBargeIn: () -> Unit,
    onRetry: (Long) -> Unit,
    onConfirm: (Long) -> Unit,
    onCancelCard: (Long) -> Unit,
    onPickContact: (Long, ContactOption) -> Unit,
    onRequestPermission: (Long, String) -> Unit,
    onFailureAction: (TurnAction) -> Unit = {},
    onOpenPhoneBrainSettings: () -> Unit = {},
    onOpenVoiceSettings: () -> Unit = {},
    readingTurnId: Long? = null,
    onReadAloud: (Long, String) -> Unit = { _, _ -> },
    onStopReading: () -> Unit = {},
    attach: AttachActions,
) {
    val composerOpen by rememberUpdatedState(state.composerOpen)
    val closeComposer by rememberUpdatedState(onCloseComposer)
    val g = LocalGlass.current
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var attachMenu by remember { mutableStateOf(false) }
    val composerAttach = remember(attach) {
        AttachActions(
            newScan = attach.newScan,
            attach = attach.attach,
            remove = attach.remove,
            summarise = {
                onModeChange(null)
                attach.summarise()
            },
        )
    }
    var hadThread by remember { mutableStateOf(state.thread.isNotEmpty()) }
    LaunchedEffect(state.thread.isNotEmpty()) {
        if (hadThread && state.thread.isEmpty()) onModeChange(null)
        hadThread = state.thread.isNotEmpty()
    }
    BackHandler(enabled = mode != null && !state.composerOpen && state.thread.isEmpty() && !talkMode && !attachMenu && !overlayOpen) {
        onModeChange(null)
    }
    val showSuggestions = mode == null &&
        state.composerOpen &&
        state.thread.isEmpty() &&
        input.text.isBlank() &&
        voicePhase == VoicePhase.Idle &&
        !attachMenu &&
        !state.attaching &&
        state.attachment == null &&
        state.attachError == null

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
    // A tool card is scrolled into view once, then the thread holds still until it's answered,
    // so streamed text can't slide the buttons under a finger.
    LaunchedEffect(state.toolCardPending) {
        if (state.toolCardPending) {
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
                detectTapGestures(onTap = { if (composerOpen) closeComposer() })
            },
    ) {
        val streamRunning = (state.card as? AgentCard.Stream)?.let { it.running && it.toolCard == null } == true
        val replyRunning = state.card is AgentCard.Working || streamRunning
        TopBar(
            thread = state.thread,
            chatBrain = state.chatBrain,
            replyRunning = replyRunning,
            phoneBrain = phoneBrain,
            settings = settings,
            onUsePhone = onUsePhone,
            onUseHosted = onUseHosted,
            onOpenMenu = onOpenMenu,
            onNewChat = onNewChat,
            onDeleteChat = onDeleteChat,
            onOpenSettings = onOpenSettings,
            onOpenModelSettings = onOpenModelSettings,
        )

        val latestAgentTurnId = (state.thread.lastOrNull { it is ThreadItem.AgentItem } as? ThreadItem.AgentItem)?.turnId
        if (state.thread.isNotEmpty()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp),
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
                            UserBubble(item.text, attachment = item.attachment)
                        }
                        is ThreadItem.AgentItem -> AgentCardView(
                            card = item.card,
                            actionable = item.turnId == state.actionableTurnId,
                            onConfirm = { onConfirm(item.turnId) },
                            onCancel = { onCancelCard(item.turnId) },
                            onPickContact = { onPickContact(item.turnId, it) },
                            onRequestPermission = { perm -> onRequestPermission(item.turnId, perm) },
                            onRetry = { onRetry(item.turnId) },
                            onFailureAction = onFailureAction,
                            inChat = true,
                            isLatest = item.turnId == latestAgentTurnId,
                            readingAloud = item.turnId == readingTurnId,
                            onReadAloud = { text -> onReadAloud(item.turnId, text) },
                            onStopReading = onStopReading,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        } else {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                contentAlignment = if (mode == null && showSuggestions) Alignment.BottomCenter else Alignment.Center,
            ) {
                val activeMode = mode
                if (activeMode != null) {
                    ComposerModeContent(
                        mode = activeMode,
                        onSelectStarter = { prompt ->
                            input.setTextAndPlaceCursorAtEnd(prompt)
                            onOpenComposer()
                        },
                    )
                } else if (showSuggestions) {
                    SuggestionList(
                        onSelect = { prompt -> input.setTextAndPlaceCursorAtEnd(prompt) },
                        modifier = Modifier
                            .padding(bottom = 16.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                } else if (!state.composerOpen) {
                    Text(
                        "What can I help with?",
                        style = NovaType.headlineLg,
                        color = NovaColors.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading() },
                    )
                }
            }
        }

        if (voiceMessage != null) {
            GlassPill(
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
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
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
            )
        } else if (state.voiceNote != null) {
            GlassChip(
                text = "${state.voiceNote} Voice settings",
                selected = false,
                onClick = onOpenVoiceSettings,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
            )
        }
        fun startPrompt(icon: ImageVector) {
            if (input.text.isBlank()) input.setTextAndPlaceCursorAtEnd(PROMPT_SUGGESTIONS.first { it.icon == icon }.prompt)
            onOpenComposer()
        }
        AttachRow(
            state = state,
            menuOpen = attachMenu,
            onMenuClose = { attachMenu = false },
            actions = composerAttach,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
            onMakeWidget = { onModeChange(ComposerMode.WIDGET) },
            onCreateImages = { startPrompt(GlassIcons.Image) },
            onCreateVideo = { onModeChange(ComposerMode.VIDEO) },
            onCreateMusic = { onModeChange(ComposerMode.MUSIC) },
            onDeepResearch = { onModeChange(ComposerMode.RESEARCH) },
        )
        mode?.let { activeMode ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            ) {
                ModeChip(
                    mode = activeMode,
                    onClear = { onModeChange(null) },
                )
            }
        }
        val canStopReply = (state.card as? AgentCard.Working)?.canStop ?: streamRunning
        AgentBar(
            onAttach = {
                if (!attachMenu) {
                    keyboard?.hide()
                    focusManager.clearFocus()
                    if (state.composerOpen) onCloseComposer()
                    attachMenu = true
                }
            },
            input = input,
            focusRequester = focusRequester,
            composerOpen = state.composerOpen,
            onFocused = onOpenComposer,
            onSubmit = {
                if (input.text.isNotBlank() || (state.attachment != null && state.attachmentIsNew)) {
                    onModeChange(null)
                }
                onSubmit()
            },
            onMic = onMic,
            voicePhase = voicePhase,
            voicePartial = voicePartial,
            voiceLevel = voiceLevel,
            onTalkMode = onTalkMode,
            onBargeIn = onBargeIn,
            replyRunning = replyRunning,
            canStop = canStopReply,
            onStop = { latestAgentTurnId?.let(onCancelCard) },
            placeholderText = mode?.placeholder ?: "Ask NovaAgent",
            attachContentDescription = mode?.attachDescription ?: "Add attachment",
            attachment = state.attachment,
            attachmentIsNew = state.attachmentIsNew,
            attaching = state.attaching,
            onRemoveAttachment = composerAttach.remove,
            micAvailable = state.micVisible,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
        )
    }
}

@Composable
private fun TopBar(
    thread: List<ThreadItem>,
    chatBrain: String,
    replyRunning: Boolean,
    phoneBrain: PhoneBrainSettings,
    settings: LauncherSettings,
    onUsePhone: () -> Unit,
    onUseHosted: () -> Unit,
    onOpenMenu: () -> Unit,
    onNewChat: () -> Unit,
    onDeleteChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenModelSettings: (String) -> Unit,
) {
    val hasThread = thread.isNotEmpty()
    var modelMenuOpen by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onOpenMenu),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Menu,
                contentDescription = "Open menu",
                tint = NovaColors.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        Box {
            Row(
                Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (modelMenuOpen) "Close model menu" else "Open model menu",
                        onClick = { modelMenuOpen = !modelMenuOpen },
                    )
                    .semantics {
                        stateDescription = if (modelMenuOpen) "Expanded" else "Collapsed"
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val chipLabel = if (chatBrain == ChatStore.BRAIN_HOSTED && settings.hostedModel.isNotBlank()) {
                    settings.hostedModel
                } else {
                    "Auto"
                }
                Text("NovaAgent", style = NovaType.titleMd, color = NovaColors.onSurface)
                Text(
                    chipLabel,
                    style = NovaType.titleMd,
                    color = NovaColors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    GlassIcons.ChevronDown,
                    contentDescription = null,
                    tint = NovaColors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            ModelPickerMenu(
                expanded = modelMenuOpen,
                onDismiss = { modelMenuOpen = false },
                phoneBrain = phoneBrain,
                settings = settings,
                chatBrain = chatBrain,
                onUsePhone = onUsePhone,
                onUseHosted = onUseHosted,
                replyRunning = replyRunning,
                onOpenModelSettings = onOpenModelSettings,
            )
        }
        Spacer(Modifier.weight(1f))
        if (hasThread) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onNewChat),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    GlassIcons.EditSquare,
                    contentDescription = "New chat",
                    tint = NovaColors.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            var chatMenuOpen by remember { mutableStateOf(false) }
            val shareText = remember(thread) { formatThreadForShare(thread) }
            Box {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = if (chatMenuOpen) "Close chat options" else "Open chat options",
                            onClick = { chatMenuOpen = !chatMenuOpen },
                        )
                        .semantics {
                            stateDescription = if (chatMenuOpen) "Expanded" else "Collapsed"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        GlassIcons.MoreVert,
                        contentDescription = "Chat options",
                        tint = NovaColors.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                ChatMenu(
                    expanded = chatMenuOpen,
                    onDismiss = { chatMenuOpen = false },
                    shareText = shareText,
                    onDelete = onDeleteChat,
                )
            }
        } else {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(enabled = false, role = Role.Button, onClick = {})
                    .semantics { contentDescription = "Temporary chat" },
                contentAlignment = Alignment.Center,
            ) {
                TemporaryChatIcon(tint = NovaColors.onSurface, modifier = Modifier.size(20.dp))
            }
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onOpenSettings)
                    .semantics { contentDescription = "Account and settings" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(NovaColors.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("D", style = NovaType.labelLg, color = NovaColors.onPrimary)
                }
            }
        }
    }
}

@Composable
private fun TemporaryChatIcon(tint: Color, modifier: Modifier = Modifier) {
    val path = remember { PathParser().parsePathString(TEMPORARY_CHAT_PATH).toPath() }
    Canvas(modifier) {
        scale(scaleX = size.width / 24f, scaleY = size.height / 24f, pivot = Offset.Zero) {
            drawPath(path = path, color = tint, style = TemporaryChatStroke)
        }
    }
}

private val CHAT_DAY_MONTH = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val CHAT_DAY_MONTH_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

private fun ChatEntity.toChatEntry(): ChatEntry =
    ChatEntry(id = id, title = title, dateLabel = formatChatDate(updatedAt))

internal fun formatChatDate(
    updatedAt: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
): String {
    val date = Instant.ofEpochMilli(updatedAt).atZone(zone).toLocalDate()
    return when (date) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> date.format(if (date.year == today.year) CHAT_DAY_MONTH else CHAT_DAY_MONTH_YEAR)
    }
}

private data class PromptSuggestion(
    val icon: ImageVector,
    val label: String,
    val prompt: String,
)

private val PROMPT_SUGGESTIONS = listOf(
    PromptSuggestion(GlassIcons.Widgets, "Make a widget", "Make a widget that "),
    PromptSuggestion(GlassIcons.Image, "Create an image", "Create an image of "),
    PromptSuggestion(GlassIcons.Search, "Research a topic", "Research "),
    PromptSuggestion(GlassIcons.Calendar, "Plan my day", "Plan my day"),
)

@Composable
private fun SuggestionList(
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (item in PROMPT_SUGGESTIONS) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .clickable(role = Role.Button) { onSelect(item.prompt) }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    item.icon,
                    contentDescription = null,
                    tint = NovaColors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(16.dp))
                Text(
                    item.label,
                    style = NovaType.bodyLg,
                    color = NovaColors.onSurface,
                )
            }
        }
    }
}
