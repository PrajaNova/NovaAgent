package com.prajanova.agent.host.phone

import com.prajanova.agent.host.apptools.notifications.NotificationsTool
import com.prajanova.agent.host.apptools.whatsapp.WhatsAppTool
import com.prajanova.agent.host.apptools.youtube.YouTubeTool

/**
 * Every tool the agent has, in the order the model sees them. One line per tool; a tool's behaviour lives in
 * its own file. This is only the list, not a registry with logic.
 */
val ALL_TOOLS: List<AgentTool> = listOf(
    OpenApp, UseApp, Call, Message, SendEmail, SetAlarm, SetTimer, AddEvent, ReadCalendar, WebSearch, Navigate, OpenLink, Media, OpenSettings,
    Flashlight, DisplaySound, Note, ListNotes, DeleteNote, Forget, Remind, ScheduleTask, ListRules, ChangeRule, DeleteRule, FindFilesTool, DeleteFilesTool, CreateFile, OpenFile, ReadFileTool, DeviceInfoTool, ToggleTool,
    NotificationsTool, CompareRoutes, FetchPage, ReadScreen, ScreenConfirm, YouTubeTool, WhatsAppTool,
    SearchTools, GetTime, SkillRead,
)
