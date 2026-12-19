package com.prajanova.agent.host.phone

import android.media.AudioManager
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

const val WRITE_SETTINGS_GRANT = "nova.grant.WRITE_SETTINGS"
private const val BRIGHTNESS_STEP = 20

private fun streamFor(call: ToolCall): Pair<Int, String> =
    if (call.args["stream"] == "alarm") AudioManager.STREAM_ALARM to "alarm"
    else AudioManager.STREAM_MUSIC to "media"

private fun brightnessStep(env: ToolEnv, desc: String, target: () -> Int): PreparedStep {
    if (!env.system.canWriteSettings()) {
        return PreparedStep.Unavailable(ToolTexts.NEED_WRITE_SETTINGS, WRITE_SETTINGS_GRANT)
    }
    return PreparedStep.Ready(desc, needsConfirm = false) {
        val level = target().coerceIn(0, 100)
        if (env.system.setBrightness(level)) ToolTexts.brightnessDone(level) else ToolTexts.brightnessFailed
    }
}

private fun volumeStep(
    desc: String,
    label: String,
    stream: Int,
    apply: () -> Boolean,
    env: ToolEnv,
): PreparedStep = PreparedStep.Ready(desc, needsConfirm = false) {
    if (apply()) ToolTexts.volumeDone(label, env.system.volume(stream)) else ToolTexts.volumeFailed(label)
}

private fun brightnessSet(raw: Int, env: ToolEnv): PreparedStep {
    val level = raw.coerceIn(0, 100)
    return brightnessStep(env, ToolTexts.brightnessSetDesc(level)) { level }
}

private fun volumeSet(raw: Int, call: ToolCall, env: ToolEnv): PreparedStep {
    val level = raw.coerceIn(0, 100)
    val (stream, label) = streamFor(call)
    return volumeStep(ToolTexts.volumeSetDesc(label, level), label, stream, { env.system.setVolume(stream, level) }, env)
}

internal val DISPLAY_SOUND_ACTIONS: Map<String, suspend (ToolCall, ToolEnv) -> PreparedStep> = mapOf(
    "brightness_up" to { call, env ->
        call.args["level"]?.toIntOrNull()?.let { brightnessSet(it, env) }
            ?: brightnessStep(env, ToolTexts.brightnessUpDesc()) { env.system.brightness() + BRIGHTNESS_STEP }
    },
    "brightness_down" to { call, env ->
        call.args["level"]?.toIntOrNull()?.let { brightnessSet(it, env) }
            ?: brightnessStep(env, ToolTexts.brightnessDownDesc()) { env.system.brightness() - BRIGHTNESS_STEP }
    },
    "brightness_set" to { call, env ->
        call.args["level"]?.toIntOrNull()?.let { brightnessSet(it, env) }
            ?: PreparedStep.Unavailable(ToolTexts.NEED_LEVEL)
    },
    "volume_up" to { call, env ->
        call.args["level"]?.toIntOrNull()?.let { volumeSet(it, call, env) } ?: run {
            val (stream, label) = streamFor(call)
            volumeStep(ToolTexts.volumeUpDesc(label), label, stream, { env.system.stepVolume(stream, 1) }, env)
        }
    },
    "volume_down" to { call, env ->
        call.args["level"]?.toIntOrNull()?.let { volumeSet(it, call, env) } ?: run {
            val (stream, label) = streamFor(call)
            volumeStep(ToolTexts.volumeDownDesc(label), label, stream, { env.system.stepVolume(stream, -1) }, env)
        }
    },
    "volume_set" to { call, env ->
        call.args["level"]?.toIntOrNull()?.let { volumeSet(it, call, env) }
            ?: PreparedStep.Unavailable(ToolTexts.NEED_LEVEL)
    },
    "mute" to { call, env ->
        val (stream, label) = streamFor(call)
        PreparedStep.Ready(ToolTexts.muteDesc(label), needsConfirm = false) {
            if (env.system.setVolume(stream, 0)) ToolTexts.muteDone(label) else ToolTexts.volumeFailed(label)
        }
    },
)

object DisplaySound : AgentTool {
    override val spec = CoreHolder.spec("display_sound")
    override val triggers = words("bright", "dim", "screen light", "volume", "louder", "quieter", "softer", "mute", "unmute")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val action = call.args["action"].orEmpty()
        val handler = DISPLAY_SOUND_ACTIONS[action]
            ?: return PreparedStep.Unavailable(ToolTexts.invalid("unknown action $action"))
        return handler(call, env)
    }
}
