package com.prajanova.agent.platform.apps

/** In-memory [AppSource] for tests; [fire] simulates a package-change broadcast. */
class FakeAppSource(var list: List<AppEntry>) : AppSource {
    var failNext = false
    private var cb: (() -> Unit)? = null
    var loads = 0
    var unregistered = false
    override fun load(): List<AppEntry> { loads++; if (failNext) throw SecurityException("locked"); return list }
    override fun observeChanges(onChange: () -> Unit): () -> Unit {
        cb = onChange
        return { unregistered = true; cb = null }
    }
    fun fire() { cb?.invoke() }
}
