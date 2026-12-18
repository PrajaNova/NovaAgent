package com.prajanova.agent.brain

import uniffi.nova_ffi.ThinkFilter as FfiThinkFilter

class ThinkFilter private constructor(private val inner: FfiThinkFilter) {
    constructor(
        openTag: String = "<think>",
        closeTag: String = "</think>",
        releaseUnclosed: Boolean = true,
    ) : this(FfiThinkFilter(openTag, closeTag, releaseUnclosed))

    fun feed(chunk: String): String = inner.feed(chunk)

    fun flush(): String = inner.flush()

    companion object {
        fun toolResponses() = ThinkFilter(FfiThinkFilter.toolResponses())
    }
}
