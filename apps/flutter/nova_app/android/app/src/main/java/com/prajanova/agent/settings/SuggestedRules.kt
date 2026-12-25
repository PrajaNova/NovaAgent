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
        title = "Morning briefing",
        description = "Weekdays at 07:00 · your calendar, the weather and news",
        request = "Give me my calendar for today, the weather and the top news",
        time = "07:00",
        days = "weekdays",
    ),
    SuggestedRule(
        title = "Evening catch-up",
        description = "Every day at 21:00 · a summary of messages you missed",
        request = "Sum up the messages I missed today",
        time = "21:00",
        days = "daily",
    ),
    SuggestedRule(
        title = "Weekly note review",
        description = "Sundays at 18:00 · the notes you saved this week",
        request = "List the notes I saved this week",
        time = "18:00",
        days = "sunday",
    ),
)
