package com.prajanova.agent.host.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

internal val SETTINGS_PAGES: Map<String, (Context) -> Intent> = mapOf(
    "wifi" to { Intent(Settings.ACTION_WIFI_SETTINGS) },
    "bluetooth" to { Intent(Settings.ACTION_BLUETOOTH_SETTINGS) },
    "display" to { Intent(Settings.ACTION_DISPLAY_SETTINGS) },
    "battery" to { Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS) },
    "sound" to { Intent(Settings.ACTION_SOUND_SETTINGS) },
    "apps" to { Intent(Settings.ACTION_APPLICATION_SETTINGS) },
    "notifications" to { ctx ->
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
    },
    "location" to { Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS) },
    "data" to { Intent(Settings.ACTION_DATA_USAGE_SETTINGS) },
    "airplane" to { Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS) },
    "nfc" to { Intent(Settings.ACTION_NFC_SETTINGS) },
    "date_time" to { Intent(Settings.ACTION_DATE_SETTINGS) },
    "language" to { Intent(Settings.ACTION_LOCALE_SETTINGS) },
    "accessibility" to { Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS) },
    "security" to { Intent(Settings.ACTION_SECURITY_SETTINGS) },
    "storage" to { Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS) },
    "dnd" to { Intent("android.settings.ZEN_MODE_PRIORITY_SETTINGS") },
    "app_info" to { ctx ->
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", ctx.packageName, null)
        }
    },
    "keyboard" to { Intent(Settings.ACTION_INPUT_METHOD_SETTINGS) },
    "default_apps" to { Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS) },
    "developer" to { Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) },
)

object OpenSettings : AgentTool {
    override val spec = CoreHolder.spec("open_settings")
    override val triggers = words("setting", "wifi", "wi-fi", "bluetooth", "dark", "mobile data", "data", "airplane", "hotspot", "rotat", "turn on", "turn off", "switch")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val page = call.args.getValue("page")
        var intent = SETTINGS_PAGES[page]?.invoke(env.ctx) ?: Intent(Settings.ACTION_SETTINGS)
        if (!env.resolves(intent)) {
            intent = if (page == "dnd") {
                Intent(Settings.ACTION_SOUND_SETTINGS).takeIf { env.resolves(it) } ?: Intent(Settings.ACTION_SETTINGS)
            } else {
                Intent(Settings.ACTION_SETTINGS)
            }
        }
        return env.intentStep(intent, ToolTexts.settingsDesc(page), ToolTexts.settingsDone(page))
    }
}
