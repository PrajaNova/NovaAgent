package com.prajanova.agent.agent.tools

import android.content.Intent
import android.net.Uri
import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import kotlinx.coroutines.withContext

/** Writes an email: opens the user's mail app with the draft filled in; the user taps send there. */
object SendEmail : AgentTool {
    override val spec = ToolSpec(
        "send_email", "Write an email to an address or a contact.",
        listOf(
            str("to", "Email address, or a contact name", false),
            str("subject", "Subject line", false),
            str("body", "What the email says"),
        ),
        Risk.CONFIRM,
    )
    override val triggers = words("email", "e-mail", "mail", "gmail")

    private val ADDRESS = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val who = call.args["to"]?.trim()?.ifEmpty { null }
        val to = when {
            who == null -> null
            ADDRESS.matches(who) -> who
            else -> withContext(env.io) { env.contacts.emailOf(who) }
                ?: return PreparedStep.Unavailable(ToolTexts.noEmailFor(who))
        }
        val subject = call.args["subject"]?.trim()?.ifEmpty { null }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
            if (to != null) putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            if (subject != null) putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, call.args.getValue("body"))
        }
        return env.intentStep(intent, ToolTexts.emailDesc(to, subject), ToolTexts.emailing(to), needsConfirm = true)
    }
}
