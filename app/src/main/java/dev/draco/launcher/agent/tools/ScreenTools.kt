package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.Risk
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime

/** "screen" but not "screenshot(s)": those mean files. Other tools own "turn on", "search" and "route". */
private val SCREEN_TRIGGERS = Regex("\\b(screen(?!shot)|tap\\b|click|scroll|press|type in|compare route)", RegexOption.IGNORE_CASE)

private fun needAccessibility() = PreparedStep.Unavailable(ToolTexts.NEED_ACCESSIBILITY, ACCESSIBILITY_PERMISSION)

/** Shows what is on the screen as a short numbered outline. The screen's text is untrusted. */
object ReadScreen : AgentTool {
    override val spec = ToolSpec(
        "read_screen",
        "Read what is on the screen right now as a numbered list of buttons, inputs and text. Use the numbers with screen_tap and screen_type.",
        emptyList(),
    )
    override val triggers = SCREEN_TRIGGERS

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        return PreparedStep.Ready(ToolTexts.READ_SCREEN, needsConfirm = false) {
            when (val r = env.screen.read()) {
                is ScreenReading.Outline -> r.text
                is ScreenReading.Denied -> ToolTexts.SCREEN_DENIED
                ScreenReading.Empty -> ToolTexts.SCREEN_EMPTY
            }
        }
    }
}

/** Taps a numbered item from the last read_screen, after a tap-only card naming it. */
object ScreenTap : AgentTool {
    override val spec = ToolSpec(
        "screen_tap", "Tap item number N from the last read_screen.",
        listOf(ParamSpec("id", ParamType.INT, "Item number from read_screen")), Risk.CONFIRM,
    )
    override val triggers = SCREEN_TRIGGERS

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val id = call.args.getValue("id").toInt()
        val what = env.screen.describe(id) ?: return PreparedStep.Unavailable(ToolTexts.SCREEN_STALE)
        return PreparedStep.Ready(ToolTexts.tapDesc(what), needsConfirm = true) {
            if (env.screen.tap(id)) ToolTexts.tapped(what) else ToolTexts.SCREEN_STALE
        }
    }
}

/** Types into a numbered input from the last read_screen, after a tap-only card showing the exact words. Never into passwords. */
object ScreenType : AgentTool {
    override val spec = ToolSpec(
        "screen_type", "Type text into input number N from the last read_screen.",
        listOf(ParamSpec("id", ParamType.INT, "Input number from read_screen"), str("text", "What to type")), Risk.CONFIRM,
    )
    override val triggers = SCREEN_TRIGGERS

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val id = call.args.getValue("id").toInt()
        val text = call.args.getValue("text")
        val what = env.screen.describe(id) ?: return PreparedStep.Unavailable(ToolTexts.SCREEN_STALE)
        if (what.startsWith("password")) return PreparedStep.Unavailable(ToolTexts.NO_PASSWORDS)
        return PreparedStep.Ready(ToolTexts.typeDesc(text, what), needsConfirm = true) {
            if (env.screen.type(id, text)) ToolTexts.typed(text) else ToolTexts.SCREEN_STALE
        }
    }
}

object ScreenScroll : AgentTool {
    override val spec = ToolSpec(
        "screen_scroll", "Scroll the screen down (to see more) or up.",
        listOf(enumP("direction", "down or up", listOf("down", "up"))),
    )
    override val triggers = SCREEN_TRIGGERS

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val down = call.args["direction"] == "down"
        return PreparedStep.Ready(ToolTexts.scrollDesc(down), needsConfirm = false) {
            if (env.screen.scroll(down)) ToolTexts.scrolled(down) else ToolTexts.NOTHING_TO_SCROLL
        }
    }
}

object ScreenPress : AgentTool {
    override val spec = ToolSpec(
        "screen_press", "Press the Back or Home button.",
        listOf(enumP("button", "back or home", listOf("back", "home"))),
    )
    override val triggers = SCREEN_TRIGGERS

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val button = call.args.getValue("button")
        return PreparedStep.Ready(ToolTexts.pressDesc(button), needsConfirm = false) {
            if (env.screen.press(button)) ToolTexts.pressed(button) else ToolTexts.FAILED
        }
    }
}
