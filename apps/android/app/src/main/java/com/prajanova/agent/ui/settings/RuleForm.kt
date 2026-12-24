package com.prajanova.agent.ui.settings

import com.prajanova.agent.core.ScheduledTask

/** The rule editor's fields (Stitch 55). [toArgs] goes through the same Rust checks as a rule made in chat. */
data class RuleForm(
    val trigger: String = "time",
    val time: String = "07:00",
    val days: String = "daily",
    val contact: String = "",
    val windowFrom: String = "",
    val windowTo: String = "",
    val action: String = "agent",
    val text: String = "",
    val note: String = "",
    val request: String = "",
    val deliver: String = "notify",
    val mode: String = "auto",
) {
    val isTimed get() = trigger == "time"

    /** Whether the rule needs a contact: a message starts it, or it sends the same words. */
    /** Whether the rule sends anything: a task that only shows a notification doesn't, so it never asks first. */
    val sends get() = action != "agent" || deliver != "notify"

    val needsContact get() = !isTimed || action == "send_text"

    /** Switches what starts the rule; a written reply only exists for messages, so a timed rule sends words instead. */
    fun withTrigger(t: String): RuleForm = copy(
        trigger = t,
        action = if (t == "time" && action == "write_reply") "send_text" else action,
        windowFrom = if (t == "time") "" else windowFrom,
        windowTo = if (t == "time") "" else windowTo,
    )

    fun toArgs(): Map<String, String> = buildMap {
        put("trigger", trigger)
        if (isTimed) {
            put("time", time)
            put("days", days)
        } else if (windowFrom.isNotEmpty() && windowTo.isNotEmpty()) {
            put("window_from", windowFrom)
            put("window_to", windowTo)
        }
        if (needsContact) put("contact", contact.trim())
        put("app", "whatsapp")
        put("action", action)
        when (action) {
            "send_text" -> put("text", text.trim())
            "write_reply" -> put("note", note.trim())
            else -> {
                put("request", request.trim())
                put("deliver", deliver)
            }
        }
        put("mode", mode)
    }.filterValues { it.isNotEmpty() }

    companion object {
        fun from(t: ScheduledTask) = RuleForm(
            trigger = t.trigger,
            time = t.time.ifEmpty { "07:00" },
            days = t.days.ifEmpty { "daily" },
            contact = t.contact,
            windowFrom = t.windowFrom,
            windowTo = t.windowTo,
            action = t.action,
            text = t.text,
            note = t.note,
            request = t.request,
            deliver = t.deliver,
            mode = t.mode,
        )
    }
}
