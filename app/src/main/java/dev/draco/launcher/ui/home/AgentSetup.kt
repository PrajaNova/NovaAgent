package dev.draco.launcher.ui.home

import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.agent.relay.RelayResetResult

/** One "Agent setup" checklist item in Settings (spec §8). */
enum class SetupItem(val title: String) {
    TERMUX("Termux installed"),
    EXTERNAL_APPS("Allow external apps"),
    RUN_COMMAND("Draco may run Termux commands"),
    RELAY("Relay reachable"),
    AGY_SIGNED_IN("agy signed in"),
}

enum class SetupState { OK, NOT_OK, UNKNOWN }

/** The fix button offered on a checklist row. */
sealed interface SetupFix {
    /** Play Store / F-Droid links. */
    data object GetTermux : SetupFix

    /** A one-line Termux command shown with a Copy button. */
    data class CopyCommand(val command: String) : SetupFix

    /** Asks for `com.termux.permission.RUN_COMMAND`. */
    data object RequestRunCommand : SetupFix
    data object StartRelay : SetupFix
    data object OpenTermux : SetupFix
}

data class SetupRow(val item: SetupItem, val state: SetupState, val fix: SetupFix?)

/** Pure checklist logic: what each row shows for the current Termux/relay state. */
object AgentSetup {
    /** Safe to run twice: only appends the line when it isn't there yet. */
    const val ALLOW_EXTERNAL_APPS_COMMAND =
        "mkdir -p ~/.termux && touch ~/.termux/termux.properties && " +
            "(grep -q '^allow-external-apps *= *true' ~/.termux/termux.properties || " +
            "echo 'allow-external-apps=true' >> ~/.termux/termux.properties) && termux-reload-settings"

    /** What Settings shows after "Reset agent connection". */
    fun resetMessage(result: RelayResetResult): String = when {
        !result.rotated ->
            "Couldn't stop the running relay, so the connection was kept as is. Try again, or stop it in Termux."
        result.staleRelay ->
            "An old relay is still running with an unknown token. Stop it in Termux (exit the session), then tap Start relay."
        else -> "Agent connection reset. " + when (result.health) {
            RelayHealth.READY -> "Relay ready."
            RelayHealth.STARTING -> "Relay starting…"
            RelayHealth.NOT_INSTALLED -> "Termux is not installed."
            RelayHealth.EXTERNAL_APPS_OFF -> "Termux doesn't allow external apps yet."
            RelayHealth.NO_PERMISSION -> "Relay not started: no permission to run Termux commands."
            RelayHealth.BAD_TOKEN -> "The relay refused the new token."
            RelayHealth.DOWN -> "Relay not reachable yet; tap Start relay."
        }
    }

    fun rows(
        termuxInstalled: Boolean,
        runCommandGranted: Boolean,
        health: RelayHealth,
        /** From the relay handshake; null when the agent didn't report it. */
        signedIn: Boolean?,
    ): List<SetupRow> {
        val hasTermux = termuxInstalled && health != RelayHealth.NOT_INSTALLED
        val ready = health == RelayHealth.READY
        val termux = SetupRow(
            SetupItem.TERMUX,
            if (hasTermux) SetupState.OK else SetupState.NOT_OK,
            if (hasTermux) null else SetupFix.GetTermux,
        )
        val externalState = when {
            health == RelayHealth.EXTERNAL_APPS_OFF -> SetupState.NOT_OK
            ready -> SetupState.OK
            else -> SetupState.UNKNOWN
        }
        val external = SetupRow(
            SetupItem.EXTERNAL_APPS,
            externalState,
            if (externalState == SetupState.OK) null else SetupFix.CopyCommand(ALLOW_EXTERNAL_APPS_COMMAND),
        )
        val permitted = runCommandGranted && health != RelayHealth.NO_PERMISSION
        val runCommand = SetupRow(
            SetupItem.RUN_COMMAND,
            if (permitted) SetupState.OK else SetupState.NOT_OK,
            if (permitted) null else SetupFix.RequestRunCommand,
        )
        val relay = SetupRow(
            SetupItem.RELAY,
            when (health) {
                RelayHealth.READY -> SetupState.OK
                RelayHealth.STARTING -> SetupState.UNKNOWN
                else -> SetupState.NOT_OK
            },
            if (ready) null else SetupFix.StartRelay,
        )
        val signIn = SetupRow(
            SetupItem.AGY_SIGNED_IN,
            when (signedIn) {
                true -> SetupState.OK
                false -> SetupState.NOT_OK
                null -> SetupState.UNKNOWN
            },
            if (signedIn == true) null else SetupFix.OpenTermux,
        )
        return listOf(termux, external, runCommand, relay, signIn)
    }
}
