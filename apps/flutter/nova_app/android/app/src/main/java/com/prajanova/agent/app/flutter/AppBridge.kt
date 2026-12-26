package com.prajanova.agent.app.flutter

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.StartupPermissions
import com.prajanova.agent.app.missingStartupPermissions
import com.prajanova.agent.chat.ImageResult
import com.prajanova.agent.chat.checkFileAvailability
import com.prajanova.agent.chat.FileAvailability
import com.prajanova.agent.chat.decodeImageFile
import com.prajanova.agent.core.FontScale
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.Theme
import com.prajanova.agent.platform.accessibility.NovaAccessibilityService
import com.prajanova.agent.platform.attach.openFileIntent
import com.prajanova.agent.platform.attach.shareFileIntent
import com.prajanova.agent.settings.VoiceSettings
import com.prajanova.agent.settings.isAccessibilityServiceEnabled
import com.prajanova.agent.settings.safeStartActivity
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoicePacing
import com.prajanova.agent.voice.models.VoiceModels
import java.io.ByteArrayOutputStream
import uniffi.nova_ffi.FfiHostedConfig
import uniffi.nova_ffi.hostedTestConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** What every bridge shares: the app, the activity on screen (if any) and its lifecycle. */
internal class HostEnv(val app: Application) {
    var activity: HostActivity? = null

    /** True between the activity's onResume and onPause. */
    val resumed = MutableStateFlow(false)

    /** Bumped on every onResume, so status topics re-read the phone. */
    val resumes = MutableStateFlow(0L)

    fun requireActivity(): HostActivity = activity ?: throw HostException("noActivity", "NovaAgent isn't on screen")
}

/** `app.*`, `settings.*`, `memory.*`, `skills.list`, `contacts.names`, `hosted.*`, `activity.list`, files and sharing. */
internal class AppBridge(private val env: HostEnv) : HostBridge {
    private val repo get() = AppGraph.settingsRepository

    override val methods: Map<String, HostMethod> = mapOf(
        "app.bootstrap" to { _ ->
            val s = repo.settings.first()
            val info = env.app.packageManager.getPackageInfo(env.app.packageName, 0)
            mapOf(
                "onboardingDone" to s.onboardingDone,
                "settings" to HostCodec.settings(s),
                "platform" to "android",
                "sdk" to Build.VERSION.SDK_INT.toLong(),
                "totalRamBytes" to AppGraph.totalRamBytes(),
                "appVersion" to info.versionName,
            )
        },
        "app.finishOnboarding" to { _ -> repo.setOnboardingDone(true); null },
        "app.startupCheck" to { _ ->
            val missing = if (StartupPermissions.askedRuntimePermissionsThisProcess) emptyList() else missingStartupPermissions(env.app)
            mapOf(
                "missingRuntime" to missing,
                "showScreenControlPrompt" to (missing.isEmpty() && !StartupPermissions.dismissedScreenControlThisProcess &&
                    !isAccessibilityServiceEnabled(env.app)),
            )
        },
        "app.requestStartupPermissions" to { _ ->
            StartupPermissions.askedRuntimePermissionsThisProcess = true
            val missing = missingStartupPermissions(env.app)
            val granted = if (missing.isEmpty()) emptyMap() else env.requireActivity().requestPermissions(missing.toTypedArray())
            mapOf("granted" to granted)
        },
        "app.dismissScreenControlPrompt" to { _ -> StartupPermissions.dismissedScreenControlThisProcess = true; null },
        "app.licenses" to { _ ->
            VoiceSettings.licenses(VoiceModels.all).map { mapOf("name" to it.name, "license" to it.license, "text" to it.detail) }
        },
        "settings.get" to { _ -> HostCodec.settings(repo.settings.first()) },
        "settings.set" to { a -> setSetting(a.str("key"), a["value"]); null },
        "memory.forget" to { a -> AppGraph.memory.forget(a.str("key")); null },
        "memory.add" to { a -> AppGraph.memory.add(a.str("text")); null },
        "skills.list" to { _ ->
            AppGraph.skills.skills.map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "description" to it.description,
                    "tools" to it.tools,
                    "pickable" to it.pickable,
                    "hint" to it.hint,
                )
            }
        },
        "contacts.names" to { _ ->
            if (!com.prajanova.agent.settings.hasPermission(env.app, android.Manifest.permission.READ_CONTACTS)) {
                throw HostException("needsPermission", "Allow contacts access to pick a contact")
            }
            withContext(Dispatchers.IO) { AppGraph.contactResolver.allNames() }
        },
        "hosted.get" to { _ ->
            val s = repo.settings.first()
            val hasKey = withContext(Dispatchers.IO) { !AppGraph.secretStore.get(PhoneBrain.HOSTED_KEY_SECRET).isNullOrBlank() }
            mapOf("url" to s.hostedUrl, "model" to s.hostedModel, "hasKey" to hasKey)
        },
        "hosted.save" to { a ->
            val url = a.str("url").trim()
            val model = a.str("model").trim()
            if (url.isEmpty() || model.isEmpty()) throw HostException("badArgs", "Enter both a server URL and model name")
            if (a.containsKey("apiKey")) {
                val key = a.strOrNull("apiKey")?.trim()?.ifEmpty { null }
                withContext(Dispatchers.IO) { AppGraph.secretStore.set(PhoneBrain.HOSTED_KEY_SECRET, key) }
            }
            repo.setHostedConnection(url, model)
            null
        },
        "hosted.remove" to { _ -> AppGraph.removeHostedConnection(); null },
        // A cheap real request (the server's model list, or Claude's model info); no chat prompt is sent.
        "hosted.test" to { a ->
            val url = a.str("url").trim()
            val model = a.str("model").trim()
            if (url.isEmpty()) throw HostException("badArgs", "Enter a server URL")
            val key = withContext(Dispatchers.IO) {
                if (a.containsKey("apiKey")) a.strOrNull("apiKey")?.trim()?.ifEmpty { null }
                else AppGraph.secretStore.get(PhoneBrain.HOSTED_KEY_SECRET)
            }
            HostCodec.hostedTest(withContext(Dispatchers.IO) { hostedTestConnection(FfiHostedConfig(url, model, key)) })
        },
        "activity.list" to { a -> activityList(a.longOrNull("limit")?.toInt() ?: 50, a.longOrNull("before")) },
        "files.open" to { a ->
            val ctx = env.activity?.activity ?: env.app
            val intent = withContext(Dispatchers.IO) { openFileIntent(ctx, a.str("path"), a.str("mime")) }
            mapOf("ok" to (intent != null && ctx.safeStartActivity(intent.withNewTaskIfNeeded(ctx))))
        },
        "files.share" to { a ->
            val ctx = env.activity?.activity ?: env.app
            val intent = withContext(Dispatchers.IO) {
                shareFileIntent(ctx, a.str("path"), a.str("mime"), a.strOrNull("name") ?: a.str("path").substringAfterLast('/'))
            }
            mapOf("ok" to (intent != null && ctx.safeStartActivity(intent.withNewTaskIfNeeded(ctx))))
        },
        "files.thumbnail" to { a -> thumbnail(a.str("path"), a.longOrNull("maxPx")?.toInt() ?: 512) },
        "text.share" to { a ->
            val ctx = env.activity?.activity ?: env.app
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, a.str("text"))
            ctx.safeStartActivity(Intent.createChooser(send, null).withNewTaskIfNeeded(ctx))
            null
        },
    )

    override val topics: Map<String, HostTopic> = mapOf(
        "settings" to { _ -> repo.settings.map(HostCodec::settings) },
        "memory.list" to { _ -> AppGraph.memory.memories.map { list -> list.map(HostCodec::memory) } },
        "app.lifecycle" to { _ -> env.resumed.map { mapOf("resumed" to it) } },
    )

    private fun Intent.withNewTaskIfNeeded(ctx: android.content.Context): Intent =
        if (ctx is android.app.Activity) this else addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private suspend fun setSetting(key: String, value: Any?) {
        fun bool() = value as? Boolean ?: throw HostException("badArgs", "$key needs a bool")
        when (key) {
            "fontScale" -> repo.setFontScale(FontScale.valueOf(value as String))
            "theme" -> repo.setTheme(Theme.valueOf(value as String))
            "voiceReply" -> repo.setVoiceReply(bool())
            "voiceHandsFree" -> repo.setVoiceHandsFree(bool())
            "voiceSpeakerId" -> repo.setVoiceSpeakerId((value as Number).toInt())
            "voiceSpeed" -> repo.setVoiceSpeed((value as Number).toFloat())
            "voicePacing" -> repo.setVoicePacing(VoicePacing.valueOf(value as String))
            "voiceListenSensitivity" -> repo.setVoiceListenSensitivity(ListenSensitivity.valueOf(value as String))
            "voiceNoiseReduction" -> repo.setVoiceNoiseReduction(bool())
            "wakeScreenOff" -> repo.setWakeScreenOff(bool())
            "talkHintShown" -> repo.setTalkHintShown(bool())
            "voiceBubble" -> {
                repo.setVoiceBubble(bool())
                if (!bool()) NovaAccessibilityService.Bridge.bubbleTurnedOff()
            }
            "keepModelLoaded" -> repo.setKeepModelLoaded(bool())
            "replyStats" -> repo.setReplyStats(bool())
            "hostedTypedChats" -> repo.setHostedTypedChats(bool())
            else -> throw HostException("badArgs", "Unknown setting $key")
        }
    }

    /**
     * What ran lately, newest first: each recorded turn (the Rust `TracesStore`, last 7 days / 200 turns) and each
     * rule run. See [ActivityRows].
     */
    private suspend fun activityList(limit: Int, before: Long?): List<HostMap> {
        val turns = withContext(Dispatchers.IO) {
            runCatching { AppGraph.traces.recentTurns(ActivityRows.MAX_TURNS.toUInt()) }.getOrDefault(emptyList())
        }
        val rules = AppGraph.taskScheduler.tasks.first().map { t ->
            ActivityRows.Rule(t.id, t.name.ifBlank { runCatching { t.describe }.getOrDefault(t.request) }, AppGraph.taskScheduler.runs(t.id).first())
        }
        return ActivityRows.build(turns, AppGraph.chats.chats.first(), rules, limit, before)
    }

    private suspend fun thumbnail(path: String, maxPx: Int): HostMap = withContext(Dispatchers.IO) {
        when (checkFileAvailability(path)) {
            FileAvailability.NEEDS_PERMISSION -> mapOf("status" to "needsPermission")
            FileAvailability.UNAVAILABLE -> mapOf("status" to "invalid")
            FileAvailability.AVAILABLE -> when (val r = decodeImageFile(path, maxPx.coerceIn(16, 2048))) {
                is ImageResult.Ok -> {
                    val out = ByteArrayOutputStream()
                    r.bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    r.bitmap.recycle()
                    mapOf("status" to "ok", "bytes" to out.toByteArray())
                }
                ImageResult.TooLarge -> mapOf("status" to "tooLarge")
                ImageResult.Invalid -> mapOf("status" to "invalid")
            }
        }
    }
}
