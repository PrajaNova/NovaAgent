package com.prajanova.agent.app.flutter

import android.app.Application
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.voice.VoiceController
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterEngineCache
import io.flutter.embedding.engine.dart.DartExecutor

/**
 * Owns the one FlutterEngine (apps/flutter/nova_module) and its NovaHost channel. The engine is created lazily by
 * the first [com.prajanova.agent.app.MainActivity] (never pre-warmed in Application.onCreate) and kept in
 * [FlutterEngineCache], so later activities reuse it and the UI keeps its state.
 */
internal object NovaFlutter {
    const val ENGINE_ID = "nova"

    lateinit var env: HostEnv
        private set
    private var channel: NovaHostChannel? = null

    /** Creates the engine and channel once; returns the cached engine id. */
    fun ensureEngine(app: Application): String {
        val cache = FlutterEngineCache.getInstance()
        if (cache.contains(ENGINE_ID) && channel != null) return ENGINE_ID
        env = HostEnv(app)
        val engine = FlutterEngine(app)
        channel = NovaHostChannel(engine.dartExecutor.binaryMessenger, bridges(env, ::attachVoice))
        engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
        cache.put(ENGINE_ID, engine)
        return ENGINE_ID
    }

    /** The voice controller, created if needed and attached to the chat with the activity's mic-permission ask. */
    fun attachVoice(): VoiceController = AppGraph.voiceController.also {
        it.attach(AppGraph.chatViewModel) { env.activity?.requestVoiceMic() }
    }

    /** On resume: re-attach a voice controller that already exists (never creates one). */
    fun reattachVoice() {
        AppGraph.voiceControllerIfCreated()?.attach(AppGraph.chatViewModel) { env.activity?.requestVoiceMic() }
    }

    fun envIfCreated(): HostEnv? = if (::env.isInitialized) env else null

    fun bridges(env: HostEnv, attachVoice: () -> VoiceController): List<HostBridge> = listOf(
        AppBridge(env),
        ChatBridge(env),
        ModelsBridge(),
        VoiceBridge(env, attachVoice),
        RulesBridge(env),
        PermBridge(env),
    )
}
