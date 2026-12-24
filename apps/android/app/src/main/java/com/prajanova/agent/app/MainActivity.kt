package com.prajanova.agent.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.graphics.Color.TRANSPARENT
import android.net.Uri
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.prajanova.agent.app.flutter.HostActivity
import com.prajanova.agent.app.flutter.NovaFlutter
import com.prajanova.agent.chat.ChatViewModel
import com.prajanova.agent.chat.ThreadItem
import io.flutter.embedding.android.FlutterFragmentActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The one activity: hosts the Flutter UI (apps/flutter/nova_module) on the cached engine from [NovaFlutter], and
 * keeps the lifecycle hooks the services rely on (bubble hide/show, voice foreground, model unload, wake service).
 * Activity-result launchers are registered here; their callbacks act even after process death (a picked file is
 * attached, a turn's permission answer goes to the chat), and also complete the NovaHost call that asked, if any.
 */
class MainActivity : FlutterFragmentActivity(), HostActivity {
    private val vm: ChatViewModel get() = AppGraph.chatViewModel

    override val activity: Activity get() = this

    private var pendingPermission: CompletableDeferred<Boolean>? = null
    private var pendingPermissions: CompletableDeferred<Map<String, Boolean>>? = null
    private var pendingPick: CompletableDeferred<Boolean>? = null

    // Saved: Android may stop NovaAgent while a dialog, the picker or the camera app is open.
    private var pendingTurnId: Long? = null
    private var pendingScan: String? = null
    private var lastAutoPromptedKey: String? = null

    private lateinit var permissionLauncher: ActivityResultLauncher<String>
    private lateinit var turnPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var micLauncher: ActivityResultLauncher<String>
    private lateinit var multiPermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var photoLauncher: ActivityResultLauncher<PickVisualMediaRequest>
    private lateinit var fileLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var cameraLauncher: ActivityResultLauncher<Uri>

    override fun getCachedEngineId(): String = NovaFlutter.ensureEngine(application)

    override fun shouldDestroyEngineWithHost(): Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        savedInstanceState?.let {
            pendingTurnId = if (it.containsKey(KEY_TURN)) it.getLong(KEY_TURN) else null
            pendingScan = it.getString(KEY_SCAN)
            lastAutoPromptedKey = it.getString(KEY_AUTO_PROMPT)
        }
        NovaFlutter.ensureEngine(application)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), SystemBarStyle.dark(TRANSPARENT))
        NovaFlutter.env.activity = this

        permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            pendingPermission?.complete(granted)
            pendingPermission = null
        }
        turnPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val turnId = pendingTurnId
            pendingTurnId = null
            if (turnId != null) vm.onPermissionResult(turnId, granted)
        }
        micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            AppGraph.voiceControllerIfCreated()?.onMicPermissionResult(granted)
        }
        multiPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            pendingPermissions?.complete(result)
            pendingPermissions = null
        }
        photoLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> onPicked(uri?.toString()) }
        fileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> onPicked(uri?.toString()) }
        cameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
            val scan = pendingScan.takeIf { taken }
            pendingScan = null
            onPicked(scan)
        }

        // A turn's card asking for a runtime permission gets the system dialog by itself, once per request.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.state.collect { state ->
                    val item = state.actionableTurnId?.let { id ->
                        state.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == id } as? ThreadItem.AgentItem
                    }
                    val key = autoPromptKey(item)
                    if (key == null) {
                        lastAutoPromptedKey = null
                    } else {
                        val serialized = "${key.first}:${key.third}:${key.second}"
                        if (lastAutoPromptedKey != serialized) {
                            lastAutoPromptedKey = serialized
                            requestTurnPermission(key.first, key.second)
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingTurnId?.let { outState.putLong(KEY_TURN, it) }
        outState.putString(KEY_SCAN, pendingScan)
        outState.putString(KEY_AUTO_PROMPT, lastAutoPromptedKey)
    }

    private fun onPicked(uri: String?) {
        if (uri != null) vm.attach(uri)
        pendingPick?.complete(uri != null)
        pendingPick = null
    }

    override fun onResume() {
        com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge.hideBubble()
        super.onResume()
        vm.onResumed()
        AppGraph.voiceControllerIfCreated()?.onAppForeground()
        NovaFlutter.reattachVoice()
        NovaFlutter.env.activity = this
        NovaFlutter.env.resumed.value = true
        NovaFlutter.env.resumes.value++
    }

    override fun onPause() {
        NovaFlutter.env.resumed.value = false
        if (!AppGraph.isBubbleInUse()) {
            AppGraph.voiceControllerIfCreated()?.onAppBackground()
        }
        super.onPause()
    }

    override fun onStop() {
        com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge.showBubble()
        AppGraph.onAppBackground()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        AppGraph.onAppForeground()
        lifecycleScope.launch {
            if (AppGraph.settingsRepository.settings.first().wakeWord) {
                VoiceService.start(this@MainActivity)
            }
        }
    }

    override fun onDestroy() {
        if (NovaFlutter.env.activity === this) NovaFlutter.env.activity = null
        pendingPermission?.complete(false)
        pendingPermissions?.cancel()
        pendingPick?.complete(false)
        super.onDestroy()
    }

    // ---- HostActivity ----

    override suspend fun requestPermission(permission: String): Boolean {
        pendingPermission?.complete(false)
        val d = CompletableDeferred<Boolean>().also { pendingPermission = it }
        permissionLauncher.launch(permission)
        return d.await()
    }

    override suspend fun requestPermissions(permissions: Array<String>): Map<String, Boolean> {
        pendingPermissions?.cancel()
        val d = CompletableDeferred<Map<String, Boolean>>().also { pendingPermissions = it }
        multiPermissionLauncher.launch(permissions)
        return d.await()
    }

    override fun requestTurnPermission(turnId: Long, permission: String) {
        pendingTurnId = turnId
        turnPermissionLauncher.launch(permission)
    }

    override fun requestVoiceMic() {
        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    override fun shouldShowRationale(permission: String): Boolean =
        ActivityCompat.shouldShowRequestPermissionRationale(this, permission)

    override suspend fun pickPhoto(): Boolean = pick {
        photoLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    override suspend fun pickFile(): Boolean = pick { fileLauncher.launch(FILE_TYPES) }

    override suspend fun takePicture(): Boolean = pick {
        val uri = AppGraph.attachments.newScan()
        pendingScan = uri.toString()
        cameraLauncher.launch(uri)
    }

    private suspend fun pick(launch: () -> Unit): Boolean {
        pendingPick?.complete(false)
        val d = CompletableDeferred<Boolean>().also { pendingPick = it }
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            pendingPick = null
            return false
        }
        return d.await()
    }

    private companion object {
        const val KEY_TURN = "nova.pendingTurnId"
        const val KEY_SCAN = "nova.pendingScan"
        const val KEY_AUTO_PROMPT = "nova.lastAutoPrompt"

        // Some file apps don't know .md and report it as plain bytes; anything unreadable is refused with a message.
        val FILE_TYPES = arrayOf("application/pdf", "text/*", "application/json", "application/octet-stream")
    }
}
