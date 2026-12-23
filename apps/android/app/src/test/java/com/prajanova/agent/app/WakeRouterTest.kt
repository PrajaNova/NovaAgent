package com.prajanova.agent.app

import org.junit.Assert.assertEquals
import org.junit.Test

class WakeRouterTest {

    @Test
    fun inFrontStartsTalk() {
        val events = mutableListOf<String>()
        val router = WakeRouter(
            isAppInFront = { true },
            startTalk = { events += "talk" },
            startBubble = { events += "startBubble" },
            showBubble = { events += "showBubble" },
        )

        router.onWake()

        assertEquals(listOf("talk"), events)
    }

    @Test
    fun elsewhereShowsAndStartsBubble() {
        val events = mutableListOf<String>()
        val router = WakeRouter(
            isAppInFront = { false },
            startTalk = { events += "talk" },
            startBubble = { events += "startBubble" },
            showBubble = { events += "showBubble" },
        )

        router.onWake()

        assertEquals(listOf("showBubble", "startBubble"), events)
    }
}
