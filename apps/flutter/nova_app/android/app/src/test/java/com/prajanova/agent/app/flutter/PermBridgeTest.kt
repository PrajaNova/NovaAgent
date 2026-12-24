package com.prajanova.agent.app.flutter

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.platform.accessibility.HandBack
import com.prajanova.agent.platform.accessibility.ScreenTaskState
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PermBridgeTest {
    private fun bridge(answer: (Boolean) -> Boolean = ScreenTaskState::answer) =
        PermBridge(HostEnv(ApplicationProvider.getApplicationContext<Application>()), answer)

    @After
    fun tearDown() {
        ScreenTaskState.ended()
    }

    @Test
    fun screenResumeContinuesPausedTaskAndClearsHandBack() = runBlocking {
        ScreenTaskState.started("Example Bank")
        val wait = async { ScreenTaskState.handBack(HandBack.SignIn, 5_000L) }
        while (ScreenTaskState.ui.value?.handBack == null) kotlinx.coroutines.yield()

        val result = bridge().methods.getValue("screen.resume")(mapOf("continue" to true))
        assertEquals(mapOf("resumed" to true), result)
        assertTrue(wait.await())
        assertNull(ScreenTaskState.ui.value?.handBack)
    }

    @Test
    fun screenResumeStopsPausedTaskAndClearsHandBack() = runBlocking {
        ScreenTaskState.started("Example Bank")
        val wait = async { ScreenTaskState.handBack(HandBack.Code, 5_000L) }
        while (ScreenTaskState.ui.value?.handBack == null) kotlinx.coroutines.yield()

        val result = bridge().methods.getValue("screen.resume")(mapOf("continue" to false))
        assertEquals(mapOf("resumed" to false), result)
        assertFalse(wait.await())
        assertNull(ScreenTaskState.ui.value?.handBack)
    }

    @Test
    fun screenResumeThrowsNotPausedWhenNothingIsWaiting() = runBlocking {
        val error = runCatching {
            bridge().methods.getValue("screen.resume")(mapOf("continue" to true))
        }.exceptionOrNull() as? HostException
        assertEquals("notPaused", error?.code)
    }

    @Test
    fun screenResumeThrowsNotPausedOnSecondCall() = runBlocking {
        ScreenTaskState.started("Example Bank")
        val wait = async { ScreenTaskState.handBack(HandBack.Payment, 5_000L) }
        while (ScreenTaskState.ui.value?.handBack == null) kotlinx.coroutines.yield()

        val resume = bridge().methods.getValue("screen.resume")
        assertEquals(mapOf("resumed" to true), resume(mapOf("continue" to true)))
        val error = runCatching { resume(mapOf("continue" to true)) }.exceptionOrNull() as? HostException
        assertEquals("notPaused", error?.code)
        assertTrue(wait.await())
    }

    @Test
    fun screenResumeRequiresBooleanContinue() = runBlocking {
        val resume = bridge().methods.getValue("screen.resume")
        val missing = runCatching { resume(emptyMap()) }.exceptionOrNull() as? HostException
        assertEquals("badArgs", missing?.code)
        val wrong = runCatching { resume(mapOf("continue" to "yes")) }.exceptionOrNull() as? HostException
        assertEquals("badArgs", wrong?.code)
    }

    @Test
    fun screenResumeDelegatesToAnswerCallback() = runBlocking {
        val seen = mutableListOf<Boolean>()
        val resume = bridge { seen += it; true }.methods.getValue("screen.resume")
        assertEquals(mapOf("resumed" to true), resume(mapOf("continue" to true)))
        assertEquals(mapOf("resumed" to false), resume(mapOf("continue" to false)))
        assertEquals(listOf(true, false), seen)
    }
}
