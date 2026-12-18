package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.net.Uri
import com.prajanova.agent.core.CoreHolder
import uniffi.nova_ffi.TurnSource

object Navigate : AgentTool {
    override val spec = ToolSpec(
        "navigate",
        "Show a place on the map, find nearby places (petrol pump, ATM, cafe, hospital, pharmacy) or start turn-by-turn directions. Does not report times or which bus to take.",
        listOf(
            str("destination", "Place name or address"),
            enumP("mode", "Travel mode", listOf("driving", "walking", "bicycling", "transit"), false),
        ),
    )
    override val triggers = words("navigat", "direction", "route", "drive", "walk", "map", "take me", "go to", "near", "nearest", "nearby", "petrol", "atm", "restaurant", "hospital", "pharmacy", "cafe")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val dest = call.args.getValue("destination")
        val m = when (call.args["mode"]) {
            "walking" -> "w"
            "bicycling" -> "b"
            "transit" -> "r"
            "driving" -> "d"
            else -> null
        }
        val nav = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("google.navigation:q=${Uri.encode(dest)}" + (m?.let { "&mode=$it" } ?: "")),
        )
        val intent = if (env.resolves(nav)) nav else Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}"))
        return env.intentStep(
            intent,
            ToolTexts.navDesc(dest),
            ToolTexts.navigating(dest),
            needsConfirm = CoreHolder.requiresConfirm(spec.name, source = TurnSource.LOCAL),
        )
    }
}
