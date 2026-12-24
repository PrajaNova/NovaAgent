package com.prajanova.agent.host.apptools.whatsapp

/** Remembers the last WhatsApp chat used by [WhatsAppTool] for 10 minutes. */
class WhatsAppMemory(
    private val maxAgeMs: Long = MAX_AGE_MS,
) {
    private var lastChat: String? = null
    private var lastAtMs: Long = 0L

    @Synchronized
    fun remember(chat: String, nowMs: Long) {
        val clean = chat.trim()
        if (clean.isEmpty()) return
        lastChat = clean
        lastAtMs = nowMs
    }

    @Synchronized
    fun contactOrLast(nowMs: Long): String? {
        val chat = lastChat ?: return null
        return if (nowMs - lastAtMs in 0 until maxAgeMs) chat else null
    }

    @Synchronized
    fun clear() {
        lastChat = null
        lastAtMs = 0L
    }

    companion object {
        const val MAX_AGE_MS = 10 * 60 * 1_000L
    }
}
