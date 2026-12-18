package com.prajanova.agent.host.phone

import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.core.CoreHolder
import uniffi.nova_ffi.TurnSource

/** Starts a phone call (opens the dialer; the user taps to dial). */
object Call : ContactTool {
    override val spec = CoreHolder.spec("phone_call")
    override val triggers = words("call", "ring", "dial", "phone")

    override fun forContact(call: ToolCall, option: ContactOption, env: ToolEnv): PreparedStep = env.intentStep(
        Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", option.number, null)),
        ToolTexts.callDesc(option), ToolTexts.calling(option), needsConfirm = CoreHolder.requiresConfirm(spec.name, source = TurnSource.LOCAL),
    )
}
