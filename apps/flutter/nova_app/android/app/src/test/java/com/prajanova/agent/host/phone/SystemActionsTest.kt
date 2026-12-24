package com.prajanova.agent.host.phone

import android.app.Application
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.view.KeyEvent
import org.robolectric.shadows.ShadowCameraCharacteristics
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.host.phone.ContactLookup.Found
import com.prajanova.agent.host.phone.ContactLookup.NoPermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SystemActionsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val actions = SystemActions(app)
    private val resolver = ContactResolver(app)

    @Test fun numberIsFoundWithoutPermission() {
        val found = resolver.resolve("+91 98765 43210") as Found
        assertEquals("+919876543210", found.option.number)
    }

    @Test fun numberNormalisesPunctuation() {
        assertEquals("5551234567", (resolver.resolve("(555) 123-4567") as Found).option.number)
    }

    @Test fun punctuationOnlyIsNotANumber() {
        assertEquals(NoPermission, resolver.resolve("-----"))
    }

    @Test fun nameWithoutPermission() {
        assertEquals(NoPermission, resolver.resolve("mom"))
    }

    private fun addCamera(id: String, flash: Boolean) {
        val ch = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(ch).set(CameraCharacteristics.FLASH_INFO_AVAILABLE, flash)
        shadowOf(app.getSystemService(Context.CAMERA_SERVICE) as CameraManager).addCamera(id, ch)
    }

    @Test fun torchUsesFirstFlashCamera() {
        addCamera("0", false)
        addCamera("1", true)
        assertTrue(actions.setTorch(true))
        val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        assertTrue(shadowOf(cm).getTorchMode("1"))
        assertTrue(actions.setTorch(false))
        assertFalse(shadowOf(cm).getTorchMode("1"))
    }

    @Test fun torchWithoutFlashReturnsFalse() {
        addCamera("0", false)
        assertFalse(actions.setTorch(true))
    }

    @Test fun mediaKeyDispatchesDownAndUp() {
        actions.mediaKey("next")
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val events = shadowOf(audio).dispatchedMediaKeyEvents
        assertEquals(2, events.size)
        assertEquals(KeyEvent.ACTION_DOWN, events[0].action)
        assertEquals(KeyEvent.ACTION_UP, events[1].action)
        assertTrue(events.all { it.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT })
    }

}
