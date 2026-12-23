package com.prajanova.agent.platform.bubble


interface BubbleOverlayHandle {
    fun onAppOpened(currentFrontPackage: String?)
    fun onWindowStateChanged(pkg: String?)
    fun onHostResumed()
    fun showForWake()
    fun destroy()
}
