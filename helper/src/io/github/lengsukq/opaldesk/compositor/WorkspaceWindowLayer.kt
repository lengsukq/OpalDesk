package io.github.lengsukq.opaldesk.compositor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.util.Base64
import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSpotlightController
import io.github.lengsukq.opaldesk.ui.OpalTopPillChip
import io.github.lengsukq.opaldesk.ui.OpalTopPillDivider
import io.github.lengsukq.opaldesk.ui.OpalTopPillIconButton
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import io.github.lengsukq.opaldesk.ui.onTapOrContextAction
import io.github.lengsukq.opaldesk.widgets.DesktopGridShortcutItem
import io.github.lengsukq.opaldesk.widgets.DesktopWidgetCallbacks
import io.github.lengsukq.opaldesk.widgets.DesktopWidgetHostLayer
import io.github.lengsukq.opaldesk.widgets.DesktopWidgetStore
import io.github.lengsukq.opaldesk.widgets.buildDesktopGridShortcuts
import io.github.lengsukq.opaldesk.widgets.WidgetAppShortcut
import io.github.lengsukq.opaldesk.widgets.WidgetMediaSnapshot
import io.github.lengsukq.opaldesk.widgets.WidgetNotificationItem
import io.github.lengsukq.opaldesk.widgets.WidgetWorkstationSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun BoxScope.WorkspaceWindowLayer(
    ui: WorkspaceUiState,
    directInputAllowed: Boolean,
    trayInfo: SystemTrayInfo,
    spotlightController: OpalSpotlightController,
    canvasW: Int,
    canvasH: Int,
    isCompactWidth: Boolean,
    effectiveDockInsetDp: Float,
    topBarVisible: Boolean = false,
    effectiveTopBarDp: Float = CompositorGeometry.TOP_BAR_DP,
    effectiveTopWorkInsetDp: Float = CompositorGeometry.TOP_BAR_DP,
    activeSlotLabel: String = "",
    shortcutRowsPerCol: Int,
    fullscreenWin: CompositorWindow?,
    isExternalMonitor: Boolean,
    suppressFullscreenExitOverlay: Boolean,
    canControlPhoneTrackpad: Boolean,
    imeActive: Boolean,
    onToggleSoftKeyboard: (() -> Unit)?,
    onOpenConsole: () -> Unit,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberDesktopCommandScope()

    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    val phoneTrackpadVisible by ExternalTrackpadBridge.phoneTrackpadVisibleFlow.collectAsState()
    val dockPinnedPkgs by AppPrefs.dockPinnedFlow.collectAsState()
    val normalDockVisible by AppPrefs.dockVisibleFlow.collectAsState()
    val stagePrefs by remember(ctx) { io.github.lengsukq.opaldesk.prefs.StageModePrefs.observe(ctx) }.collectAsState(initial = io.github.lengsukq.opaldesk.prefs.StageModePrefs.current(ctx))
    val dockVisible = stagePrefs.dockVisible(ui.stageRequested, normalDockVisible)
    val dockOpacity by AppPrefs.dockOpacityFlow.collectAsState()
    val dockScale by AppPrefs.dockScaleFlow.collectAsState()
    val storedDockCustom by remember(ctx) { io.github.lengsukq.opaldesk.prefs.DockCustomizationStore.observe(ctx) }.collectAsState()
    val dockCustom = storedDockCustom.copy(orbMode = stagePrefs.dockOrbMode(ui.stageRequested, storedDockCustom.orbMode))
    val effectiveDockPos = io.github.lengsukq.opaldesk.prefs.DockCustomizationStore.resolveEffectivePosition(
        position = dockCustom.position,
        orbMode = dockCustom.orbMode,
        topBarVisible = topBarVisible,
    )
    val dockEdgeInsets = DockAppearancePolicy.computeEdgeInsetsDp(
        visible = dockVisible,
        scale = dockScale,
        isCompactWidth = isCompactWidth,
        sizePreset = dockCustom.sizePreset,
        floatingStyle = dockCustom.floatingStyle,
        autoHide = stagePrefs.dockAutoHide(ui.stageRequested, dockCustom.autoHide),
        orbMode = dockCustom.orbMode,
        position = effectiveDockPos,
    )
    // Portrait uses a top rail; landscape retains the existing side rail.
    val stageTopRail = StageWorkspaceLayout.usesTopRail(canvasW, canvasH)
    val stageRailWidthDp = StageWorkspaceLayout.railWidthDp(canvasW, density.density, isCompactWidth,
        dockEdgeInsets.left, dockEdgeInsets.right)
    val stageOverlayRail = StageWorkspaceLayout.usesOverlayRail(canvasW, canvasH, stagePrefs.autoHideRail,
        density.density, effectiveTopWorkInsetDp, dockEdgeInsets.bottom)
    val stageRailReservationDp = if (stageTopRail) StageWorkspaceLayout.TOP_RAIL_HEIGHT_DP else stageRailWidthDp
    val stageWorkArea = if (ui.stageRequested || ui.stage.groups != null)
        StageWorkspaceLayout.workArea(canvasW, canvasH, density.density, if (stageOverlayRail) 0f else stageRailReservationDp, false,
            dockEdgeInsets.left, dockEdgeInsets.right, effectiveTopWorkInsetDp, dockEdgeInsets.bottom)
        else null
    SideEffect { ui.stage.workArea = stageWorkArea }
    val notifications by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.notificationsFlow.collectAsState()
    val notifAccessGranted by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.accessGrantedFlow.collectAsState()
    val doNotDisturb by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.doNotDisturbFlow.collectAsState()
    val pinnedWindowIds by io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.pinnedIdsFlow.collectAsState()
    val mediaSnap by io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.snapshotFlow.collectAsState()
    val audioMgr = remember(ctx) { ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    var isMuted by remember(audioMgr) {
        mutableStateOf(runCatching { audioMgr?.isStreamMute(AudioManager.STREAM_MUSIC) == true }.getOrDefault(false))
    }
    LaunchedEffect(Unit) {
        io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.ensureStartedIfPermitted(ctx)
    }
    LaunchedEffect(scene.windows.size, notifAccessGranted) {
        io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.ensureStartedIfPermitted(ctx)
    }

    // Mode-owned backdrop and content; the common window layer stays mounted.
    when (ui.workMode) {
        WorkspaceMode.DESKTOP -> if (fullscreenWin == null) {
            DesktopModeSurface(ui, trayInfo, spotlightController, canvasW, canvasH,
                effectiveDockInsetDp, effectiveTopBarDp, dockEdgeInsets, isExternalMonitor, phoneTrackpadVisible, onOpenConsole)
        } else WorkspaceModeBackdrop(ui, stage = false, fullscreen = true)
        WorkspaceMode.STAGE -> WorkspaceModeBackdrop(ui, stage = true, fullscreen = fullscreenWin != null)
    }

    // Edge/corner snap frosted-glass preview frame
    AnimatedSnapPreview(ui.snapPreviewRect, if (ui.stageRequested) Modifier.zIndex(10_003f) else Modifier)

    // Live Z-ordered macOS Compositor Windows:
    // Keep composition order STABLE by windowId so AndroidView(TextureView) never detaches
    // or desyncs AndroidViewsHandler hit-testing on focus changes; drive draw & touch order via zIndex!
    val stableWindows = remember(scene.windows) {
        // Keep the original AndroidView/TextureView alive across stage switches.
        // A second preview Surface would race the existing renderer grant.
        scene.windows.filter { !it.isMinimized || it.stageParked }.sortedBy { it.windowId }
    }
    val appLabels = remember(ui.allApps) { ui.allApps.associate { it.appKey to it.label } }
    val visibleIds = scene.visibleWindows.map { it.windowId }.toSet()
    var previousVisibleIds by remember { mutableStateOf(visibleIds) }
    val knownIds = scene.windows.map { it.windowId }.toSet()
    LaunchedEffect(knownIds, status.connected) { WindowCloseMotion.reconcile(knownIds, status.connected) }
    var previousKnownIds by remember { mutableStateOf(knownIds) }
    val enteringIds = visibleIds - previousVisibleIds
    val restoringIds = enteringIds.intersect(previousKnownIds)
    SideEffect {
        if (previousVisibleIds != visibleIds) previousVisibleIds = visibleIds
        if (previousKnownIds != knownIds) previousKnownIds = knownIds
    }
    val visualGeometry = remember { WindowVisualGeometryRegistry() }
    Box(Modifier.fillMaxSize().onGloballyPositioned { visualGeometry.canvasOrigin = it.positionInRoot() })
    val directWindow = scene.visibleWindows.singleOrNull { it.focused }?.takeIf {
        it.isLive && it.focused && it.taskVerified && !it.isMinimized
    }
    val extSession by ExternalTrackpadBridge.sessionFlow.collectAsState()
    // Dynamic Dock/orb hit regions are not yet published. Keep those desktops on the original path.
    val staticChrome = !dockVisible || (!dockCustom.orbMode && !stagePrefs.dockAutoHide(ui.stageRequested, dockCustom.autoHide))
    val safeBounds = if (directWindow?.isFullscreen == true) io.github.lengsukq.opaldesk.protocol.WindowRect(0, 0, canvasW, canvasH)
        else if (ui.stageRequested) stageWorkArea ?: io.github.lengsukq.opaldesk.protocol.WindowRect(0, 0, 0, 0)
        else with(density) { io.github.lengsukq.opaldesk.protocol.WindowRect(
            dockEdgeInsets.left.dp.roundToPx(), effectiveTopWorkInsetDp.dp.roundToPx(),
            canvasW - dockEdgeInsets.right.dp.roundToPx(), canvasH - dockEdgeInsets.bottom.dp.roundToPx()) }
    PublishRemoteInputHitMap(LocalDesktopRenderGrant.current, directWindow, extSession.widthPx, extSession.heightPx,
        visualGeometry, safeBounds, scene.visibleWindows.filter { it.windowId != directWindow?.windowId }, pinnedWindowIds,
        directInputAllowed && (directWindow?.isFullscreen == true || staticChrome) &&
            (!ui.stageRequested || directWindow?.isFullscreen == true || (!stageOverlayRail && stageWorkArea != null)) &&
            canvasW == extSession.widthPx && canvasH == extSession.heightPx)
    val exitMotionStore = remember(visualGeometry) { WindowExitMotionStore(visualGeometry) }
    androidx.compose.runtime.DisposableEffect(exitMotionStore) {
        WindowExitMotionRegistry.register(exitMotionStore)
        onDispose { WindowExitMotionRegistry.unregister(exitMotionStore) }
    }
    SideEffect { exitMotionStore.visibleIds = if (status.connected && !ui.stage.busy) visibleIds else emptySet() }
    WindowExitMotionLayer(exitMotionStore, visibleIds, status.connected && !ui.stage.busy, canvasW, canvasH,
        effectiveDockPos, dockVisible && !dockCustom.orbMode,
        scene.windows.filter { it.isMinimized }.map { it.windowId }.toSet())
    for (win in stableWindows) {
        key(win.windowId) {
            val stagePreviewOnly = win.stageParked || (ui.stageRequested && fullscreenWin != null && win.windowId != fullscreenWin.windowId)
            val displayTitle = rememberWindowAppTitle(win, appLabels[win.appKey])
            CompositionLocalProvider(LocalWindowVisualGeometry provides visualGeometry) {
                CompositorWindowFrameNode(
                    window = if (win.title == displayTitle) win else win.copy(title = displayTitle),
                    canvasW = canvasW,
                    canvasH = canvasH,
                    dockInsetDp = effectiveDockInsetDp,
                    topBarDp = effectiveTopWorkInsetDp,
                    leftDockInsetDp = dockEdgeInsets.left,
                    rightDockInsetDp = dockEdgeInsets.right,
                    occludedByFullscreen = (!stagePreviewOnly && fullscreenWin != null && win.windowId != fullscreenWin.windowId),
                    animateEntrance = win.windowId in enteringIds,
                    restoringWindow = win.windowId in restoringIds,
                    suppressWindowMotion = stagePreviewOnly || ui.stage.busy || ui.stage.ghosts.isNotEmpty() || ui.exposeMotion.isReturning(win.windowId) ||
                        (fullscreenWin != null && win.windowId != fullscreenWin.windowId),
                    onSnapPreviewChanged = { ui.snapPreviewRect = it },
                    onWindowInteraction = { ui.dexSettingsFocused = false },
                    onOpenAppDpi = {
                        ui.dismissAllPopovers()
                        ui.editingAppDpiTarget = win.pkg to displayTitle
                    },
                    onOpenHeaderMenu = ui::openWindowHeaderMenu,
                    stageWorkArea = stageWorkArea?.takeIf { ui.stageRequested && ui.stage.groups?.active?.windows?.contains(win.windowId) == true },
                    onStageMinimize = if (ui.stageRequested && ui.stage.groups?.active?.windows?.contains(win.windowId) == true) ({
                        if (!ui.stage.busy) ui.stage.moveRequest = win.windowId to StageTaskGroups.NEW_GROUP_TARGET
                    }) else null,
                    onStageSnap = { presentation, _ ->
                        WorkspaceWindowActions.requestSnap(ui, win.windowId, presentation)
                    },
                    onStageDrop = { root ->
                        val groups = ui.stage.groups
                        val target = ui.stage.dropTargets.entries.firstOrNull { (id, rect) ->
                            groups != null && id != groups.activeId &&
                                (groups.groups.any { it.id == id } || (id == StageTaskGroups.NEW_GROUP_TARGET && groups.groups.size < 16)) && rect.contains(root)
                        }?.key
                        if (target != null && !ui.stage.busy) {
                            ui.stage.moveRequest = win.windowId to target
                            true
                        } else false
                    },
                    onStageHover = { root ->
                        val groups = ui.stage.groups
                        if (root != null && groups != null && !ui.stage.busy) {
                            val edge = with(density) { (dockEdgeInsets.left + 22f).dp.toPx() }
                            val topEdge = with(density) { effectiveTopWorkInsetDp.dp.toPx() }
                            val revealEdge = if (stageTopRail) root.y in topEdge..(topEdge + with(density) { 22.dp.toPx() })
                                else root.x <= edge
                            if (revealEdge) ui.stage.railRevealed = true
                        }
                        val target = if (root == null || groups == null || ui.stage.busy) null else
                            ui.stage.dropTargets.entries.firstOrNull { (id, rect) ->
                                (groups.groups.any { it.id == id && id != groups.activeId } ||
                                    (id == StageTaskGroups.NEW_GROUP_TARGET && groups.groups.size < 16)) && rect.contains(root)
                            }?.key
                        ui.stage.hoverId = target
                        target != null
                    },
                    topCropPreviewDp = ui.appTopCropPreviewFor(win.pkg),
                    modifier = if (stagePreviewOnly) Modifier.zIndex(-1f).graphicsLayer {
                        // Nonzero scale/alpha keep the native texture attached and consuming frames,
                        // without leaving a full-sized interactive window over the active group.
                        scaleX = 0.001f; scaleY = 0.001f; alpha = 0.01f
                    } else Modifier.zIndex(CompositorGeometry.effectiveZOrder(win, pinnedWindowIds).toFloat()),
                )
            }
        }
    }

    // Optional Global 28dp Translucent Workstation Top Menu Bar (default OFF; hidden during true app fullscreen)
    if (fullscreenWin == null && topBarVisible) {
        val focusedWin = scene.focusedWindow
        val focusedTitle = focusedWin?.let { rememberWindowAppTitle(it, appLabels[it.appKey]) }.orEmpty()
        MacDesktopMenuBar(
            focusedWindow = focusedWin,
            focusedWindowTitle = focusedTitle,
            activeSlotLabel = activeSlotLabel,
            tray = trayInfo,
            isExternalMonitor = isExternalMonitor,
            hostScreenOff = status.hostScreenOff,
            showHostScreenToggle = isExternalMonitor || remote.connected || status.hostScreenOff,
            isCompactWidth = isCompactWidth,
            showWorkstationMenu = ui.showWorkstationMenu,
            showTilingPopover = ui.showTilingPopover,
            showControlCenter = ui.showControlCenter,
            showDpiPopover = ui.showDpiPopover,
            notificationCount = notifications.size,
            showNotificationCenter = ui.showNotificationCenter,
            doNotDisturb = doNotDisturb,
            showPhoneTrackpadButton = canControlPhoneTrackpad,
            phoneTrackpadVisible = phoneTrackpadVisible,
            showDockFallbackActions = TopMenuBarPolicy.shouldShowDockFallbackActions(dockVisible, dockCustom.orbMode),
            showAppDrawer = ui.showAppDrawer,
            showExpose = ui.showExposeOverview,
            showSpotlight = ui.showSpotlight,
            onToggleWorkstationMenu = {
                val next = !ui.showWorkstationMenu
                ui.dismissAllPopovers()
                ui.showWorkstationMenu = next
            },
            onToggleAppDrawer = ui::toggleAppPicker,
            onToggleExpose = {
                val next = !ui.showExposeOverview
                ui.dismissAllPopovers()
                ui.showExposeOverview = next
            },
            onToggleTilingPopover = { ui.toggleTilingPopover(PopoverAnchorSource.TOP_BAR) },
            onOpenSlotsTab = {
                val next = !(ui.showControlCenter && ui.controlCenterInitialTab == 1)
                ui.dismissAllPopovers()
                ui.controlCenterAnchor = PopoverAnchorSource.TOP_BAR
                ui.controlCenterInitialTab = 1
                ui.showControlCenter = next
            },
            onToggleSpotlight = {
                val next = !ui.showSpotlight
                ui.dismissAllPopovers()
                if (next) {
                    spotlightController.resetSelection()
                    ui.showSpotlight = true
                }
            },
            onTogglePhoneTrackpad = {
                ui.dismissAllPopovers()
                togglePhoneTrackpadAction(ctx, phoneTrackpadVisible, onOpenConsole)
            },
            onToggleHostScreenPower = { screenOn ->
                toggleHostScreenPowerAction(ctx, screenOn)
            },
            onToggleDpiPopover = {
                val next = !ui.showDpiPopover
                ui.dismissAllPopovers()
                ui.showDpiPopover = next
            },
            onToggleNotificationCenter = {
                val next = !ui.showNotificationCenter
                ui.dismissAllPopovers()
                ui.notificationCenterAnchor = PopoverAnchorSource.TOP_BAR
                ui.showNotificationCenter = next
                if (next) {
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.refreshAccessState(ctx)
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.requestSync()
                }
            },
            onToggleFullscreen = {
                val focused = scene.focusedWindow ?: return@MacDesktopMenuBar
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(
                    focused.windowId,
                    BridgeProtocol.WinAction.TOGGLE_FULLSCREEN,
                )
            },
            onToggleControlCenter = {
                val next = !ui.showControlCenter
                ui.dismissAllPopovers()
                ui.controlCenterAnchor = PopoverAnchorSource.TOP_BAR
                ui.controlCenterInitialTab = 0
                ui.showControlCenter = next
            },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .zIndex(10_012f),
        )
    } else if (fullscreenWin != null && !suppressFullscreenExitOverlay) {
        // Unobtrusive top-center pull-down handle to exit fullscreen or return to desktop
        // (suppressed on remote cast displays where the outer receiver already owns the single top-center pill).
        FullscreenExitOverlay(
            windowTitle = rememberWindowAppTitle(fullscreenWin, appLabels[fullscreenWin.appKey]),
            imeActive = imeActive,
            onOpenMoreMenu = { anchor, actions ->
                ui.openWindowHeaderMenu(WindowHeaderMenuRequest(fullscreenWin.windowId, anchor, actions))
            },
            moreMenuOpen = ui.windowHeaderMenu?.windowId == fullscreenWin.windowId,
            onToggleSoftKeyboard = onToggleSoftKeyboard,
            onCloseWindow = {
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(
                    fullscreenWin.windowId,
                    BridgeProtocol.WinAction.CLOSE,
                )
            },
            onMinimizeWindow = {
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(
                    fullscreenWin.windowId,
                    BridgeProtocol.WinAction.MINIMIZE,
                )
            },
            onExitFullscreen = {
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(
                    fullscreenWin.windowId,
                    BridgeProtocol.WinAction.TOGGLE_FULLSCREEN,
                )
            },
            onBack = {
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(fullscreenWin.windowId, BridgeProtocol.WinAction.SEND_BACK)
            },
            onToggleOrientation = {
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(
                    fullscreenWin.windowId,
                    BridgeProtocol.WinAction.TOGGLE_ORIENTATION,
                )
            },
            onReturnToDesktop = {
                ui.dismissAllPopovers()
                BridgeClient.sendWindowActionAsync(
                    fullscreenWin.windowId,
                    BridgeProtocol.WinAction.TOGGLE_FULLSCREEN,
                )
                BridgeClient.sendWindowActionAsync(
                    fullscreenWin.windowId,
                    BridgeProtocol.WinAction.MINIMIZE,
                )
            },
            onOpenAppDpi = {
                ui.dismissAllPopovers()
                ui.editingAppDpiTarget = fullscreenWin.pkg to fullscreenWin.title
            },
            onOpenControlCenter = {
                val next = !ui.showControlCenter
                ui.dismissAllPopovers()
                ui.controlCenterAnchor = PopoverAnchorSource.FULLSCREEN_BAR
                ui.controlCenterInitialTab = 0
                ui.showControlCenter = next
            },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .zIndex(10_040f),
        )
    }

    // Controller must also be mounted during exit to restore daemon window frames.
    if (ui.workMode == WorkspaceMode.STAGE || ui.stage.groups != null || ui.stage.busy || ui.stage.managedWindows.isNotEmpty() || scene.windows.any { it.stageParked }) {
        StageModeSurface(ui, scene, status.connected, fullscreenWin != null, canvasW, canvasH,
            stageWorkArea, stageRailWidthDp, effectiveTopWorkInsetDp, dockEdgeInsets, stageOverlayRail)
    }

    // Bottom/Edge Floating Liquid Frosted Glass Dock (hidden during true app fullscreen or when disabled)
    // Widget configuration is modal inside the desktop layer. A floating/auto-hide
    // Dock is a higher sibling and may cover its Save/Done controls even with insets.
    // Suppress only the Dock surface during editing; keep the saved settings and
    // layout reservations unchanged so finishing an edit never reflows the grid.
    val dockOrderMemo = remember(ctx) { DockEntryOrderMemo(io.github.lengsukq.opaldesk.prefs.DockEntryOrderStore.load(ctx)) }
    val dockSceneReady = status.connected && scene.seq > 0L
    val dockWindows = remember(scene.windows, dockSceneReady) {
        if (dockSceneReady) dockOrderMemo.stabilize(scene.windows) else scene.windows
    }
    val dockSequence = dockOrderMemo.sequence
    LaunchedEffect(dockSequence, dockSceneReady) {
        if (dockSceneReady) io.github.lengsukq.opaldesk.prefs.DockEntryOrderStore.save(ctx, dockSequence)
    }
    val editingDesktopWidgets = ui.workMode == WorkspaceMode.DESKTOP && ui.isWidgetEditMode
    if (fullscreenWin == null && dockVisible && !editingDesktopWidgets) {
        DesktopDockOrbHost(
            allApps = ui.allApps,
            dockPinnedPkgs = dockPinnedPkgs,
            windows = dockWindows,
            canvasW = canvasW,
            canvasH = canvasH,
            showAppDrawer = ui.showAppDrawer,
            showExpose = ui.showExposeOverview,
            showSpotlight = ui.showSpotlight,
            showControlCenter = ui.showControlCenter,
            showNotificationCenter = ui.showNotificationCenter,
            dexSettingsRunning = ui.dexSettingsRunning,
            showFileShelf = ui.showFileShelf,
            onToggleFileShelf = ui::toggleFileShelf,
            dexSettingsActive = ui.showDexSettings && ui.dexSettingsFocused,
            onToggleDexSettings = {
                if (ui.showDexSettings && ui.dexSettingsFocused) ui.minimizeDexSettings(ui.dexSettingsInitialCategory)
                else ui.openDexSettings(ui.dexSettingsInitialCategory)
            },
            unreadNotificationCount = notifications.size,
            hasOpenOverlay = ui.hasAnyOpenOverlay(),
            collapsePulse = ui.orbDockCollapsePulse,
            isCompactWidth = isCompactWidth,
            dockOpacity = dockOpacity,
            dockScale = dockScale,
            imeActive = imeActive,
            onToggleSoftKeyboard = onToggleSoftKeyboard,
            onToggleAppDrawer = ui::toggleAppPicker,
            onOpenSearch = {
                val next = !ui.showSpotlight
                ui.dismissAllPopovers()
                if (next) {
                    spotlightController.resetSelection()
                    ui.showSpotlight = true
                }
            },
            onToggleControlCenter = {
                val next = !ui.showControlCenter
                ui.dismissAllPopovers()
                ui.controlCenterAnchor = PopoverAnchorSource.DOCK
                ui.controlCenterInitialTab = 0
                ui.showControlCenter = next
            },
            onToggleNotificationCenter = {
                val next = !ui.showNotificationCenter
                ui.dismissAllPopovers()
                ui.notificationCenterAnchor = PopoverAnchorSource.DOCK
                ui.showNotificationCenter = next
                if (next) {
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.refreshAccessState(ctx)
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.requestSync()
                }
            },
            onToggleExpose = {
                if (ui.stageRequested) {
                    if (status.connected && !ui.stage.busy) ui.stageRequested = false
                } else {
                    val next = !ui.showExposeOverview
                    ui.dismissAllPopovers()
                    ui.showExposeOverview = next
                }
            },
            onSendBackToFocused = {
                val focused = scene.focusedWindow
                if (focused != null && !focused.isMinimized) {
                    BridgeClient.sendWindowActionAsync(focused.windowId, BridgeProtocol.WinAction.SEND_BACK)
                }
            },
            onShowDesktopToggle = {
                if (ui.showDexSettings) ui.minimizeDexSettings(ui.dexSettingsInitialCategory)
                ui.dismissAllPopovers()
                if (scene.visibleWindows.isNotEmpty()) {
                    minimizeAllVisibleWindows(scene)
                } else {
                    val lastMin = scene.windows.maxByOrNull { it.zOrder }
                    if (lastMin != null) {
                        BridgeClient.sendWindowActionAsync(lastMin.windowId, BridgeProtocol.WinAction.FOCUS)
                    }
                }
            },
            onLaunchOrToggleApp = { pkg, cls, userId ->
                ui.dexSettingsFocused = false
                launchOrToggleDockAppAction(ctx, scope, ui, scene, pkg, cls, userId)
            },
            onContextApp = { appKey, win, rootPos ->
                ui.dismissAllPopovers()
                ui.contextMenuTarget = Triple(appKey, win, rootPos)
            },
            topBarVisible = topBarVisible,
            topBarDp = effectiveTopBarDp,
            stageAutoHideOverride = stagePrefs.dockAutoHide(ui.stageRequested, dockCustom.autoHide),
            stageMode = ui.stageRequested,
            showTiling = ui.showTilingPopover && ui.tilingAnchor == PopoverAnchorSource.DOCK,
            onToggleTiling = { if (!ui.stage.busy) ui.toggleTilingPopover(PopoverAnchorSource.DOCK) },
            modifier = Modifier.zIndex(10_010f),
        )
    } else if (fullscreenWin == null && !editingDesktopWidgets &&
        TopMenuBarPolicy.shouldShowHiddenDockPill(dockVisible, topBarVisible)) {
        HiddenDockQuickPill(
            stageEnabled = ui.stageRequested,
            stageAvailable = status.connected && !ui.stage.busy,
            onToggleStage = { if (status.connected && !ui.stage.busy) ui.stageRequested = !ui.stageRequested },
            onOpenApps = {
                val next = !ui.showSpotlight
                ui.dismissAllPopovers()
                if (next) {
                    spotlightController.resetSelection()
                    ui.showSpotlight = true
                }
            },
            onOpenControlCenter = {
                val next = !ui.showControlCenter
                ui.dismissAllPopovers()
                ui.controlCenterAnchor = PopoverAnchorSource.DOCK
                ui.controlCenterInitialTab = 0
                ui.showControlCenter = next
            },
            onOpenSettings = {
                ui.dismissAllPopovers()
                ui.openDexSettings(io.github.lengsukq.opaldesk.settings.DexSettingsCategory.DOCK)
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 10.dp)
                .zIndex(10_010f),
        )
    }
}

@Composable
private fun HiddenDockQuickPill(
    onOpenApps: () -> Unit,
    onOpenControlCenter: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    stageEnabled: Boolean = false,
    stageAvailable: Boolean = true,
    onToggleStage: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .liquidGlassSurface(
                shape = CircleShape,
                fill = OpalPalette.LiquidDockFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 14.dp,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        OpalTopPillChip(
            label = stringResource(R.string.taskbar_hidden_dock_apps),
            glyph = ChromeGlyph.SEARCH,
            tint = OpalPalette.AccentBlue,
            active = true,
            activeColor = OpalPalette.AccentBlue,
            onClick = onOpenApps,
        )
        OpalTopPillDivider()
        OpalTopPillIconButton(
            glyph = ChromeGlyph.CONTROL_CENTER,
            contentDescription = stringResource(R.string.taskbar_cc_title),
            onClick = onOpenControlCenter,
        )
        OpalTopPillDivider()
        OpalTopPillIconButton(
            glyph = ChromeGlyph.CONSOLE,
            contentDescription = stringResource(R.string.taskbar_cc_dex_settings),
            onClick = onOpenSettings,
        )
        if (stageAvailable) {
            OpalTopPillDivider()
            OpalTopPillIconButton(
                glyph = if (stageEnabled) ChromeGlyph.HOME_DESKTOP else ChromeGlyph.STAGE_MANAGER,
                contentDescription = stringResource(if (stageEnabled) R.string.workspace_switch_to_desktop else R.string.workspace_switch_to_stage),
                onClick = onToggleStage,
            )
        }
    }
}
