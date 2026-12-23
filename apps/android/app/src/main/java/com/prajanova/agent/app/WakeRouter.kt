package com.prajanova.agent.app

/**
 * Routes a "Hey Nova" wake hit to full-screen Talk mode when NovaAgent is in front, or to the
 * floating bubble conversation otherwise.
 */
class WakeRouter(
    private val isAppInFront: () -> Boolean,
    private val startTalk: () -> Unit,
    private val startBubble: () -> Unit,
    private val showBubble: () -> Unit,
) {
    fun onWake() {
        if (isAppInFront()) {
            startTalk()
        } else {
            showBubble()
            startBubble()
        }
    }
}
