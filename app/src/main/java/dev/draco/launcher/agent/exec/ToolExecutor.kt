package dev.draco.launcher.agent.exec

import android.Manifest
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.draco.launcher.agent.Risk
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.tools.AndroidDeviceProbe
import dev.draco.launcher.agent.tools.DeviceProbe
import dev.draco.launcher.agent.tools.FindFiles
import dev.draco.launcher.agent.tools.FindResult
import dev.draco.launcher.agent.tools.RealShizuku
import dev.draco.launcher.agent.tools.ReadFile
import dev.draco.launcher.agent.tools.ReadResult
import dev.draco.launcher.agent.tools.SHIZUKU_PERMISSION
import dev.draco.launcher.agent.tools.ShizukuAccess
import dev.draco.launcher.agent.tools.ShizukuState
import dev.draco.launcher.agent.tools.describe
import dev.draco.launcher.agent.tools.describeFound
import dev.draco.launcher.agent.tools.gateSharedFile
import dev.draco.launcher.agent.tools.sharedRoot
import dev.draco.launcher.ui.chat.openFileIntent
import dev.draco.launcher.agent.tools.toggleCommand
import dev.draco.launcher.agent.tools.toggleLabel
import dev.draco.launcher.agent.tools.toggleSettingsIntent
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.notes.NotesRepository
import dev.draco.launcher.notes.ReminderScheduler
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
    data class Ready(val description: String, val needsConfirm: Boolean, val run: suspend () -> String) : PreparedStep
    data class ChooseContact(val call: ToolCall, val options: List<ContactOption>) : PreparedStep
    data class Unavailable(val message: String, val permission: String? = null) : PreparedStep
}

/** Every user-facing string the executor produces. */
object ToolTexts {
    const val NO_APP_FOR_INTENT = "No app can do that"
    const val TIME_PASSED = "That time has passed"
    const val NEED_CONTACTS = "Allow contacts access to find people"
    const val NEED_NOTIFICATIONS = "Allow notifications so reminders can show"
    const val TIMER_RANGE = "Timers can be 1 second to 24 hours"
    const val FAILED = "Something went wrong"
    const val NOTE_SAVED = "Note saved"
    const val NOTE_DELETED = "Note deleted"
    const val NO_NOTES = "No notes yet"
    const val SHOW_NOTES = "Show notes"
    const val TORCH_FAILED = "Couldn't switch the flashlight"
    const val NEED_ALL_FILES = "Allow all files access so Draco can find and read your files"
    const val NOT_SHARED = "I can only read files in shared storage (not Android/ or hidden folders)"
    const val FILE_NOT_FOUND = "That file doesn't exist"
    const val NO_PDF_TEXT = "Can't read PDF text: it has no text layer, is encrypted or is damaged"
    const val TRUNCATED = "\n[truncated]"
    const val PDF_TOO_LARGE = "That PDF is over 40 MB, too big to read on the phone"
    const val DEVICE_INFO = "Check battery and storage"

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
        "To switch $label, Draco needs Shizuku access. Tap Allow to ask Shizuku, then try again."

    fun noAppCalled(name: String) = "No app called $name"
    fun noContact(who: String) = "No contact called $who"
    fun noNote(id: Long) = "No note #$id"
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
    fun navDesc(dest: String) = "Navigate to $dest"
    fun navigating(dest: String) = "Navigating to $dest"
    fun settingsDesc(page: String) = "Open $page settings"
    fun settingsDone(page: String) = "Opening $page settings"
    fun torch(on: Boolean) = if (on) "Flashlight on" else "Flashlight off"
    fun noteDesc(text: String) = "Save note: $text"
    fun deleteNoteDesc(id: Long, text: String) = "Delete note #$id: $text"
    fun remindDesc(text: String, at: LocalDateTime) = "Remind me: $text, ${WHEN.format(at)}"
    fun remindDone(at: LocalDateTime) = "Reminder set for ${WHEN.format(at)}"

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
    private val findFiles: FindFiles = FindFiles.create(context),
    private val readFile: ReadFile = ReadFile.create(context),
    private val device: DeviceProbe = AndroidDeviceProbe(context),
    private val shizuku: ShizukuAccess = RealShizuku(),
    private val sharedRoot: () -> File? = ::sharedRoot,
    /** Shows [file] (of MIME type) in its viewer; false if nothing can. */
    private val openFile: (file: File, mime: String) -> Boolean = { file, mime ->
        val intent = openFileIntent(context.applicationContext, file.path, mime)
        intent != null && runCatching { context.applicationContext.startActivity(intent) }.isSuccess
    },
) : StepExecutor {
    private val ctx = context.applicationContext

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
        registry.validate(raw)?.let { return PreparedStep.Unavailable(ToolTexts.invalid(it)) }
        val call = registry.normalize(raw)
        val a = call.args
        return when (call.tool) {
            "open_app" -> openApp(a.getValue("name"))
            "call", "message" -> contactLookup(call)
            "set_alarm" -> {
                val time = LocalTime.parse(a.getValue("time"))
                val text = a.getValue("time")
                val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, time.hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, time.minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                a["label"]?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                intentStep(intent, ToolTexts.alarmDesc(text), ToolTexts.alarmDone(text))
            }
            "set_timer" -> {
                val seconds = a.getValue("seconds").toInt()
                if (seconds !in 1..MAX_TIMER_SECONDS) return PreparedStep.Unavailable(ToolTexts.TIMER_RANGE)
                val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                a["label"]?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                intentStep(intent, ToolTexts.timerDesc(seconds), ToolTexts.timerDone(seconds))
            }
            "add_event" -> {
                val title = a.getValue("title")
                val start = LocalDateTime.parse(a.getValue("start"))
                val end = a["end"]?.let { LocalDateTime.parse(it) }?.takeIf { it.isAfter(start) }
                    ?: start.plusHours(1)
                val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, title)
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, millis(start))
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, millis(end))
                a["location"]?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
                intentStep(intent, ToolTexts.eventDesc(title), ToolTexts.eventDone(title))
            }
            "web_search" -> {
                val q = a.getValue("query")
                val intent = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q)
                intentStep(intent, ToolTexts.searchDesc(q), ToolTexts.searching(q))
            }
            "navigate" -> navigate(a.getValue("destination"), a["mode"])
            "media" -> {
                val action = a.getValue("action")
                PreparedStep.Ready(ToolTexts.media(action), needsConfirm = false) {
                    system.mediaKey(action)
                    ToolTexts.media(action)
                }
            }
            "open_settings" -> openSettings(a.getValue("page"))
            "flashlight" -> {
                val on = a.getValue("state") == "on"
                PreparedStep.Ready(ToolTexts.torch(on), needsConfirm = false) {
                    if (system.setTorch(on)) ToolTexts.torch(on) else ToolTexts.TORCH_FAILED
                }
            }
            "note" -> {
                val text = a.getValue("text")
                PreparedStep.Ready(ToolTexts.noteDesc(text), needsConfirm = false) {
                    notes.add(text)
                    ToolTexts.NOTE_SAVED
                }
            }
            "list_notes" -> PreparedStep.Ready(ToolTexts.SHOW_NOTES, needsConfirm = false) {
                val list = notes.list().take(MAX_LISTED_NOTES)
                if (list.isEmpty()) ToolTexts.NO_NOTES
                else list.joinToString("\n") { "#${it.id} ${it.text}" }
            }
            "delete_note" -> {
                val id = a.getValue("id").toLong()
                val note = notes.list().firstOrNull { it.id == id }
                    ?: return PreparedStep.Unavailable(ToolTexts.noNote(id))
                PreparedStep.Ready(ToolTexts.deleteNoteDesc(id, note.text), needsConfirm = confirm(call)) {
                    if (notes.delete(id)) ToolTexts.NOTE_DELETED else ToolTexts.noNote(id)
                }
            }
            "remind" -> remind(a.getValue("text"), LocalDateTime.parse(a.getValue("at")), now)
            "find_files" -> findStep(a["query"].orEmpty().trim(), a["folder"], a["kind"])
            "open_file" -> openStep(a.getValue("path"))
            "read_file" -> readStep(a.getValue("path"))
            "device_info" -> PreparedStep.Ready(ToolTexts.DEVICE_INFO, needsConfirm = false) {
                withContext(io) { device.snapshot().describe() }
            }
            "toggle" -> toggleStep(a.getValue("setting"), a.getValue("on") == "true")
            else -> PreparedStep.Unavailable(ToolTexts.invalid("unknown tool ${call.tool}"))
        }
    }

    private fun confirm(call: ToolCall) = registry.spec(call.tool)?.risk == Risk.CONFIRM

    /** Top match must be exact, prefix or word-prefix; AppSearch already orders personal before work. */
    private fun openApp(name: String): PreparedStep {
        val match = AppSearch.filter(name, apps.apps.value).firstOrNull()?.takeIf { it.tier <= AppSearch.WORD_PREFIX }
            ?: return PreparedStep.Unavailable(ToolTexts.noAppCalled(name))
        val app = match.app
        return PreparedStep.Ready(ToolTexts.openApp(app.label), needsConfirm = false) {
            appActions.launch(app)
            ToolTexts.opening(app.label)
        }
    }

    private suspend fun contactLookup(call: ToolCall): PreparedStep {
        val who = call.args.getValue("who")
        return when (val r = withContext(io) { contacts.resolve(who) }) {
            is ContactLookup.Found -> contactStep(call, r.option)
            is ContactLookup.Ambiguous -> PreparedStep.ChooseContact(call, r.options)
            ContactLookup.NotFound -> PreparedStep.Unavailable(ToolTexts.noContact(who))
            ContactLookup.NoPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_CONTACTS, Manifest.permission.READ_CONTACTS)
        }
    }

    private fun contactStep(call: ToolCall, o: ContactOption): PreparedStep = when (call.tool) {
        "call" -> intentStep(
            Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", o.number, null)),
            ToolTexts.callDesc(o), ToolTexts.calling(o), needsConfirm = confirm(call),
        )
        "message" -> {
            val text = call.args["text"].orEmpty()
            intentStep(
                Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", o.number, null)).putExtra("sms_body", text),
                ToolTexts.textDesc(o, text), ToolTexts.texting(o), needsConfirm = confirm(call),
            )
        }
        else -> PreparedStep.Unavailable(ToolTexts.invalid("${call.tool} has no contact"))
    }

    private fun navigate(dest: String, mode: String?): PreparedStep {
        val m = when (mode) {
            "walking" -> "w"
            "bicycling" -> "b"
            "transit" -> "r"
            "driving" -> "d"
            else -> null
        }
        val nav = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("google.navigation:q=${Uri.encode(dest)}" + (m?.let { "&mode=$it" } ?: "")),
        )
        val intent = if (resolves(nav)) nav else Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}"))
        return intentStep(intent, ToolTexts.navDesc(dest), ToolTexts.navigating(dest))
    }

    private fun openSettings(page: String): PreparedStep {
        val action = when (page) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "data" -> Settings.ACTION_DATA_USAGE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        var intent = Intent(action)
        if (page == "notifications") {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            if (!resolves(intent)) intent = Intent(Settings.ACTION_SETTINGS)
        }
        return intentStep(intent, ToolTexts.settingsDesc(page), ToolTexts.settingsDone(page))
    }

    private fun remind(text: String, at: LocalDateTime, now: LocalDateTime): PreparedStep {
        if (!at.isAfter(now)) return PreparedStep.Unavailable(ToolTexts.TIME_PASSED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS)
        }
        return PreparedStep.Ready(ToolTexts.remindDesc(text, at), needsConfirm = false) {
            if (reminders().schedule(text, at, now)) ToolTexts.remindDone(at) else ToolTexts.TIME_PASSED
        }
    }

    private suspend fun findStep(query: String, folder: String?, kind: String?): PreparedStep =
        when (val r = withContext(io) { findFiles.find(query, folder, kind) }) {
            FindResult.NeedsPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is FindResult.Found -> PreparedStep.Ready(ToolTexts.findDesc(query), needsConfirm = false) {
                describeFound(query, r.files)
            }
        }

    /** open_file: a photo, video, audio file or PDF in shared storage, shown in its viewer. */
    private fun openStep(path: String): PreparedStep {
        val file = gateSharedFile(path, sharedRoot()) ?: return PreparedStep.Unavailable(ToolTexts.NOT_SHARED)
        if (!file.isFile) return PreparedStep.Unavailable(ToolTexts.FILE_NOT_FOUND)
        val mime = viewableMime(file.name) ?: return PreparedStep.Unavailable(ToolTexts.CANT_OPEN_KIND)
        return PreparedStep.Ready(ToolTexts.openDesc(file.path), needsConfirm = false) {
            if (openFile(file, mime)) ToolTexts.opened(file.path) else ToolTexts.NO_APP_FOR_INTENT
        }
    }

    private suspend fun readStep(path: String): PreparedStep =
        when (val r = withContext(io) { readFile.read(path) }) {
            is ReadResult.Text -> PreparedStep.Ready(ToolTexts.readDesc(path), needsConfirm = false) {
                if (r.truncated) r.text + ToolTexts.TRUNCATED else r.text
            }
            ReadResult.Blocked -> PreparedStep.Unavailable(ToolTexts.NOT_SHARED)
            ReadResult.NotFound -> PreparedStep.Unavailable(ToolTexts.FILE_NOT_FOUND)
            ReadResult.TooLarge -> PreparedStep.Unavailable(ToolTexts.PDF_TOO_LARGE)
            ReadResult.NeedsPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is ReadResult.Unsupported -> PreparedStep.Unavailable(
                if (path.endsWith(".pdf", ignoreCase = true)) ToolTexts.NO_PDF_TEXT else ToolTexts.unsupportedFile(r.reason),
            )
        }

    /** Always a confirm card; Shizuku if granted, else the settings page. Never asks Shizuku without a tap. */
    private fun toggleStep(setting: String, on: Boolean): PreparedStep {
        val label = toggleLabel(setting)
        return when (shizuku.state()) {
            ShizukuState.READY -> PreparedStep.Ready(ToolTexts.toggleDesc(label, on), needsConfirm = true) {
                val ok = withContext(io) { shizuku.run(toggleCommand(setting, on)) }
                if (ok) ToolTexts.toggleDone(label, on) else ToolTexts.toggleFailed(label)
            }
            ShizukuState.NOT_GRANTED -> PreparedStep.Unavailable(ToolTexts.shizukuNotGranted(label), SHIZUKU_PERMISSION)
            ShizukuState.UNAVAILABLE -> intentStep(
                toggleSettingsIntent(setting),
                ToolTexts.toggleSettingsDesc(label, on),
                ToolTexts.toggleSettingsDone(label, on),
                needsConfirm = true,
            )
        }
    }

    /** Unavailable if nothing handles [intent]; otherwise a step that starts it as a new task. */
    private fun intentStep(intent: Intent, description: String, done: String, needsConfirm: Boolean = false): PreparedStep {
        if (!resolves(intent)) return PreparedStep.Unavailable(ToolTexts.NO_APP_FOR_INTENT)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PreparedStep.Ready(description, needsConfirm) {
            try {
                ctx.startActivity(intent)
                done
            } catch (_: ActivityNotFoundException) {
                ToolTexts.NO_APP_FOR_INTENT
            } catch (_: SecurityException) {
                ToolTexts.NO_APP_FOR_INTENT
            }
        }
    }

    private fun resolves(intent: Intent) = intent.resolveActivity(ctx.packageManager) != null

    private fun millis(t: LocalDateTime) = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private companion object {
        const val MAX_TIMER_SECONDS = 86_400
        const val MAX_LISTED_NOTES = 10
    }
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
