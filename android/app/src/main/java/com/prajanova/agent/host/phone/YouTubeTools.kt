package com.prajanova.agent.host.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

private const val MAX_RESULTS = 5
private const val MAX_SCROLLS = 3

/** Remembers the last YouTube search so [PlayYouTube] can find the chosen video by title and reopen the search. */
object YouTubeResults {
    @Volatile var query: String? = null
    @Volatile var titles: List<String> = emptyList()
}

private fun youtubeSearchIntent(query: String): Intent = Intent(
    Intent.ACTION_VIEW,
    Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}"),
).setPackage(YouTubeScreen.PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

private fun startSearch(env: ToolEnv, query: String): Boolean = try {
    env.ctx.startActivity(youtubeSearchIntent(query))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

private val VERIFIED_SUFFIX_RE = Regex(""",\s*verified$""", RegexOption.IGNORE_CASE)

private fun shortTitle(title: String): String = title.substringBefore(" | ").trim().take(60)

private fun formatVideoLine(index: Int, title: String, card: OutlineLine): String {
    val short = shortTitle(title)
    val channel = card.parts.getOrNull(1)
        ?.replace(VERIFIED_SUFFIX_RE, "")
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !title.contains(it, ignoreCase = true) }
    val item = if (channel != null) "$short | $channel" else short
    return "${index + 1}. $item"
}

private suspend fun waitForResults(env: ToolEnv, query: String): ScreenReading.Outline? {
    val wanted = query.trim()
    return env.screen.readWhenReady(
        YouTubeScreen.PKG,
        until = { r ->
            r.lines.any { it.label.trim().equals(wanted, ignoreCase = true) } &&
                YouTubeScreen.videos(r).isNotEmpty()
        },
    )
}

/** Searches YouTube directly and lists the top videos from [OutlineLine.parts] (never the 60-char shown label). */
object SearchYouTube : AgentTool {
    override val spec = CoreHolder.spec("search_youtube")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val query = call.args.getValue("query").trim()
        if (query.isEmpty()) return PreparedStep.Unavailable(ToolTexts.invalid("query is empty"))
        if (!env.resolves(youtubeSearchIntent(query))) return PreparedStep.Unavailable(ToolTexts.NO_YOUTUBE)
        return PreparedStep.Ready(ToolTexts.youtubeSearchDesc(query)) {
            if (!startSearch(env, query)) return@Ready ToolTexts.NO_YOUTUBE
            val first = waitForResults(env, query) ?: return@Ready ToolTexts.YOUTUBE_UNREADABLE
            val collected = LinkedHashMap<String, OutlineLine>()
            fun addVideos(screen: ScreenReading.Outline) {
                for (card in YouTubeScreen.videos(screen)) {
                    val title = YouTubeScreen.title(card)
                    if (title.isNotBlank() && title !in collected && collected.size < MAX_RESULTS) {
                        collected[title] = card
                    }
                }
            }
            addVideos(first)
            var scrolls = 0
            while (collected.size < MAX_RESULTS && scrolls < MAX_SCROLLS) {
                if (!env.screen.scroll(forward = true)) break
                scrolls++
                val next = env.screen.readWhenReady(YouTubeScreen.PKG) ?: break
                addVideos(next)
            }
            if (collected.isEmpty()) {
                YouTubeResults.query = query
                YouTubeResults.titles = emptyList()
                return@Ready ToolTexts.youtubeNoResults(query)
            }
            val entries = collected.entries.toList()
            YouTubeResults.query = query
            YouTubeResults.titles = entries.map { it.key }
            val opening = if (entries.size == 1) {
                "I found ${shortTitle(entries[0].key)}. Should I play it?"
            } else {
                "Top two: ${shortTitle(entries[0].key)}, and ${shortTitle(entries[1].key)}. Which one should I play?"
            }
            val list = entries.mapIndexed { i, (title, card) -> formatVideoLine(i, title, card) }.joinToString("\n")
            "$opening\n$list"
        }
    }
}

/** Plays one video from [YouTubeResults] by finding its card by title, reopening the search if needed. */
object PlayYouTube : AgentTool {
    override val spec = CoreHolder.spec("play_youtube")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val titles = YouTubeResults.titles
        if (titles.isEmpty()) return PreparedStep.Unavailable(ToolTexts.YOUTUBE_NO_LIST)
        val index = call.args["index"]?.toIntOrNull()
        if (index == null || index !in 1..titles.size) {
            return PreparedStep.Unavailable(ToolTexts.youtubeBadIndex(titles.size))
        }
        val title = titles[index - 1]
        val query = YouTubeResults.query
        if (!env.resolves(youtubeSearchIntent(query ?: title))) return PreparedStep.Unavailable(ToolTexts.NO_YOUTUBE)
        return PreparedStep.Ready(ToolTexts.youtubePlayDesc(title)) {
            fun findCard(screen: ScreenReading.Outline): OutlineLine? =
                YouTubeScreen.videos(screen).firstOrNull { YouTubeScreen.title(it) == title }

            var reopened = false
            suspend fun reopenSearch(): ScreenReading.Outline? {
                if (query == null) return null
                reopened = true
                if (!startSearch(env, query)) return null
                return waitForResults(env, query)
            }

            var screen = if (env.screen.frontPackage() == YouTubeScreen.PKG) {
                (env.screen.read() as? ScreenReading.Outline)?.takeIf { it.pkg == YouTubeScreen.PKG }
            } else {
                reopenSearch()
            }
            if (screen == null && !reopened) screen = reopenSearch()
            if (screen == null) return@Ready ToolTexts.youtubeFailed(title)

            var card = findCard(screen)
            if (card == null && !reopened) {
                screen = reopenSearch() ?: return@Ready ToolTexts.youtubeFailed(title)
                card = findCard(screen)
            }
            if (card == null && env.screen.scroll(forward = true)) {
                screen = env.screen.readWhenReady(YouTubeScreen.PKG) ?: return@Ready ToolTexts.youtubeFailed(title)
                card = findCard(screen)
            }
            if (card == null || !env.screen.tap(card.id)) return@Ready ToolTexts.youtubeFailed(title)
            val player = env.screen.readWhenReady(YouTubeScreen.PKG, until = YouTubeScreen::isPlayer)
            if (player != null) ToolTexts.youtubePlaying(title) else ToolTexts.youtubeFailed(title)
        }
    }
}
