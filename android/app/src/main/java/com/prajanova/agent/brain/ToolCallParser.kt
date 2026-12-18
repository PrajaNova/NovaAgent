package com.prajanova.agent.brain

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.core.CoreHolder
import uniffi.nova_ffi.ToolCallFilter as FfiToolCallFilter

object ToolCallParser {
    const val MAX_CALL_CHARS = 4_000

    fun parse(text: String): ToolCall? = CoreHolder.parseToolCall(text)

    fun hasDuplicateKeys(raw: String): Boolean = CoreHolder.hasDuplicateJsonKeys(raw)
}

class ToolCallFilter(
    open: String = "<tool_call>",
    close: String = "</tool_call>",
    bareJson: Boolean = true,
) {
    private val inner = FfiToolCallFilter(open, close, bareJson)

    val call: String? get() = inner.call()
    val sawCall: Boolean get() = inner.sawCall()

    fun feed(chunk: String): String = inner.feed(chunk)

    fun flush(): String = inner.flush()
}
