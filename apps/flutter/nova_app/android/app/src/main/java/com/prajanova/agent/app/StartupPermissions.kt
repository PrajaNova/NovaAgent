package com.prajanova.agent.app

import android.Manifest
import android.content.Context
import android.os.Build
import com.prajanova.agent.settings.hasPermission
import com.prajanova.agent.settings.hasShowNotificationsPermission
import com.prajanova.agent.settings.isAccessibilityServiceEnabled

/**
 * Process-scoped startup permission gate: asks at most once per process for
 * POST_NOTIFICATIONS + RECORD_AUDIO, then prompts for screen control if off (NovaHost `app.startupCheck`).
 */
internal object StartupPermissions {
    var askedRuntimePermissionsThisProcess: Boolean = false
    var dismissedScreenControlThisProcess: Boolean = false

    fun resetForTest() {
        askedRuntimePermissionsThisProcess = false
        dismissedScreenControlThisProcess = false
    }
}

internal fun missingStartupPermissions(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT,
): List<String> = buildList {
    if (!hasShowNotificationsPermission(context, sdkInt)) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
    if (!hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
        add(Manifest.permission.RECORD_AUDIO)
    }
}
