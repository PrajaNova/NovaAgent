package dev.draco.launcher

import android.Manifest
import android.content.Intent
import dev.draco.launcher.agent.tools.ACCESSIBILITY_PERMISSION
import dev.draco.launcher.agent.tools.NOTIFICATION_ACCESS_PERMISSION
import dev.draco.launcher.agent.tools.SHIZUKU_PERMISSION
import dev.draco.launcher.ui.chat.openManageAllFiles
import android.graphics.Color.TRANSPARENT
import android.provider.Settings
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.draco.launcher.settings.Theme
import dev.draco.launcher.ui.home.AgentCard
import dev.draco.launcher.ui.home.HomeScreen
import dev.draco.launcher.ui.home.HomeViewModel
import dev.draco.launcher.ui.home.SettingsScreen
import dev.draco.launcher.ui.home.ThreadItem
import dev.draco.launcher.ui.models.AddModelScreen
import dev.draco.launcher.ui.models.ModelSettingsScreen
import dev.draco.launcher.ui.models.ModelsScreen
import dev.draco.launcher.ui.models.ModelsTab
import dev.draco.launcher.ui.theme.DracoTheme

class MainActivity : ComponentActivity() {
    private val vm: HomeViewModel by viewModels { HomeViewModel.Factory }

    private var showSettings by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            var modelRoute by rememberSaveable(stateSaver = ModelRouteSaver) { mutableStateOf(ModelRoute.None) }
            var modelsTab by rememberSaveable { mutableStateOf(ModelsTab.Chat) }
            // "Open Settings" on the download card and the agent bar chip now open Models.
            LaunchedEffect(Unit) {
                vm.openPhoneBrainSettings.collect {
                    modelsTab = ModelsTab.Chat
                    modelRoute = ModelRoute.Models
                }
            }
            DracoTheme(theme = Theme.BLACK, fontScale = state.settings.fontScale) {
                when (val route = modelRoute) {
                    ModelRoute.Models -> {
                        BackHandler { modelRoute = ModelRoute.None }
                        ModelsScreen(
                            selectedTab = modelsTab,
                            onSelectTab = { modelsTab = it },
                            phoneBrain = AppGraph.phoneBrainSettings,
                            voiceModels = AppGraph.modelManager,
                            onBack = { modelRoute = ModelRoute.None },
                            onModelClick = { id -> modelRoute = ModelRoute.ModelSettings(id, fromModels = true) },
                            onAddModel = { modelRoute = ModelRoute.AddModel },
                        )
                    }
                    is ModelRoute.ModelSettings -> {
                        val backTarget = if (route.fromModels) ModelRoute.Models else ModelRoute.None
                        BackHandler { modelRoute = backTarget }
                        ModelSettingsScreen(
                            modelId = route.modelId,
                            settings = state.settings,
                            phoneBrain = AppGraph.phoneBrainSettings,
                            onBrainOptions = AppGraph::setBrainOptions,
                            onBack = { modelRoute = backTarget },
                        )
                    }
                    ModelRoute.AddModel -> {
                        BackHandler { modelRoute = ModelRoute.Models }
                        AddModelScreen(
                            phoneBrain = AppGraph.phoneBrainSettings,
                            onBack = { modelRoute = ModelRoute.Models },
                            onAdded = { modelRoute = ModelRoute.Models },
                        )
                    }
                    ModelRoute.None -> if (showSettings) {
                        BackHandler { showSettings = false }
                        SettingsScreen(
                            settings = state.settings,
                            repo = AppGraph.settingsRepository,
                            onBrainOptions = AppGraph::setBrainOptions,
                            phoneBrain = AppGraph.phoneBrainSettings,
                            memory = AppGraph.memory,
                            tasks = AppGraph.taskScheduler,
                            onClose = { showSettings = false },
                            voiceModels = AppGraph.modelManager,
                            onPreviewVoice = { s -> AppGraph.voiceController.previewVoice(s) },
                        )
                    } else {
                        HomeScreen(
                            vm = vm,
                            phoneBrain = AppGraph.phoneBrainSettings,
                            voiceProvider = { AppGraph.voiceController },
                            voiceIfCreated = AppGraph::voiceControllerIfCreated,
                            onOpenSettings = { showSettings = true },
                            onOpenModels = {
                                modelsTab = ModelsTab.Chat
                                modelRoute = ModelRoute.Models
                            },
                            onOpenModelSettings = { id -> modelRoute = ModelRoute.ModelSettings(id, fromModels = false) },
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
                                        startActivity(
                                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                        vm.onPermissionResult(turnId, false)
                                    }
                                    NOTIFICATION_ACCESS_PERMISSION -> {
                                        startActivity(
                                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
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

    override fun onResume() {
        super.onResume()
        vm.onResumed()
        AppGraph.voiceControllerIfCreated()?.onAppForeground()
    }

    override fun onPause() {
        AppGraph.voiceControllerIfCreated()?.onAppBackground()
        super.onPause()
    }

    override fun onStop() {
        AppGraph.onAppBackground()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        AppGraph.onAppForeground()
    }
}

internal fun autoPromptKey(item: ThreadItem.AgentItem?): Triple<Long, String, Long>? {
    if (item == null) return null
    val perm = (item.card as? AgentCard.NeedsPermission)
        ?: ((item.card as? AgentCard.Stream)?.toolCard as? AgentCard.NeedsPermission)
        ?: return null
    // Shizuku and all-files access are never asked for automatically: only from the card's Allow tap.
    if (perm.permission == SHIZUKU_PERMISSION || perm.permission == Manifest.permission.MANAGE_EXTERNAL_STORAGE ||
        perm.permission == NOTIFICATION_ACCESS_PERMISSION || perm.permission == ACCESSIBILITY_PERMISSION
    ) return null
    return Triple(item.turnId, perm.permission, perm.requestSeq)
}

private sealed interface ModelRoute {
    data object None : ModelRoute
    data object Models : ModelRoute
    data class ModelSettings(val modelId: String, val fromModels: Boolean) : ModelRoute
    data object AddModel : ModelRoute
}

private val ModelRouteSaver = listSaver<ModelRoute, Any>(
    save = { route ->
        when (route) {
            ModelRoute.None -> listOf("none")
            ModelRoute.Models -> listOf("models")
            is ModelRoute.ModelSettings -> listOf("settings", route.modelId, route.fromModels)
            ModelRoute.AddModel -> listOf("add")
        }
    },
    restore = { list ->
        when (list.firstOrNull()) {
            "models" -> ModelRoute.Models
            "settings" -> ModelRoute.ModelSettings(list[1] as String, list[2] as Boolean)
            "add" -> ModelRoute.AddModel
            else -> ModelRoute.None
        }
    },
)
