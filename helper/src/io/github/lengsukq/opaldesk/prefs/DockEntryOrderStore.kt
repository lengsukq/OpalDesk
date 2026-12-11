package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import io.github.lengsukq.opaldesk.compositor.DockEntryOrderPolicy

/**
 * Remembers the Dock's stable icon sequence across a helper restart, the equivalent of macdesk's
 * persisted `Taskbar.orderKeys` (`Taskbar.java:57-60`).
 *
 * The live daemon scene stays the single source of truth for *which* apps are on the bar; this key
 * only records *where* the entries that were already on the bar sat, so restarting the console
 * cannot rebuild the bar from z-order. Stale keys are pruned by [DockEntryOrderPolicy.mergeSequence]
 * on the first scene, and unpinned / closed apps simply drop out.
 */
object DockEntryOrderStore {

    private const val NAME = "opaldesk_dock_entry_order"
    private const val KEY_SEQUENCE = "dock_entry_sequence_v1"

    private fun prefs(ctx: Context) =
        (ctx.applicationContext ?: ctx).getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun load(ctx: Context?): List<String> {
        val app = ctx ?: return emptyList()
        return DockEntryOrderPolicy.decode(prefs(app).getString(KEY_SEQUENCE, null))
    }

    /**
     * Scene JSON arrives on every daemon frame, so an unchanged sequence must not touch storage.
     * Returns true only when something was actually written.
     */
    fun save(ctx: Context?, sequence: List<String>): Boolean {
        val app = ctx ?: return false
        val encoded = DockEntryOrderPolicy.encode(sequence)
        if ((prefs(app).getString(KEY_SEQUENCE, null) ?: "") == encoded) return false
        prefs(app).edit().putString(KEY_SEQUENCE, encoded).apply()
        return true
    }
}
