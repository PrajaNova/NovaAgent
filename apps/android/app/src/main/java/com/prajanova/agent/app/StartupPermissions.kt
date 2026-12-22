package com.prajanova.agent.app

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.prajanova.agent.ui.settings.hasPermission
import com.prajanova.agent.ui.settings.hasShowNotificationsPermission
import com.prajanova.agent.ui.settings.isAccessibilityServiceEnabled

/**
 * Process-scoped startup permission gate: asks at most once per process for
 * POST_NOTIFICATIONS + RECORD_AUDIO, then prompts for screen control if off.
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

@Composable
internal fun rememberStartupScreenControlPrompt(
    onboardingDone: Boolean?,
): Pair<Boolean, () -> Unit> {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showScreenControl by rememberSaveable { mutableStateOf(false) }
    var awaitingRuntime by rememberSaveable { mutableStateOf(false) }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        awaitingRuntime = false
        if (!StartupPermissions.dismissedScreenControlThisProcess &&
            !isAccessibilityServiceEnabled(context)
        ) {
            showScreenControl = true
        }
    }

    LaunchedEffect(onboardingDone) {
        if (onboardingDone != true) return@LaunchedEffect
        if (!StartupPermissions.askedRuntimePermissionsThisProcess) {
            StartupPermissions.askedRuntimePermissionsThisProcess = true
            val missing = missingStartupPermissions(context)
            if (missing.isNotEmpty()) {
                awaitingRuntime = true
                runtimeLauncher.launch(missing.toTypedArray())
                return@LaunchedEffect
            }
        }
        if (!awaitingRuntime &&
            !StartupPermissions.dismissedScreenControlThisProcess &&
            !isAccessibilityServiceEnabled(context)
        ) {
            showScreenControl = true
        }
    }

    DisposableEffect(lifecycleOwner, context, showScreenControl) {
        if (!showScreenControl) {
            return@DisposableEffect onDispose {}
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && isAccessibilityServiceEnabled(context)) {
                showScreenControl = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val dismiss: () -> Unit = {
        StartupPermissions.dismissedScreenControlThisProcess = true
        showScreenControl = false
    }
    return showScreenControl to dismiss
}
