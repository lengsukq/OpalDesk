package io.github.lengsukq.opaldesk.compositor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.lengsukq.opaldesk.ui.BuiltinDesktopShortcut
import io.github.lengsukq.opaldesk.ui.SpotlightDragController
import io.github.lengsukq.opaldesk.widgets.DesktopGridShortcutItem
import org.junit.Assert.*
import org.junit.Test

class DockDesktopDropPolicyTest {
    private val desktop = Rect(10f,30f,990f,700f)
    private val dock = Rect(250f,680f,750f,750f)
    private val start = Offset(400f,720f)
    private fun plan(position: Offset = Offset(350f,400f), installed: Boolean = true,
                     existing: Boolean = false, pinned: Boolean = true) =
        DockDesktopDropPolicy.plan(position,start,desktop,dock,12f,installed,existing,pinned)

    @Test fun pinnedAppMovesToDesktopAndUnpins() {
        assertEquals(DockDesktopDropPlan(true,true), plan())
    }
    @Test fun duplicateKeepsDesktopAndOnlyRemovesDockPin() {
        assertEquals(DockDesktopDropPlan(false,true), plan(existing = true))
    }
    @Test fun runningOnlyAppCreatesShortcutWithoutUnpinning() {
        assertEquals(DockDesktopDropPlan(true,false), plan(pinned = false))
        assertEquals(DockDesktopDropPlan(false,false), plan(pinned = false, existing = true))
    }
    @Test fun invalidDropDoesNotChangeEitherLocation() {
        assertNull(plan(Offset(400f,719f)))
        assertNull(plan(Offset(400f,690f)))
        assertNull(plan(Offset(0f,400f)))
        assertNull(plan(installed = false))
    }
    @Test fun builtinsOnlyMoveWithinDesktopAndKeepStablePlacementKeys() {
        assertEquals(DesktopGridShortcutItem.BuiltinDexSettings.stableKey,
            DesktopDockDropPolicy.builtinPlacementKey(BuiltinDesktopShortcut.DEX_SETTINGS, SpotlightDropTarget.DESKTOP,100f,12f,true))
        assertEquals(DesktopGridShortcutItem.BuiltinGuide.stableKey,
            DesktopDockDropPolicy.builtinPlacementKey(BuiltinDesktopShortcut.GUIDE, SpotlightDropTarget.DESKTOP,100f,12f,true))
        for (builtin in BuiltinDesktopShortcut.entries) {
            assertNull(DesktopDockDropPolicy.builtinPlacementKey(builtin,SpotlightDropTarget.DOCK,100f,12f,true))
            assertNull(DesktopDockDropPolicy.builtinPlacementKey(builtin,SpotlightDropTarget.NONE,100f,12f,true))
            assertNull(DesktopDockDropPolicy.builtinPlacementKey(builtin,SpotlightDropTarget.DESKTOP,5f,12f,true))
            assertNull(DesktopDockDropPolicy.builtinPlacementKey(builtin,SpotlightDropTarget.DESKTOP,100f,12f,false))
        }
    }
    @Test fun builtinDragDoesNotRevealDockOrLoseItsIdentity() {
        val drag = SpotlightDragController()
        for (builtin in BuiltinDesktopShortcut.entries) {
            drag.start(builtin.placementKey,"Builtin",null,Offset(100f,100f),builtin)
            assertFalse(drag.isTransferActive)
            assertEquals(builtin,drag.item?.builtin)
            drag.move(Offset(200f,200f))
            var released: BuiltinDesktopShortcut? = null
            drag.onDrop = { released = it.builtin }
            drag.end(Offset(250f,250f))
            assertEquals(builtin,released)
        }
        drag.start("example.app","App",null,Offset.Zero)
        assertTrue(drag.isTransferActive)
        drag.cancel()
    }
    @Test fun desktopToDockPinsBeforeRemovingShortcut() {
        assertEquals(DesktopDockDropAction.PIN_AND_REMOVE, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.REMOVE_DUPLICATE, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,true,true,8,8))
        assertEquals(DesktopDockDropAction.FULL, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,true,false,8,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.NONE,100f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.DESKTOP,100f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,5f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,false,false,3,8))
    }

    @Test fun dockTrashActionUnpinsPinnedAndClosesUnpinnedRunning() {
        assertEquals(
            DockTrashAction.UNPIN_FROM_DOCK,
            DockTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, pinned = true, hasRunningWindows = true),
        )
        assertEquals(
            DockTrashAction.UNPIN_FROM_DOCK,
            DockTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, pinned = true, hasRunningWindows = false),
        )
        assertEquals(
            DockTrashAction.CLOSE_RUNNING_WINDOWS,
            DockTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, pinned = false, hasRunningWindows = true),
        )
        assertEquals(
            DockTrashAction.NONE,
            DockTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, pinned = false, hasRunningWindows = false),
        )
        assertEquals(
            DockTrashAction.NONE,
            DockTrashDropPolicy.action(SpotlightDropTarget.TRASH, 5f, 12f, pinned = true, hasRunningWindows = true),
        )
        assertEquals(
            DockTrashAction.NONE,
            DockTrashDropPolicy.action(SpotlightDropTarget.DESKTOP, 100f, 12f, pinned = true, hasRunningWindows = true),
        )
    }

    @Test fun desktopTrashActionRemovesAppsAndBuiltinIcons() {
        assertEquals(
            DesktopTrashAction.REMOVE_APP_SHORTCUT,
            DesktopTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, builtin = null, guideVisible = true, onDesktop = true),
        )
        assertEquals(
            DesktopTrashAction.NONE,
            DesktopTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, builtin = null, guideVisible = true, onDesktop = false),
        )
        assertEquals(
            DesktopTrashAction.HIDE_GUIDE_ICON,
            DesktopTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, builtin = BuiltinDesktopShortcut.GUIDE, guideVisible = true, onDesktop = false),
        )
        assertEquals(
            DesktopTrashAction.NONE,
            DesktopTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, builtin = BuiltinDesktopShortcut.GUIDE, guideVisible = false, onDesktop = false),
        )
        assertEquals(
            DesktopTrashAction.HIDE_DEX_SETTINGS_ICON,
            DesktopTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, builtin = BuiltinDesktopShortcut.DEX_SETTINGS, guideVisible = true, onDesktop = false),
        )
        assertEquals(
            DesktopTrashAction.NONE,
            DesktopTrashDropPolicy.action(SpotlightDropTarget.TRASH, 100f, 12f, builtin = BuiltinDesktopShortcut.DEX_SETTINGS, guideVisible = true, onDesktop = false, dexSettingsVisible = false),
        )
    }

    @Test fun dockToDesktopPlanIgnoresTrashZoneAndFormatsPlacementKey() {
        val trash = Rect(400f, 0f, 600f, 80f)
        assertNull(
            DockDesktopDropPolicy.plan(
                position = Offset(500f, 45f),
                start = start,
                desktop = desktop,
                dock = dock,
                minimumDistance = 12f,
                installed = true,
                alreadyOnDesktop = false,
                pinned = true,
                trash = trash,
            ),
        )
        assertEquals("app_com.example.demo", DesktopGridShortcutItem.appPlacementKey("com.example.demo"))
    }

    @Test fun trashBoundsClearsActiveTopBarWithoutBlockingMenuBar() {
        val d = 2f
        val trashNoTopBar = SpotlightDropPolicy.trashBounds(
            canvasW = 1920f,
            canvasH = 1080f,
            density = d,
            topBarDp = 0f,
        )
        assertEquals(0f, trashNoTopBar.top, 0.01f)

        val trashWithTopBar = SpotlightDropPolicy.trashBounds(
            canvasW = 1920f,
            canvasH = 1080f,
            density = d,
            topBarDp = 28f,
        )
        assertTrue(
            "Trash hitTop (${trashWithTopBar.top}) must clear 28dp Top Bar (${28f * d})",
            trashWithTopBar.top >= 28f * d,
        )
        assertTrue(trashWithTopBar.bottom > trashWithTopBar.top)
    }
}
