package com.prajanova.agent.host.apptools.youtube

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ToolEnv
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.host.phone.readWhenReady

private const val MAX_RESULTS = 5
private const val MAX_SCROLLS = 3
private const val MAX_PLAY_SCROLLS = 4

/** Remembers the last YouTube video list so [YouTubeTool] can find the chosen video by title and reopen a search if one was used. */
object YouTubeResults {
    @Volatile var query: String? = null
    @Volatile var titles: List<String> = emptyList()
}

internal fun youtubeSearchIntent(query: String): Intent = Intent(
    Intent.ACTION_VIEW,
    Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}"),
).setPackage(YouTubeScreen.PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

internal fun startSearch(env: ToolEnv, query: String): Boolean = try {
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

internal suspend fun waitForResults(env: ToolEnv, query: String): ScreenReading.Outline? {
    val wanted = query.trim()
    return env.screen.readWhenReady(
        YouTubeScreen.PKG,
        until = { r ->
            r.lines.any { it.label.trim().equals(wanted, ignoreCase = true) } &&
                YouTubeScreen.videos(r).isNotEmpty()
        },
    )
}

/** Collects up to 5 video cards across up to 3 forward scrolls, then scrolls back the same number of steps. */
suspend fun collectVideos(env: ToolEnv, first: ScreenReading.Outline): LinkedHashMap<String, OutlineLine> {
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
    for (i in 0 until scrolls) {
        val scrolled = env.screen.scroll(forward = false)
        if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "scrollBack step=${i + 1}/$scrolls ok=$scrolled")
        if (!scrolled) break
    }
    return collected
}

/** Formats the spoken lead-in and numbered video lines shown to the user. */
fun speakList(entries: List<Map.Entry<String, OutlineLine>>): String {
    val opening = if (entries.size == 1) {
        "I found ${shortTitle(entries[0].key)}. Should I play it?"
    } else {
        "Top two: ${shortTitle(entries[0].key)}, and ${shortTitle(entries[1].key)}. Which one should I play?"
    }
    val list = entries.mapIndexed { i, (title, card) -> formatVideoLine(i, title, card) }.joinToString("\n")
    return "$opening\n$list"
}

/** Finds [title]'s card on the current YouTube screen (reopening a search only when [query] != null), taps it, and waits for the player. */
suspend fun playTitle(env: ToolEnv, title: String, query: String?): String {
    fun findCard(screen: ScreenReading.Outline): OutlineLine? =
        YouTubeScreen.videos(screen).firstOrNull { YouTubeScreen.title(it) == title }

    val front = env.screen.frontPackage()
    if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "play want='$title' query='$query' front=$front")

    var reopened = false
    suspend fun reopenSearch(): ScreenReading.Outline? {
        if (query == null) {
            if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "reopenSearch skipped: query=null")
            return null
        }
        reopened = true
        if (!startSearch(env, query)) {
            if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "reopenSearch startSearch=false")
            return null
        }
        val result = waitForResults(env, query)
        if (BuildConfig.DEBUG) {
            val titlesOnScreen = result?.let { YouTubeScreen.videos(it).map(YouTubeScreen::title) }
            android.util.Log.d("NovaYouTube", "reopenSearch started=true returned=${result != null} pkg=${result?.pkg} titles=$titlesOnScreen")
        }
        return result
    }

    var screen = if (front == YouTubeScreen.PKG) {
        val raw = env.screen.read()
        val outline = (raw as? ScreenReading.Outline)?.takeIf { it.pkg == YouTubeScreen.PKG }
        if (BuildConfig.DEBUG) {
            val titlesOnScreen = outline?.let { YouTubeScreen.videos(it).map(YouTubeScreen::title) }
            android.util.Log.d("NovaYouTube", "firstRead type=${raw::class.simpleName} pkg=${(raw as? ScreenReading.Outline)?.pkg} ok=${outline != null} titles=$titlesOnScreen")
        }
        outline
    } else {
        reopenSearch()
    }
    if (screen == null && !reopened) screen = reopenSearch()
    if (screen == null) {
        if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "abort: screen=null reopened=$reopened")
        return ToolTexts.youtubeFailed(title)
    }

    var card = findCard(screen)
    if (BuildConfig.DEBUG) {
        android.util.Log.d("NovaYouTube", "findCard initial found=${card != null} id=${card?.id} label=${card?.label} reopened=$reopened")
    }
    if (card == null && !reopened) {
        screen = reopenSearch() ?: run {
            if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "abort: reopenSearch after missing card returned null")
            return ToolTexts.youtubeFailed(title)
        }
        card = findCard(screen)
        if (BuildConfig.DEBUG) {
            android.util.Log.d("NovaYouTube", "findCard afterReopen found=${card != null} id=${card?.id} label=${card?.label}")
        }
    }
    for (forward in listOf(false, true)) {
        var step = 0
        while (card == null && step < MAX_PLAY_SCROLLS) {
            val scrolled = env.screen.scroll(forward = forward)
            if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "scroll forward=$forward step=${step + 1} ok=$scrolled")
            if (!scrolled) break
            step++
            screen = env.screen.readWhenReady(YouTubeScreen.PKG) ?: run {
                if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "abort: readWhenReady after scroll forward=$forward step=$step returned null")
                return ToolTexts.youtubeFailed(title)
            }
            card = findCard(screen)
            if (BuildConfig.DEBUG) {
                val titlesOnScreen = YouTubeScreen.videos(screen).map(YouTubeScreen::title)
                android.util.Log.d("NovaYouTube", "findCard afterScroll forward=$forward step=$step found=${card != null} id=${card?.id} label=${card?.label} titles=$titlesOnScreen")
            }
        }
    }
    if (card == null) {
        if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "abort: card not found")
        return ToolTexts.youtubeFailed(title)
    }
    val tapped = env.screen.tap(card.id)
    if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "tap id=${card.id} label=${card.label} result=$tapped")
    if (!tapped) return ToolTexts.youtubeFailed(title)
    val player = env.screen.readWhenReady(YouTubeScreen.PKG, until = YouTubeScreen::isPlayer)
    if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "playerWait returned=${player != null}")
    return if (player != null) ToolTexts.youtubePlaying(title) else ToolTexts.youtubeFailed(title)
}
