package com.prajanova.agent.host.apptools.notifications

import com.prajanova.agent.platform.notifications.NovaNotificationListener

/** Settings → Notification access is a Settings page, not a runtime dialog (like all-files access); never asked automatically. */
const val NOTIFICATION_ACCESS_PERMISSION = "com.prajanova.agent.permission.NOTIFICATION_ACCESS"

/** A notification as the tools see it. [id] is how a later reply refers to it. */
data class NoticeView(
    val id: Int,
    val app: String,
    val title: String,
    val text: String,
    val postedMs: Long,
    val canReply: Boolean,
    val history: List<String> = emptyList(),
)

/** What notification tools may touch: injected so tests can fake it. */
interface NoticeBoard {
    /** The user has turned on notification access for NovaAgent. */
    fun enabled(): Boolean

    /** Newest first; [app] (if given) must appear in the app's name. */
    fun recent(app: String?, limit: Int): List<NoticeView>

    fun find(id: Int): NoticeView?

    /** Sends [text] through the notification's own Reply action; false if it can't be sent. */
    fun reply(id: Int, text: String): Boolean
}

object NoNotices : NoticeBoard {
    override fun enabled() = false
    override fun recent(app: String?, limit: Int) = emptyList<NoticeView>()
    override fun find(id: Int): NoticeView? = null
    override fun reply(id: Int, text: String) = false
}

/**
 * The last [max] notifications, in memory only (never written to disk, gone when the service disconnects or
 * the app process ends). Fed by `NovaNotificationListener`; [reply] is the notification's own reply action.
 */
class NoticeStore(
    private val enabled: () -> Boolean = { true },
    private val max: Int = 50,
) : NoticeBoard {
    private class Entry(val view: NoticeView, val key: String, val pkg: String, val reply: ((String) -> Boolean)?)

    private val entries = ArrayList<Entry>()
    private var nextId = 1

    /** Called after a reply went out through a notification's Reply action (the rules' loop guard listens). */
    @Volatile var onReplied: (id: Int) -> Unit = {}

    @Synchronized
    fun idFor(key: String): Int? = entries.firstOrNull { it.key == key }?.view?.id

    @Synchronized
    fun add(
        key: String,
        pkg: String,
        app: String,
        title: String,
        text: String,
        postedMs: Long,
        history: List<String> = emptyList(),
        reply: ((String) -> Boolean)?,
    ) {
        val old = entries.indexOfFirst { it.key == key }
        // An updated notification (a new message in the same chat) keeps its id, so a pending reply still points at it.
        val id = if (old >= 0) entries.removeAt(old).view.id else nextId++
        val kept = history.takeLast(MAX_HISTORY).map { it.take(MAX_TEXT) }
        entries += Entry(
            NoticeView(id, app, title.take(MAX_TITLE), text.take(MAX_TEXT), postedMs, reply != null, kept), key, pkg, reply,
        )
        while (entries.size > max) entries.removeAt(0)
    }

    @Synchronized
    fun remove(key: String) {
        entries.removeAll { it.key == key }
    }

    @Synchronized
    fun clear() = entries.clear()

    override fun enabled() = enabled.invoke()

    @Synchronized
    override fun recent(app: String?, limit: Int): List<NoticeView> {
        val wanted = app?.trim()?.ifEmpty { null }
        return entries.asReversed()
            .filter { wanted == null || it.view.app.contains(wanted, ignoreCase = true) || it.pkg.contains(wanted, ignoreCase = true) }
            .take(limit).map { it.view }
    }

    @Synchronized
    override fun find(id: Int): NoticeView? = entries.firstOrNull { it.view.id == id }?.view

    override fun reply(id: Int, text: String): Boolean {
        val send = synchronized(this) { entries.firstOrNull { it.view.id == id }?.reply } ?: return false
        return send(text).also { if (it) onReplied(id) }
    }

    companion object {
        const val MAX_TITLE = 80
        const val MAX_TEXT = 300
        const val MAX_HISTORY = 10
    }
}
