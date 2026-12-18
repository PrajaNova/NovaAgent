package com.prajanova.agent.core

import uniffi.nova_ffi.Core
import uniffi.nova_ffi.Decision
import uniffi.nova_ffi.TapRisk
import uniffi.nova_ffi.TurnContext
import uniffi.nova_ffi.TurnSource

object CoreHolder {
    private val core: Core by lazy { Core() }

    fun decide(
        tool: String,
        tainted: Boolean = false,
        holdsAttachment: Boolean = false,
        source: TurnSource = TurnSource.BRAIN,
    ): Decision = core.decide(tool, TurnContext(tainted = tainted, holdsAttachment = holdsAttachment, source = source))

    fun requiresConfirm(
        tool: String,
        tainted: Boolean = false,
        holdsAttachment: Boolean = false,
        source: TurnSource = TurnSource.BRAIN,
    ): Boolean = decide(tool, tainted, holdsAttachment, source) != Decision.RUN

    fun taintsTurn(tool: String): Boolean = core.taintsTurn(tool)

    fun tapRisk(label: String): TapRisk = core.tapRisk(label)
}
