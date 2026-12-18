package com.prajanova.agent.agent.tools

import android.content.Intent
import android.net.Uri
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import com.prajanova.agent.core.CoreHolder
import uniffi.nova_ffi.TurnSource
import java.time.LocalDateTime
import kotlinx.coroutines.delay

/**
 * The first screen skill: opens Google Maps directions to a place, waits for the routes to load, reads them
 * through the accessibility service and returns the options (time, distance, "via"). One tool call, so the small
 * phone brain only has to phrase the answer. Nothing is tapped; NovaAgent comes back to the front afterwards.
 */
object CompareRoutes : AgentTool {
    const val MAPS = "com.google.android.apps.maps"
    private const val MAX_ROUTE_LINES = 150
    private const val POLL_MS = 700L
    private const val MAX_WAIT_MS = 14_000L

    override val spec = ToolSpec(
        "compare_routes",
        "Look up in Google Maps how to get to a place and report the options with times: the fastest route, how long a trip takes, " +
            "or which bus, train or MRT to take (mode transit). To just start turn-by-turn navigation use navigate.",
        listOf(
            str("destination", "Place name or address"),
            enumP("mode", "Travel mode", listOf("driving", "walking", "bicycling", "transit"), false),
        ),
        directText = true,
    )
    override val triggers = Regex(
        "\\b((best|fastest|quickest|shortest|compare)\\b.*\\b(route|way|path)|traffic|\\b(bus|buses|train|mrt|metro|transit|subway)\\b|how long.*\\b(drive|take|get)|eta\\b)",
        RegexOption.IGNORE_CASE,
    )

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return PreparedStep.Unavailable(ToolTexts.NEED_ACCESSIBILITY, ACCESSIBILITY_PERMISSION)
        val dest = call.args.getValue("destination")
        val mode = call.args["mode"] ?: "driving"
        val maps = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.google.com/maps/dir/?api=1&destination=${Uri.encode(dest)}&travelmode=$mode"),
        ).setPackage(MAPS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!env.resolves(maps)) return PreparedStep.Unavailable(ToolTexts.NO_MAPS)
        return PreparedStep.Ready(
            ToolTexts.routesDesc(dest),
            needsConfirm = CoreHolder.requiresConfirm(spec.name, source = TurnSource.LOCAL),
        ) {
            try {
                env.ctx.startActivity(maps)
            } catch (_: Exception) {
                return@Ready ToolTexts.NO_MAPS
            }
            var options = emptyList<String>()
            var waited = 0L
            while (waited <= MAX_WAIT_MS) {
                delay(POLL_MS)
                waited += POLL_MS
                val r = env.screen.read(MAX_ROUTE_LINES)
                if (r is ScreenReading.Outline && r.pkg == MAPS) {
                    val labels = r.lines.map { it.label }
                    val places = placeChoices(labels)
                    if (places.isNotEmpty()) {
                        // Several places match (e.g. airport terminals): the user picks, then the tool runs again.
                        backToNova(env)
                        return@Ready ToolTexts.chooseDestination(dest, places)
                    }
                    options = routeOptions(labels)
                    if (options.isNotEmpty()) break
                }
            }
            backToNova(env)
            if (options.isEmpty()) ToolTexts.ROUTES_UNREADABLE else ToolTexts.routesFound(dest, options)
        }
    }

    /** Back to NovaAgent so the answer is seen; Maps stays one tap away in recents. */
    private fun backToNova(env: ToolEnv) {
        // NovaAgent is the home screen, and a background app can't start its own activity, so press Home.
        env.screen.press("home")
    }

    /** When Maps asks "Choose destination" (several places match), the place names it lists; otherwise empty. */
    fun placeChoices(labels: List<String>): List<String> {
        if (labels.none { it.equals("Choose destination", ignoreCase = true) }) return emptyList()
        return labels.filter { it.length > 2 && !it.startsWith("Directions to", ignoreCase = true) && it.lowercase() !in NOISE }
            .distinct().take(8)
    }

    private val CLOCK_RANGE = Regex("^\\d{1,2}:\\d{2}\\s*[–-]\\s*\\d{1,2}:\\d{2}$")

    /**
     * Maps' public-transport cards: "Duration 1 hr 17 min", "11:23 – 12:39", "Walk for 5 min, then Bus, 145, then ...",
     * "in 6 min (live) from <stop> Also scheduled at ...". One line per card: duration (times): what to take; when it leaves.
     */
    fun transitOptions(clean: List<String>): List<String> {
        val starts = clean.indices.filter { clean[it].startsWith("Duration ", ignoreCase = true) }
        return starts.mapIndexedNotNull { n, start ->
            val card = clean.subList(start, starts.getOrNull(n + 1) ?: clean.size).takeWhile { !it.equals("Your location", true) }
            val duration = card.first().removePrefix("Duration ").removePrefix("duration ")
            val times = card.firstOrNull { CLOCK_RANGE.matches(it) }?.replace(" ", "")
            val steps = card.firstOrNull { it.contains(" then ") && (it.startsWith("Walk", true) || it.contains("Bus", true) || it.contains("Underground", true)) }
                ?.replace(Regex(",\\s*"), " ")?.replace(Regex("\\s+then\\s+"), ", ")
            val leaves = card.firstOrNull { it.contains("(live)") || it.contains("scheduled", true) }
                ?.replace(Regex("\\s+Also\\s+"), "; also ")
            if (steps == null && leaves == null) return@mapIndexedNotNull null
            val head = "$duration${times?.let { " ($it)" } ?: ""}"
            listOfNotNull(steps?.let { "$head: $it" } ?: head, leaves).joinToString("; ")
        }.take(3)
    }

    private val NOISE = setOf("choose destination", "close", "button", "list", "text", "input", "layers", "re-centre map to your location", "re-center map to your location")

    private val DURATION = Regex("\\b(\\d+\\s*h(?:r|our)?s?\\s*)?\\d+\\s*min\\b|\\b\\d+\\s*h(?:r|our)s?\\b", RegexOption.IGNORE_CASE)
    private val DISTANCE = Regex("\\b\\d+([.,]\\d+)?\\s*(km|mi|m)\\b", RegexOption.IGNORE_CASE)

    /** The lines of a Maps directions screen that describe a route: a time, a distance or a "via ..." name. */
    fun routeOptions(labels: List<String>): List<String> {
        val clean = labels.map { it.replace("\u200b", "").trim() }
        transitOptions(clean).takeIf { it.isNotEmpty() }?.let { return it }
        // Maps' own route cards are the best source: "Selected route 14 minutes via X, has tolls" and "Alternate route ...".
        val cards = clean.filter { it.startsWith("Selected route", true) || it.startsWith("Alternate route", true) }.distinct()
        if (cards.isNotEmpty()) {
            val distance = clean.firstOrNull { DISTANCE.matches(it.trim('(', ')').replace('\u00a0', ' ')) }
            return cards.sortedBy { !it.startsWith("Selected", true) }.take(4).mapIndexed { i, c ->
                val text = c.replace(Regex("^(Selected|Alternate) route\\s*", RegexOption.IGNORE_CASE), "")
                (if (c.startsWith("Selected", true)) "Selected: " else "Alternative: ") + text + if (i == 0 && distance != null) " ${distance.trim('(', ')')}" else ""
            }
        }
        return clean
            .filter { DURATION.containsMatchIn(it) || DISTANCE.containsMatchIn(it) || it.startsWith("via ", ignoreCase = true) }
            .distinct().take(8)
    }
}
