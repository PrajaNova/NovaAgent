package com.prajanova.agent.app

import android.app.Application

class NovaApp : Application() {
    val graph: AppGraph = AppGraph

    override fun onCreate() {
        super.onCreate()
        graph.init(this)
        graph.appRepository.start()
        graph.armTasks()
    }
}
