package com.prajanova.agent.app.flutter

import android.Manifest
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.chat.openManageAllFiles
import com.prajanova.agent.platform.accessibility.HandBack
import com.prajanova.agent.platform.accessibility.NovaAccessibilityService
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.platform.accessibility.ScreenTaskState
import com.prajanova.agent.settings.PhoneControlsStatus
import com.prajanova.agent.settings.hasPermission
import com.prajanova.agent.settings.isAccessibilityServiceEnabled
import com.prajanova.agent.settings.openAccessibilitySettings
import com.prajanova.agent.settings.openAppDetailsSettings
import com.prajanova.agent.settings.openAppNotificationSettings
import com.prajanova.agent.settings.openDndAccessSettings
import com.prajanova.agent.settings.openNotificationListenerSettings
import com.prajanova.agent.settings.openWriteSettings
import com.prajanova.agent.settings.readPhoneControlsStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/** `perm.*` (Phone controls) and `screen.*` (screen control through the accessibility service). */
internal class PermBridge(
    private val env: HostEnv,
    private val answerHandBack: (Boolean) -> Boolean = ScreenTaskState::answer,
) : HostBridge {

    override val methods: Map<String, HostMethod> = mapOf(
        "perm.status" to { _ -> status() },
        "perm.request" to { a -> request(a.str("permission")) },
        "perm.openSettings" to { a ->
            val ctx = env.activity?.activity ?: env.app
            when (a.str("page")) {
                "accessibility" -> openAccessibilitySettings(ctx)
                "notificationListener" -> openNotificationListenerSettings(ctx)
                "allFiles" -> openManageAllFiles(ctx)
                "writeSettings" -> openWriteSettings(ctx)
                "dnd" -> openDndAccessSettings(ctx)
                "appNotifications" -> openAppNotificationSettings(ctx)
                "appDetails" -> openAppDetailsSettings(ctx)
                else -> throw HostException("badArgs", "Unknown page")
            }
            null
        },
        "screen.state" to { _ -> screenState() },
        // A screen task runs inside a chat turn: stopping the running turns stops it.
        "screen.stop" to { _ -> AppGraph.chatViewModel.supersedeInFlight(); null },
        "screen.resume" to { a -> resumeScreen(a.bool("continue")) },
    )

    override val topics: Map<String, HostTopic> = mapOf(
        // Re-read on every resume: the user may have changed access in Settings.
        "perm.status" to { _ -> env.resumes.map { status() }.distinctUntilChanged() },
        // The accessibility bridge has no Flow: polled once a second while watched, and pushed right away when a
        // task starts, pauses, resumes or ends.
        "screen.state" to { _ ->
            merge(
                flow {
                    while (true) {
                        emit(Unit)
                        delay(SCREEN_POLL_MS)
                    }
                },
                ScreenTaskState.ui.drop(1).map { },
                ScreenTask.live.drop(1).map { },
            ).map { screenState() }.distinctUntilChanged()
        },
    )

    private fun status(): HostMap = encodeStatus(readPhoneControlsStatus(env.app), shizukuReady())

    /** null when Shizuku isn't installed or running, else whether NovaAgent may use it. */
    private fun shizukuReady(): Boolean? = when (runCatching { AppGraph.shizuku.state() }.getOrNull()) {
        com.prajanova.agent.host.phone.ShizukuState.READY -> true
        com.prajanova.agent.host.phone.ShizukuState.NOT_GRANTED -> false
        else -> null
    }

    /**
     * The Phone controls row tap: a runtime dialog when it can still show, else the app's Settings page (the dialog
     * was refused for good). A granted POST_NOTIFICATIONS goes on to notification access, as before.
     */
    private suspend fun request(permission: String): HostMap {
        val ctx = env.activity?.activity ?: env.app
        when (permission) {
            "files", Manifest.permission.MANAGE_EXTERNAL_STORAGE -> {
                openManageAllFiles(ctx)
                return mapOf("granted" to false, "openedSettings" to true)
            }
            "screenControl" -> {
                openAccessibilitySettings(ctx)
                return mapOf("granted" to false, "openedSettings" to true)
            }
            "readNotifications" -> {
                openNotificationListenerSettings(ctx)
                return mapOf("granted" to false, "openedSettings" to true)
            }
            "shizuku", com.prajanova.agent.host.phone.SHIZUKU_PERMISSION -> return mapOf("granted" to requestShizuku(), "openedSettings" to false)
        }
        val runtime = RUNTIME[permission] ?: permission
        if (hasPermission(env.app, runtime)) {
            openAppDetailsSettings(ctx)
            return mapOf("granted" to true, "openedSettings" to true)
        }
        val activity = env.requireActivity()
        val wasRationale = activity.shouldShowRationale(runtime)
        val granted = activity.requestPermission(runtime)
        if (granted) {
            val opened = runtime == Manifest.permission.POST_NOTIFICATIONS && !readPhoneControlsStatus(env.app).readNotifications
            if (opened) openNotificationListenerSettings(ctx)
            return mapOf("granted" to true, "openedSettings" to opened)
        }
        if (!wasRationale && !activity.shouldShowRationale(runtime)) {
            if (runtime == Manifest.permission.POST_NOTIFICATIONS) openAppNotificationSettings(ctx) else openAppDetailsSettings(ctx)
            return mapOf("granted" to false, "openedSettings" to true)
        }
        return mapOf("granted" to false, "openedSettings" to false)
    }

    /** Shizuku's own dialog (from the user's tap on the Phone controls row). False when Shizuku isn't running. */
    private suspend fun requestShizuku(): Boolean = when (runCatching { AppGraph.shizuku.state() }.getOrNull()) {
        com.prajanova.agent.host.phone.ShizukuState.READY -> true
        com.prajanova.agent.host.phone.ShizukuState.NOT_GRANTED -> kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            AppGraph.shizuku.requestPermission { granted -> if (cont.isActive) cont.resumeWith(Result.success(granted)) }
        }
        else -> false
    }

    private fun resumeScreen(go: Boolean): HostMap {
        if (!answerHandBack(go)) throw HostException("notPaused", "No screen task is paused")
        return mapOf("resumed" to go)
    }

    private fun screenState(): HostMap {
        val bridge = NovaAccessibilityService.Bridge
        val front = runCatching { bridge.frontPackage() }.getOrNull()
        return encodeScreen(
            enabled = isAccessibilityServiceEnabled(env.app),
            connected = bridge.enabled(),
            frontPackage = front,
            frontLabel = front?.let(::appLabel),
            task = ScreenTask.live.value,
            handBack = ScreenTaskState.ui.value?.handBack,
        )
    }

    /** The launcher label of [pkg], from the app list (no PackageManager call); null if it isn't a launchable app. */
    private fun appLabel(pkg: String): String? = runCatching {
        AppGraph.appRepository.apps.value.firstOrNull { it.packageName == pkg }?.label
    }.getOrNull()

    companion object {
        private const val SCREEN_POLL_MS = 1_000L

        /** perm.request names (the perm.status keys) to Android permissions. */
        private val RUNTIME = mapOf(
            "contacts" to Manifest.permission.READ_CONTACTS,
            "calendar" to Manifest.permission.READ_CALENDAR,
            "microphone" to Manifest.permission.RECORD_AUDIO,
            "showNotifications" to Manifest.permission.POST_NOTIFICATIONS,
        )

        /**
         * `screen.state`. `task` is `{label, step?, app, goal, handBack?}` while a screen task runs, else null;
         * `handBack` is `{reason, title, message}` while the task waits for the user, else null.
         */
        fun encodeScreen(
            enabled: Boolean,
            connected: Boolean,
            frontPackage: String?,
            frontLabel: String?,
            task: ScreenTask.Live?,
            handBack: HandBack? = null,
        ): HostMap = mapOf(
            "enabled" to enabled,
            "connected" to connected,
            "frontPackage" to frontPackage,
            "frontLabel" to frontLabel,
            "task" to task?.let {
                mapOf(
                    "label" to if (it.waitingForYou) "Waiting for your OK in NovaAgent" else it.label,
                    "step" to it.step.takeIf { s -> s > 0 }?.toLong(),
                    "app" to it.app,
                    "goal" to it.goal,
                    "handBack" to handBack?.let { hb ->
                        mapOf(
                            "reason" to hb.name,
                            "title" to hb.title,
                            "message" to hb.text,
                        )
                    },
                )
            },
        )

        fun encodeStatus(s: PhoneControlsStatus, shizuku: Boolean?): HostMap = mapOf(
            "contacts" to s.contacts,
            "calendar" to s.calendar,
            "microphone" to s.microphone,
            "files" to s.files,
            "showNotifications" to s.showNotifications,
            "readNotifications" to s.readNotifications,
            "screenControl" to s.screenControl,
            "shizuku" to shizuku,
        )
    }
}
