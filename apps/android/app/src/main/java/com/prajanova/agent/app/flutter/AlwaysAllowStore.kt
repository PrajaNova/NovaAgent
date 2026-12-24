package com.prajanova.agent.app.flutter

import com.prajanova.agent.core.ToolCall

/** One saved ✓✓ always-allow entry. */
data class AllowItem(val key: String, val tool: String, val target: String, val label: String)

/** The saved always-allow list, as NovaHost's `allowList.*` methods and the "always" choice see it. */
interface AlwaysAllowStore {
    /** The entry's label when this exact call may be saved with always allow, else null (never for deletes). */
    fun labelFor(call: ToolCall): String?

    /** Saves [call]; returns false when it can't be saved. */
    fun add(call: ToolCall): Boolean

    fun list(): List<AllowItem>

    fun remove(key: String)
}

/**
 * TODO(nova-policy): replace with the Rust always-allow list (`AllowListStore` + `Core.canAlwaysAllow`). Until then
 * nothing is savable, "always" runs once, and the list is empty.
 */
object NoAlwaysAllow : AlwaysAllowStore {
    override fun labelFor(call: ToolCall): String? = null
    override fun add(call: ToolCall): Boolean = false
    override fun list(): List<AllowItem> = emptyList()
    override fun remove(key: String) = Unit
}
