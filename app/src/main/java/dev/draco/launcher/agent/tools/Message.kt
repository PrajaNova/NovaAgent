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
            ToolTexts.textDesc(option, text), ToolTexts.texting(option), needsConfirm = spec.risk == Risk.CONFIRM,
        )
    }
}
