package com.prajanova.agent.platform.apps

import android.content.Context
import android.content.pm.LauncherApps
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Builds an [AppEntry] with the canonical id `"$pkg/$activity#$serial"`. */
fun appEntryOf(
    label: String,
    pkg: String,
    activity: String,
    serial: Long,
    isWork: Boolean,
    category: AppCategory = AppCategory.OTHER,
): AppEntry =
    AppEntry(
        id = "$pkg/$activity#$serial",
        label = label,
        packageName = pkg,
        activityName = activity,
        userSerial = serial,
        isWork = isWork,
        category = category,
    )

interface AppSource {
    fun load(): List<AppEntry>

    /** Registers [onChange] for package changes; returns an unregister function. */
    fun observeChanges(onChange: () -> Unit): () -> Unit
}

class LauncherAppsSource(context: Context) : AppSource {
    private val ctx = context.applicationContext
    private val launcherApps = ctx.getSystemService(LauncherApps::class.java)
    private val userManager = ctx.getSystemService(UserManager::class.java)

    override fun load(): List<AppEntry> {
        val me = Process.myUserHandle()
        val out = ArrayList<AppEntry>()
        for (profile in userManager.userProfiles) {
            val serial = userManager.getSerialNumberForUser(profile)
            val isWork = profile != me
            for (info in launcherApps.getActivityList(null, profile)) {
                val pkg = info.componentName.packageName
                if (pkg == ctx.packageName) continue
                out += appEntryOf(
                    label = info.label.toString(),
                    pkg = pkg,
                    activity = info.componentName.className,
                    serial = serial,
                    isWork = isWork,
                    category = categoryOf(info.applicationInfo.category),
                )
            }
        }
        return out
    }

    override fun observeChanges(onChange: () -> Unit): () -> Unit {
        val cb = object : LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String, user: UserHandle) = onChange()
            override fun onPackageAdded(packageName: String, user: UserHandle) = onChange()
            override fun onPackageChanged(packageName: String, user: UserHandle) = onChange()
            override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = onChange()
            override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = onChange()
        }
        launcherApps.registerCallback(cb)
        return { launcherApps.unregisterCallback(cb) }
    }
}

class AppRepository(
    private val source: AppSource,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps

    private var debounce: Job? = null
    private var unregister: (() -> Unit)? = null

    // Case-insensitive by label; personal before work on ties so name lookups prefer personal.
    private val order = compareBy<AppEntry>({ it.label.lowercase() }, { it.isWork }, { it.id })

    fun start() {
        synchronized(this) {
            if (unregister != null) return
            unregister = source.observeChanges { scheduleReload(DEBOUNCE_MS) }
            scheduleReload(0L)
        }
    }

    fun stop() {
        synchronized(this) {
            unregister?.invoke()
            unregister = null
            debounce?.cancel()
            debounce = null
        }
    }

    fun find(id: String): AppEntry? = _apps.value.firstOrNull { it.id == id }

    /** Single job slot: a newer request cancels any older pending or in-flight reload. */
    private fun scheduleReload(delayMs: Long) {
        synchronized(this) {
            if (unregister == null) return
            debounce?.cancel()
            debounce = scope.launch {
                if (delayMs > 0) delay(delayMs)
                reload()
            }
        }
    }

    private suspend fun reload() {
        try {
            _apps.value = withContext(io) { source.load().sortedWith(order) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // Keep the last known list (e.g. a locked or stopped profile).
        }
    }

    private companion object {
        const val DEBOUNCE_MS = 300L
    }
}
