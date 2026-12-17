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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.draco.launcher.settings.Theme
import dev.draco.launcher.ui.home.AgentCard
import dev.draco.launcher.ui.home.HomeScreen
import dev.draco.launcher.ui.home.HomeViewModel
import dev.draco.launcher.ui.home.SettingsScreen
import dev.draco.launcher.ui.home.ThreadItem
import dev.draco.launcher.ui.theme.DracoTheme

class MainActivity : ComponentActivity() {
    private val vm: HomeViewModel by viewModels { HomeViewModel.Factory }

    private var showSettings by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Before the first frame: the theme the VM already holds (after recreation), else the GLASS default
        // (dark bars), which is also what the first frame draws until settings load.
        applyBarStyle(vm.state.value.settings.theme)
        setContent {
            val state by vm.state.collectAsState()
            val theme = state.settings.theme
            DisposableEffect(theme) {
                applyBarStyle(theme)
                onDispose {}
            }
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
            var phoneBrainScrollRequest by rememberSaveable { mutableIntStateOf(0) }
            // "Open Settings" on the download card and the agent bar chip.
            LaunchedEffect(Unit) {
                vm.openPhoneBrainSettings.collect {
                    showSettings = true
                    phoneBrainScrollRequest++
                }
            }
            // Back on home is a no-op; screens register their own handlers after this one, which win.
            BackHandler {}
            DracoTheme(theme = theme, fontScale = state.settings.fontScale) {
                if (showSettings) {
                    BackHandler { showSettings = false }
                    SettingsScreen(
                        settings = state.settings,
                        repo = AppGraph.settingsRepository,
                        onBrainOptions = AppGraph::setBrainOptions,
                        phoneBrain = AppGraph.phoneBrainSettings,
                        memory = AppGraph.memory,
                        tasks = AppGraph.taskScheduler,
                        scrollToPhoneBrain = phoneBrainScrollRequest,
                        onClose = { showSettings = false },
                        voiceModels = AppGraph.modelManager,
                        onPreviewVoice = { s -> AppGraph.voiceController.previewVoice(s) },
                    )
                } else {
                    HomeScreen(
                        vm = vm,
                        voiceProvider = { AppGraph.voiceController },
                        voiceIfCreated = AppGraph::voiceControllerIfCreated,
                        systemActions = AppGraph.systemActions,
                        iconLoader = AppGraph.appIconLoader,
                        onOpenSettings = { showSettings = true },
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

    override fun onNewIntent(intent: Intent) {
        // Home while Draco was already in front (focused, not brought forward from another app),
        // as Launcher3 does. Coming back from another app must not clear the thread (final-review I1).
        val alreadyHome = hasWindowFocus() && (intent.flags and Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT) == 0
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            showSettings = false
            vm.onHomePressed(alreadyHome)
        }
    }

    private fun applyBarStyle(theme: Theme) {
        if (theme == Theme.LIGHT) {
            enableEdgeToEdge(SystemBarStyle.light(TRANSPARENT, TRANSPARENT), SystemBarStyle.light(TRANSPARENT, TRANSPARENT))
        } else {
            enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), SystemBarStyle.dark(TRANSPARENT))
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
        perm.permission == NOTIFICATION_ACCESS_PERMISSION || perm.permission == ACCESSIBILITY_PERMISSION
    ) return null
    return Triple(item.turnId, perm.permission, perm.requestSeq)
}
