package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.net.Uri
import dev.nova.agent.agent.exec.ContactOption
import dev.nova.agent.core.CoreHolder
import uniffi.nova_ffi.TurnSource

/** Starts a phone call (opens the dialer; the user taps to dial). */
object Call : ContactTool {
    override val spec = ToolSpec("phone_call", "Start a phone call to a contact or number.", listOf(str("who", "Contact name or phone number")))
    override val triggers = words("call", "ring", "dial", "phone")

    override fun forContact(call: ToolCall, option: ContactOption, env: ToolEnv): PreparedStep = env.intentStep(
        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", option.number, null)),
        ToolTexts.callDesc(option), ToolTexts.calling(option), needsConfirm = CoreHolder.requiresConfirm(spec.name, source = TurnSource.LOCAL),
    )
}
