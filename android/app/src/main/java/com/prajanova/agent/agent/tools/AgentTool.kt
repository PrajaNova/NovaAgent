package com.prajanova.agent.agent.tools

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.ContactLookup
import com.prajanova.agent.agent.exec.ContactOption
import com.prajanova.agent.agent.exec.ContactResolver
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.SystemActions
import com.prajanova.agent.agent.exec.ToolTexts
import com.prajanova.agent.apps.AppActions
import com.prajanova.agent.apps.AppRepository
import com.prajanova.agent.memory.ChatMemory
import com.prajanova.agent.notes.NotesRepository
import com.prajanova.agent.notes.ReminderScheduler
import com.prajanova.agent.schedule.TaskScheduler
import com.prajanova.agent.skills.SkillCatalog
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * One tool, everything about it in one file: its [spec] (what the model sees and what validation checks),
 * the words that make the phone brain offer it ([triggers], [core]) and what it does ([prepare]).
 * To add a tool: write one `object`, add it to [ALL_TOOLS]. Nothing else changes.
 */
interface AgentTool {
    val spec: ToolSpec

    /** Words (regex) in the user's message that make this tool available to the model; null = never by words. */
    val triggers: Regex? get() = null

    /** Offered on every turn, even when no trigger matched. */
    val core: Boolean get() = false

    /** Turns a validated, normalized [call] into what will happen (see [PreparedStep]). */
    suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep
}

/** A tool that needs a person: the user may be asked to pick between several matches. */
interface ContactTool : AgentTool {
    /** The step once [option] was chosen (or was the only match). */
    fun forContact(call: ToolCall, option: ContactOption, env: ToolEnv): PreparedStep

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val who = call.args.getValue("who")
        return when (val r = withContext(env.io) { env.contacts.resolve(who) }) {
            is ContactLookup.Found -> forContact(call, r.option, env)
            is ContactLookup.Ambiguous -> PreparedStep.ChooseContact(call, r.options)
            ContactLookup.NotFound -> PreparedStep.Unavailable(ToolTexts.noContact(who))
            ContactLookup.NoPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_CONTACTS, Manifest.permission.READ_CONTACTS)
        }
    }
}

/** What tools may touch: the phone's services, injected so tests can fake them. */
class ToolEnv(
    val ctx: Context,
    val io: CoroutineDispatcher,
    val apps: AppRepository,
    val appActions: AppActions,
    val contacts: ContactResolver,
    val system: SystemActions,
    val notes: NotesRepository,
    val reminders: () -> ReminderScheduler,
    val findFiles: FindFiles,
    val readFile: ReadFile,
    val device: DeviceProbe,
    val shizuku: ShizukuAccess,
    val search: BraveSearch,
    val calendar: CalendarReader,
    val fileCreator: FileCreator,
    val pageFetcher: PageFetcher,
    val sharedRoot: () -> File?,
    /** Shows [file] (of MIME type) in its viewer; false if nothing can. */
    val openFile: (file: File, mime: String) -> Boolean,
    /** Asks the vision model [question] about the image at [path]; null when the model can't look at images. */
    val lookAtImage: suspend (path: String, question: String) -> String?,
    /** Moves [files] to the system trash (recoverable); returns how many were moved. */
    val trash: (files: List<File>) -> Int = { 0 },
    val notices: NoticeBoard = NoNotices,
    val screen: ScreenControl = NoScreen,
    val skills: SkillCatalog = SkillCatalog.EMPTY,
    val memory: ChatMemory? = null,
    val tasks: TaskScheduler? = null,
) {
    fun resolves(intent: Intent) = intent.resolveActivity(ctx.packageManager) != null

    /** Unavailable if nothing handles [intent]; otherwise a step that starts it as a new task. */
    fun intentStep(intent: Intent, description: String, done: String, needsConfirm: Boolean = false): PreparedStep {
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
}

internal fun str(name: String, description: String, required: Boolean = true) =
    ParamSpec(name, ParamType.STRING, description, required)

internal fun enumP(name: String, description: String, values: List<String>, required: Boolean = true) =
    ParamSpec(name, ParamType.ENUM, description, required, values)

/** Trigger words as a regex: each is a word prefix, case-insensitive ("alarm" also matches "alarms"). */
internal fun words(vararg w: String) = Regex("\\b(${w.joinToString("|")})", RegexOption.IGNORE_CASE)
