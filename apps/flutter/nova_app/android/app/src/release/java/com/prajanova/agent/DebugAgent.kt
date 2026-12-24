package com.prajanova.agent

import com.prajanova.agent.core.TurnEngine

/** Release builds never replace the real engine. */
internal object DebugAgent {
    fun engine(): TurnEngine? = null
}
