package com.prajanova.agent.host.phone

import android.Manifest
import android.app.SearchManager
import android.content.ActivityNotFoundException
import com.prajanova.agent.host.apptools.notifications.NoNotices
import com.prajanova.agent.host.apptools.notifications.NoticeBoard
import com.prajanova.agent.host.apptools.notifications.NoticeView
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.platform.attach.openFileIntent
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.AppSearch
import com.prajanova.agent.core.ChatMemory
import com.prajanova.agent.core.NotesRepository
import com.prajanova.agent.platform.schedule.ReminderScheduler
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.platform.schedule.TaskScheduler
import com.prajanova.agent.core.SkillCatalog
import java.io.File
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface PreparedStep {
    /** [run] performs the action and returns the done text (or a failure text). */
    data class Ready(val description: String, val run: suspend () -> String) : PreparedStep
    data class ChooseContact(val call: ToolCall, val options: List<ContactOption>) : PreparedStep
    data class Unavailable(val message: String, val permission: String? = null) : PreparedStep
}

/** Every user-facing string the executor produces. */
object ToolTexts {
    const val NO_APP_FOR_INTENT = "No app can do that"
    const val UNLOCK_FIRST = "Unlock your phone first."
    const val TIME_PASSED = "That time has passed"
    const val NEED_CONTACTS = "Allow contacts access to find people"
    const val NEED_NOTIFICATIONS = "Allow notifications so reminders can show"
    const val TIMER_RANGE = "Timers can be 1 second to 24 hours"
    const val FAILED = "Something went wrong"
    const val NOTE_SAVED = "Note saved"
    const val NOTE_DELETED = "Note deleted"
    const val FORGOTTEN = "Forgotten"
    const val NO_NOTES = "No notes yet"
    const val SHOW_NOTES = "Show notes"
    const val TORCH_FAILED = "Couldn't switch the flashlight"
    const val NEED_ALL_FILES = "Allow all files access so NovaAgent can find and read your files"
    const val NOT_SHARED = "I can only read files in shared storage (not Android/ or hidden folders)"
    const val FILE_NOT_FOUND = "That file doesn't exist"
    const val NO_PDF_TEXT = "Can't read PDF text: it has no text layer, is encrypted or is damaged"
    const val TRUNCATED = "\n[truncated]"
    const val PDF_TOO_LARGE = "That PDF is over 40 MB, too big to read on the phone"
    const val DEVICE_INFO = "Check battery and storage"
    const val NO_VISION = "I can't look inside pictures with the current model, so I can only filter by name, date and kind"
    const val DELETE_NEEDS_FILTER = "Say which files to delete, for example screenshots or a file name"
    const val ONLY_MEDIA_TRASH = "I can only move photos, videos and audio to the trash, not other kinds of files"
    const val NOTHING_TO_DELETE = "No files matched, so nothing to delete"
    const val BAD_FIND_DATE = "Can't search that: period must be today, yesterday, last_7_days or last_30_days, and date must be yyyy-MM-dd"

    fun deleteDesc(count: Int, size: String, what: String) = "Move $count $what to the trash ($size)"
    fun deleted(moved: Int, of: Int) =
        if (moved == of) "Moved $moved to the trash; you can restore them from the Gallery trash" else "Moved $moved of $of to the trash; the rest couldn't be moved"
    fun emailDesc(to: String?, subject: String?) =
        "Email ${to ?: "(no recipient yet)"}" + (subject?.let { ": $it" } ?: "")
    fun emailing(to: String?) =
        "Opened an email draft${to?.let { " to $it" } ?: ""} in the mail app. It is NOT sent yet: the user must tap Send there."
    fun noEmailFor(who: String) = "I don't have an email address for $who. Give me the address."
    const val NEED_NOTIFICATION_ACCESS = "Allow notification access so NovaAgent can read and answer your messages"
    fun readNoticesDesc(app: String?) = if (app == null) "Read notifications" else "Read $app notifications"
    fun noNotices(app: String?) = if (app == null) "No recent notifications" else "No recent $app notifications"
    fun noNotice(id: Int) = "That message is gone (notification #$id). Ask me to read notifications again."
    const val NO_REPLYABLE = "I don't see a message I can reply to."
    fun askReplyText(who: String) = "What should I say to $who?"
    fun cantReply(app: String) = "$app doesn't let me reply from the notification"
    fun replyDesc(n: NoticeView, text: String) = "Reply to ${n.title} on ${n.app}: $text"
    fun replied(n: NoticeView) = "Replied to ${n.title} on ${n.app}"
    fun replyFailed(app: String) = "Couldn't send the reply through $app"
    fun chooseDestination(dest: String, places: List<String>) =
        "Which one do you mean by \"$dest\": ${places.joinToString(", ")}?"
    const val NO_MAPS = "Google Maps isn't available on this phone"
    const val ROUTES_UNREADABLE = "I opened Google Maps but couldn't read the routes. Have a look at Maps."
    fun routesDesc(dest: String) = "Check the routes to $dest in Maps"
    fun routesFound(dest: String, options: List<String>) =
        "Routes to $dest (Google Maps):\n" + options.joinToString("\n") { "• $it" }
    const val NO_YOUTUBE = "YouTube isn't available on this phone"
    const val YOUTUBE_UNREADABLE = "I opened YouTube but couldn't read the search results. Have a look at YouTube."
    const val YOUTUBE_NO_LIST = "Search YouTube first so I know which video to play."
    const val YOUTUBE_NOT_OPEN = "YouTube isn't open."
    const val YOUTUBE_PAUSED = "Paused."
    const val YOUTUBE_RESUMED = "Playing."
    const val YOUTUBE_WENT_BACK = "Went back."
    const val YOUTUBE_NOTHING_LISTED = "I can't see any videos on this YouTube screen."
    fun youtubeSearchDesc(query: String) = "Search YouTube for $query"
    fun youtubeNoResults(query: String) = "I couldn't find any YouTube videos for \"$query\"."
    fun youtubeBadIndex(count: Int) = "Pick a video number from 1 to $count"
    fun youtubePlayDesc(title: String) = "Play $title on YouTube"
    fun youtubePlaying(title: String) = "Playing $title"
    fun youtubeFailed(title: String) = "I couldn't start $title."
    const val NO_WHATSAPP = "WhatsApp isn't available on this phone"
    const val WHATSAPP_UNREADABLE = "I opened WhatsApp but couldn't read the screen."
    const val WHATSAPP_NO_SEARCH = "I couldn't open WhatsApp search."
    const val WHATSAPP_LEFT = "WhatsApp kept closing before I could search."
    const val WHATSAPP_NO_ENTRY = "I couldn't find the message box in that WhatsApp chat."
    const val WHATSAPP_NO_SEND = "I typed the message but couldn't find the Send button, so nothing was sent."
    const val WHATSAPP_WHICH_CHAT = "Which WhatsApp chat?"
    const val WHATSAPP_NO_REPLY = "No WhatsApp message to reply to."
    fun whatsappReadDesc(chat: String) = if (chat.isEmpty()) "Read open WhatsApp chat" else "Read WhatsApp chat with $chat"
    fun whatsappSendDesc(chat: String, text: String) = "WhatsApp $chat: \"$text\""
    fun whatsappSent(chat: String, text: String): String = "Sent to $chat: \"$text\"."
    fun whatsappSendUnconfirmed(chat: String) =
        "I tapped Send to $chat but couldn't see the message yet. Check WhatsApp before sending it again."
    fun whatsappReplyDesc(name: String, text: String) = "Reply to $name on WhatsApp: \"$text\""
    fun whatsappReplied(name: String, text: String) = "Replied to $name: \"$text\"."
    fun whatsappNotFound(chat: String) = "I couldn't find a WhatsApp chat matching \"$chat\"."
    fun whatsappSeveral(names: List<String>) =
        "Several WhatsApp chats match: " + names.mapIndexed { i, n -> "${i + 1}. $n" }.joinToString(", ") + ". Which one?"
    fun whatsappWrongChat(chat: String) = "I couldn't confirm that the \"$chat\" WhatsApp chat opened."
    fun whatsappChatEmpty(chat: String) = "Chat: $chat\n(no messages visible)"
    const val NEED_ACCESSIBILITY = "Turn on NovaAgent in Settings → Accessibility so I can use other apps for you"
    const val READ_SCREEN = "Read the screen"
    const val SCREEN_DENIED = "That screen is private (payments, passwords or security), so I won't read or touch it. You do it, then tell me."
    const val SCREEN_EMPTY = "I can't see anything on the screen"
    const val APPROVED = "Approved"
    fun useAppDesc(app: String, task: String) = "Use $app to: $task"
    fun findDesc(q: String) = if (q.isBlank()) "Find files" else "Find files: $q"
    fun openDesc(path: String) = "Open ${path.substringAfterLast('/')}"
    fun opened(path: String) = "Opened ${path.substringAfterLast('/')}"
    const val CANT_OPEN_KIND = "I can only open photos, videos, audio and PDFs"
    fun readDesc(path: String) = "Read ${path.substringAfterLast('/')}"
    fun unsupportedFile(reason: String) = "Can't read that file: $reason"
    fun toggleDesc(label: String, on: Boolean) = "Turn $label ${if (on) "on" else "off"}"
    fun toggleDone(label: String, on: Boolean) = "$label ${if (on) "on" else "off"}"
    fun toggleFailed(label: String) = "Couldn't switch $label"
    fun toggleSettingsDesc(label: String, on: Boolean) =
        "Open $label settings to turn it ${if (on) "on" else "off"} (Shizuku isn't running)"
    fun toggleSettingsDone(label: String, on: Boolean) =
        "Shizuku isn't running, so I opened $label settings: turn it ${if (on) "on" else "off"} there"
    fun shizukuNotGranted(label: String) =
        "To switch $label, NovaAgent needs Shizuku access. Tap Allow to ask Shizuku, then try again."

    fun noAppCalled(name: String) = "No app called $name"
    fun noContact(who: String) = "No contact called $who"
    fun noNote(id: Long) = "No note #$id"
    fun noMemory(what: String) = "Nothing saved about $what"
    fun forgetDesc(text: String) = "Forget: $text"
    fun invalid(reason: String) = "Can't do that: $reason"

    fun openApp(label: String) = "Open $label"
    fun opening(label: String) = "Opening $label"
    fun callDesc(o: ContactOption) = "Call ${who(o)}"
    fun calling(o: ContactOption) = "Calling ${o.name}"
    fun textDesc(o: ContactOption, text: String) = "Text ${who(o)}: $text"
    fun texting(o: ContactOption) = "Texting ${o.name}"
    fun alarmDesc(time: String) = "Set alarm for $time"
    fun alarmDone(time: String) = "Alarm set for $time"
    fun timerDesc(seconds: Int) = "Set timer for ${duration(seconds)}"
    fun timerDone(seconds: Int) = "Timer set for ${duration(seconds)}"
    fun eventDesc(title: String) = "Add $title to calendar"
    fun eventDone(title: String) = "Adding $title"
    fun searchDesc(q: String) = "Search for $q"
    fun searching(q: String) = "Searching for $q"
    const val NO_RESULTS = "No results"
    const val SEARCH_NOT_SET_UP = "Web search isn't set up"
    const val NEED_CALENDAR = "Allow calendar access to read your events"
    const val FILE_TOO_LONG = "That's too long to write to a file in one go"
    const val FILE_FAILED = "Couldn't create the file"
    fun createFileDesc(name: String, ext: String) = "Create file: $name.$ext"
    fun fileSaved(displayName: String, location: String, path: String) =
        "Saved $displayName to $location. To open it, use open_file with path $path"
    const val FETCH_FAILED = "Couldn't load that page"
    const val HTTPS_ONLY = "Only https pages can be read"
    fun fetchDesc(url: String) = "Read $url"
    fun calendarDesc(range: com.prajanova.agent.host.phone.CalRange) = "Check ${calendarWhen(range).second} calendar"
    fun noEvents(range: com.prajanova.agent.host.phone.CalRange) = "Nothing on your calendar ${calendarWhen(range).first}"
    /** (plain, possessive) forms, e.g. ("tomorrow", "tomorrow's"). */
    private fun calendarWhen(range: com.prajanova.agent.host.phone.CalRange) = when (range) {
        com.prajanova.agent.host.phone.CalRange.TODAY -> "today" to "today's"
        com.prajanova.agent.host.phone.CalRange.TOMORROW -> "tomorrow" to "tomorrow's"
        com.prajanova.agent.host.phone.CalRange.WEEK -> "this week" to "this week's"
    }
    const val LINK_NOT_ALLOWED = "That link is not allowed. Only YouTube, WhatsApp and Google Maps links open."
    fun linkDesc(url: String) = "Open $url"
    fun linkOpening(url: String) = "Opening $url"
    fun navDesc(dest: String) = "Navigate to $dest"
    fun navigating(dest: String) = "Navigating to $dest"
    fun settingsDesc(page: String) = "Open ${settingsLabel(page)} settings"
    fun settingsDone(page: String) = "Opening ${settingsLabel(page)} settings"

    private fun settingsLabel(page: String) = when (page) {
        "wifi" -> "Wi-Fi"
        "nfc" -> "NFC"
        "dnd" -> "Do Not Disturb"
        "date_time" -> "date and time"
        "app_info" -> "app info"
        "default_apps" -> "default apps"
        "developer" -> "developer options"
        else -> page
    }
    fun torch(on: Boolean) = if (on) "Flashlight on" else "Flashlight off"
    const val NEED_WRITE_SETTINGS = "Allow Modify system settings so NovaAgent can change screen brightness"
    const val NEED_DND_ACCESS = "Allow Do Not Disturb access so NovaAgent can change Do Not Disturb and ringer mode"
    const val NEED_LEVEL = "Give a level from 0 to 100"
    const val brightnessFailed = "Couldn't change screen brightness"
    fun brightnessUpDesc() = "Turn brightness up"
    fun brightnessDownDesc() = "Turn brightness down"
    fun brightnessSetDesc(level: Int) = "Set brightness to $level%"
    fun brightnessDone(level: Int) = "Brightness set to $level%"
    fun volumeUpDesc(stream: String) = "Turn $stream volume up"
    fun volumeDownDesc(stream: String) = "Turn $stream volume down"
    fun volumeSetDesc(stream: String, level: Int) = "Set $stream volume to $level%"
    fun volumeDone(stream: String, level: Int) = "${stream.replaceFirstChar { it.uppercase() }} volume at $level%"
    fun volumeFailed(stream: String) = "Couldn't change $stream volume"
    fun muteDesc(stream: String) = "Mute $stream"
    fun muteDone(stream: String) = "${stream.replaceFirstChar { it.uppercase() }} muted"
    fun noteDesc(text: String) = "Save note: $text"
    fun deleteNoteDesc(id: Long, text: String) = "Delete note #$id: $text"
    fun remindDesc(text: String, at: LocalDateTime) = "Remind me: $text, ${WHEN.format(at)}"
    fun remindDone(at: LocalDateTime) = "Reminder set for ${WHEN.format(at)}"

    fun scheduleDesc(t: ScheduledTask) = "${t.whenText}: ${t.request}"
    fun scheduled(t: ScheduledTask) = "Scheduled. ${t.whenText} I'll send the answer as a notification. To stop it: Settings, Scheduled tasks"

    fun media(action: String) = when (action) {
        "play" -> "Playing"
        "pause" -> "Paused"
        "next" -> "Next track"
        else -> "Previous track"
    }

    fun duration(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return buildList {
            if (h > 0) add("$h h")
            if (m > 0) add("$m min")
            if (s > 0) add("$s sec")
        }.joinToString(" ")
    }

    private fun who(o: ContactOption) = if (o.name == o.number) o.number else "${o.name} (${o.number})"
    private val WHEN = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH)
}

interface StepExecutor {
    suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep>
    fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep
    suspend fun runAll(steps: List<PreparedStep.Ready>): List<String>
}

/**
 * Turns validated [ToolCall]s into [PreparedStep]s: what will happen, whether it needs a tap,
 * and a `run` that does it. Nothing leaves the phone without a tap: calls open the dialer,
 * messages open the composer.
 */
class ToolExecutor(
    context: Context,
    private val registry: ToolRegistry,
    private val apps: AppRepository,
    private val appActions: AppActions,
    private val contacts: ContactResolver,
    private val system: SystemActions,
    private val notes: NotesRepository,
    private val reminders: () -> ReminderScheduler,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val allTools: List<AgentTool> = ALL_TOOLS,
    private val findFiles: FindFiles = FindFiles.create(context),
    private val readFile: ReadFile = ReadFile.create(context),
    private val device: DeviceProbe = AndroidDeviceProbe(context),
    private val shizuku: ShizukuAccess = RealShizuku(),
    private val search: BraveSearch = BraveSearch.create(context),
    private val calendar: CalendarReader = CalendarReader.create(context),
    private val fileCreator: FileCreator = FileCreator.create(context),
    private val pageFetcher: PageFetcher = PageFetcher.create(),
    private val sharedRoot: () -> File? = ::sharedRoot,
    /** Asks the vision model about an image; null when it can't look at images. */
    private val lookAtImage: suspend (path: String, question: String) -> String? = { _, _ -> null },
    /** Shows [file] (of MIME type) in its viewer; false if nothing can. */
    /** Moves files to the system trash (recoverable); returns how many were moved. */
    private val trash: (files: List<File>) -> Int = TrashFiles.create(context),
    private val notices: NoticeBoard = NoNotices,
    private val screen: ScreenControl = NoScreen,
    skills: SkillCatalog = SkillCatalog.EMPTY,
    memory: ChatMemory? = null,
    tasks: TaskScheduler? = null,
    private val openFile: (file: File, mime: String) -> Boolean = { file, mime ->
        val intent = openFileIntent(context.applicationContext, file.path, mime)
        intent != null && runCatching { context.applicationContext.startActivity(intent) }.isSuccess
    },
    private val isLocked: () -> Boolean = { false },
) : StepExecutor {
    private val tools: Map<String, AgentTool> = allTools.associateBy { it.spec.name }
    private val env = ToolEnv(
        context.applicationContext, io, apps, appActions, contacts, system, notes, reminders,
        findFiles, readFile, device, shizuku, search, calendar, fileCreator, pageFetcher, sharedRoot, openFile, lookAtImage, trash, notices, screen, skills, memory, tasks, isLocked,
    )

    override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> =
        calls.map { prepareOne(it, now) }

    /** Prepares a call/message after the user picked [option] from a [PreparedStep.ChooseContact]. */
    override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
        contactStep(registry.normalize(call), option)

    override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> = steps.map { step ->
        try {
            step.run()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ToolTexts.FAILED
        }
    }

    private suspend fun prepareOne(raw: ToolCall, now: LocalDateTime): PreparedStep {
        val call = registry.normalize(raw)
        registry.validate(call)?.let { return PreparedStep.Unavailable(ToolTexts.invalid(it)) }
        val tool = tools[call.tool] ?: return PreparedStep.Unavailable(ToolTexts.invalid("unknown tool ${call.tool}"))
        if (tool.needsUnlocked && env.isLocked()) return PreparedStep.Unavailable(ToolTexts.UNLOCK_FIRST)
        return tool.prepare(call, env, now)
    }

    private fun contactStep(call: ToolCall, o: ContactOption): PreparedStep =
        (tools[call.tool] as? ContactTool)?.forContact(call, o, env)
            ?: PreparedStep.Unavailable(ToolTexts.invalid("${call.tool} has no contact"))
}

/** MIME type of a file open_file may show; null for anything else (apps, scripts, web pages…). */
internal fun viewableMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase(java.util.Locale.US)) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "heic", "heif" -> "image/heic"
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "3gp" -> "video/3gpp"
    "mp3" -> "audio/mpeg"
    "m4a", "aac" -> "audio/mp4"
    "ogg", "opus" -> "audio/ogg"
    "wav" -> "audio/wav"
    "flac" -> "audio/flac"
    "pdf" -> "application/pdf"
    else -> null
}
