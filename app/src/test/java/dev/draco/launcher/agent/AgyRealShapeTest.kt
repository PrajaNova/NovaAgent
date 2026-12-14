package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpProtocol
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.ui.home.permissionPromptOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `session/request_permission` params captured on-device from `agy acp` (Galaxy S22 Ultra,
 * 2026-12-14, debug log tag DracoAcp). agy titles MCP calls "MCP Tool <name>" and puts
 * `call_mcp_tool` in a non-spec `name` field, so the title alone doesn't identify the wrapper.
 */
class AgyRealShapeTest {
    private val phoneShellParams = """
        {"sessionId":"f260db8e-c0ae-4ee4-bdb0-e6134cf283e5","toolCall":{"sessionUpdate":"tool_call","toolCallId":"call_4579019881087795077","name":"call_mcp_tool","args":{"Arguments":{"command":"termux-battery-status"},"ServerName":"draco-phone","ToolName":"phone_shell"},"status":"pending","kind":"execute","title":"MCP Tool phone_shell","rawInput":{"Arguments":{"command":"termux-battery-status"},"ServerName":"draco-phone","ToolName":"phone_shell"}},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}
    """.trimIndent()

    private val readFileParams = """
        {"sessionId":"f260db8e-c0ae-4ee4-bdb0-e6134cf283e5","toolCall":{"sessionUpdate":"tool_call","toolCallId":"call_12436098519879070702","name":"read_file","args":{"EndLine":100,"Path":"/data/data/com.termux/files/home/.gemini/skills/phone-agent/SKILL.md","StartLine":1},"status":"pending","kind":"read","title":"File ../../../data/data/com.termux/files/home/.gemini/skills/phone-agent/SKILL.md","locations":[{"path":"/data/data/com.termux/files/home/.gemini/skills/phone-agent/SKILL.md"}],"rawInput":{"EndLine":100,"Path":"/data/data/com.termux/files/home/.gemini/skills/phone-agent/SKILL.md","StartLine":1}},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}
    """.trimIndent()

    private val runCommandParams = """
        {"sessionId":"14ce2e16-cb84-4de9-b4bb-20e7da01e6fc","toolCall":{"sessionUpdate":"tool_call","toolCallId":"call_11436743355688541922","name":"run_command","args":{"CommandLine":"termux-battery-status","WaitMsBeforeAsync":5000,"toolSummary":"Check battery status"},"status":"pending","kind":"execute","title":"termux-battery-status","rawInput":{"CommandLine":"termux-battery-status","WaitMsBeforeAsync":5000,"toolSummary":"Check battery status"}},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}
    """.trimIndent()

    private fun parse(json: String): AcpEvent.PermissionRequest =
        AcpProtocol.parsePermissionRequest(JsonPrimitive(3), AcpProtocol.json.parseToJsonElement(json) as JsonObject)

    /** The same request with the command swapped, keeping agy's exact envelope. */
    private fun phoneShell(command: String): AcpEvent.PermissionRequest =
        parse(phoneShellParams.replace("\"command\":\"termux-battery-status\"", "\"command\":\"$command\""))

    @Test fun parsesAgyNameField() {
        val req = parse(phoneShellParams)
        assertEquals("MCP Tool phone_shell", req.toolCall.title)
        assertEquals("call_mcp_tool", req.toolCall.name)
    }

    @Test fun extractsPhoneShellCommand() {
        assertEquals("termux-battery-status", PermissionPolicy.shellCommandOf(parse(phoneShellParams)))
        assertEquals("phone_shell", PermissionPolicy.toolNameOf(parse(phoneShellParams)))
    }

    @Test fun batteryStatusAsksWithProgramKey() {
        assertEquals(
            PolicyDecision.Ask("prog:termux-battery-status"),
            PermissionPolicy.decide(parse(phoneShellParams), emptySet()),
        )
    }

    @Test fun batteryStatusAutoAllowsOnceRemembered() {
        assertEquals(
            PolicyDecision.AutoAllow("allow"),
            PermissionPolicy.decide(parse(phoneShellParams), setOf("prog:termux-battery-status")),
        )
    }

    @Test fun rmStaysAlwaysAsk() {
        assertEquals(PolicyDecision.AlwaysAsk, PermissionPolicy.decide(phoneShell("rm -rf /sdcard/DCIM"), emptySet()))
        assertEquals(
            PolicyDecision.AlwaysAsk,
            PermissionPolicy.decide(phoneShell("rm -rf /sdcard/DCIM"), setOf("prog:rm", "tool:phone_shell")),
        )
    }

    @Test fun unextractablePhoneShellAlwaysAsks() {
        val req = parse(phoneShellParams.replace("\"command\":\"termux-battery-status\"", "\"cmd\":\"x\""))
        assertEquals(null, PermissionPolicy.shellCommandOf(req))
        assertEquals(PolicyDecision.AlwaysAsk, PermissionPolicy.decide(req, setOf("tool:phone_shell")))
    }

    @Test fun readFileUsesToolNameNotPathTitleForAlwaysKey() {
        val req = parse(readFileParams)
        assertEquals("read_file", PermissionPolicy.toolNameOf(req))
        // The captured read is in Termux home: never always-allowable, even with tool:read_file remembered.
        assertEquals(PolicyDecision.Ask(null), PermissionPolicy.decide(req, setOf("tool:read_file")))
        val shared = parse(readFileParams.replace("/data/data/com.termux/files/home/.gemini/skills/phone-agent/SKILL.md", "/sdcard/Download/a.txt"))
        assertEquals(PolicyDecision.Ask("tool:read_file"), PermissionPolicy.decide(shared, emptySet()))
        assertEquals(PolicyDecision.AutoAllow("allow"), PermissionPolicy.decide(shared, setOf("tool:read_file")))
    }

    @Test fun cardShowsCommandForRealShape() {
        val req = parse(phoneShellParams)
        val prompt = permissionPromptOf(TurnEvent.Permission(req, PermissionPolicy.decide(req, emptySet())))
        assertEquals("termux-battery-status", prompt.detail)
        assertTrue(prompt.detailIsCommand)
        assertEquals("termux-battery-status", prompt.alwaysLabel)
    }

    @Test fun nativeRunCommandShape() {
        val req = parse(runCommandParams)
        assertEquals("termux-battery-status", PermissionPolicy.shellCommandOf(req))
        assertEquals(PolicyDecision.Ask("prog:termux-battery-status"), PermissionPolicy.decide(req, emptySet()))
        val rm = parse(runCommandParams.replace("\"CommandLine\":\"termux-battery-status\"", "\"CommandLine\":\"rm -rf /sdcard\""))
        assertEquals(PolicyDecision.AlwaysAsk, PermissionPolicy.decide(rm, setOf("prog:rm")))
    }
}
