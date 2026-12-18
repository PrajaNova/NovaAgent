package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

/** Opens a web link in the app that owns it (YouTube, WhatsApp, Maps). Only links to the hosts in [HOSTS] open. */
object OpenLink : AgentTool {
    override val spec = CoreHolder.spec("open_link")
    override val triggers = words("youtube", "whatsapp", "video", "watch")

    private val HOSTS = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be",
        "wa.me", "api.whatsapp.com", "www.google.com", "maps.google.com", "maps.app.goo.gl",
    )

    /** The link to open, or null when it is not one token, not https, has user info or is on another host. */
    fun clean(raw: String): String? {
        val url = raw.trim()
        if (url.isEmpty() || url.any { it.isWhitespace() }) return null
        val uri = Uri.parse(url)
        if (uri.scheme != "https" || uri.host !in HOSTS || uri.userInfo != null || url.contains('@')) return null
        if (uri.host == "www.google.com" && uri.path?.startsWith("/maps") != true) return null
        return url
    }

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val url = clean(call.args.getValue("url")) ?: return PreparedStep.Unavailable(ToolTexts.LINK_NOT_ALLOWED)
        return env.intentStep(Intent(Intent.ACTION_VIEW, Uri.parse(url)), ToolTexts.linkDesc(url), ToolTexts.linkOpening(url))
    }
}
