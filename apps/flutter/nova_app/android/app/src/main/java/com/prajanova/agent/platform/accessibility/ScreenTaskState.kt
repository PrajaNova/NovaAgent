package com.prajanova.agent.platform.accessibility

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Why a screen task stops and gives the screen back: a step only the user may do. NovaAgent never types these. */
enum class HandBack(val title: String, val text: String) {
    SignIn(
        "Your turn: sign in",
        "This app wants your password. NovaAgent never types passwords, codes or card numbers. Sign in yourself, then tap Continue.",
    ),
    Code(
        "Your turn: enter the code",
        "This app wants a code. NovaAgent never types passwords, codes or card numbers. Enter it yourself, then tap Continue.",
    ),
    Payment(
        "Your turn: payment details",
        "This app wants card details. NovaAgent never types passwords, codes or card numbers. Enter them yourself, then tap Continue.",
    ),
}

/** What the screen-control bar shows while a screen task drives another app. */
data class ScreenTaskUi(
    val app: String,
    val step: Int,
    val label: String,
    /** Set while the task waits for the user. */
    val handBack: HandBack? = null,
)

/** How a [ScreenTask] reports its progress and waits for the user. */
interface ScreenTaskProgress {
    fun started(app: String)

    fun step(step: Int, label: String)

    /** Shows the hand-back card; true when the user taps Continue, false on Stop task or after [timeoutMs]. */
    suspend fun handBack(reason: HandBack, timeoutMs: Long): Boolean

    fun ended()
}

object NoScreenTaskProgress : ScreenTaskProgress {
    override fun started(app: String) = Unit
    override fun step(step: Int, label: String) = Unit
    override suspend fun handBack(reason: HandBack, timeoutMs: Long) = false
    override fun ended() = Unit
}

/** The one running screen task's state, for the overlay over other apps (only one task drives the screen at a time). */
object ScreenTaskState : ScreenTaskProgress {
    private val _ui = MutableStateFlow<ScreenTaskUi?>(null)
    val ui: StateFlow<ScreenTaskUi?> = _ui.asStateFlow()

    @Volatile private var pending: CompletableDeferred<Boolean>? = null

    override fun started(app: String) {
        _ui.value = ScreenTaskUi(app, step = 0, label = "Opening $app…")
    }

    override fun step(step: Int, label: String) {
        val now = _ui.value ?: return
        _ui.value = now.copy(step = step, label = label, handBack = null)
    }

    override suspend fun handBack(reason: HandBack, timeoutMs: Long): Boolean {
        val answer = CompletableDeferred<Boolean>()
        pending = answer
        _ui.value = (_ui.value ?: ScreenTaskUi("", 0, "")).copy(handBack = reason)
        return try {
            withTimeoutOrNull(timeoutMs) { answer.await() } ?: false
        } finally {
            if (pending === answer) pending = null
            _ui.value = _ui.value?.copy(handBack = null)
        }
    }

    /** The hand-back card's Continue (true) or Stop task (false). Returns true if a paused task was waiting. */
    fun answer(go: Boolean): Boolean = pending?.complete(go) == true

    override fun ended() {
        pending?.complete(false)
        pending = null
        _ui.value = null
    }
}
