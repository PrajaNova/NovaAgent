package dev.draco.launcher

import android.content.Intent
import android.graphics.Color.TRANSPARENT
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.draco.launcher.settings.Theme
import dev.draco.launcher.ui.home.AgentCard
import dev.draco.launcher.ui.home.HomeScreen
import dev.draco.launcher.ui.home.HomeViewModel
import dev.draco.launcher.ui.home.ThreadItem
import dev.draco.launcher.ui.theme.DracoTheme

class MainActivity : ComponentActivity() {
    private val vm: HomeViewModel by viewModels { HomeViewModel.Factory }

    /** Placeholder route until the settings screen lands (Task 15). */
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
            var lastAutoPromptedTurnId by rememberSaveable { mutableStateOf<Long?>(null) }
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
                val perm = actionableItem?.card as? AgentCard.NeedsPermission
                if (perm == null) {
                    lastAutoPromptedTurnId = null
                } else if (lastAutoPromptedTurnId != actionableItem.turnId) {
                    lastAutoPromptedTurnId = actionableItem.turnId
                    pendingPermissionTurnId = actionableItem.turnId
                    permissionLauncher.launch(perm.permission)
                }
            }
            // Back on home is a no-op; screens register their own handlers after this one, which win.
            BackHandler {}
            DracoTheme(theme = theme, fontScale = state.settings.fontScale) {
                if (showSettings) {
                    BackHandler { showSettings = false }
                    Box(
                        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Settings — coming soon", color = MaterialTheme.colorScheme.onBackground)
                    }
                } else {
                    HomeScreen(
                        vm = vm,
                        systemActions = AppGraph.systemActions,
                        iconLoader = AppGraph.appIconLoader,
                        onOpenSettings = { showSettings = true },
                        onRequestPermission = { turnId, permission ->
                            pendingPermissionTurnId = turnId
                            permissionLauncher.launch(permission)
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            showSettings = false
            vm.onHomePressed()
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
