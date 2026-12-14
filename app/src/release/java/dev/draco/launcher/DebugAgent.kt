package dev.draco.launcher

import dev.draco.launcher.agent.TurnEngine

/** Release builds never replace the real engine. */
internal object DebugAgent {
    fun engine(): TurnEngine? = null
}
