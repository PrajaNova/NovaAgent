package com.prajanova.agent.host.phone

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OpenSettingsTest {
    @Test
    fun everyPageInSpecHasAnIntent() {
        val specPages = OpenSettings.spec.params.first { it.name == "page" }.enumValues.toSet()
        assertEquals(specPages, SETTINGS_PAGES.keys)
    }

    @Test
    fun appInfoTargetsNovaAgentsPackage() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = SETTINGS_PAGES.getValue("app_info")(ctx)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${ctx.packageName}", intent.data?.toString())
    }
}
