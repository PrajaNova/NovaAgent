package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

/** "screen" but not "screenshot(s)": those mean files. */
private val SCREEN_TRIGGERS = Regex("\\bscreen(?!shot)", RegexOption.IGNORE_CASE)

private fun needAccessibility() = PreparedStep.Unavailable(ToolTexts.NEED_ACCESSIBILITY, ACCESSIBILITY_PERMISSION)

/** Shows what is on the screen as a short numbered outline. The screen's text is untrusted. */
object ReadScreen : AgentTool {
    override val spec = ToolSpec(
        "read_screen",
        "Read what is on the screen right now as a numbered list of buttons, inputs and text.",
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

/**
 * Opens an app and lets NovaAgent work in it until [task] is done (`ScreenTask` runs the steps after this card). One
 * tap-only card covers ordinary taps, typing and scrolling in that app; risky taps still ask ([ScreenConfirm]).
 */
object UseApp : AgentTool {
    override val spec = ToolSpec(
        "use_app",
        "Do something inside an app by tapping, typing and scrolling in it, or look something up in it. Use this instead of open_app when " +
            "the user wants more than just opening the app.",
        listOf(str("app", "App name"), str("task", "What to do in the app, in the user's words")), Risk.CONFIRM,
    )
    override val triggers = Regex(
        "\\b(tap\\b|click|scroll|swipe|press\\b|type in|(open|use|launch|start|go to)\\b.+\\b(and|then|to)\\b|in (the )?\\w+ app\\b)",
        RegexOption.IGNORE_CASE,
    )

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val name = call.args.getValue("app")
        val app = findApp(name, env.apps.apps.value) ?: return PreparedStep.Unavailable(ToolTexts.noAppCalled(name))
        if (ScreenOutline.denied(app.packageName)) return PreparedStep.Unavailable(ToolTexts.SCREEN_DENIED)
        return PreparedStep.Ready(ToolTexts.useAppDesc(app.label, call.args.getValue("task")), needsConfirm = true) {
            env.appActions.launch(app)
            ToolTexts.opening(app.label)
        }
    }
}

/** The card for one risky tap during a [UseApp] task. It does nothing itself: the task taps after a yes. Never offered to the model. */
object ScreenConfirm : AgentTool {
    override val spec = ToolSpec("screen_confirm", "Ask the user to approve one tap.", listOf(str("what", "The tap")), Risk.CONFIRM)

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep =
        PreparedStep.Ready(call.args.getValue("what"), needsConfirm = true) { ToolTexts.APPROVED }
}
