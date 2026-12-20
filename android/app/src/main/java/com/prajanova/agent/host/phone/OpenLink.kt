package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

/** Opens a web link in the app that owns it (YouTube, WhatsApp, Maps). Only links to the hosts in [HOSTS] open. */
object OpenLink : AgentTool {
    override val spec = CoreHolder.spec("open_link")
    override val triggers = words("youtube", "whatsapp", "video", "watch")

    private val HOSTS = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be",
        "wa.me", "api.whatsapp.com", "www.google.com", "maps.google.com", "maps.app.goo.gl",
    )

    /** The link to open, or null when it is not one token, not https, has user info or is on another host. Spaces after `?` become `+`. */
    fun clean(raw: String): String? {
        val trimmed = raw.trim()
        val q = trimmed.indexOf('?')
        // Small models write search_query=two words; encode those spaces instead of refusing the link.
        val url = if (q < 0) trimmed else trimmed.substring(0, q) + trimmed.substring(q).replace(' ', '+')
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
