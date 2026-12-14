package dev.draco.launcher

import android.app.Application
import dev.draco.launcher.apps.AppLauncher
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.LauncherAppsSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Manual wiring of every singleton. Call [init] once from [LauncherApp.onCreate]. */
object AppGraph {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var appRepository: AppRepository
        private set
    lateinit var appLauncher: AppLauncher
        private set

    fun init(app: Application) {
        if (::appRepository.isInitialized) appRepository.stop()
        appRepository = AppRepository(LauncherAppsSource(app), scope, Dispatchers.IO)
        appLauncher = AppLauncher(app)
    }
}
