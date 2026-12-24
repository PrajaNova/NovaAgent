package com.prajanova.agent.host.apptools.youtube

import com.prajanova.agent.host.phone.AppScreen
import com.prajanova.agent.host.phone.ItemKind
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading

/** Cleans YouTube accessibility outlines into video cards and detects the watch-page player. */
object YouTubeScreen : AppScreen {
    const val PKG = "com.google.android.youtube"
    private const val PLAYER_ID = "com.google.android.youtube:id/watch_player"

    override val pkg: String = PKG

    private val DURATION_RE = Regex(
        """^(?:\d+\s+(?:hour|minute|second)s?(?:,\s*\d+\s+(?:hour|minute|second)s?)*|\d{1,2}:\d{2}(?::\d{2})?)$""",
        RegexOption.IGNORE_CASE,
    )
    private const val SPOKEN_UNIT = """\d+\s+(?:hours?|minutes?|seconds?)"""
    private const val SPOKEN_DURATION = """$SPOKEN_UNIT(?:\s+$SPOKEN_UNIT)*"""
    private val PROGRESS_BAR_RE = Regex("""^$SPOKEN_DURATION\s+of\s+$SPOKEN_DURATION$""", RegexOption.IGNORE_CASE)
    private val ELAPSED_CARD_RE = Regex("""^$SPOKEN_UNIT\b.*\belapsed of\b""", RegexOption.IGNORE_CASE)
    private const val VIEW_ON_YOUTUBE = "View on YouTube"
    private val PRODUCTS_RE = Regex("""^\d+\s+products?$""", RegexOption.IGNORE_CASE)
    private val VIEWS_RE = Regex("""\b(?:views?|watching)\b""", RegexOption.IGNORE_CASE)
    private val AGE_RE = Regex("""\bago\b|^(?:Streamed|Premiered)\b""", RegexOption.IGNORE_CASE)
    private val AD_RE = Regex("""^(?:Sponsored\b|Ad(?:\s|·|–|—|-|:|$))""", RegexOption.IGNORE_CASE)
    private val ARTIST_SUFFIX_RE = Regex(""",?\s*Official Artist Channel$""", RegexOption.IGNORE_CASE)

    private val DROPPED_EXACT = setOf(
        "shorts",
        "view channel",
        "action menu",
        "minimised player",
        "minimized player",
        "replay video",
        "close minimised player",
        "close minimized player",
        "home",
        "create",
        "you",
    )
    private val DROPPED_PREFIXES = listOf(
        "go to channel",
        "subscribe to",
        "tap to watch live",
    )
    private val CHIPS = setOf(
        "all",
        "shorts",
        "videos",
        "unwatched",
        "watched",
        "recently uploaded",
        "live",
        "music",
        "mixes",
        "gaming",
        "news",
        "podcasts",
        "playlists",
        "channels",
        "filters",
        "search filters",
    )

    override fun clean(items: List<OutlineLine>): List<OutlineLine> = items.mapNotNull { item ->
        if (shouldDrop(item)) return@mapNotNull null
        val cleaned = cleanParts(item) ?: return@mapNotNull item
        val label = cleaned.joinToString(" | ").take(ScreenReader.MAX_LABEL)
        val kind = if (cleaned.size >= 2 && item.tappable) ItemKind.CARD else item.kind
        item.copy(label = label, name = label, kind = kind, parts = cleaned)
    }

    fun videos(r: ScreenReading.Outline): List<OutlineLine> =
        r.lines.filter { it.kind == ItemKind.CARD && it.parts.size >= 2 && !isNonVideoCard(it) }

    private fun isNonVideoCard(item: OutlineLine): Boolean {
        if (ELAPSED_CARD_RE.containsMatchIn(item.label.trim()) ||
            item.parts.any { ELAPSED_CARD_RE.containsMatchIn(it.trim()) }
        ) {
            return true
        }
        return item.label.contains(VIEW_ON_YOUTUBE, ignoreCase = true) ||
            item.parts.any { it.contains(VIEW_ON_YOUTUBE, ignoreCase = true) } ||
            item.node.text?.contains(VIEW_ON_YOUTUBE, ignoreCase = true) == true ||
            item.node.desc?.contains(VIEW_ON_YOUTUBE, ignoreCase = true) == true
    }

    fun title(line: OutlineLine): String =
        line.parts.firstOrNull()?.takeIf { it.isNotBlank() } ?: line.label.substringBefore(" | ").trim()

    fun isPlayer(r: ScreenReading.Outline): Boolean =
        r.lines.any { it.node.viewId == PLAYER_ID || PROGRESS_BAR_RE.matches(it.label.trim()) }

    private fun shouldDrop(item: OutlineLine): Boolean {
        if (item.node.editable || item.node.password) return false
        val label = item.label.trim()
        if (label.isEmpty()) return true
        val lower = label.lowercase()
        if (lower in DROPPED_EXACT) return true
        if (DROPPED_PREFIXES.any { lower.startsWith(it) }) return true
        if (AD_RE.containsMatchIn(label)) return true
        if (item.parts.any { it.equals("Sponsored", ignoreCase = true) || it.equals("Ad", ignoreCase = true) }) return true
        if (lower.contains("play short")) return true
        if (item.kind == ItemKind.BTN && item.parts.size == 1 && lower in CHIPS) return true
        return false
    }

    private fun cleanParts(item: OutlineLine): List<String>? {
        if (item.node.editable || item.node.password) return null
        if (item.parts.size == 1) {
            val part = item.parts[0]
            val nodeRaw = (item.node.text?.takeIf { it.isNotBlank() } ?: item.node.desc?.takeIf { it.isNotBlank() })
                ?.replace('\n', ' ')?.trim()
            val raw = if (nodeRaw != null && nodeRaw.startsWith(part)) nodeRaw else part
            if (!raw.contains(" – ")) return null
            val segments = raw.split(" – ").map { it.trim() }.filter { it.isNotEmpty() }
            if (segments.size < 2) return null
            val title: String
            val rest: List<String>
            if (segments[0].equals("Mix", ignoreCase = true)) {
                val sub = segments[1].split(" - ").map { it.trim() }.filter { it.isNotEmpty() }
                if (sub.isEmpty()) return null
                title = "Mix – ${sub[0]}"
                rest = sub.drop(1) + segments.drop(2).flatMap { it.split(" - ") }
            } else {
                // Never split the title segment on " - "; only split trailing metadata segments.
                title = segments[0]
                rest = segments.drop(1).flatMap { it.split(" - ") }
            }
            return assemble(title, rest)
        }
        if (item.parts.size >= 2) {
            return assemble(item.parts[0], item.parts.drop(1))
        }
        return null
    }

    private fun assemble(rawTitle: String, rawMeta: List<String>): List<String> {
        val title = rawTitle.trim()
        val other = ArrayList<String>()
        val stats = ArrayList<String>()
        for (entry in rawMeta) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            val lower = trimmed.lowercase()
            if (lower == "play video" || lower == "go to channel" || lower == "official artist channel") continue
            if (DURATION_RE.matches(trimmed) || PRODUCTS_RE.matches(trimmed)) continue
            val cleaned = ARTIST_SUFFIX_RE.replace(trimmed, "").trim()
            if (cleaned.isEmpty()) continue
            if (VIEWS_RE.containsMatchIn(cleaned) || AGE_RE.containsMatchIn(cleaned)) {
                stats += cleaned
            } else {
                other += cleaned
            }
        }
        val out = ArrayList<String>(2 + other.size)
        out += title
        out += other
        if (stats.isNotEmpty()) out += stats.joinToString(" · ")
        return out
    }
}
