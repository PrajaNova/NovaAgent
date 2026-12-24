package com.prajanova.agent.settings

/** A starter rule offered on the Scheduled screen; [request] set means a "do a task" rule that is ready to go. */
data class SuggestedRule(
    val title: String,
    val description: String,
    val request: String? = null,
    val time: String = "",
    val days: String = "",
)

val SUGGESTED_RULES = listOf(
    SuggestedRule(
        title = "Goodnight message",
        description = "Send the same words to someone every night",
    ),
    SuggestedRule(
        title = "Auto reply at night",
        description = "Answer a contact while you sleep",
    ),
    SuggestedRule(
        title = "News digest",
        description = "Get a daily summary on topics you follow",
        request = "Search the web for the top world news",
        time = "08:00",
        days = "daily",
    ),
)
