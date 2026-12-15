package dev.draco.launcher.agent

import dev.draco.launcher.agent.tools.FindFiles
import dev.draco.launcher.agent.tools.TOGGLE_SETTINGS
import java.time.LocalDateTime
import java.time.format.DateTimeParseException

private fun str(name: String, description: String, required: Boolean = true) =
    ParamSpec(name, ParamType.STRING, description, required)

private fun enumP(name: String, description: String, values: List<String>, required: Boolean = true) =
    ParamSpec(name, ParamType.ENUM, description, required, values)

val DEFAULT_TOOLS: List<ToolSpec> = listOf(
    ToolSpec("open_app", "Open an installed app by name.", listOf(str("name", "App name"))),
    ToolSpec("call", "Start a phone call to a contact or number.", listOf(str("who", "Contact name or phone number"))),
    ToolSpec(
        "message", "Send a text message to a contact or number.",
        listOf(str("who", "Contact name or phone number"), str("text", "Message body")),
        Risk.CONFIRM,
    ),
    ToolSpec(
        "set_alarm", "Set an alarm at a time of day.",
        listOf(ParamSpec("time", ParamType.TIME_HHMM, "Time as 24h HH:mm"), str("label", "Alarm label", false)),
    ),
    ToolSpec(
        "set_timer", "Start a countdown timer.",
        listOf(ParamSpec("seconds", ParamType.INT, "Duration in seconds"), str("label", "Timer label", false)),
    ),
    ToolSpec(
        "add_event", "Add an event to the calendar.",
        listOf(
            str("title", "Event title"),
            ParamSpec("start", ParamType.DATETIME, "Start as yyyy-MM-ddTHH:mm local time"),
            ParamSpec("end", ParamType.DATETIME, "End as yyyy-MM-ddTHH:mm local time", false),
            str("location", "Event location", false),
        ),
    ),
    ToolSpec("web_search", "Search the web.", listOf(str("query", "Search query"))),
    ToolSpec(
        "navigate", "Start navigation to a destination.",
        listOf(
            str("destination", "Place name or address"),
            enumP("mode", "Travel mode", listOf("driving", "walking", "bicycling", "transit"), false),
        ),
    ),
    ToolSpec(
        "media", "Control media playback.",
        listOf(enumP("action", "Playback action", listOf("play", "pause", "next", "previous"))),
    ),
    ToolSpec(
        "open_settings", "Open a system settings page.",
        listOf(
            enumP(
                "page", "Settings page",
                listOf("wifi", "bluetooth", "display", "battery", "sound", "apps", "notifications", "location", "data"),
            ),
        ),
    ),
    ToolSpec("flashlight", "Turn the flashlight on or off.", listOf(enumP("state", "Flashlight state", listOf("on", "off")))),
    ToolSpec("note", "Save a note.", listOf(str("text", "Note text"))),
    ToolSpec("list_notes", "Show saved notes.", emptyList()),
    ToolSpec(
        "delete_note", "Delete a saved note by id.",
        listOf(ParamSpec("id", ParamType.INT, "Note id")),
        Risk.CONFIRM,
    ),
    ToolSpec(
        "remind", "Set a reminder at a date and time.",
        listOf(str("text", "Reminder text"), ParamSpec("at", ParamType.DATETIME, "When, as yyyy-MM-ddTHH:mm local time")),
    ),
    ToolSpec(
        "find_files", "List the user's files, photos, screenshots and documents, newest first (top 10).",
        listOf(
            str("query", "Words from the file name, only if the user gave one (e.g. invoice); leave out otherwise", false),
            enumP("folder", "Only this folder; leave out unless the user names it", FindFiles.FOLDERS, false),
            enumP("kind", "Kind of file", FindFiles.KINDS, false),
        ),
    ),
    ToolSpec(
        "open_file", "Open a photo, screenshot, video, audio file or PDF on screen. Use a path from find_files.",
        listOf(str("path", "Full path from find_files")),
    ),
    ToolSpec(
        "read_file", "Read a text, markdown, csv, json or PDF file from shared storage (first 8000 characters).",
        listOf(str("path", "Absolute path, e.g. /storage/emulated/0/Download/notes.txt")),
    ),
    ToolSpec("device_info", "Battery, charging, temperature, free storage and Android version.", emptyList()),
    ToolSpec(
        "toggle", "Turn a phone setting on or off.",
        listOf(
            enumP("setting", "Setting", TOGGLE_SETTINGS),
            enumP("on", "true to turn on, false to turn off", listOf("true", "false")),
        ),
        Risk.CONFIRM,
    ),
)

class ToolRegistry(val specs: List<ToolSpec> = DEFAULT_TOOLS) {
    private val byName = specs.associateBy { it.name }

    fun spec(name: String): ToolSpec? = byName[name]

    /** Returns null if the call is valid, otherwise the reason it is not. */
    fun validate(call: ToolCall): String? {
        val spec = byName[call.tool] ?: return "Unknown tool: ${call.tool}"
        val known = spec.params.associateBy { it.name }
        for (key in call.args.keys) {
            if (key !in known) return "Unknown parameter '$key' for ${spec.name}"
        }
        for (p in spec.params) {
            val value = call.args[p.name]
            if (value == null) {
                if (p.required) return "Missing required parameter '${p.name}' for ${spec.name}"
                continue
            }
            checkValue(p, value)?.let { return it }
        }
        return null
    }

    fun normalize(call: ToolCall): ToolCall {
        val spec = byName[call.tool] ?: return call
        val enums = spec.params.filter { it.type == ParamType.ENUM }.map { it.name }.toSet()
        return call.copy(args = call.args.mapValues { (k, v) -> if (k in enums) v.trim().lowercase() else v })
    }

    private fun checkValue(p: ParamSpec, value: String): String? = when (p.type) {
        ParamType.STRING -> if (value.isBlank()) "Parameter '${p.name}' is empty" else null
        ParamType.INT ->
            if (value.isNotEmpty() && value.all { it in '0'..'9' } && value.toIntOrNull() != null) null
            else "Parameter '${p.name}' must be a non-negative integer"
        ParamType.TIME_HHMM -> if (TIME_RE.matches(value)) null else "Parameter '${p.name}' must be HH:mm (00:00-23:59)"
        ParamType.DATETIME ->
            try {
                LocalDateTime.parse(value)
                null
            } catch (_: DateTimeParseException) {
                "Parameter '${p.name}' must be yyyy-MM-ddTHH:mm"
            }
        ParamType.ENUM ->
            if (p.enumValues.any { it.equals(value.trim(), ignoreCase = true) }) null
            else "Parameter '${p.name}' must be one of ${p.enumValues.joinToString()}"
    }

    private companion object {
        val TIME_RE = Regex("([01]\\d|2[0-3]):[0-5]\\d")
    }
}
