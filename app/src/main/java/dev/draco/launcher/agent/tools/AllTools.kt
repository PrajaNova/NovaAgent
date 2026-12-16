package dev.draco.launcher.agent.tools

/**
 * Every tool the agent has, in the order the model sees them. One line per tool; a tool's behaviour lives in
 * its own file. This is only the list, not a registry with logic.
 */
val ALL_TOOLS: List<AgentTool> = listOf(
    OpenApp, Call, Message, SendEmail, SetAlarm, SetTimer, AddEvent, ReadCalendar, WebSearch, Navigate, OpenLink, Media, OpenSettings,
    Flashlight, Note, ListNotes, DeleteNote, Remind, FindFilesTool, DeleteFilesTool, CreateFile, OpenFile, ReadFileTool, DeviceInfoTool, ToggleTool,
    ReadNotifications, ReplyNotification, CompareRoutes, FetchPage, ReadScreen, ScreenTap, ScreenType, ScreenScroll, ScreenPress,
    SkillRead,
)
