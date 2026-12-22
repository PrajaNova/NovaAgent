package com.prajanova.agent.app

import android.os.Looper
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class MainActivityVoiceLazyTest {
    @Test
    fun mainActivityCompositionDoesNotCreateVoiceController() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(AppGraph.voiceControllerIfCreated())
        controller.pause().stop().destroy()
    }
}
