package com.prajanova.agent.host.phone

/**
 * Every tool the agent has, in the order the model sees them. One line per tool; a tool's behaviour lives in
 * its own file. This is only the list, not a registry with logic.
 */
val ALL_TOOLS: List<AgentTool> = listOf(
    OpenApp, UseApp, Call, Message, SendEmail, SetAlarm, SetTimer, AddEvent, ReadCalendar, WebSearch, Navigate, OpenLink, Media, OpenSettings,
    Flashlight, DisplaySound, Note, ListNotes, DeleteNote, Forget, Remind, ScheduleTask, FindFilesTool, DeleteFilesTool, CreateFile, OpenFile, ReadFileTool, DeviceInfoTool, ToggleTool,
    ReadNotifications, ReplyNotification, CompareRoutes, FetchPage, ReadScreen, ScreenConfirm, SearchYouTube, PlayYouTube, ReadWhatsAppChat, SendWhatsApp,
    SearchTools, GetTime, SkillRead,
)
