package com.prajanova.agent.ui.chat

import com.prajanova.agent.voice.MdBlock
import com.prajanova.agent.voice.MdBlockList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Buffers each streamed reply's text and re-parses its markdown off the main thread, at most every [ChatViewModel.MARKDOWN_THROTTLE_MS]. */
internal class ReplyMarkdown(
    private val chat: ChatThread,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val uptimeMs: () -> Long,
    private val parseMarkdown: (String) -> List<MdBlock>,
) {
    private val parseJobs = mutableMapOf<Long, Job>()
    private val lastParseAtMs = mutableMapOf<Long, Long>()
    private val parsedTextByTurn = mutableMapOf<Long, String>()
    private val textBuffers = mutableMapOf<Long, StringBuilder>()

    fun append(turnId: Long, text: String) {
        textBuffers.getOrPut(turnId) { StringBuilder() }.append(text)
    }

    /** The text the blocks on screen were parsed from. */
    fun parsedText(turnId: Long): String? = parsedTextByTurn[turnId]

    fun bufferedText(turnId: Long): String? = textBuffers[turnId]?.toString()

    fun takeBufferedText(turnId: Long): String? = textBuffers.remove(turnId)?.toString()

    fun dropBuffer(turnId: Long) {
        textBuffers.remove(turnId)
    }

    suspend fun resolveFinalBlocks(
        finalText: String,
        alreadyParsed: String?,
        cached: MdBlockList?,
    ): MdBlockList = when {
        finalText.isEmpty() -> MdBlockList()
        alreadyParsed == finalText -> cached ?: MdBlockList()
        else -> MdBlockList(withContext(compute) { parseMarkdown(finalText) })
    }

    fun scheduleMarkdownParse(turnId: Long, input: String) {
        if (parseJobs[turnId]?.isActive == true) return
        parseJobs[turnId] = scope.launch {
            try {
                while (true) {
                    if (!chat.isStreamOrWorking(turnId)) break
                    val buffered = textBuffers[turnId]?.toString().orEmpty()
                    if (buffered == parsedTextByTurn[turnId]) break
                    val waitMs = lastParseAtMs[turnId]?.let { last ->
                        (ChatViewModel.MARKDOWN_THROTTLE_MS - (uptimeMs() - last)).coerceAtLeast(0L)
                    } ?: 0L
                    if (waitMs > 0L) delay(waitMs)
                    if (!chat.isStreamOrWorking(turnId)) break
                    val toParse = textBuffers[turnId]?.toString().orEmpty()
                    if (toParse.isEmpty()) {
                        parsedTextByTurn[turnId] = ""
                        break
                    }
                    if (toParse == parsedTextByTurn[turnId]) break
                    val blocks = MdBlockList(withContext(compute) { parseMarkdown(toParse) })
                    if (!chat.isStreamOrWorking(turnId)) break
                    lastParseAtMs[turnId] = uptimeMs()
                    parsedTextByTurn[turnId] = toParse
                    chat.updateStream(turnId, input) { it.copy(text = toParse, blocks = blocks) }
                }
            } finally {
                if (parseJobs[turnId] === coroutineContext[Job]) parseJobs.remove(turnId)
            }
        }
    }

    fun cancelMarkdownParse(turnId: Long) {
        parseJobs.remove(turnId)?.cancel()
        lastParseAtMs.remove(turnId)
        parsedTextByTurn.remove(turnId)
    }

    fun clearMarkdownState(turnId: Long) {
        cancelMarkdownParse(turnId)
        textBuffers.remove(turnId)
    }

    fun clearAll() {
        parseJobs.values.forEach { it.cancel() }
        parseJobs.clear()
        lastParseAtMs.clear()
        parsedTextByTurn.clear()
        textBuffers.clear()
    }
}
