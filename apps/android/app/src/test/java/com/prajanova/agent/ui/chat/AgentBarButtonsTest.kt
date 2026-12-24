package com.prajanova.agent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentBarButtonsTest {
    private fun buttons(mic: Boolean, text: Boolean = false, running: Boolean = false) =
        agentBarButtons(micAvailable = mic, hasText = text, replyRunning = running, isListening = false, isSpeaking = false)

    @Test fun withoutOmniAnEmptyBarHasNoVoiceButtons() {
        assertEquals(AgentBarButtons(mic = false, primary = false), buttons(mic = false))
    }

    @Test fun withoutOmniTypingStillShowsSend() {
        assertEquals(AgentBarButtons(mic = false, primary = true), buttons(mic = false, text = true))
    }

    @Test fun withoutOmniARunningReplyCanStillBeStopped() {
        assertEquals(AgentBarButtons(mic = false, primary = true), buttons(mic = false, running = true))
    }

    @Test fun withOmniAnEmptyBarShowsMicAndTalkMode() {
        assertEquals(AgentBarButtons(mic = true, primary = true), buttons(mic = true))
    }
}
