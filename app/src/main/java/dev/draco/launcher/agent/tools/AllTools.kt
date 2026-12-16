package dev.draco.launcher.agent.tools

/**
 * Every tool the agent has, in the order the model sees them. One line per tool; a tool's behaviour lives in
 * its own file. This is only the list, not a registry with logic.
 */
val ALL_TOOLS: List<AgentTool> = listOf(
    OpenApp, Call, Message, SendEmail, ReadNotifications, ReplyNotification, ReadScreen, ScreenTap, ScreenType, ScreenScroll, ScreenPress, SetAlarm, SetTimer, AddEvent, WebSearch, Navigate, Media, OpenSettings,
    Flashlight, Note, ListNotes, DeleteNote, Remind, FindFilesTool, DeleteFilesTool, OpenFile, ReadFileTool, DeviceInfoTool, ToggleTool,
)
