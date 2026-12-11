package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Dock bar order must be a stable join order, never a z-order (macdesk `Taskbar.order`).
 *
 * The daemon stamps `zOrder = nextZOrder++` on every focus / raise / resize
 * (`CompositorLayoutManager.java:814`) and serializes the scene in ascending `zOrder`
 * (`CompositorSceneSerializer.java:29`), so [DaemonScene] replays exactly the input the client
 * receives and the assertions are the positions the user would see.
 */
class DockEntryOrderPolicyTest {

    private fun window(
        id: Int,
        pkg: String,
        zOrder: Int,
        minimized: Boolean = false,
        userId: Int = 0,
    ) = CompositorWindow(
        windowId = id,
        pkg = pkg,
        activityClass = "",
        title = pkg,
        state = if (minimized) BridgeProtocol.WinState.MINIMIZED else BridgeProtocol.WinState.LIVE,
        presentation = BridgeProtocol.Presentation.FLOATING,
        frame = WindowRect(0, 0, 800, 600),
        contentWidth = 800,
        contentHeight = 600,
        contentDpi = 240,
        displayId = 10 + id,
        taskId = 100 + id,
        zOrder = zOrder,
        focused = false,
        snapshotVersion = 0L,
        hasSnapshot = false,
        userId = userId,
    )

    /** Mirrors the daemon: one top-focused window per scene, `zOrder` monotonically increasing. */
    private inner class DaemonScene {
        private val sessions = LinkedHashMap<Int, CompositorWindow>()
        private var nextZOrder = 1
        private var focusedId = -1

        fun open(id: Int, pkg: String, userId: Int = 0) {
            sessions[id] = window(id, pkg, 0, userId = userId)
            focus(id)
        }

        fun close(id: Int) {
            sessions.remove(id)
            if (focusedId == id) focusedId = -1
        }

        /** `focusWindowLocked`: the target becomes the only focused one and moves above all. */
        fun focus(id: Int) {
            val target = sessions[id] ?: return
            val top = nextZOrder++
            sessions[id] = target.copy(zOrder = top)
            focusedId = id
        }

        /** `WIN_ACTION_MINIMIZE`: only the state changes, the session stays in the scene. */
        fun minimize(id: Int) {
            sessions[id]?.let { sessions[id] = it.copy(state = BridgeProtocol.WinState.MINIMIZED) }
            if (focusedId == id) focusedId = -1
        }

        fun push(): List<CompositorWindow> = sessions.values
            .sortedBy { it.zOrder }
            .map { it.copy(focused = it.windowId == focusedId) }
    }

    @Test
    fun focusRaiseMinimizeAndRestoreNeverMoveAnIcon() {
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.mail")
            open(3, "com.example.camera")
            open(4, "com.example.music")
        }
        val memo = DockEntryOrderMemo(emptyList())
        val expected = memo.stabilize(daemon.push()).map { it.windowId }
        assertEquals(listOf(1, 2, 3, 4), expected)

        // Clicking, raising, or restoring a window re-stamps its zOrder above every other window.
        // Every one of those scene pushes must reproduce the very same bar, slot for slot.
        val churn: List<(DaemonScene) -> Unit> = listOf(
            { it.focus(4) },
            { it.focus(1) },
            { it.minimize(2) },
            { it.focus(3) },
            { it.focus(2) },
            { d -> d.focus(4); d.focus(1) },
            { d -> d.minimize(3); d.minimize(4) },
        )
        for (step in churn) {
            step(daemon)
            val bar = memo.stabilize(daemon.push())
            assertEquals("icon positions moved on a focus / minimize step", expected, bar.map { it.windowId })
        }
    }

    /**
     * Names the symptom directly: the scene the client receives really does move the raised icon to
     * the end, and this policy is what keeps it in its slot.
     */
    @Test
    fun theIncomingZOrderedSceneIsWhatWouldMoveAnIcon() {
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.mail")
            open(3, "com.example.camera")
        }
        val memo = DockEntryOrderMemo(emptyList())
        memo.stabilize(daemon.push())

        daemon.focus(2)
        val scene = daemon.push()
        assertEquals("the daemon scene is z-ascending, so the raised window arrived last",
            listOf(1, 3, 2), scene.map { it.windowId })
        assertEquals(listOf(1, 2, 3), memo.stabilize(scene).map { it.windowId })
    }

    @Test
    fun everyZOrderPermutationOfTheSameWindowsRendersTheSameBar() {
        val base = listOf(
            window(1, "com.example.notes", 0),
            window(2, "com.example.mail", 0),
            window(3, "com.example.camera", 0),
        )
        val memo = DockEntryOrderMemo(emptyList())
        val first = memo.stabilize(base).map { it.windowId }

        val orders = listOf(
            listOf(9, 4, 1), listOf(1, 4, 9), listOf(4, 9, 1),
            listOf(9, 1, 4), listOf(1, 9, 4), listOf(4, 1, 9),
        )
        for (z in orders) {
            val scene = base.mapIndexed { i, w -> w.copy(zOrder = z[i], focused = z[i] == 9) }
            assertEquals("z-order $z changed the bar", first, memo.stabilize(scene).map { it.windowId })
        }
    }

    @Test
    fun aNewWindowIsAppendedInsteadOfJumpingToTheFront() {
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.mail")
        }
        val memo = DockEntryOrderMemo(emptyList())
        memo.stabilize(daemon.push())

        // A fresh launch is focused, therefore topmost in z - but it joins at the end of the bar.
        daemon.open(3, "com.example.camera")
        assertEquals(listOf(1, 2, 3), memo.stabilize(daemon.push()).map { it.windowId })

        daemon.focus(1)
        assertEquals(listOf(1, 2, 3), memo.stabilize(daemon.push()).map { it.windowId })
    }

    @Test
    fun closingTheMiddleIconLeavesTheRestInPlaceAndAReopenJoinsAtTheEnd() {
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.mail")
            open(3, "com.example.camera")
        }
        val memo = DockEntryOrderMemo(emptyList())
        memo.stabilize(daemon.push())

        daemon.close(2)
        assertEquals(listOf(1, 3), memo.stabilize(daemon.push()).map { it.windowId })

        // Closing a window frees its slot; the app that returns later joins at the end (macdesk does
        // the same: `order.retainAll(live)` drops it, fresh windows are appended).
        daemon.open(4, "com.example.mail")
        assertEquals(listOf(1, 3, 4), memo.stabilize(daemon.push()).map { it.windowId })
    }

    @Test
    fun oneAppWithSeveralWindowsKeepsOneIconInItsFirstSlot() {
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.mail")
            open(3, "com.example.notes")
        }
        val memo = DockEntryOrderMemo(emptyList())
        val bar = memo.stabilize(daemon.push())
        assertEquals(listOf(1, 3, 2), bar.map { it.windowId })

        // Raising the app's newest window must not move the app's icon away from its first slot.
        daemon.focus(3)
        assertEquals(listOf(1, 3, 2), memo.stabilize(daemon.push()).map { it.windowId })

        // Its oldest window closing leaves the app running from the second window, still in place.
        daemon.close(1)
        assertEquals(listOf(3, 2), memo.stabilize(daemon.push()).map { it.windowId })
    }

    @Test
    fun clonedProfilesAreDistinctEntriesThatStayStable() {
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.notes", userId = 10)
        }
        val memo = DockEntryOrderMemo(emptyList())
        val expected = memo.stabilize(daemon.push()).map { it.windowId }
        assertEquals(listOf(1, 2), expected)

        daemon.focus(2)
        daemon.focus(1)
        assertEquals(expected, memo.stabilize(daemon.push()).map { it.windowId })
    }

    @Test
    fun runningWindowZChangesNeverMovePinnedIcons() {
        // The Dock lays the persisted pin list out first (`DesktopTaskbar.kt:178`); a pinned app with
        // no window, plus a pinned app that is running, must both hold their slots.
        val pinned = listOf("com.example.favorite", "com.example.notes")
        val daemon = DaemonScene().apply {
            open(1, "com.example.notes")
            open(2, "com.example.camera")
            open(3, "com.example.music")
        }
        val memo = DockEntryOrderMemo(emptyList())

        val expected = barKeys(pinned, memo.stabilize(daemon.push()))
        for (round in 1..4) {
            daemon.focus(3 - (round % 3))
            daemon.minimize(1)
            daemon.focus(1)
            assertEquals("a z change moved the pinned part of the bar",
                expected, barKeys(pinned, memo.stabilize(daemon.push())))
        }
        assertEquals(
            listOf("com.example.favorite", "com.example.notes", "com.example.camera", "com.example.music"),
            expected,
        )
    }

    /** Mirrors `DexMacTaskbar`'s rule: pinned order first, then the running sequence minus pins. */
    private fun barKeys(pinned: List<String>, dockWindows: List<CompositorWindow>): List<String> {
        val pins = pinned.toSet()
        return pinned + dockWindows.map { it.appKey }.distinct().filterNot { it in pins }
    }

    @Test
    fun persistedSequenceSurvivesADamagedOrBlankStore() {
        val sequence = listOf("com.example.notes", "com.example.mail#u10")
        assertEquals(sequence, DockEntryOrderPolicy.decode(DockEntryOrderPolicy.encode(sequence)))

        assertEquals(emptyList<String>(), DockEntryOrderPolicy.decode(null))
        assertEquals(emptyList<String>(), DockEntryOrderPolicy.decode("  ,, "))
        assertEquals(listOf("a.b"), DockEntryOrderPolicy.decode("a.b,,a.b"))

        // A remembered sequence keeps the positions of the apps that are still open and ignores the
        // apps that were closed while the console was away.
        val remembered = DockEntryOrderPolicy.decode("com.example.mail,com.example.gone,com.example.notes")
        val live = listOf(
            window(7, "com.example.notes", 12),
            window(8, "com.example.mail", 3),
        )
        assertEquals(listOf("com.example.mail", "com.example.notes"),
            DockEntryOrderPolicy.mergeSequence(remembered, live))
        assertEquals(listOf(8, 7), DockEntryOrderPolicy.applySequence(remembered, live).map { it.windowId })
    }
}
