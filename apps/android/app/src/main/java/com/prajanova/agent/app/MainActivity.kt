package com.prajanova.agent.app

import android.Manifest
import android.graphics.Color.TRANSPARENT
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.prajanova.agent.host.phone.ACCESSIBILITY_PERMISSION
import com.prajanova.agent.host.apptools.notifications.NOTIFICATION_ACCESS_PERMISSION
import com.prajanova.agent.host.phone.DND_ACCESS_GRANT
import com.prajanova.agent.host.phone.SHIZUKU_PERMISSION
import com.prajanova.agent.host.phone.WRITE_SETTINGS_GRANT
import com.prajanova.agent.core.Theme
import com.prajanova.agent.ui.chat.openManageAllFiles
import com.prajanova.agent.ui.chat.AgentCard
import com.prajanova.agent.ui.chat.HomeScreen
import com.prajanova.agent.ui.chat.ChatViewModel
import com.prajanova.agent.ui.chat.ThreadItem
import com.prajanova.agent.ui.library.AssistantsScreen
import com.prajanova.agent.ui.library.LibraryContent
import com.prajanova.agent.ui.library.LibraryScreen
import com.prajanova.agent.ui.library.NotebookScreen
import com.prajanova.agent.ui.models.MarketplaceHomeScreen
import com.prajanova.agent.ui.models.MarketplaceScreen
import com.prajanova.agent.ui.models.McpServersScreen
import com.prajanova.agent.ui.models.ModelSettingsScreen
import com.prajanova.agent.ui.onboarding.OnboardingScreen
import com.prajanova.agent.ui.settings.CustomiseScreen
import com.prajanova.agent.ui.settings.CustomiseTab
import com.prajanova.agent.ui.settings.ConnectLocalLlmScreen
import com.prajanova.agent.ui.settings.HfTokenScreen
import com.prajanova.agent.ui.settings.LicensesScreen
import com.prajanova.agent.ui.settings.MemoryScreen
import com.prajanova.agent.ui.settings.PhoneControlsScreen
import com.prajanova.agent.ui.settings.ScheduledScreen
import com.prajanova.agent.ui.settings.ScheduledTaskScreen
import com.prajanova.agent.ui.settings.SettingsScreen
import com.prajanova.agent.ui.settings.TurnOnScreenControlScreen
import com.prajanova.agent.ui.settings.VoiceSettingsScreen
import com.prajanova.agent.ui.settings.VoiceSetupScreen
import com.prajanova.agent.voice.models.PackState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.ui.settings.openAccessibilitySettings
import com.prajanova.agent.ui.settings.openDndAccessSettings
import com.prajanova.agent.ui.settings.openNotificationListenerSettings
import com.prajanova.agent.ui.settings.openWriteSettings
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.prajanova.agent.core.Memory
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.ui.chat.VoiceSettings

class MainActivity : ComponentActivity() {
    private val vm: ChatViewModel get() = AppGraph.chatViewModel

    companion object {
        /** A back-stack entry to open, such as "scheduled_task:12" (see [routeFromString]). */
        const val EXTRA_ROUTE = "com.prajanova.agent.ROUTE"
    }

    /** A route asked for from outside the app (the Today widget), until it is opened. */
    private val requestedRoute = MutableStateFlow<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestedRoute.value = intent.getStringExtra(EXTRA_ROUTE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) requestedRoute.value = intent?.getStringExtra(EXTRA_ROUTE)
        enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), SystemBarStyle.dark(TRANSPARENT))
        setContent {
            val state by vm.state.collectAsState()
            var pendingPermissionTurnId by rememberSaveable { mutableStateOf<Long?>(null) }
            var lastAutoPromptedKey by rememberSaveable { mutableStateOf<String?>(null) }
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission(),
            ) { granted ->
                val turnId = pendingPermissionTurnId
                pendingPermissionTurnId = null
                if (turnId != null) vm.onPermissionResult(turnId, granted)
            }
            val actionableItem = state.actionableTurnId?.let { id ->
                state.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == id } as? ThreadItem.AgentItem
            }
            LaunchedEffect(actionableItem?.turnId, actionableItem?.card) {
                val key = autoPromptKey(actionableItem)
                if (key == null) {
                    lastAutoPromptedKey = null
                } else {
                    val serialized = "${key.first}:${key.third}:${key.second}"
                    if (lastAutoPromptedKey != serialized) {
                        lastAutoPromptedKey = serialized
                        pendingPermissionTurnId = key.first
                        permissionLauncher.launch(key.second)
                    }
                }
            }

            var backStack by rememberSaveable(stateSaver = BackStackSaver) { mutableStateOf(emptyList<AppRoute>()) }
            var customiseTab by rememberSaveable { mutableStateOf(CustomiseTab.Connectors) }
            var openSidebarOnHome by rememberSaveable { mutableStateOf(false) }
            var voiceSetupDismissed by rememberSaveable { mutableStateOf(false) }

            val routeRequest by requestedRoute.collectAsState()
            LaunchedEffect(routeRequest) {
                val route = routeRequest?.let(::routeFromString) ?: return@LaunchedEffect
                openSidebarOnHome = false
                backStack = when (route) {
                    is AppRoute.ScheduledTask -> listOf(AppRoute.Scheduled, route)
                    else -> listOf(route)
                }
                requestedRoute.value = null
            }

            fun push(route: AppRoute) {
                openSidebarOnHome = false
                if (backStack.lastOrNull() != route) {
                    backStack = backStack + route
                }
            }

            fun pop() {
                if (backStack.isNotEmpty()) {
                    backStack = backStack.dropLast(1)
                }
            }

            fun popToChat() {
                openSidebarOnHome = false
                backStack = emptyList()
            }

            fun popToMenu() {
                openSidebarOnHome = true
                backStack = emptyList()
            }

            // "Open Settings" on the download card and the agent bar chip open Models directly.
            LaunchedEffect(Unit) {
                vm.openPhoneBrainSettings.collect {
                    push(AppRoute.MarketplaceModels)
                }
            }

            NovaTheme(theme = Theme.BLACK, fontScale = state.settings.fontScale) {
                val onboardingDone by remember {
                    AppGraph.settingsRepository.settings.map { it.onboardingDone }
                }.collectAsState(initial = null)
                val (showScreenControlPrompt, dismissScreenControlPrompt) =
                    rememberStartupScreenControlPrompt(onboardingDone)
                when (onboardingDone) {
                    null -> Box(Modifier.fillMaxSize().background(NovaColors.surface))
                    false -> OnboardingScreen(
                        phoneBrain = AppGraph.phoneBrainSettings,
                        onFinish = {
                            lifecycleScope.launch {
                                AppGraph.settingsRepository.setOnboardingDone(true)
                            }
                        },
                    )
                    true -> if (showScreenControlPrompt) {
                        TurnOnScreenControlScreen(
                            onContinue = { openAccessibilitySettings(this@MainActivity) },
                            onNotNow = dismissScreenControlPrompt,
                        )
                    } else {
                        if (backStack.isNotEmpty()) {
                            BackHandler { pop() }
                        }
                        when (val route = backStack.lastOrNull()) {
                            AppRoute.Settings -> SettingsScreen(
                                settings = state.settings,
                                repo = AppGraph.settingsRepository,
                                onBack = ::pop,
                                onOpenModels = { push(AppRoute.Marketplace) },
                                onOpenConnectLlm = { push(AppRoute.ConnectLocalLlm) },
                                onOpenHfToken = { push(AppRoute.HfToken) },
                                hfTokenSet = AppGraph.hfToken.isSet,
                                onOpenMemory = { push(AppRoute.Memory) },
                                onOpenVoice = { push(AppRoute.VoiceSettings) },
                                onOpenPhoneControls = { push(AppRoute.PhoneControls) },
                                onOpenLicenses = { push(AppRoute.Licenses) },
                            )
                            AppRoute.ConnectLocalLlm -> ConnectLocalLlmScreen(
                                settings = state.settings,
                                repo = AppGraph.settingsRepository,
                                secretStore = AppGraph.secretStore,
                                onRemove = AppGraph::removeHostedConnection,
                                onBack = ::pop,
                            )
                            AppRoute.HfToken -> HfTokenScreen(
                                store = AppGraph.hfToken,
                                onBack = ::pop,
                            )
                            AppRoute.Marketplace -> MarketplaceHomeScreen(
                                phoneBrain = AppGraph.phoneBrainSettings,
                                voiceModels = AppGraph.modelManager,
                                onOpenModels = { push(AppRoute.MarketplaceModels) },
                                onOpenMcp = { push(AppRoute.McpServers) },
                                onBack = ::pop,
                            )
                            AppRoute.MarketplaceModels -> MarketplaceScreen(
                                hfTokenSet = AppGraph.hfToken.isSet,
                                onOpenHfToken = { push(AppRoute.HfToken) },
                                phoneBrain = AppGraph.phoneBrainSettings,
                                voiceModels = AppGraph.modelManager,
                                hfCatalog = AppGraph.hfCatalog,
                                memoryGate = AppGraph.memoryGate,
                                totalRamBytes = AppGraph.totalRamBytes(),
                                onBack = ::pop,
                            )
                            AppRoute.McpServers -> McpServersScreen(
                                onBack = ::pop,
                            )
                            is AppRoute.ModelSettings -> ModelSettingsScreen(
                                modelId = route.modelId,
                                brainOptions = remember(route.modelId) { AppGraph.settingsRepository.brainFor(route.modelId) },
                                phoneBrain = AppGraph.phoneBrainSettings,
                                memoryGate = AppGraph.memoryGate,
                                onSave = { AppGraph.setBrainOptions(route.modelId, it) },
                                onBack = ::pop,
                            )
                            AppRoute.VoiceSettings -> {
                                val packState by AppGraph.modelManager.pack.collectAsState()
                                val kwsState by remember {
                                    AppGraph.modelManager.state(VoiceModelId.KWS_EN)
                                }.collectAsState()
                                VoiceSettingsScreen(
                                    settings = state.settings,
                                    repo = AppGraph.settingsRepository,
                                    packState = packState,
                                    kwsState = kwsState,
                                    isKwsReady = { AppGraph.modelManager.ready(VoiceModelId.KWS_EN) != null },
                                    onDownloadPack = { lifecycleScope.launch { AppGraph.modelManager.downloadPack() } },
                                    onDeletePack = { lifecycleScope.launch { AppGraph.modelManager.deletePack() } },
                                    onDownloadKws = {
                                        AppGraph.modelManager.download(VoiceModelId.KWS_EN)
                                        AppGraph.modelManager.state(VoiceModelId.KWS_EN).value
                                    },
                                    onStartWake = { VoiceService.start(this@MainActivity) },
                                    onStopWake = {
                                        AppGraph.bubbleControllerIfCreated()?.stop()
                                        VoiceService.stop(this@MainActivity)
                                    },
                                    onPreviewVoice = { s -> AppGraph.voiceController.previewVoice(s) },
                                    actionScope = lifecycleScope,
                                    onBack = ::pop,
                                )
                            }
                            AppRoute.VoiceSetup -> {
                                val packState by AppGraph.modelManager.pack.collectAsState()
                                VoiceSetupScreen(
                                    packState = packState,
                                    onDownload = { lifecycleScope.launch { AppGraph.modelManager.downloadPack() } },
                                    onReady = ::pop,
                                    onNotNow = {
                                        voiceSetupDismissed = true
                                        pop()
                                    },
                                )
                            }
                            AppRoute.Memory -> MemoryScreen(
                                memory = AppGraph.memory,
                                onBack = ::pop,
                            )
                            AppRoute.PhoneControls -> PhoneControlsScreen(
                                onBack = ::pop,
                            )
                            AppRoute.Licenses -> LicensesScreen(
                                onBack = ::pop,
                            )
                            AppRoute.Library -> LibraryScreen(
                                content = LibraryContent(),
                                onMenu = ::popToMenu,
                                onCreateSomething = ::popToChat,
                            )
                            AppRoute.Assistants -> AssistantsScreen(
                                onMenu = ::popToMenu,
                            )
                            AppRoute.Notebook -> NotebookScreen(
                                title = "New notebook",
                                onBack = ::pop,
                            )
                            AppRoute.Customise -> CustomiseScreen(
                                selectedTab = customiseTab,
                                onSelectTab = { customiseTab = it },
                                skills = AppGraph.skills.skills,
                                onMenu = ::popToMenu,
                                onOpenPhoneControls = { push(AppRoute.PhoneControls) },
                            )
                            AppRoute.Scheduled -> ScheduledScreen(
                                tasks = AppGraph.taskScheduler,
                                onMenu = ::popToMenu,
                                onTaskClick = { id -> push(AppRoute.ScheduledTask(id)) },
                                onAskNova = ::popToChat,
                            )
                            is AppRoute.ScheduledTask -> ScheduledTaskScreen(
                                taskId = route.taskId,
                                tasks = AppGraph.taskScheduler,
                                onBack = ::pop,
                            )
                            null -> HomeScreen(
                                vm = vm,
                                phoneBrain = AppGraph.phoneBrainSettings,
                                settings = state.settings,
                                voiceProvider = { AppGraph.voiceController },
                                voiceIfCreated = AppGraph::voiceControllerIfCreated,
                                isVoicePackReady = { voiceSetupDismissed || AppGraph.modelManager.pack.value is PackState.Ready },
                                onNeedVoiceSetup = { push(AppRoute.VoiceSetup) },
                                onOpenSettings = { push(AppRoute.Settings) },
                                onOpenModelSettings = { id -> push(AppRoute.ModelSettings(id)) },
                                onOpenLibrary = { push(AppRoute.Library) },
                                onOpenAssistants = { push(AppRoute.Assistants) },
                                onOpenScheduled = { push(AppRoute.Scheduled) },
                                onOpenCustomise = {
                                    customiseTab = CustomiseTab.Connectors
                                    push(AppRoute.Customise)
                                },
                                onOpenNotebook = { push(AppRoute.Notebook) },
                                openSidebarInitially = openSidebarOnHome,
                                newScan = AppGraph.attachments::newScan,
                                onRequestPermission = { turnId, permission ->
                                    when (permission) {
                                        SHIZUKU_PERMISSION -> AppGraph.shizuku.requestPermission { granted ->
                                            vm.onPermissionResult(turnId, granted)
                                        }
                                        // A Settings page, not a runtime dialog: the card ends with its message; ask again after.
                                        Manifest.permission.MANAGE_EXTERNAL_STORAGE -> {
                                            openManageAllFiles(this@MainActivity)
                                            vm.onPermissionResult(turnId, false)
                                        }
                                        ACCESSIBILITY_PERMISSION -> {
                                            openAccessibilitySettings(this@MainActivity)
                                            vm.onPermissionResult(turnId, false)
                                        }
                                        NOTIFICATION_ACCESS_PERMISSION -> {
                                            openNotificationListenerSettings(this@MainActivity)
                                            vm.onPermissionResult(turnId, false)
                                        }
                                        WRITE_SETTINGS_GRANT -> {
                                            openWriteSettings(this@MainActivity)
                                            vm.onPermissionResult(turnId, false)
                                        }
                                        DND_ACCESS_GRANT -> {
                                            openDndAccessSettings(this@MainActivity)
                                            vm.onPermissionResult(turnId, false)
                                        }
                                        else -> {
                                            pendingPermissionTurnId = turnId
                                            permissionLauncher.launch(permission)
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge.hideBubble()
        super.onResume()
        vm.onResumed()
        AppGraph.voiceControllerIfCreated()?.onAppForeground()
    }

    override fun onPause() {
        if (!AppGraph.isBubbleInUse()) {
            AppGraph.voiceControllerIfCreated()?.onAppBackground()
        }
        super.onPause()
    }

    override fun onStop() {
        com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge.showBubble()
        AppGraph.onAppBackground()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        AppGraph.onAppForeground()
        lifecycleScope.launch {
            if (AppGraph.settingsRepository.settings.first().wakeWord) {
                VoiceService.start(this@MainActivity)
            }
        }
    }
}

internal fun autoPromptKey(item: ThreadItem.AgentItem?): Triple<Long, String, Long>? {
    if (item == null) return null
    val perm = (item.card as? AgentCard.NeedsPermission)
        ?: ((item.card as? AgentCard.Stream)?.toolCard as? AgentCard.NeedsPermission)
        ?: return null
    // Shizuku and all-files access are never asked for automatically: only from the card's Allow tap.
    if (perm.permission == SHIZUKU_PERMISSION || perm.permission == Manifest.permission.MANAGE_EXTERNAL_STORAGE ||
        perm.permission == NOTIFICATION_ACCESS_PERMISSION || perm.permission == ACCESSIBILITY_PERMISSION ||
        perm.permission == WRITE_SETTINGS_GRANT || perm.permission == DND_ACCESS_GRANT
    ) return null
    return Triple(item.turnId, perm.permission, perm.requestSeq)
}

private sealed interface AppRoute {
    data object Settings : AppRoute
    data object Marketplace : AppRoute
    data object MarketplaceModels : AppRoute
    data object McpServers : AppRoute
    data object ConnectLocalLlm : AppRoute
    data object HfToken : AppRoute
    data class ModelSettings(val modelId: String) : AppRoute
    data object VoiceSettings : AppRoute
    data object VoiceSetup : AppRoute
    data object Memory : AppRoute
    data object PhoneControls : AppRoute
    data object Licenses : AppRoute
    data object Library : AppRoute
    data object Assistants : AppRoute
    data object Notebook : AppRoute
    data object Customise : AppRoute
    data object Scheduled : AppRoute
    data class ScheduledTask(val taskId: Long) : AppRoute
}

private val BackStackSaver = listSaver<List<AppRoute>, String>(
    save = { stack ->
        stack.map { route ->
            when (route) {
                AppRoute.Settings -> "settings"
                AppRoute.Marketplace -> "marketplace"
                AppRoute.MarketplaceModels -> "models"
                AppRoute.McpServers -> "mcp_servers"
                AppRoute.ConnectLocalLlm -> "connect_local_llm"
                AppRoute.HfToken -> "hf_token"
                is AppRoute.ModelSettings -> "model_settings:${route.modelId}"
                AppRoute.VoiceSettings -> "voice"
                AppRoute.VoiceSetup -> "voice_setup"
                AppRoute.Memory -> "memory"
                AppRoute.PhoneControls -> "phone_controls"
                AppRoute.Licenses -> "licenses"
                AppRoute.Library -> "library"
                AppRoute.Assistants -> "assistants"
                AppRoute.Notebook -> "notebook"
                AppRoute.Customise -> "customise"
                AppRoute.Scheduled -> "scheduled"
                is AppRoute.ScheduledTask -> "scheduled_task:${route.taskId}"
            }
        }
    },
    restore = { saved -> saved.mapNotNull(::routeFromString) },
)

/** The route a saved back-stack entry (or [MainActivity.EXTRA_ROUTE]) names, or null. */
private fun routeFromString(entry: String): AppRoute? =
    when {
        entry == "settings" -> AppRoute.Settings
        entry == "marketplace" -> AppRoute.Marketplace
        entry == "models" -> AppRoute.MarketplaceModels
        entry == "mcp_servers" -> AppRoute.McpServers
        entry == "connect_local_llm" -> AppRoute.ConnectLocalLlm
        entry == "hf_token" -> AppRoute.HfToken
        entry.startsWith("model_settings:") -> AppRoute.ModelSettings(entry.substringAfter(':'))
        entry == "voice" -> AppRoute.VoiceSettings
        entry == "voice_setup" -> AppRoute.VoiceSetup
        entry == "memory" -> AppRoute.Memory
        entry == "phone_controls" -> AppRoute.PhoneControls
        entry == "licenses" -> AppRoute.Licenses
        entry == "library" -> AppRoute.Library
        entry == "assistants" -> AppRoute.Assistants
        entry == "notebook" -> AppRoute.Notebook
        entry == "customise" -> AppRoute.Customise
        entry == "scheduled" -> AppRoute.Scheduled
        entry.startsWith("scheduled_task:") -> entry.substringAfter(':').toLongOrNull()?.let(AppRoute::ScheduledTask)
        else -> null
    }
