package com.prajanova.agent.host.apptools.youtube

import com.prajanova.agent.BuildConfig
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.host.phone.AgentTool
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ToolEnv
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.host.phone.needAccessibility
import com.prajanova.agent.host.phone.readWhenReady
import java.time.LocalDateTime

/** Single YouTube app tool: search, list, play (by index), resume, pause, and back. */
object YouTubeTool : AgentTool {
    override val spec = CoreHolder.spec("youtube")
    override val needsUnlocked = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val action = call.args["action"]?.trim()?.lowercase().orEmpty()
        return when (action) {
            "search" -> prepareSearch(call, env)
            "list" -> prepareList(env)
            "play" -> preparePlay(call, env)
            "resume" -> PreparedStep.Ready("Resume YouTube") {
                env.system.mediaKey("play")
                ToolTexts.YOUTUBE_RESUMED
            }
            "pause" -> PreparedStep.Ready("Pause YouTube") {
                env.system.mediaKey("pause")
                ToolTexts.YOUTUBE_PAUSED
            }
            "back" -> prepareBack(env)
            else -> PreparedStep.Unavailable(ToolTexts.invalid("unknown action"))
        }
    }

    private fun prepareSearch(call: ToolCall, env: ToolEnv): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val query = call.args["query"]?.trim().orEmpty()
        if (query.isEmpty()) return PreparedStep.Unavailable(ToolTexts.invalid("query is empty"))
        if (!env.resolves(youtubeSearchIntent(query))) return PreparedStep.Unavailable(ToolTexts.NO_YOUTUBE)
        return PreparedStep.Ready(ToolTexts.youtubeSearchDesc(query)) {
            if (!startSearch(env, query)) return@Ready ToolTexts.NO_YOUTUBE
            val first = waitForResults(env, query) ?: return@Ready ToolTexts.YOUTUBE_UNREADABLE
            val collected = collectVideos(env, first)
            if (collected.isEmpty()) {
                YouTubeResults.query = query
                YouTubeResults.titles = emptyList()
                return@Ready ToolTexts.youtubeNoResults(query)
            }
            val entries = collected.entries.toList()
            YouTubeResults.query = query
            YouTubeResults.titles = entries.map { it.key }
            if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "search stored query='$query' titles=${YouTubeResults.titles}")
            speakList(entries)
        }
    }

    private fun prepareList(env: ToolEnv): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        if (env.screen.frontPackage() != YouTubeScreen.PKG) return PreparedStep.Unavailable(ToolTexts.YOUTUBE_NOT_OPEN)
        return PreparedStep.Ready("Read the YouTube screen") {
            val first = env.screen.readWhenReady(YouTubeScreen.PKG) ?: run {
                YouTubeResults.query = null
                YouTubeResults.titles = emptyList()
                return@Ready ToolTexts.YOUTUBE_NOTHING_LISTED
            }
            listAndStore(env, first)
        }
    }

    private fun preparePlay(call: ToolCall, env: ToolEnv): PreparedStep {
        val rawIndex = call.args["index"]?.trim()
        if (rawIndex.isNullOrEmpty()) {
            return PreparedStep.Ready("Resume YouTube") {
                env.system.mediaKey("play")
                ToolTexts.YOUTUBE_RESUMED
            }
        }
        if (!env.screen.enabled()) return needAccessibility()
        val titles = YouTubeResults.titles
        if (titles.isEmpty()) return PreparedStep.Unavailable(ToolTexts.YOUTUBE_NO_LIST)
        val index = rawIndex.toIntOrNull()
        if (index == null || index !in 1..titles.size) {
            return PreparedStep.Unavailable(ToolTexts.youtubeBadIndex(titles.size))
        }
        val title = titles[index - 1]
        val query = YouTubeResults.query
        if (query != null && !env.resolves(youtubeSearchIntent(query))) {
            return PreparedStep.Unavailable(ToolTexts.NO_YOUTUBE)
        }
        return PreparedStep.Ready(ToolTexts.youtubePlayDesc(title)) {
            playTitle(env, title, query)
        }
    }

    private fun prepareBack(env: ToolEnv): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        if (env.screen.frontPackage() != YouTubeScreen.PKG) return PreparedStep.Unavailable(ToolTexts.YOUTUBE_NOT_OPEN)
        return PreparedStep.Ready("Go back in YouTube") {
            env.screen.press("back")
            val s = env.screen.readWhenReady(YouTubeScreen.PKG)
            if (s != null && YouTubeScreen.videos(s).isNotEmpty()) {
                listAndStore(env, s)
            } else {
                ToolTexts.YOUTUBE_WENT_BACK
            }
        }
    }

    private suspend fun listAndStore(env: ToolEnv, first: ScreenReading.Outline): String {
        val collected = collectVideos(env, first)
        if (collected.isEmpty()) {
            YouTubeResults.query = null
            YouTubeResults.titles = emptyList()
            return ToolTexts.YOUTUBE_NOTHING_LISTED
        }
        val entries = collected.entries.toList()
        YouTubeResults.query = null
        YouTubeResults.titles = entries.map { it.key }
        if (BuildConfig.DEBUG) android.util.Log.d("NovaYouTube", "list stored titles=${YouTubeResults.titles}")
        return speakList(entries)
    }
}
