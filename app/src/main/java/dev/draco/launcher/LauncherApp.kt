package dev.draco.launcher

import android.app.Application
import dev.draco.launcher.settings.CloudProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class LauncherApp : Application() {
    val graph: AppGraph = AppGraph
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        graph.init(this)
        graph.appRepository.start()
        appScope.launch {
            val s = graph.settingsRepository.settings.first()
            // Task 5 switches this check to Brain.AGY / Brain.AUTO once Brain is introduced.
            if (s.cloudProvider == CloudProvider.TERMUX_AGY || s.preferTermuxAgy) {
                graph.relayManager.warmUp("agy")
            }
        }
    }
}
