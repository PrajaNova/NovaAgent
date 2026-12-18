package com.prajanova.agent

import android.app.Application

class LauncherApp : Application() {
    val graph: AppGraph = AppGraph

    override fun onCreate() {
        super.onCreate()
        graph.init(this)
        graph.appRepository.start()
        graph.armTasks()
    }
}
