package com.prajanova.agent.core


internal object FactFinder {
    const val MAX_FACT_CHARS = 160

    fun worthAsking(message: String): Boolean = CoreHolder.factWorthAsking(message)

    fun request(message: String, keys: List<String>): LlmRequest = CoreHolder.factRequest(message, keys)

    fun parse(reply: String, message: String): Map<String, String> = CoreHolder.factParse(reply, message)

    fun words(text: String): List<String> = CoreHolder.factWords(text)

    fun stems(text: String): Set<String> = CoreHolder.factStems(text)
}
