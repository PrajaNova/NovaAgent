package dev.draco.launcher

import android.app.Application
import androidx.datastore.preferences.preferencesDataStore
import dev.draco.launcher.agent.exec.SystemActions
import dev.draco.launcher.apps.AppLauncher
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.LauncherAppsSource
import dev.draco.launcher.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private val Application.settingsDataStore by preferencesDataStore(name = "launcher_settings")

/** Manual wiring of every singleton. Call [init] once from [LauncherApp.onCreate]. */
object AppGraph {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var appRepository: AppRepository
        private set
    lateinit var appLauncher: AppLauncher
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var systemActions: SystemActions
        private set

    fun init(app: Application) {
        if (::appRepository.isInitialized) appRepository.stop()
        appRepository = AppRepository(LauncherAppsSource(app), scope, Dispatchers.IO)
        appLauncher = AppLauncher(app)
        settingsRepository = SettingsRepository(app.settingsDataStore)
        systemActions = SystemActions(app)
    }
}
