package io.github.lengsukq.opaldesk.compositor

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.*
import io.github.lengsukq.opaldesk.widgets.DesktopGridShortcutItem
import io.github.lengsukq.opaldesk.widgets.DesktopPlacementStore
import kotlinx.coroutines.delay

internal data class DockDesktopDropPlan(val addShortcut: Boolean, val removePin: Boolean)

internal object DockDesktopDropPolicy {
    fun plan(position: Offset, start: Offset, desktop: Rect?, dock: Rect?, minimumDistance: Float,
             installed: Boolean, alreadyOnDesktop: Boolean, pinned: Boolean, trash: Rect? = null): DockDesktopDropPlan? {
        if (!installed || (position - start).getDistance() < minimumDistance ||
            SpotlightDropPolicy.target(position, desktop, dock, trash) != SpotlightDropTarget.DESKTOP) return null
        return DockDesktopDropPlan(!alreadyOnDesktop, pinned)
    }
}

internal enum class DockTrashAction { UNPIN_FROM_DOCK, CLOSE_RUNNING_WINDOWS, NONE }

internal object DockTrashDropPolicy {
    fun action(
        target: SpotlightDropTarget,
        distance: Float,
        minimumDistance: Float,
        pinned: Boolean,
        hasRunningWindows: Boolean,
    ): DockTrashAction = when {
        target != SpotlightDropTarget.TRASH || distance < minimumDistance -> DockTrashAction.NONE
        pinned -> DockTrashAction.UNPIN_FROM_DOCK
        hasRunningWindows -> DockTrashAction.CLOSE_RUNNING_WINDOWS
        else -> DockTrashAction.NONE
    }
}

internal enum class DesktopTrashAction { REMOVE_APP_SHORTCUT, HIDE_GUIDE_ICON, HIDE_DEX_SETTINGS_ICON, NONE }

internal object DesktopTrashDropPolicy {
    fun action(
        target: SpotlightDropTarget,
        distance: Float,
        minimumDistance: Float,
        builtin: BuiltinDesktopShortcut?,
        guideVisible: Boolean,
        onDesktop: Boolean,
        dexSettingsVisible: Boolean = true,
    ): DesktopTrashAction = when {
        target != SpotlightDropTarget.TRASH || distance < minimumDistance -> DesktopTrashAction.NONE
        builtin == BuiltinDesktopShortcut.DEX_SETTINGS ->
            if (dexSettingsVisible) DesktopTrashAction.HIDE_DEX_SETTINGS_ICON else DesktopTrashAction.NONE
        builtin == BuiltinDesktopShortcut.GUIDE ->
            if (guideVisible) DesktopTrashAction.HIDE_GUIDE_ICON else DesktopTrashAction.NONE
        onDesktop -> DesktopTrashAction.REMOVE_APP_SHORTCUT
        else -> DesktopTrashAction.NONE
    }
}

internal enum class DesktopDockDropAction { PIN_AND_REMOVE, REMOVE_DUPLICATE, FULL, CANCEL }

internal object DesktopDockDropPolicy {
    fun builtinPlacementKey(builtin: BuiltinDesktopShortcut, target: SpotlightDropTarget, distance: Float, minimumDistance: Float, desktopEnabled: Boolean): String? =
        builtin.placementKey.takeIf { desktopEnabled && target == SpotlightDropTarget.DESKTOP && distance >= minimumDistance }

    fun action(target: SpotlightDropTarget, distance: Float, minimumDistance: Float, onDesktop: Boolean, pinned: Boolean, pinCount: Int, limit: Int): DesktopDockDropAction = when {
        !onDesktop || distance < minimumDistance || target != SpotlightDropTarget.DOCK -> DesktopDockDropAction.CANCEL
        pinned -> DesktopDockDropAction.REMOVE_DUPLICATE
        pinCount >= limit -> DesktopDockDropAction.FULL
        else -> DesktopDockDropAction.PIN_AND_REMOVE
    }
}

/** Dock and desktop gestures share lift/landing feedback; transfers move or remove shortcuts, never apps. */
@Composable
internal fun DockShortcutDragHost(
    ui: WorkspaceUiState,
    density: Float,
    enabled: Boolean,
    desktopEnabled: Boolean = enabled,
    canvasW: Int = 0,
    canvasH: Int = 0,
    dockPosition: DockPosition = DockPosition.BOTTOM,
    topBarDp: Float = io.github.lengsukq.opaldesk.protocol.CompositorGeometry.TOP_BAR_DP,
    windows: List<CompositorWindow> = emptyList(),
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val drag = remember { SpotlightDragController() }
    val desktopDrag = remember { SpotlightDragController() }
    var desktopLanding by remember { mutableStateOf<SpotlightDragItem?>(null) }
    var desktopLandingCenter by remember { mutableStateOf<Offset?>(null) }
    var desktopLandingTarget by remember { mutableStateOf(SpotlightDropTarget.NONE) }
    var landing by remember { mutableStateOf<SpotlightDragItem?>(null) }
    var landingCenter by remember { mutableStateOf<Offset?>(null) }
    var landingTarget by remember { mutableStateOf(SpotlightDropTarget.NONE) }
    val isZh = ctx.resources.configuration.locales[0].language == "zh"
    val grid = ui.desktopDropGrid
    val latestWindows by rememberUpdatedState(windows)
    val latestDockPosition by rememberUpdatedState(dockPosition)
    val latestTopBarDp by rememberUpdatedState(topBarDp)
    val latestCanvasW by rememberUpdatedState(canvasW)
    val latestCanvasH by rememberUpdatedState(canvasH)
    val dockPinnedPkgs by AppPrefs.dockPinnedFlow.collectAsState()
    fun resolveTrashBounds(dockBounds: Rect?): Rect? =
        if (latestCanvasW > 0 && latestCanvasH > 0) {
            SpotlightDropPolicy.trashBounds(
                canvasW = latestCanvasW.toFloat(),
                canvasH = latestCanvasH.toFloat(),
                density = density,
                dockPosition = latestDockPosition,
                dockBounds = dockBounds,
                topBarDp = latestTopBarDp,
            )
        } else {
            null
        }
    val trashBounds = resolveTrashBounds(drag.sourceBounds.takeIf { enabled })

    fun foregroundStageTarget(position: Offset): Int? {
        val groups = ui.stage.groups ?: return null
        if (!ui.stageRequested || ui.stage.busy) return null
        return groups.activeId.takeIf {
            latestWindows.any { win ->
                win.windowId in groups.active.windows && !win.isMinimized &&
                    Rect(win.frame.left.toFloat(), win.frame.top.toFloat(), win.frame.right.toFloat(), win.frame.bottom.toFloat()).contains(position)
            }
        }
    }

    val stageDragPosition = drag.item?.position
    LaunchedEffect(stageDragPosition, ui.stage.groups, enabled) {
        val groups = ui.stage.groups
        if (stageDragPosition != null && enabled && groups != null && !ui.stage.busy) {
            val edge = 22f * density
            if (stageDragPosition.x <= edge) ui.stage.railRevealed = true
            ui.stage.hoverId = ui.stage.dropTargets.entries.firstOrNull { (id, bounds) ->
                groups.groups.any { it.id == id } && bounds.contains(stageDragPosition)
            }?.key
        } else if (ui.stage.hoverId != null && drag.item == null) {
            ui.stage.hoverId = null
        }
    }

    SideEffect {
        drag.onDrop = { item ->
            val latestGrid = ui.desktopDropGrid
            val latestTrash = resolveTrashBounds(drag.sourceBounds.takeIf { enabled })
            val minDist = 12f * density
            val distance = (item.position - item.start).getDistance()
            val stageTarget = if (enabled && distance >= minDist && !ui.stage.busy && ui.stage.groups != null) {
                ui.stage.dropTargets.entries.firstOrNull { (id, bounds) ->
                    ui.stage.groups?.groups?.any { it.id == id } == true && bounds.contains(item.position)
                }
            } else null
            val frontTarget = if (enabled && distance >= minDist && latestTrash?.contains(item.position) != true && drag.sourceBounds?.contains(item.position) != true) foregroundStageTarget(item.position) else null
            val targetGroup = stageTarget?.key ?: frontTarget
            if (targetGroup != null) {
                ui.stage.appDropRequest = item.appKey to targetGroup
                landingTarget = SpotlightDropTarget.DESKTOP
                landingCenter = stageTarget?.value?.center ?: item.position
                drag.settling = true
                landing = item
            } else {
            val pinned = item.appKey in AppPrefs.getDockPinnedPackages(ctx)
            val matchingWindows = latestWindows.filter { it.appKey == item.appKey }
            val rawTarget = SpotlightDropPolicy.target(item.position, latestGrid?.bounds, drag.sourceBounds, latestTrash)
            val trashAction = if (enabled) {
                DockTrashDropPolicy.action(rawTarget, distance, minDist, pinned, matchingWindows.isNotEmpty())
            } else {
                DockTrashAction.NONE
            }
            when (trashAction) {
                DockTrashAction.UNPIN_FROM_DOCK -> {
                    landingTarget = SpotlightDropTarget.TRASH
                    landingCenter = latestTrash?.center ?: item.position
                    drag.settling = true
                    landing = item
                    if (AppPrefs.removeDockPin(ctx, item.appKey)) {
                        Toast.makeText(ctx, ctx.getString(R.string.workspace_dock_unpinned), Toast.LENGTH_SHORT).show()
                    }
                }
                DockTrashAction.CLOSE_RUNNING_WINDOWS -> {
                    landingTarget = SpotlightDropTarget.TRASH
                    landingCenter = latestTrash?.center ?: item.position
                    drag.settling = true
                    landing = item
                    matchingWindows.forEach { win ->
                        BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.CLOSE)
                    }
                    Toast.makeText(ctx, ctx.getString(R.string.workspace_window_closed_toast, item.title), Toast.LENGTH_SHORT).show()
                }
                DockTrashAction.NONE -> {
                    val plan = if (enabled) DockDesktopDropPolicy.plan(
                        item.position, item.start, latestGrid?.bounds, drag.sourceBounds, minDist,
                        ui.allApps.any { it.appKey == item.appKey },
                        item.appKey in AppPrefs.getDesktopShortcuts(ctx),
                        pinned,
                        trash = latestTrash,
                    ) else null
                    landingTarget = if (plan != null) SpotlightDropTarget.DESKTOP else SpotlightDropTarget.NONE
                    landingCenter = if (plan == null) item.start else if (plan.addShortcut) latestGrid?.cellCenter(item.position) else item.position
                    drag.settling = true
                    landing = item
                    // Commit only after a valid release. Existing desktop shortcuts keep their positions.
                    if (plan != null && latestGrid != null) {
                        if (plan.addShortcut) {
                            val (col, row) = latestGrid.cellAt(item.position)
                            DesktopPlacementStore.place(ctx, latestGrid.slot, latestGrid.cols, DesktopGridShortcutItem.appPlacementKey(item.appKey), col, row)
                            AppPrefs.toggleDesktopShortcut(ctx, item.appKey)
                        }
                        if (plan.removePin) AppPrefs.removeDockPin(ctx, item.appKey)
                    }
                }
            }
            }
        }
    }
    SideEffect {
        desktopDrag.onDrop = { item ->
            val latestGrid = ui.desktopDropGrid
            val dock = drag.sourceBounds.takeIf { enabled }
            val canTrash = desktopEnabled
            val latestTrash = if (canTrash) resolveTrashBounds(dock) else null
            val target = SpotlightDropPolicy.target(item.position, latestGrid?.bounds, dock, latestTrash)
            val distance = (item.position - item.start).getDistance()
            val minDist = 12f * density
            val builtin = item.builtin
            val guideVisible = AppPrefs.isDesktopGuideIconVisible(ctx)
            val dexSettingsVisible = AppPrefs.isDesktopDexSettingsIconVisible(ctx)
            val exists = item.appKey in AppPrefs.getDesktopShortcuts(ctx)
            val trashAction = if (canTrash) {
                DesktopTrashDropPolicy.action(target, distance, minDist, builtin, guideVisible, exists, dexSettingsVisible)
            } else {
                DesktopTrashAction.NONE
            }
            if (trashAction != DesktopTrashAction.NONE) {
                when (trashAction) {
                    DesktopTrashAction.HIDE_GUIDE_ICON -> {
                        AppPrefs.setDesktopGuideIconVisible(ctx, false)
                        latestGrid?.let { DesktopPlacementStore.remove(ctx, it.slot, BuiltinDesktopShortcut.GUIDE.placementKey) }
                        Toast.makeText(ctx, ctx.getString(R.string.workspace_guide_hidden_toast), Toast.LENGTH_SHORT).show()
                    }
                    DesktopTrashAction.HIDE_DEX_SETTINGS_ICON -> {
                        AppPrefs.setDesktopDexSettingsIconVisible(ctx, false)
                        latestGrid?.let { DesktopPlacementStore.remove(ctx, it.slot, BuiltinDesktopShortcut.DEX_SETTINGS.placementKey) }
                        Toast.makeText(ctx, ctx.getString(R.string.workspace_dex_settings_hidden_toast), Toast.LENGTH_SHORT).show()
                    }
                    DesktopTrashAction.REMOVE_APP_SHORTCUT -> {
                        if (AppPrefs.removeDesktopShortcut(ctx, item.appKey)) {
                            latestGrid?.let { DesktopPlacementStore.remove(ctx, it.slot, DesktopGridShortcutItem.appPlacementKey(item.appKey)) }
                            Toast.makeText(ctx, ctx.getString(R.string.workspace_desktop_unpinned), Toast.LENGTH_SHORT).show()
                        }
                    }
                    DesktopTrashAction.NONE -> Unit
                }
                desktopLandingTarget = SpotlightDropTarget.TRASH
                desktopLandingCenter = latestTrash?.center ?: item.position
                desktopDrag.settlingBuiltin = builtin != null
                desktopDrag.settling = true
                desktopLanding = item
            } else if (builtin != null) {
                val key = DesktopDockDropPolicy.builtinPlacementKey(builtin, target, distance, minDist, desktopEnabled &&
                    (builtin != BuiltinDesktopShortcut.GUIDE || guideVisible) &&
                    (builtin != BuiltinDesktopShortcut.DEX_SETTINGS || dexSettingsVisible))
                desktopLandingTarget = SpotlightDropTarget.NONE
                desktopLandingCenter = item.start
                if (key != null && latestGrid != null) {
                    val (c, r) = latestGrid.cellAt(item.position)
                    DesktopPlacementStore.place(ctx, latestGrid.slot, latestGrid.cols, key, c, r)
                    desktopLandingTarget = SpotlightDropTarget.DESKTOP
                    desktopLandingCenter = latestGrid.cellCenter(item.position)
                }
                desktopDrag.settlingBuiltin = true
                desktopDrag.settling = true
                desktopLanding = item
            } else {
                val pins = AppPrefs.getDockPinnedPackages(ctx)
                val action = DesktopDockDropPolicy.action(target, distance, minDist, enabled && exists, item.appKey in pins, pins.size, Int.MAX_VALUE)
                val moved = when (action) {
                    DesktopDockDropAction.PIN_AND_REMOVE -> AppPrefs.toggleDockPin(ctx, item.appKey) == AppPrefs.DockPinResult.ADDED
                    DesktopDockDropAction.REMOVE_DUPLICATE -> true
                    DesktopDockDropAction.FULL -> false
                    DesktopDockDropAction.CANCEL -> false
                }
                desktopLandingTarget = SpotlightDropTarget.NONE
                desktopLandingCenter = item.start
                if (moved) {
                    // Never delete the desktop shortcut before confirming the Dock pin exists.
                    AppPrefs.removeDesktopShortcut(ctx, item.appKey)
                    latestGrid?.let { DesktopPlacementStore.remove(ctx, it.slot, DesktopGridShortcutItem.appPlacementKey(item.appKey)) }
                    desktopLandingTarget = SpotlightDropTarget.DOCK
                    desktopLandingCenter = item.position
                } else if (desktopEnabled && exists && distance >= minDist && target == SpotlightDropTarget.DESKTOP && latestGrid != null) {
                    val (c, r) = latestGrid.cellAt(item.position)
                    DesktopPlacementStore.place(ctx, latestGrid.slot, latestGrid.cols, DesktopGridShortcutItem.appPlacementKey(item.appKey), c, r)
                    desktopLandingTarget = SpotlightDropTarget.DESKTOP
                    desktopLandingCenter = latestGrid.cellCenter(item.position)
                }
                desktopDrag.settlingBuiltin = false
                desktopDrag.settling = true
                desktopLanding = item
            }
        }
    }
    LaunchedEffect(desktopLanding) {
        if (desktopLanding != null) { delay(190L); desktopLanding = null; desktopDrag.settling = false; desktopDrag.settlingBuiltin = false }
    }
    LaunchedEffect(landing) {
        if (landing != null) {
            delay(190L)
            landing = null
            landingTarget = SpotlightDropTarget.NONE
            drag.settling = false
        }
    }
    LaunchedEffect(enabled) {
        if (!enabled) { drag.cancel(); landing = null; landingTarget = SpotlightDropTarget.NONE; drag.settling = false; drag.sourceBounds = null }
    }
    LaunchedEffect(desktopEnabled) {
        if (!desktopEnabled) { desktopDrag.cancel(); desktopLanding = null; desktopDrag.settling = false; desktopDrag.settlingBuiltin = false }
    }

    CompositionLocalProvider(LocalDockShortcutDrag provides if (enabled) drag else null,
        LocalDesktopShortcutDrag provides if (desktopEnabled) desktopDrag else null) { content() }
    (desktopLanding ?: desktopDrag.item)?.let { item ->
        val dockBounds = drag.sourceBounds.takeIf { enabled }
        val itemTrash = trashBounds.takeIf {
            desktopLanding == null || desktopLandingTarget == SpotlightDropTarget.TRASH
        }
        val target = if (desktopLanding != null) {
            desktopLandingTarget
        } else {
            SpotlightDropPolicy.target(item.position, grid?.bounds, dockBounds, itemTrash)
        }
        val effectiveTarget = if (item.builtin != null && target == SpotlightDropTarget.DOCK) SpotlightDropTarget.NONE else target
        SpotlightDropFeedback(
            item = item,
            dock = dockBounds.takeIf { item.builtin == null },
            grid = grid,
            target = effectiveTarget,
            isZh = isZh,
            settling = desktopLanding != null,
            settleCenter = desktopLandingCenter.takeIf { desktopLanding != null },
            trash = itemTrash,
            trashLabel = ctx.getString(R.string.workspace_desktop_drag_remove),
        )
    }
    (landing ?: drag.item)?.let { item ->
        val isPinned = item.appKey in dockPinnedPkgs
        val isRunning = windows.any { it.appKey == item.appKey }
        val itemTrash = trashBounds.takeIf {
            (isPinned || isRunning) && (landing == null || landingTarget == SpotlightDropTarget.TRASH)
        }
        val target = if (landing != null) {
            landingTarget
        } else {
            SpotlightDropPolicy.target(item.position, grid?.bounds, drag.sourceBounds, itemTrash)
        }
        val dockTrashLabel = ctx.getString(
            if (isPinned) R.string.workspace_dock_drag_unpin else R.string.workspace_dock_drag_close_window,
        )
        SpotlightDropFeedback(
            item = item,
            dock = null,
            grid = grid,
            target = target,
            isZh = isZh,
            settling = landing != null,
            settleCenter = landingCenter.takeIf { landing != null },
            showGridTarget = landing == null || (landingTarget == SpotlightDropTarget.DESKTOP && landingCenter != item.position),
            trash = itemTrash,
            trashLabel = dockTrashLabel,
        )
    }
}
