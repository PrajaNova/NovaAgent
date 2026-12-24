package com.prajanova.agent.app.flutter

import android.Manifest
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.VoiceService
import com.prajanova.agent.settings.WakeToggleController
import com.prajanova.agent.settings.hasPermission
import com.prajanova.agent.settings.isAccessibilityServiceEnabled
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.PackState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.tts.SupertonicVoices
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/**
 * `voice.*`. Methods that need the voice runtime create the [VoiceController] (as a mic tap did before) and attach
 * it to the chat; watching `voice.state` / `voice.levels` / `voice.pack` / `voice.model` never creates anything and
 * sends the idle state until it exists.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class VoiceBridge(private val env: HostEnv, private val attachVoice: () -> VoiceController) : HostBridge {

    private fun packReady(): Boolean = AppGraph.modelManager.pack.value is PackState.Ready

    override val methods: Map<String, HostMethod> = mapOf(
        "voice.tapMic" to { _ ->
            if (!packReady()) mapOf("needsSetup" to true) else { attachVoice().tapMic(); mapOf("needsSetup" to false) }
        },
        "voice.startTalkMode" to { _ ->
            if (!packReady()) mapOf("needsSetup" to true) else { attachVoice().startTalkMode(); mapOf("needsSetup" to false) }
        },
        "voice.endTalkMode" to { _ -> AppGraph.voiceControllerIfCreated()?.endTalkMode(); null },
        "voice.holdStart" to { _ -> if (packReady()) attachVoice().holdStart(); null },
        "voice.holdEnd" to { _ -> AppGraph.voiceControllerIfCreated()?.holdEnd(); null },
        "voice.bargeIn" to { _ -> AppGraph.voiceControllerIfCreated()?.bargeIn(); null },
        "voice.stop" to { _ -> AppGraph.voiceControllerIfCreated()?.stop(); null },
        "voice.setMuted" to { a -> AppGraph.voiceControllerIfCreated()?.setMuted(a.bool("muted")); null },
        "voice.clearMessage" to { _ -> AppGraph.voiceControllerIfCreated()?.clearMessage(); null },
        "voice.previewVoice" to { _ -> attachVoice().previewVoice(AppGraph.settingsRepository.settings.first()); null },
        "voice.readAloud" to { a -> attachVoice().readAloud(a.str("text")); null },
        "voice.voices" to { _ -> mapOf("count" to SupertonicVoices.COUNT.toLong()) },
        "voice.pack.download" to { _ -> AppGraph.modelManager.downloadPack(); null },
        "voice.pack.delete" to { _ -> AppGraph.modelManager.deletePack(); null },
        "voice.model.download" to { a -> AppGraph.modelManager.download(modelId(a)); null },
        "voice.model.delete" to { a -> AppGraph.modelManager.delete(modelId(a)); null },
        "voice.setWakeWord" to { a -> setWakeWord(a.bool("enabled")) },
    )

    override val topics: Map<String, HostTopic> = mapOf(
        "voice.state" to { _ -> AppGraph.voiceCreated.flatMapLatest { vc -> vc?.let(::voiceState) ?: flowOf(IDLE) } },
        // Its own topic, conflated to ~30 Hz so a slow UI never queues levels.
        "voice.levels" to { _ ->
            AppGraph.voiceCreated.flatMapLatest { vc ->
                if (vc == null) flowOf(mapOf("in" to 0.0, "out" to 0.0))
                else combine(vc.level, vc.outputLevel) { i, o -> mapOf("in" to i.toDouble(), "out" to o.toDouble()) }
            }.conflate().onEach { delay(LEVEL_FRAME_MS) }
        },
        "voice.pack" to { _ -> AppGraph.modelManagerCreated.flatMapLatest { m -> m?.pack ?: flowOf(null) }.map(HostCodec::pack) },
        "voice.model" to { a ->
            val id = modelId(a)
            val total = com.prajanova.agent.voice.models.VoiceModels.all.firstOrNull { it.id == id }?.approxBytes
            AppGraph.modelManagerCreated.flatMapLatest { m -> m?.state(id) ?: flowOf(null) }.map { HostCodec.voiceModel(id.name, it, total) }
        },
    )

    private fun voiceState(vc: VoiceController): Flow<Any?> = combine(
        combine(vc.phase, vc.partial, vc.talkMode) { p, partial, talk -> Triple(p, partial, talk) },
        vc.message,
        vc.readingAloud,
        combine(vc.bubbleConversation, vc.muted, ::Pair),
    ) { (phase, partial, talk), message, reading, (bubble, muted) ->
        mapOf(
            "phase" to phase.name,
            "partial" to partial,
            "talkMode" to talk,
            "message" to message,
            "readingAloud" to reading,
            "bubbleConversation" to bubble,
            "muted" to muted,
        )
    }

    private fun modelId(a: HostArgs): VoiceModelId =
        runCatching { VoiceModelId.valueOf(a.str("id")) }.getOrNull() ?: throw HostException("badArgs", "Unknown voice model")

    /** The "Hey Nova" switch. Returns what's missing instead of asking, so the UI can explain before it asks. */
    private suspend fun setWakeWord(enabled: Boolean): HostMap {
        var needs: String? = null
        val ok = WakeToggleController(
            hasMicPermission = { hasPermission(env.app, Manifest.permission.RECORD_AUDIO) },
            requestMicPermission = { needs = "mic" },
            hasOverlayPermission = { isAccessibilityServiceEnabled(env.app) },
            requestOverlayPermission = { needs = "screenControl" },
            isKwsReady = { AppGraph.modelManager.ready(VoiceModelId.KWS_EN) != null },
            downloadKws = {
                AppGraph.modelManager.download(VoiceModelId.KWS_EN)
                AppGraph.modelManager.state(VoiceModelId.KWS_EN).value.also { if (it !is ModelState.Ready) needs = "download" }
            },
            saveWakeWord = AppGraph.settingsRepository::setWakeWord,
            startWakeService = { VoiceService.start(env.app) },
            stopWakeService = {
                AppGraph.bubbleControllerIfCreated()?.stop()
                VoiceService.stop(env.app)
            },
        ).setEnabled(enabled)
        return mapOf("ok" to (ok == enabled), "needs" to needs)
    }

    private companion object {
        const val LEVEL_FRAME_MS = 33L
        val IDLE: Map<String, Any?> = mapOf(
            "phase" to "Idle",
            "partial" to "",
            "talkMode" to false,
            "message" to null,
            "readingAloud" to false,
            "bubbleConversation" to false,
            "muted" to false,
        )
    }
}
