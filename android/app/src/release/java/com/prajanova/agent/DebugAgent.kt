package com.prajanova.agent

import com.prajanova.agent.agent.TurnEngine

/** Release builds never replace the real engine. */
internal object DebugAgent {
    fun engine(): TurnEngine? = null
}
