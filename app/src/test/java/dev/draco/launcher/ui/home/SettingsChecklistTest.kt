package dev.draco.launcher.ui.home

import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.agent.relay.RelayResetResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsChecklistTest {

    private fun rows(
        termuxInstalled: Boolean = true,
        runCommandGranted: Boolean = true,
        health: RelayHealth = RelayHealth.READY,
        signedIn: Boolean? = null,
    ) = AgentSetup.rows(termuxInstalled, runCommandGranted, health, signedIn).associateBy { it.item }

    @Test fun checklistReflectsHealth() {
        val r = rows(termuxInstalled = true, health = RelayHealth.NOT_INSTALLED)
        val termux = r.getValue(SetupItem.TERMUX)
        assertEquals(SetupState.NOT_OK, termux.state)
        assertEquals(SetupFix.GetTermux, termux.fix)
    }

    @Test fun rowsInFixedOrder() {
        assertEquals(
            listOf(
                SetupItem.TERMUX,
                SetupItem.EXTERNAL_APPS,
                SetupItem.RUN_COMMAND,
                SetupItem.RELAY,
                SetupItem.AGY_SIGNED_IN,
            ),
            AgentSetup.rows(true, true, RelayHealth.READY, null).map { it.item },
        )
    }

    @Test fun readyRelayMarksEverythingButSignInOk() {
        val r = rows(health = RelayHealth.READY, signedIn = null)
        assertEquals(SetupState.OK, r.getValue(SetupItem.TERMUX).state)
        assertEquals(SetupState.OK, r.getValue(SetupItem.EXTERNAL_APPS).state)
        assertEquals(SetupState.OK, r.getValue(SetupItem.RUN_COMMAND).state)
        assertEquals(SetupState.OK, r.getValue(SetupItem.RELAY).state)
        assertNull(r.getValue(SetupItem.RELAY).fix)
        assertEquals(SetupState.UNKNOWN, r.getValue(SetupItem.AGY_SIGNED_IN).state)
        assertEquals(SetupFix.OpenTermux, r.getValue(SetupItem.AGY_SIGNED_IN).fix)
    }

    @Test fun externalAppsOffOffersCommandToCopy() {
        val row = rows(health = RelayHealth.EXTERNAL_APPS_OFF).getValue(SetupItem.EXTERNAL_APPS)
        assertEquals(SetupState.NOT_OK, row.state)
        val fix = row.fix as SetupFix.CopyCommand
        assertTrue(fix.command.contains("allow-external-apps=true"))
        assertTrue(fix.command.contains("~/.termux/termux.properties"))
    }

    @Test fun missingRunCommandPermissionRequestsIt() {
        val row = rows(runCommandGranted = false, health = RelayHealth.DOWN).getValue(SetupItem.RUN_COMMAND)
        assertEquals(SetupState.NOT_OK, row.state)
        assertEquals(SetupFix.RequestRunCommand, row.fix)
        // NO_PERMISSION from the relay also counts as missing, even if the check said granted.
        val fromHealth = rows(runCommandGranted = true, health = RelayHealth.NO_PERMISSION).getValue(SetupItem.RUN_COMMAND)
        assertEquals(SetupState.NOT_OK, fromHealth.state)
    }

    @Test fun relayDownOffersStart() {
        val row = rows(health = RelayHealth.DOWN).getValue(SetupItem.RELAY)
        assertEquals(SetupState.NOT_OK, row.state)
        assertEquals(SetupFix.StartRelay, row.fix)
        assertEquals(SetupState.UNKNOWN, rows(health = RelayHealth.STARTING).getValue(SetupItem.RELAY).state)
    }

    @Test fun signedInReportedByRelay() {
        assertEquals(SetupState.OK, rows(signedIn = true).getValue(SetupItem.AGY_SIGNED_IN).state)
        assertEquals(SetupState.NOT_OK, rows(signedIn = false).getValue(SetupItem.AGY_SIGNED_IN).state)
    }

    @Test fun termuxMissingLocallyIsNotOk() {
        val row = rows(termuxInstalled = false, health = RelayHealth.DOWN).getValue(SetupItem.TERMUX)
        assertEquals(SetupState.NOT_OK, row.state)
        assertEquals(SetupFix.GetTermux, row.fix)
    }

    @Test fun allowExternalAppsCommandIsIdempotent() {
        val cmd = AgentSetup.ALLOW_EXTERNAL_APPS_COMMAND
        assertTrue(cmd.contains("grep -q"))
        assertTrue(cmd.contains("||"))
        assertTrue(cmd.indexOf("grep -q") < cmd.indexOf("echo"))
    }

    @Test fun resetMessages() {
        assertEquals(
            "Agent connection reset. Relay ready.",
            AgentSetup.resetMessage(RelayResetResult(rotated = true, staleRelay = false, health = RelayHealth.READY)),
        )
        assertTrue(
            AgentSetup.resetMessage(RelayResetResult(rotated = true, staleRelay = true, health = RelayHealth.BAD_TOKEN))
                .contains("Stop it in Termux"),
        )
        assertTrue(
            AgentSetup.resetMessage(RelayResetResult(rotated = false, staleRelay = false, health = RelayHealth.READY))
                .startsWith("Couldn't stop the running relay"),
        )
        assertTrue(
            AgentSetup.resetMessage(RelayResetResult(rotated = true, staleRelay = false, health = RelayHealth.NO_PERMISSION))
                .contains("no permission"),
        )
    }
}
