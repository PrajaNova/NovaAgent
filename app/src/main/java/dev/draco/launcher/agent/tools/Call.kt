package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.net.Uri
import dev.draco.launcher.agent.Risk
import dev.draco.launcher.agent.exec.ContactOption

/** Starts a phone call (opens the dialer; the user taps to dial). */
object Call : ContactTool {
    override val spec = ToolSpec("phone_call", "Start a phone call to a contact or number.", listOf(str("who", "Contact name or phone number")))
    override val triggers = words("call", "ring", "dial", "phone")

    override fun forContact(call: ToolCall, option: ContactOption, env: ToolEnv): PreparedStep = env.intentStep(
        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", option.number, null)),
        ToolTexts.callDesc(option), ToolTexts.calling(option), needsConfirm = spec.risk == Risk.CONFIRM,
    )
}
