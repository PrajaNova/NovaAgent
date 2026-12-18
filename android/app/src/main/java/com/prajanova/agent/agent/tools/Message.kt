package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.exec.ContactOption
import com.prajanova.agent.core.CoreHolder
import uniffi.nova_ffi.TurnSource

/** Writes a text message (opens the composer; the user taps send). */
object Message : ContactTool {
    override val spec = ToolSpec(
        "message", "Send a text message to a contact or number.",
        listOf(str("who", "Contact name or phone number"), str("text", "Message body")),
        Risk.CONFIRM,
    )
    override val triggers = words("text", "message", "sms", "whatsapp", "send")

    override fun forContact(call: ToolCall, option: ContactOption, env: ToolEnv): PreparedStep {
        val text = call.args["text"].orEmpty()
        return env.intentStep(
            Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", option.number, null)).putExtra("sms_body", text),
            ToolTexts.textDesc(option, text), ToolTexts.texting(option), needsConfirm = CoreHolder.requiresConfirm(spec.name, source = TurnSource.LOCAL),
        )
    }
}
