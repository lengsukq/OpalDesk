package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.BridgeService
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DockCustomizationStore
import io.github.lengsukq.opaldesk.prefs.WallpaperStorage
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.settings.DexSettingsCategory

/**
 * State-wired host for the 4-Tab Workstation Control Center Popover (`Quick` | `Windows` | `Display` | `Desktop`),
 * split out from [WorkspaceOverlayHost] to maintain clean separation and strict <= 800-line file budgets.
 */
@Composable
internal fun WorkspaceControlCenterHost(
    ui: WorkspaceUiState,
    trayInfo: SystemTrayInfo,
    canvasW: Int,
    canvasH: Int,
    maxHeight: Dp,
    densityVal: Float,
    effectiveDockInsetDp: Float,
    effectiveTopWorkInsetDp: Float,
    verticalReserveDp: Float,
    displaySummary: String,
    actualRefreshHz: Int,
    maxSupportedRefreshHz: Int,
    isExternalMonitor: Boolean,
    canControlPhoneTrackpad: Boolean,
    onPickCustomWallpaper: () -> Unit,
    onOpenConsole: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    val extDisplay by BridgeService.externalDisplayFlow.collectAsState()
    val phoneTrackpadVisible by ExternalTrackpadBridge.phoneTrackpadVisibleFlow.collectAsState()

    val topBarVisible by AppPrefs.topBarVisibleFlow.collectAsState()
    val dockVisible by AppPrefs.dockVisibleFlow.collectAsState()
    val dockCustom by remember(ctx) { DockCustomizationStore.observe(ctx) }.collectAsState()
    val themeMode by AppPrefs.themeModeFlow.collectAsState()
    val wallpaperPreset by AppPrefs.wallpaperPresetFlow.collectAsState()
    val externalUiScale by AppPrefs.externalUiScaleFlow.collectAsState()
    val mouseTargetMode by AppPrefs.mouseTargetFlow.collectAsState()
    val autoBlackoutOnCast by AppPrefs.autoBlackoutOnCastFlow.collectAsState()
    val autoShowPhoneTrackpad by AppPrefs.autoShowPhoneTrackpadFlow.collectAsState()
    val dexImeDisplayMode by AppPrefs.dexImeDisplayModeFlow.collectAsState()
    val dexLockedImeId by AppPrefs.dexLockedImeIdFlow.collectAsState()
    val muteHostImeOnCast by AppPrefs.muteHostImeOnCastFlow.collectAsState()
    val hardKbdSoftImeMode by AppPrefs.hardKbdSoftImeModeFlow.collectAsState()
    val autoBridgeImeOnCast by AppPrefs.autoBridgeImeOnCastFlow.collectAsState()

    val resolutionEditable = isExternalMonitor || extDisplay != null || remote.connected
    val ccMaxH = (maxHeight - verticalReserveDp.dp).coerceAtLeast(240.dp)

    MacControlCenterPopover(
        tray = trayInfo,
        totalWindows = scene.windows.size,
        focusedWindowId = scene.focusedWindow?.windowId ?: -1,
        canvasW = canvasW,
        canvasH = canvasH,
        displaySummary = displaySummary,
        inputBackendLabel = status.injectBackendLabel,
        targetFps = status.targetFps,
        actualRefreshHz = actualRefreshHz,
        maxSupportedRefreshHz = maxSupportedRefreshHz,
        windowSupersampleMode = status.windowSupersampleMode,
        isRemoteCast = remote.connected,
        externalUiScale = externalUiScale,
        themeMode = themeMode,
        wallpaperPreset = wallpaperPreset,
        mouseTargetMode = mouseTargetMode,
        isExternalMonitor = isExternalMonitor,
        hostScreenOff = status.hostScreenOff,
        autoBlackoutOnCast = autoBlackoutOnCast,
        rootEnhanced = status.rootEnhanced,
        showHostScreenToggle = isExternalMonitor || remote.connected || status.hostScreenOff,
        showRemoteMediaSection = remote.connected,
        showPhoneTrackpadSection = canControlPhoneTrackpad,
        phoneTrackpadVisible = phoneTrackpadVisible,
        showAutoTrackpadSwitch = isExternalMonitor || remote.connected,
        autoShowPhoneTrackpad = autoShowPhoneTrackpad,
        topBarVisible = topBarVisible,
        dockVisible = dockVisible,
        dockCustom = dockCustom,
        isWidgetEditMode = ui.isWidgetEditMode,
        dexImeDisplayMode = dexImeDisplayMode,
        maxHeight = ccMaxH,
        initialTab = ui.controlCenterInitialTab,
        onToggleTopBarVisible = { enabled ->
            TopMenuBarPolicy.toggleTopBarVisible(ctx, enabled)
        },
        onToggleDockVisible = { enabled ->
            AppPrefs.setDockVisible(ctx, enabled)
        },
        onSelectDockPosition = { pos ->
            if (!DockCustomizationStore.setPositionIfAllowed(ctx, pos, topBarVisible)) {
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.topbar_blocks_top_dock_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
        onToggleDockOrbMode = { enabled ->
            DockCustomizationStore.update(ctx) { it.copy(orbMode = enabled) }
        },
        onToggleDockAutoHide = { enabled ->
            DockCustomizationStore.update(ctx) { it.copy(autoHide = enabled) }
        },
        onSelectDockSizePreset = { preset ->
            DockCustomizationStore.update(ctx) { it.copy(sizePreset = preset) }
            AppPrefs.setDockScale(ctx, dockCustom.copy(sizePreset = preset).toDockScale())
        },
        onSelectDockGlassStyle = { style ->
            DockCustomizationStore.update(ctx) { it.copy(glassStyle = style) }
            AppPrefs.setDockOpacity(ctx, dockCustom.copy(glassStyle = style).toDockOpacity())
        },
        onResetDockStyle = {
            DockCustomizationStore.reset(ctx)
            AppPrefs.resetDockAppearance(ctx)
            AppPrefs.setDockVisible(ctx, true)
        },
        onOpenSystemSettings = { action ->
            ui.showControlCenter = false
            launchSystemSettingsInDex(ctx, scope, status.connected, action)
        },
        onTogglePhoneTrackpad = {
            ui.showControlCenter = false
            togglePhoneTrackpadAction(ctx, phoneTrackpadVisible, onOpenConsole)
        },
        onToggleAutoPhoneTrackpad = { enabled ->
            AppPrefs.setAutoShowPhoneTrackpadEnabled(ctx, enabled)
        },
        onSelectTargetFps = { fps ->
            BridgeClient.updateDisplayPrefsAsync(fps, status.windowDpiScalePct, status.windowSupersampleMode)
        },
        onSelectWindowSupersample = { mode ->
            BridgeClient.updateDisplayPrefsAsync(status.targetFps, status.windowDpiScalePct, mode)
        },
        onSelectUiScale = { scale ->
            AppPrefs.setExternalUiScale(ctx, scale)
        },
        onToggleHostScreenPower = { screenOn ->
            toggleHostScreenPowerAction(ctx, screenOn)
        },
        onToggleAutoBlackout = { enabled ->
            AppPrefs.setAutoBlackoutOnCast(ctx, enabled)
        },
        onSelectThemeMode = { mode ->
            AppPrefs.setThemeMode(ctx, mode)
        },
        onSelectWallpaper = { preset ->
            WallpaperStorage.clearCustomWallpaper(ctx)
            AppPrefs.setWallpaperPreset(ctx, preset)
        },
        onPickCustomWallpaper = {
            ui.showControlCenter = false
            onPickCustomWallpaper()
        },
        onSelectMouseTarget = { target ->
            AppPrefs.setMouseTarget(ctx, target)
            val extId = extDisplay?.displayId ?: -1
            if (extId > 0) {
                BridgeClient.setMouseTargetAsync(target, extId)
            }
        },
        onOpenDpiSettings = {
            ui.dismissAllPopovers()
            ui.showDpiPopover = true
        },
        onOpenResolutionSettings = if (resolutionEditable) {
            {
                ui.dismissAllPopovers()
                ui.showResolutionModal = true
            }
        } else {
            null
        },
        onToggleExternalImeSync = { localMode ->
            val nextMode = if (localMode) {
                BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL
            } else {
                BridgeProtocol.DexImeDisplayMode.AUTO
            }
            BridgeClient.setDexImeConfigAsync(
                ctx = ctx,
                displayMode = nextMode,
                lockedImeId = dexLockedImeId,
                muteHostOnCast = muteHostImeOnCast,
                showWithHardKbd = hardKbdSoftImeMode,
                autoBridgeImeOnCast = autoBridgeImeOnCast,
            )
        },
        onOpenImeSettings = {
            ui.dismissAllPopovers()
            ui.showImePopover = true
        },
        onOpenKeyboardShortcuts = {
            ui.dismissAllPopovers()
            ui.showShortcutsPopover = true
        },
        onOpenExpose = {
            ui.openExposeOverview(openTools = false)
        },
        onApplyTilingLayout = { layout ->
            ui.showControlCenter = false
            applyWindowTilingLayout(
                layout = layout,
                scene = scene,
                canvasW = canvasW,
                canvasH = canvasH,
                density = densityVal,
                dockInsetDp = effectiveDockInsetDp,
                topBarDp = effectiveTopWorkInsetDp,
            )
        },
        onMinimizeAll = {
            ui.showControlCenter = false
            minimizeAllVisibleWindows(scene)
        },
        onCloseAll = {
            ui.showControlCenter = false
            BridgeClient.closeAllWindowsAsync(removeTasks = false)
        },
        onOpenWidgetStore = {
            ui.showControlCenter = false
            ui.showWidgetStore = true
        },
        onToggleWidgetEditMode = {
            ui.showControlCenter = false
            ui.isWidgetEditMode = !ui.isWidgetEditMode
        },
        onOpenFeatureGuide = {
            ui.dismissAllPopovers()
            ui.showFeatureGuide = true
        },
        onOpenDexSettings = { category ->
            ui.openDexSettings(category)
        },
        onDismissPopover = {
            ui.showControlCenter = false
        },
        onOpenConsole = {
            ui.showControlCenter = false
            onOpenConsole()
        },
        onExitDesktop = {
            ui.showControlCenter = false
            ui.showExitSlotModal = true
        },
    )
}

@Composable
internal fun BoxScope.WorkspaceTopBarPopoversHost(
    ui: WorkspaceUiState,
    scene: CompositorScene,
    hasFullscreenWindow: Boolean,
    effectiveTopBarDp: Float,
    effectiveDockInsetDp: Float,
    effectiveTopWorkInsetDp: Float,
    canvasW: Int,
    canvasH: Int,
    densityVal: Float,
    onOpenConsole: () -> Unit,
) {
    val ctx = LocalContext.current
    if (ui.showWorkstationMenu && !hasFullscreenWindow) {
        WorkstationBrandMenuPopover(
            isWidgetEditMode = ui.isWidgetEditMode,
            hasWindows = scene.windows.isNotEmpty(),
            onOpenDexSettings = {
                ui.openDexSettings(DexSettingsCategory.APPEARANCE)
            },
            onOpenWidgetStore = {
                ui.dismissAllPopovers()
                ui.showWidgetStore = true
            },
            onToggleWidgetEditMode = {
                ui.dismissAllPopovers()
                ui.isWidgetEditMode = !ui.isWidgetEditMode
            },
            onOpenWindowTiling = {
                ui.dismissAllPopovers()
                ui.showTilingPopover = true
            },
            onOpenExpose = {
                ui.openExposeOverview(openTools = false)
            },
            onHideTopBar = {
                ui.showWorkstationMenu = false
                TopMenuBarPolicy.toggleTopBarVisible(ctx, false)
            },
            onOpenGuide = {
                ui.dismissAllPopovers()
                ui.showFeatureGuide = true
            },
            onOpenFaq = {
                ui.dismissAllPopovers()
                ui.showFaqModal = true
            },
            onOpenConsole = {
                ui.dismissAllPopovers()
                onOpenConsole()
            },
            onExitDesktop = {
                ui.dismissAllPopovers()
                ui.showExitSlotModal = true
            },
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = (effectiveTopBarDp + 6f).dp, start = 8.dp)
                .zIndex(10_024f),
        )
    }

    if (ui.showTilingPopover && !hasFullscreenWindow) {
        WindowTilingPopover(
            windowCount = scene.windows.size,
            onApplyLayout = { layout ->
                ui.showTilingPopover = false
                applyWindowTilingLayout(
                    layout = layout,
                    scene = scene,
                    canvasW = canvasW,
                    canvasH = canvasH,
                    density = densityVal,
                    dockInsetDp = effectiveDockInsetDp,
                    topBarDp = effectiveTopWorkInsetDp,
                )
            },
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = (effectiveTopBarDp + 6f).dp, start = 12.dp, end = 12.dp)
                .zIndex(10_024f),
        )
    }
}
