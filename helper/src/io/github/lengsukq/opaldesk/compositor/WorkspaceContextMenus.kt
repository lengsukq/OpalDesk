package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.WallpaperStorage
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.settings.DexSettingsCategory
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSpotlightController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun WorkspaceContextMenusHost(
    ui: WorkspaceUiState,
    spotlightController: OpalSpotlightController,
    canvasW: Int,
    canvasH: Int,
    densityVal: Float,
    effectiveDockInsetDp: Float,
    effectiveTopBarDp: Float = CompositorGeometry.TOP_BAR_DP,
    canControlPhoneTrackpad: Boolean,
    onPickCustomWallpaper: () -> Unit,
    onOpenConsole: () -> Unit,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // Built-in Desktop "使用指南" Icon Right-Click / Long-Press Context Menu
    ui.guideIconMenuPos?.let { pos ->
        val menuW = with(density) { 214.dp.toPx() }.roundToInt()
        val menuH = with(density) { 112.dp.toPx() }.roundToInt()
        val (xPx, yPx) = CompositorGeometry.computeAnchoredMenuPosition(
            anchorX = pos.x.roundToInt(),
            anchorY = pos.y.roundToInt(),
            menuW = menuW,
            menuH = menuH,
            canvasW = canvasW,
            canvasH = canvasH,
            density = densityVal,
            topBarDp = effectiveTopBarDp,
        )
        io.github.lengsukq.opaldesk.ui.GuideIconContextMenu(
            onOpenGuide = { ui.showFeatureGuide = true },
            onHideFromDesktop = {
                AppPrefs.setDesktopGuideIconVisible(ctx, false)
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.workspace_guide_hidden_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            },
            onDismiss = { ui.guideIconMenuPos = null },
            modifier = Modifier
                .offset { IntOffset(xPx, yPx) }
                .zIndex(10_026f),
        )
    }

    // Desktop Wallpaper Right-Click / Long-Press Context Menu (anchored right at cursor)
    ui.wallpaperMenuPos?.let { pos ->
        val wallpaperPreset by AppPrefs.wallpaperPresetFlow.collectAsState()
        val customWallpaperPath by AppPrefs.customWallpaperPathFlow.collectAsState()
        val showDesktopGuideIcon by AppPrefs.showDesktopGuideIconFlow.collectAsState()
        val topBarVisible by AppPrefs.topBarVisibleFlow.collectAsState()
        val phoneTrackpadVisible by ExternalTrackpadBridge.phoneTrackpadVisibleFlow.collectAsState()

        val isCurrentlyDark = OpalPalette.isDark
        val menuW = with(density) { 252.dp.toPx() }.roundToInt()
        val baseMenuDp = ((if (customWallpaperPath.isNotBlank()) 524f else 488f) +
            (if (canControlPhoneTrackpad) 38f else 0f) +
            (if (!showDesktopGuideIcon) 38f else 0f)).coerceAtMost(590f)
        val menuH = with(density) { baseMenuDp.dp.toPx() }.roundToInt()
        val (xPx, yPx) = CompositorGeometry.computeAnchoredMenuPosition(
            anchorX = pos.x.roundToInt(),
            anchorY = pos.y.roundToInt(),
            menuW = menuW,
            menuH = menuH,
            canvasW = canvasW,
            canvasH = canvasH,
            density = densityVal,
            topBarDp = effectiveTopBarDp,
        )
        DesktopWallpaperContextMenu(
            wallpaperPreset = wallpaperPreset,
            hasCustomWallpaper = customWallpaperPath.isNotBlank(),
            showPhoneTrackpadAction = canControlPhoneTrackpad,
            phoneTrackpadVisible = phoneTrackpadVisible,
            showDesktopGuideIcon = showDesktopGuideIcon,
            isWidgetEditMode = ui.isWidgetEditMode,
            topBarVisible = topBarVisible,
            onToggleTopBarVisible = {
                TopMenuBarPolicy.toggleTopBarVisible(ctx, !topBarVisible)
            },
            onOpenWidgetStore = { ui.showWidgetStore = true },
            onOpenDexSettings = {
                ui.openDexSettings(DexSettingsCategory.APPEARANCE)
            },
            onToggleWidgetEditMode = { ui.isWidgetEditMode = !ui.isWidgetEditMode },
            onOpenSpotlight = {
                ui.dismissAllPopovers()
                spotlightController.resetSelection()
                ui.showSpotlight = true
            },
            onOpenControlCenter = {
                ui.dismissAllPopovers()
                ui.controlCenterAnchor = PopoverAnchorSource.DOCK
                ui.controlCenterInitialTab = 0
                ui.showControlCenter = true
            },
            onOpenNotifications = {
                ui.dismissAllPopovers()
                ui.notificationCenterAnchor = PopoverAnchorSource.DOCK
                ui.showNotificationCenter = true
                io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.refreshAccessState(ctx)
                io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.requestSync()
            },
            onTogglePhoneTrackpad = { togglePhoneTrackpadAction(ctx, phoneTrackpadVisible, onOpenConsole) },
            onSelectPreset = { idx ->
                WallpaperStorage.clearCustomWallpaper(ctx)
                AppPrefs.setWallpaperPreset(ctx, idx)
            },
            onPickCustomWallpaper = onPickCustomWallpaper,
            onClearCustomWallpaper = {
                WallpaperStorage.clearCustomWallpaper(ctx)
                Toast.makeText(ctx, ctx.getString(R.string.display_wallpaper_restored_toast), Toast.LENGTH_SHORT).show()
            },
            onOpenTilingMenu = {
                ui.controlCenterAnchor = PopoverAnchorSource.DOCK
                ui.controlCenterInitialTab = 1
                ui.showControlCenter = true
            },
            onOpenDockSettings = {
                ui.openDexSettings(DexSettingsCategory.DOCK)
            },
            onOpenAppDrawer = { ui.showAppDrawer = true },
            onOpenFeatureGuide = { ui.showFeatureGuide = true },
            onRestoreDesktopGuideIcon = {
                AppPrefs.setDesktopGuideIconVisible(ctx, true)
                Toast.makeText(ctx, ctx.getString(R.string.workspace_guide_restored_toast), Toast.LENGTH_SHORT).show()
            },
            onToggleLightDark = {
                val next = if (isCurrentlyDark) AppPrefs.THEME_LIGHT else AppPrefs.THEME_DARK
                AppPrefs.setThemeMode(ctx, next)
            },
            onOpenConsole = onOpenConsole,
            onExitDesktop = {
                ui.dismissAllPopovers()
                ui.showExitSlotModal = true
            },
            onDismiss = { ui.wallpaperMenuPos = null },
            modifier = Modifier
                .offset { IntOffset(xPx, yPx) }
                .zIndex(10_025f),
        )
    }

    // Header menus live above app surfaces, not inside a clipped TextureView/window.
    ui.windowHeaderMenu?.let { request ->
        val menuScene by BridgeClient.sceneFlow.collectAsState()
        val visible = menuScene.visibleWindows.any { it.windowId == request.windowId }
        LaunchedEffect(visible, request.windowId) {
            if (!visible && ui.windowHeaderMenu == request) ui.windowHeaderMenu = null
        }
        if (visible) {
            val width = with(density) { canvasW.toDp() }.minus(20.dp).coerceIn(1.dp, 224.dp)
            val maxHeight = with(density) { canvasH.toDp() }.minus(24.dp).coerceAtLeast(1.dp)
            val height = (request.actions.size * 34 + request.actions.count { it.dividerBefore } * 9 + 12).dp.coerceAtMost(maxHeight)
            val (x, y) = CompositorGeometry.computeAnchoredMenuPosition(
                request.anchor.x.roundToInt(), request.anchor.y.roundToInt(),
                with(density) { width.roundToPx() }, with(density) { height.roundToPx() },
                canvasW, canvasH, densityVal, effectiveTopBarDp,
            )
            Box(
                Modifier.fillMaxSize().zIndex(10_051f)
                    .pointerInput(Unit) { detectTapGestures { ui.windowHeaderMenu = null } },
            )
            WindowHeaderMenu(
                request, width, maxHeight,
                onDismiss = { ui.windowHeaderMenu = null },
                modifier = Modifier.offset { IntOffset(x, y) }.zIndex(10_052f),
            )
        }
    }

    // Unified App Context Menu anchored right at cursor / finger position (auto-flips near edges!)
    ui.contextMenuTarget?.let { (appKey, win, anchorPos) ->
        val aboveSpotlight = ui.showSpotlight
        if (aboveSpotlight) {
            Box(
                Modifier.fillMaxSize().zIndex(10_049f)
                    .pointerInput(Unit) { detectTapGestures { ui.dismissSpotlightLayer() } },
            )
        }
        val desktopPkgs by AppPrefs.desktopShortcutsFlow.collectAsState()
        val dockPinnedPkgs by AppPrefs.dockPinnedFlow.collectAsState()

        val (parsedPkg, parsedUid) = io.github.lengsukq.opaldesk.protocol.AppProfileKey.parse(appKey)
        val appEntry = ui.allApps.firstOrNull { it.appKey == appKey }
        val targetPkg = appEntry?.pkg ?: win?.pkg ?: parsedPkg
        val targetUserId = appEntry?.userId ?: win?.userId ?: parsedUid
        val targetProfileType = appEntry?.profileType?.ifEmpty { win?.profileType.orEmpty() }
            ?: win?.profileType.orEmpty()
        val baseLabel = win?.title ?: appEntry?.label ?: targetPkg
        val profileSuffix = if (targetUserId > 0) {
            " · ${AppCatalogRepository.formatProfileBadge(ctx, targetProfileType, targetUserId)}"
        } else {
            ""
        }
        val menuW = with(density) { 248.dp.toPx() }.roundToInt()
        val menuH = with(density) { (if (win != null) 316.dp else 174.dp).toPx() }.roundToInt()
        val (xPx, yPx) = CompositorGeometry.computeAnchoredMenuPosition(
            anchorX = anchorPos.x.roundToInt(),
            anchorY = anchorPos.y.roundToInt(),
            menuW = menuW,
            menuH = menuH,
            canvasW = canvasW,
            canvasH = canvasH,
            density = densityVal,
            topBarDp = effectiveTopBarDp,
        )
        TaskbarContextMenuPopover(
            pkg = targetPkg,
            label = baseLabel + profileSuffix,
            window = win,
            isOnDesktop = desktopPkgs.contains(appKey),
            isPinnedToDock = dockPinnedPkgs.contains(appKey),
            dockPinnedCount = dockPinnedPkgs.size,
            onFocusOrLaunch = {
                ui.showSpotlight = false
                ui.showAppDrawer = false
                if (win != null) {
                    BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.FOCUS)
                } else {
                    AppPrefs.recordAppLaunch(ctx, appKey)
                    scope.launch(Dispatchers.IO) {
                        BridgeClient.openWindow(
                            targetPkg,
                            appEntry?.activityClass.orEmpty(),
                            BridgeProtocol.Profile.AUTO,
                            userId = targetUserId,
                        )
                    }
                }
            },
            onSnapLeft = {
                if (win != null) {
                    val r = CompositorGeometry.computeSnapPreviewRect(
                        BridgeProtocol.Presentation.SNAP_LEFT, canvasW, canvasH, densityVal, effectiveDockInsetDp, effectiveTopBarDp,
                    )
                    BridgeClient.updateWindowFrameAsync(
                        win.windowId, r.left, r.top, r.right, r.bottom,
                        BridgeProtocol.Presentation.SNAP_LEFT,
                    )
                }
            },
            onSnapRight = {
                if (win != null) {
                    val r = CompositorGeometry.computeSnapPreviewRect(
                        BridgeProtocol.Presentation.SNAP_RIGHT, canvasW, canvasH, densityVal, effectiveDockInsetDp, effectiveTopBarDp,
                    )
                    BridgeClient.updateWindowFrameAsync(
                        win.windowId, r.left, r.top, r.right, r.bottom,
                        BridgeProtocol.Presentation.SNAP_RIGHT,
                    )
                }
            },
            onMaximize = {
                if (win != null) {
                    BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.TOGGLE_MAXIMIZE)
                }
            },
            onEditAppDpi = {
                ui.showSpotlight = false
                ui.editingAppDpiTarget = targetPkg to baseLabel
            },
            onToggleDesktopShortcut = {
                val added = AppPrefs.toggleDesktopShortcut(ctx, appKey)
                Toast.makeText(
                    ctx,
                    ctx.getString(
                        if (added) R.string.workspace_desktop_pinned else R.string.workspace_desktop_unpinned,
                    ),
                    Toast.LENGTH_SHORT,
                ).show()
            },
            onToggleDockPin = {
                when (AppPrefs.toggleDockPin(ctx, appKey)) {
                    AppPrefs.DockPinResult.ADDED ->
                        Toast.makeText(ctx, ctx.getString(R.string.workspace_dock_pinned), Toast.LENGTH_SHORT).show()
                    AppPrefs.DockPinResult.REMOVED ->
                        Toast.makeText(ctx, ctx.getString(R.string.workspace_dock_unpinned), Toast.LENGTH_SHORT).show()
                    AppPrefs.DockPinResult.LIMIT_REACHED ->
                        Toast.makeText(
                            ctx,
                            ctx.getString(R.string.workspace_dock_limit, AppPrefs.MAX_DOCK_PINNED),
                            Toast.LENGTH_SHORT,
                        ).show()
                }
            },
            onCloseWindow = {
                if (win != null) {
                    BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.CLOSE)
                }
            },
            onDismiss = { ui.contextMenuTarget = null },
            modifier = Modifier
                .offset { IntOffset(xPx, yPx) }
                .zIndex(if (aboveSpotlight) 10_050f else 10_026f),
        )
    }
}
