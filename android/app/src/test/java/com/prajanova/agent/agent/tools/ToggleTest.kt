package com.prajanova.agent.agent.tools

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ToggleTest {
    @Test fun shizukuCommands() {
        assertEquals(listOf("svc", "wifi", "enable"), toggleCommand("wifi", true))
        assertEquals(listOf("svc", "wifi", "disable"), toggleCommand("wifi", false))
        assertEquals(listOf("svc", "bluetooth", "enable"), toggleCommand("bluetooth", true))
        assertEquals(listOf("svc", "data", "disable"), toggleCommand("mobile_data", false))
        assertEquals(listOf("cmd", "uimode", "night", "yes"), toggleCommand("dark_mode", true))
        assertEquals(listOf("cmd", "uimode", "night", "no"), toggleCommand("dark_mode", false))
    }

    @Test fun settingsFallbackPages() {
        assertEquals(Settings.Panel.ACTION_WIFI, toggleSettingsIntent("wifi").action)
        assertEquals(Settings.Panel.ACTION_INTERNET_CONNECTIVITY, toggleSettingsIntent("mobile_data").action)
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, toggleSettingsIntent("bluetooth").action)
        assertEquals(Settings.ACTION_DISPLAY_SETTINGS, toggleSettingsIntent("dark_mode").action)
    }
}
