package dev.nova.agent

import dev.nova.agent.agent.TurnEngine

/** Release builds never replace the real engine. */
internal object DebugAgent {
    fun engine(): TurnEngine? = null
}
