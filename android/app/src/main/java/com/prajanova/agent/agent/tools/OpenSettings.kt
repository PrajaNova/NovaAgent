package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.provider.Settings

object OpenSettings : AgentTool {
    override val spec = ToolSpec(
        "open_settings", "Open a system settings page.",
        listOf(
            enumP(
                "page", "Settings page",
                listOf("wifi", "bluetooth", "display", "battery", "sound", "apps", "notifications", "location", "data"),
            ),
        ),
    )
    override val triggers = words("setting", "wifi", "wi-fi", "bluetooth", "dark", "mobile data", "data", "airplane", "hotspot", "rotat", "turn on", "turn off", "switch")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val page = call.args.getValue("page")
        val action = when (page) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "data" -> Settings.ACTION_DATA_USAGE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        var intent = Intent(action)
        if (page == "notifications") {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, env.ctx.packageName)
            if (!env.resolves(intent)) intent = Intent(Settings.ACTION_SETTINGS)
        }
        return env.intentStep(intent, ToolTexts.settingsDesc(page), ToolTexts.settingsDone(page))
    }
}
