package com.prajanova.agent.app.flutter

import android.util.Log
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import uniffi.nova_ffi.AllowListStore

/** One saved ✓✓ always-allow entry. */
data class AllowItem(val key: String, val tool: String, val target: String, val label: String)

/**
 * The saved ✓✓ always-allow list, as NovaHost's `allowList.*` methods, the "always" choice and every turn see it.
 * What may be saved, and when a saved call skips its card, is decided in `nova-policy`; this only stores it.
 */
interface AlwaysAllowStore {
    /** The entry's label when this exact call may be saved with always allow, else null (never for deletes). */
    fun labelFor(call: ToolCall): String?

    /** Saves [call]; returns false when it can't be saved. */
    fun add(call: ToolCall): Boolean

    fun list(): List<AllowItem>

    fun remove(key: String)

    /** The saved keys, for `TurnConfig.allowList` and `Core.decideCall`. */
    fun keys(): List<String>
}

/** Nothing saved, nothing savable (tests, and before the store opens). */
object NoAlwaysAllow : AlwaysAllowStore {
    override fun labelFor(call: ToolCall): String? = null
    override fun add(call: ToolCall): Boolean = false
    override fun list(): List<AllowItem> = emptyList()
    override fun remove(key: String) = Unit
    override fun keys(): List<String> = emptyList()
}

/** The Rust `AllowListStore` (`filesDir/allow_list.db`). Best effort: a store error reads as an empty list. */
class RustAlwaysAllow(private val store: AllowListStore, private val clock: () -> Long = System::currentTimeMillis) : AlwaysAllowStore {
    override fun labelFor(call: ToolCall): String? =
        if (CoreHolder.canAlwaysAllow(call)) CoreHolder.allowEntry(call)?.label else null

    override fun add(call: ToolCall): Boolean = attempt(false) { store.allowListAdd(call.toFfiCall(), clock()) != null }

    override fun list(): List<AllowItem> = attempt(emptyList()) {
        store.allowListList().map { AllowItem(it.key, it.tool, it.target, it.label) }
    }

    override fun remove(key: String) {
        attempt(Unit) { store.allowListRemove(key) }
    }

    override fun keys(): List<String> = attempt(emptyList()) { store.allowListKeys() }

    private fun ToolCall.toFfiCall() = uniffi.nova_ffi.ToolCall(tool, args)

    private inline fun <T> attempt(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: uniffi.nova_ffi.FfiStoreException) {
        if (BuildConfig.DEBUG) Log.w("NovaAllowList", "allow list failed", e)
        fallback
    }
}
