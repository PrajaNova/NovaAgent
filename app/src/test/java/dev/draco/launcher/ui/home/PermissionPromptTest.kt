package dev.draco.launcher.ui.home

import dev.draco.launcher.agent.PolicyDecision
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.PermissionOption
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The permission card must always say what will run: a command, or the tool name plus its input. */
class PermissionPromptTest {
    private fun req(title: String, kind: String = "other", rawInput: JsonElement?) = AcpEvent.PermissionRequest(
        requestId = JsonPrimitive(1),
        toolCall = AcpEvent.ToolCall(id = "tc1", title = title, kind = kind, status = "pending", rawInput = rawInput),
        options = listOf(
            PermissionOption("allow", "Allow", "allow_once"),
            PermissionOption("deny", "Deny", "reject_once"),
        ),
    )

    private fun prompt(r: AcpEvent.PermissionRequest, decision: PolicyDecision = PolicyDecision.AlwaysAsk) =
        permissionPromptOf(TurnEvent.Permission(r, decision))

    @Test fun commandIsTheDetail() {
        val p = prompt(req("phone_shell", "execute", buildJsonObject { put("command", "ls /sdcard") }))
        assertEquals("ls /sdcard", p.command)
        assertEquals("ls /sdcard", p.detail)
        assertTrue(p.detailIsCommand)
        assertNull(p.detailFull)
    }

    @Test fun unextractableInputShowsToolNameAndPrettyJson() {
        val p = prompt(
            req(
                "mystery_tool",
                rawInput = buildJsonObject {
                    put("path", "/sdcard/x")
                    putJsonObject("opts") { put("force", true) }
                },
            ),
        )
        assertNull(p.command)
        assertFalse(p.detailIsCommand)
        assertTrue(p.detail, p.detail.startsWith("mystery_tool\n"))
        assertTrue(p.detail, p.detail.contains("\"path\": \"/sdcard/x\""))
        assertTrue(p.detail, p.detail.contains("\"force\": true"))
        assertTrue(p.detail, p.detail.contains("\n")) // pretty-printed, not one line
    }

    @Test fun jsonStringArgumentsAreExpanded() {
        val p = prompt(
            req("mystery_tool", rawInput = buildJsonObject { put("Arguments", "{\"target\":\"wifi\"}") }),
        )
        assertTrue(p.detail, p.detail.contains("\"target\": \"wifi\""))
    }

    @Test fun missingInputStillSaysSomething() {
        val p = prompt(req("mystery_tool", rawInput = null))
        assertFalse(p.detailIsCommand)
        assertTrue(p.detail.isNotBlank())
        assertTrue(p.detail, p.detail.contains("mystery_tool"))
        assertTrue(p.detail, p.detail.contains("no input", ignoreCase = true))
    }

    @Test fun longInputIsTruncatedAndExpandable() {
        val big = "x".repeat(2_000)
        val p = prompt(req("mystery_tool", rawInput = buildJsonObject { put("blob", big) }))
        assertTrue("detail length ${p.detail.length}", p.detail.length <= PERMISSION_DETAIL_MAX)
        assertTrue(p.detail.endsWith("…"))
        val full = p.detailFull
        assertNotNull(full)
        assertTrue(full!!.contains(big))
    }

    @Test fun shortInputHasNoExpand() {
        val p = prompt(req("mystery_tool", rawInput = buildJsonObject { put("a", 1) }))
        assertNull(p.detailFull)
    }
}
