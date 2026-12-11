package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.CompositorWindow

/**
 * Pure Dock icon ordering, ported from macdesk `Taskbar.order` ("任务栏按钮的**稳定顺序**：拖动重排
 * 只改这里，不跟着焦点/创建时间跳", `macdesk/app/java/com/macwin/app/Taskbar.java:53`).
 *
 * Why this exists: the daemon hands the client `windows` sorted by `zOrder`
 * (`CompositorSceneSerializer.java:29`, re-sorted by the parser at `CompositorModels.kt:526`) and
 * `zOrder` is bumped on every focus, raise, resize and maximize
 * (`CompositorLayoutManager.java:814`). Feeding that list straight to the Dock therefore makes an
 * icon jump to the far end each time its window is clicked. The Dock still consumes the same list
 * shape; only its order is re-derived here.
 *
 * Invariants (locked by `DockEntryOrderPolicyTest`):
 *  1. An entry keeps the index it first appeared at. `zOrder`, `focused` and activity time never
 *     take part in the order; they only drive the highlight / running dot inside the tile.
 *  2. A newly appearing app is appended at the end.
 *  3. A closed app leaves a hole: the surviving entries keep their relative positions.
 *  4. Minimize does not remove an entry and restore does not move it (`WindowSession` stays in the
 *     scene with `state = minimized`, so the remembered index is simply reused).
 *  5. Pinned shortcuts are a separate, already-stable input laid out before this sequence
 *     (`DesktopTaskbar.kt:178`), and per-app slots placed in the bar editor win over both
 *     (`BarComponentRegistry.dockAppsForItem`), so a running window's z change cannot move a fixed
 *     or explicitly placed icon.
 */
internal object DockEntryOrderPolicy {

    /** Same comma-separated list convention as the other Dock/App pref keys. */
    private const val SEPARATOR = ","

    /**
     * Folds one scene snapshot into the remembered sequence.
     *
     * [previous] is the sequence used by the last scene; [windows] is the incoming z-ordered scene.
     * Keys that still have a window keep their old index, unknown keys are appended in creation
     * order ([CompositorWindow.windowId] is issued monotonically by the daemon, so it is a stable
     * "first seen" proxy that survives any z permutation), and keys without a window drop out.
     */
    fun mergeSequence(previous: List<String>, windows: List<CompositorWindow>): List<String> {
        val open = HashSet<String>(windows.size)
        windows.forEach { open.add(it.appKey) }
        val kept = previous.distinct().filter { open.contains(it) }
        val known = kept.toHashSet()
        val added = windows
            .sortedBy { it.windowId }
            .map { it.appKey }
            .distinct()
            .filterNot { known.contains(it) }
        return kept + added
    }

    /**
     * Re-orders [windows] into Dock drawing order: one app block per sequence entry, apps in
     * [sequence] order, an app's own windows oldest-first. Every window survives the mapping, so a
     * stale or short sequence can never hide a live window.
     */
    fun applySequence(sequence: List<String>, windows: List<CompositorWindow>): List<CompositorWindow> {
        val grouped = windows.groupBy { it.appKey }
        return mergeSequence(sequence, windows)
            .flatMap { key -> grouped.getValue(key).sortedBy { it.windowId } }
    }

    fun encode(sequence: List<String>): String = sequence.joinToString(SEPARATOR)

    /** Damaged or absent data simply means "no memory yet": the scene rebuilds the order itself. */
    fun decode(raw: String?): List<String> = raw?.split(SEPARATOR)
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        .orEmpty()
}

/**
 * Per-mount memory of [DockEntryOrderPolicy.mergeSequence]: the Dock needs the sequence that the
 * previous scene used, which the stateless scene JSON alone cannot express.
 *
 * Deliberately not a Compose `State` - only [stabilize] reads or writes it, and it is written while
 * `remember(windows)` runs, so updating it must not schedule an extra recomposition.
 */
internal class DockEntryOrderMemo(seed: List<String>) {

    var sequence: List<String> = seed
        private set

    fun stabilize(windows: List<CompositorWindow>): List<CompositorWindow> {
        sequence = DockEntryOrderPolicy.mergeSequence(sequence, windows)
        return DockEntryOrderPolicy.applySequence(sequence, windows)
    }
}
