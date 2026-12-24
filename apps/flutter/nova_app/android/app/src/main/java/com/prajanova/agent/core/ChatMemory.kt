package com.prajanova.agent.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.MemoryStore

/** One thing the user said about themselves. [key] names the topic ("car_location"), so a newer fact replaces the old one. */
data class Memory(val key: String, val text: String, val updatedAt: Long)

/**
 * What NovaAgent remembers: facts about the user (kept on the phone, across chats) and a running summary of the older part
 * of the current chat (in memory only). Both are updated after a turn, in [scope], so a reply never waits for them.
 * Best effort: if reading or updating fails, the chat goes on without it.
 */
class ChatMemory(
    private val store: MemoryStore,
    private val generate: (LlmRequest) -> Flow<String>,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
) {
    /** [notes], oldest first, stand in for the chat's first messages, [covered]. */
    private class Summary(val covered: List<ChatTurn>, val notes: List<String>)

    @Volatile private var summary: Summary? = null
    private val updating = Mutex()
    private val version = MutableStateFlow(0L)

    val memories: Flow<List<Memory>> = version
        .map { withContext(Dispatchers.IO) { store.all().map { Memory(it.key, it.text, it.updatedAt) } } }
        .distinctUntilChanged()

    suspend fun forget(key: String) {
        withContext(Dispatchers.IO) { store.delete(key) }
        version.update { it + 1 }
    }

    /**
     * Saves a fact the user typed (Memory → Add). Kept under one of its subject words, so a newer fact on the same
     * subject replaces the old one just as a learned fact would; an exact repeat is skipped.
     */
    suspend fun add(text: String) {
        val fact = text.trim().replace('\n', ' ').take(MAX_ADDED_CHARS)
        if (fact.isEmpty()) return
        updating.withLock {
            val saved = memories.first()
            if (saved.any { it.text.equals(fact, ignoreCase = true) }) return
            val key = (topicWords(fact) - FEELINGS).minOrNull() ?: "fact"
            val slotKey = slot(key, fact, saved.associateBy { it.key })
            withContext(Dispatchers.IO) { store.save(slotKey, fact, clock()) }
            version.update { it + 1 }
        }
    }

    /** The memory that best matches [what], or null when none shares a word with it. */
    suspend fun find(what: String): Memory? {
        val asked = topicWords(what)
        return memories.first().map { it to overlap(it, asked) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }

    /**
     * Facts for the prompt, one per line: all of them while they fit in [maxChars], else health facts, then the newest.
     * The pick never depends on the message, so the system prompt stays the same from turn to turn.
     */
    suspend fun facts(maxChars: Int): String = try {
        var left = maxChars
        memories.first()
            .sortedByDescending { it.updatedAt }
            .sortedByDescending { HEALTH.containsMatchIn(it.text) } // stable: ties stay newest first
            .map { it.key to "- ${it.text}${saidOn(it)}" }
            .filter { (_, line) -> (line.length < left).also { if (it) left -= line.length + 1 } }
            .sortedBy { it.first } // a steady order keeps the prompt's start the same from turn to turn
            .joinToString("\n") { it.second }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("facts failed: ${e.message}")
        ""
    }

    /** The summary of the start of [history] ("" when there is none) and the turns it doesn't cover. */
    fun split(history: List<ChatTurn>): Pair<String, List<ChatTurn>> {
        val s = summaryOf(history) ?: return "" to history
        return s.notes.joinToString(" ") to history.drop(s.covered.size)
    }

    private fun summaryOf(history: List<ChatTurn>): Summary? =
        summary?.takeIf { it.covered.size <= history.size && history.subList(0, it.covered.size) == it.covered }

    /**
     * Learns from a finished turn: [input] is the user's message, [history] the chat before it. Once the next turn would
     * have more than [maxTurns] messages to send, the older half is folded into the summary. Replies that are tainted,
     * from an attachment, or matched by [skip] are left out of it.
     */
    fun afterTurn(input: String, history: List<ChatTurn>, maxTurns: Int, skip: (ChatTurn) -> Boolean): Job = scope.launch {
        updating.withLock {
            attempt("learn") { learn(input) }
            attempt("summarise") { summarise(history, maxTurns, skip) }
        }
    }

    private suspend fun learn(message: String) {
        if (!FactFinder.worthAsking(message)) return
        val reply = reply(FactFinder.request(message, memories.first().map { it.key }))
        val facts = FactFinder.parse(reply, message)
        log("learn \"$message\" -> ${reply.replace("\n", " | ")} => $facts")
        for ((key, text) in facts) {
            val saved = memories.first()
            if (saved.any { it.text.equals(text, ignoreCase = true) }) continue
            val slotKey = slot(key, text, saved.associateBy { it.key })
            withContext(Dispatchers.IO) { store.save(slotKey, text, clock()) }
            version.update { it + 1 }
        }
    }

    /**
     * Where to keep [text]: over an older fact on the same subject (the car's new spot), but beside one that only shares
     * the key. The model files "hates coriander" and "allergic to peanuts" together, and losing the second is dangerous.
     */
    private fun slot(key: String, text: String, saved: Map<String, Memory>): String {
        val subject = topicWords(text) - FEELINGS
        return generateSequence(1) { it + 1 }.map { if (it == 1) key else "${key}_$it" }
            .first { k -> saved[k]?.let { old -> (topicWords(old.text) - FEELINGS).any { it in subject } } ?: true }
    }

    private suspend fun summarise(history: List<ChatTurn>, maxTurns: Int, skip: (ChatTurn) -> Boolean) {
        val before = summaryOf(history)
        val rest = history.drop(before?.covered?.size ?: 0)
        if (rest.size + 2 <= maxTurns) return
        // Keep half the window, starting at a message of the user's.
        var cut = rest.size - (maxTurns / 2 - 2).coerceAtLeast(1)
        while (cut > 0 && !rest[cut].fromUser) cut--
        if (cut == 0) return
        val lines = rest.take(cut).filter { it.fromUser || (!it.tainted && !it.fromFile && !skip(it)) }.takeLast(MAX_FOLDED)
            .joinToString("\n") { (if (it.fromUser) "User: " else "NovaAgent: ") + it.text.take(MAX_FOLDED_CHARS) }
        val text = reply(
            LlmRequest(
                system = CoreHolder.promptsSummary(),
                user = lines,
                maxTokens = SUMMARY_TOKENS,
                temperature = 0.0,
            ),
        )
        if (text.isBlank()) return
        // One note per stretch, newest kept: rewriting a single summary kept its first topics and lost every later one.
        val notes = (before?.notes.orEmpty() + text.replace('\n', ' ').take(MAX_NOTE_CHARS)).takeLast(MAX_NOTES)
        summary = Summary(history.take(history.size - rest.size + cut), notes)
        log("summary of ${history.size - rest.size + cut} messages: $notes")
    }

    private suspend fun reply(request: LlmRequest): String = generate(request).toList().joinToString("").trim()

    private suspend fun attempt(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("$what failed: $e")
        }
    }

    private fun topicWords(text: String) = FactFinder.stems(text) - COMMON

    private fun overlap(m: Memory, asked: Set<String>) = (topicWords(m.key.replace('_', ' ')) + topicWords(m.text)).count { it in asked }

    /** "tomorrow" means nothing a week later without the day it was said. */
    private fun saidOn(m: Memory) =
        if (RELATIVE.containsMatchIn(m.text)) " (said on ${DAY.format(Instant.ofEpochMilli(m.updatedAt).atZone(ZoneId.systemDefault()))})" else ""

    private companion object {
        const val MAX_FOLDED = 12
        const val MAX_FOLDED_CHARS = 300
        const val SUMMARY_TOKENS = 64
        const val MAX_NOTE_CHARS = 220
        const val MAX_NOTES = 4
        const val MAX_ADDED_CHARS = 300
        val HEALTH = Regex("\\b(allerg|intoleran|diabet|asthma|coeliac|celiac|epilep|pregnan|medic|vegan|vegetarian|halal|kosher)", RegexOption.IGNORE_CASE)
        val RELATIVE = Regex("\\b(today|tonight|tomorrow|yesterday|now|next|this|last|ago|soon|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b", RegexOption.IGNORE_CASE)
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH)
        /** Sharing one of these doesn't make two facts about the same thing. */
        val FEELINGS = FactFinder.stems("like likes love loves hate hates dislike dislikes enjoy enjoys prefer prefers want wants has have had doesn don t not no never eat eats play plays learning called and or with as")
        val COMMON = FactFinder.stems("user i me my is are was the a an to of in at on and for it what when where which who how do does about forget remember saved memory that this you your")
    }
}
