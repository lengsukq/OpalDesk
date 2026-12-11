package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.DesktopRenderGrant
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.external.ExternalTrackpadPolicy
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DockCustomizationStore
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.external.ExternalNavigationAction
import io.github.lengsukq.opaldesk.external.ExternalNavigationController
import io.github.lengsukq.opaldesk.search.DexCommandCatalog
import io.github.lengsukq.opaldesk.search.DexSpotlightState
import io.github.lengsukq.opaldesk.search.SpotlightCategory
import io.github.lengsukq.opaldesk.ui.OpalAmbientBackdrop
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSpotlightController
import io.github.lengsukq.opaldesk.ui.OpalSpotlightOverlay
import io.github.lengsukq.opaldesk.ui.UnifiedAppItem
import io.github.lengsukq.opaldesk.ui.UnifiedAppLauncherPanel
import io.github.lengsukq.opaldesk.ui.ProvideOpalModalPortal
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher
import io.github.lengsukq.opaldesk.ui.rememberOpalSpotlightController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Shared macOS-Styled + Samsung-DeX-Layout Multi-Window Compositor Workspace.
 *
 * Runs seamlessly inside [io.github.lengsukq.opaldesk.DesktopActivity] (on-device tablet/phone),
 * [io.github.lengsukq.opaldesk.ExternalDesktopActivity] (extended external display), and
 * [io.github.lengsukq.opaldesk.external.ExternalMonitorPresentation] (full-bleed native external monitor).
 */
@Composable
internal fun OpalCompositorWorkspace(
    renderGrant: DesktopRenderGrant?,
    isExternalMonitor: Boolean,
    externalMonitorSummary: String = "",
    suppressFullscreenExitOverlay: Boolean = false,
    virtualCursorPx: Offset? = null,
    imeActive: Boolean = false,
    onToggleSoftKeyboard: (() -> Unit)? = null,
    onLocalOverlayNeedsFocusChanged: (Boolean) -> Unit = {},
    onPickCustomWallpaper: () -> Unit = {},
    onOpenConsole: () -> Unit,
    onOpenConsoleSection: ((tabIndex: Int, sectionKey: String) -> Unit)? = null,
    onExitDesktop: () -> Unit,
    externalNavigationController: ExternalNavigationController? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope {
        io.github.lengsukq.opaldesk.DesktopSessionCoordinator.commandContext(renderGrant)
    }

    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val pendingPairing by BridgeClient.pendingPairingFlow.collectAsState()
    val extSession by ExternalTrackpadBridge.sessionFlow.collectAsState()
    val phoneTrackpadVisible by ExternalTrackpadBridge.phoneTrackpadVisibleFlow.collectAsState()
    val wallpaperPreset by AppPrefs.wallpaperPresetFlow.collectAsState()
    val autoBlackoutOnCast by AppPrefs.autoBlackoutOnCastFlow.collectAsState()
    val spotlightTogglePulse by WorkstationKeyDispatcher.spotlightTogglePulseFlow.collectAsState()

    val ui = remember { WorkspaceUiState(WorkstationKeyDispatcher.spotlightTogglePulseFlow.value) }
    DisposableEffect(ui, ui.stageRequested) {
        if (ui.stageRequested) WorkspaceStageInputRouter.attach(ui)
        onDispose { WorkspaceStageInputRouter.detach(ui) }
    }
    DisposableEffect(ui, renderGrant) {
        io.github.lengsukq.opaldesk.automation.McpWorkspaceRegistry.attach(ui, ctx, renderGrant)
        onDispose {
            io.github.lengsukq.opaldesk.automation.McpWorkspaceRegistry.detach(ui)
            ui.exposeMotion.clear()
            ui.stage.ghosts = emptyList()
        }
    }
    LaunchedEffect(renderGrant) {
        // A composed workspace is ready to host windows; this is not an app first-frame guarantee.
        if (renderGrant != null) {
            androidx.compose.runtime.withFrameNanos { }
            io.github.lengsukq.opaldesk.DesktopSessionCoordinator.reportRendererReady(renderGrant)
        }
    }
    LaunchedEffect(status.connected) {
        if (!status.connected) {
            ui.closeExposeOverview()
            ui.exposeMotion.clear()
            ui.stage.ghosts = emptyList()
        }
    }
    val spotlightController = rememberOpalSpotlightController()
    val trayInfo = rememberWorkspaceSystemTrayInfo(ctx)
    val desktopTheme by remember(ctx) { io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.observe(ctx) }.collectAsState()
    val inheritedDensity = LocalDensity.current
    // External hosts already supply their existing external UI density. Local scaling is independent.
    val workspaceDensity = if (isExternalMonitor || desktopTheme.localUiScale == 1f) inheritedDensity else
        Density(io.github.lengsukq.opaldesk.prefs.DesktopScalePolicy.density(inheritedDensity.density, desktopTheme.localUiScale, external = false), inheritedDensity.fontScale)

    LaunchedEffect(Unit) {
        io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.hydrate(ctx)
        BridgeClient.bindAppContext(ctx)
    }

    LaunchedEffect(scene.windows) {
        val ids = scene.windows.map { it.windowId }.toSet()
        io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.prune(ids)
        LiveWindowPreviewRegistry.prunePreviews(ids)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    val safeDensity = Density(
        io.github.lengsukq.opaldesk.prefs.DesktopScalePolicy.fitViewport(
            workspaceDensity.density, constraints.maxWidth, constraints.maxHeight),
        workspaceDensity.fontScale,
    )
    CompositionLocalProvider(LocalDensity provides safeDensity, LocalDesktopRenderGrant provides renderGrant) {
    ProvideOpalModalPortal(modifier = Modifier.fillMaxSize()) { modalPortal ->
        // Handler belongs to this particular host, not the global shortcut dispatcher.
        val navigationHandler by rememberUpdatedState<(ExternalNavigationAction) -> Unit>({ action ->
            if (BridgeClient.statusFlow.value.connected && !ui.stage.busy) {
                val current = BridgeClient.sceneFlow.value
                when (action) {
                    ExternalNavigationAction.BACK -> {
                        if (modalPortal.dismissTop() || ui.dismissAnyOpenOverlay()) Unit
                        else if (imeActive) onToggleSoftKeyboard?.invoke()
                        else current.focusedWindow?.takeIf { it.isLive && !it.isMinimized }?.let {
                            BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.SEND_BACK)
                        }
                    }
                    ExternalNavigationAction.EXIT_FULLSCREEN -> {
                        if (!modalPortal.hasOpenModal && !ui.hasAnyOpenOverlay() && !ui.isWidgetEditMode && !imeActive) {
                            current.visibleWindows.firstOrNull { it.isFullscreen && it.isLive && !it.isMinimized }?.let {
                                ui.dismissAllPopovers()
                                BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.TOGGLE_FULLSCREEN)
                            }
                        }
                    }
                    ExternalNavigationAction.HOME -> {
                        if (!modalPortal.hasOpenModal && !ui.isWidgetEditMode) {
                            if (ui.stageRequested) ui.openExposeOverview()
                            else {
                                if (ui.showDexSettings) ui.minimizeDexSettings(ui.dexSettingsInitialCategory)
                                ui.dismissAllPopovers()
                                minimizeAllVisibleWindows(current)
                            }
                        }
                    }
                    ExternalNavigationAction.OVERVIEW -> {
                        if (!modalPortal.hasOpenModal && !ui.isWidgetEditMode) ui.openExposeOverview()
                    }
                    ExternalNavigationAction.PREVIOUS,
                    ExternalNavigationAction.NEXT -> {
                        if (!modalPortal.hasOpenModal && !ui.hasAnyOpenOverlay() && !ui.isWidgetEditMode) {
                            val candidates = WorkspaceWindowActions.scopedWindows(current, ui)
                                .filterNot { it.isMinimized }.sortedBy { it.windowId }
                            val delta = if (action == ExternalNavigationAction.NEXT) 1 else -1
                            val index = candidates.indexOfFirst { it.focused }
                            if (candidates.size > 1) {
                                val next = if (index < 0) 0 else (index + delta + candidates.size) % candidates.size
                                WorkspaceWindowActions.focus(ui, candidates[next])
                            }
                        }
                    }
                }
            }
        })
        DisposableEffect(externalNavigationController, ui) {
            val handler: (ExternalNavigationAction) -> Unit = { navigationHandler(it) }
            externalNavigationController?.actionHandler = handler
            onDispose {
                if (externalNavigationController?.actionHandler === handler) externalNavigationController.actionHandler = null
            }
        }
        val fullscreenGestureTarget by rememberUpdatedState<() -> Int?>({
            if (!BridgeClient.statusFlow.value.connected || ui.stage.busy || modalPortal.hasOpenModal ||
                ui.hasAnyOpenOverlay() || ui.isWidgetEditMode || imeActive) null
            else BridgeClient.sceneFlow.value.visibleWindows.firstOrNull { it.isFullscreen && it.isLive && !it.isMinimized }?.windowId
        })
        DisposableEffect(externalNavigationController, ui) {
            val target: () -> Int? = { fullscreenGestureTarget() }
            externalNavigationController?.fullscreenTarget = target
            onDispose {
                if (externalNavigationController?.fullscreenTarget === target) externalNavigationController.fullscreenTarget = null
            }
        }
        if (!isExternalMonitor) {
            io.github.lengsukq.opaldesk.ui.StartupUpdatePrompt(
                canShow = pendingPairing == null && !ui.hasAnyOpenOverlay(),
            )
        }
        val localOverlayNeedsFocus = ui.localOverlayNeedsFocus(hasPendingPairing = pendingPairing != null) || modalPortal.hasOpenModal
        val directInputAllowed = status.connected && !status.restartRequired && extSession.isRemoteCastDisplay &&
            suppressFullscreenExitOverlay && !ui.stage.busy && ui.stage.menuGroupId == null && ui.stage.splitAssist == null &&
            !localOverlayNeedsFocus && !ui.hasAnyOpenOverlay() && ui.snapPreviewRect == null && !imeActive && !phoneTrackpadVisible
        LaunchedEffect(localOverlayNeedsFocus) {
            onLocalOverlayNeedsFocusChanged(localOverlayNeedsFocus)
        }

        LaunchedEffect(spotlightTogglePulse) {
            if (spotlightTogglePulse != ui.lastSpotlightTogglePulse) {
                ui.lastSpotlightTogglePulse = spotlightTogglePulse
                val next = !ui.showSpotlight
                ui.dismissAllPopovers()
                if (next) {
                    spotlightController.resetSelection()
                    ui.showSpotlight = true
                }
            }
        }

        DisposableEffect(ui.showSpotlight, spotlightController) {
            if (ui.showSpotlight) {
                val keyHandler: (android.view.KeyEvent) -> Boolean = { ev -> spotlightController.handleKeyEvent(ev) }
                WorkstationKeyDispatcher.setActiveSpotlightKeyHandler(keyHandler)
                onDispose {
                    WorkstationKeyDispatcher.clearActiveSpotlightKeyHandler(keyHandler)
                }
            } else {
                onDispose {}
            }
        }

        DisposableEffect(ui, modalPortal) {
            val dismissHandler: () -> Boolean = {
                modalPortal.dismissTop() || ui.dismissAnyOpenOverlay()
            }
            WorkstationKeyDispatcher.setActiveOverlayBackHandlers(
                isOverlayOpen = { modalPortal.hasOpenModal || ui.hasAnyOpenOverlay() },
                dismissOverlay = dismissHandler,
            )
            onDispose {
                WorkstationKeyDispatcher.clearActiveOverlayBackHandlers(dismissHandler)
            }
        }

        LaunchedEffect(status.connected) {
            if (status.connected) {
                BridgeClient.fetchInputBindingsAsync()
            }
            ui.allApps = AppCatalogRepository.loadLaunchableApps(ctx, forceReload = status.connected)
            scope.launch(Dispatchers.IO) { AppCatalogRepository.prewarmIcons(ctx, ui.allApps) }
        }

        // Keep hostScreenOff status indicator synced if the user wakes Display 0 via power button
        // (relaxed 5s interval halves idle Binder wakeups).
        LaunchedEffect(status.connected, status.hostScreenOff) {
            if (status.connected && status.hostScreenOff) {
                while (true) {
                    delay(5_000L)
                    withContext(Dispatchers.IO) {
                        BridgeClient.refreshStatus()
                    }
                }
            }
        }

        // Optional thermal-saving auto-blackout: turns off the phone's OLED panel 3s after entering
        // external monitor or remote cast DeX mode, firing once per session so manual wake-ups stay on.
        WorkspaceAutoBlackoutEffect(
            ctx = ctx,
            isExternalMonitor = isExternalMonitor,
            autoBlackoutOnCast = autoBlackoutOnCast,
            daemonConnected = status.connected,
            hostScreenOff = status.hostScreenOff,
            phoneTrackpadVisible = phoneTrackpadVisible,
            isPresentationMode = extSession.isPresentation,
        )

        val hasFullscreenWindow = scene.visibleWindows.any { it.isFullscreen }
        val wallpaperRemote by BridgeClient.remoteStatusFlow.collectAsState()
        val videoWallpaper by io.github.lengsukq.opaldesk.wallpaper.VideoWallpaperStore.observe(ctx).collectAsState()
        LaunchedEffect(videoWallpaper?.id, wallpaperRemote.connected, scene.memoryPressure, hasFullscreenWindow) {
            if (videoWallpaper != null) {
                io.github.lengsukq.opaldesk.diagnostics.OpalLogStore.i("VideoWallpaper",
                    "workspace_policy ext=$isExternalMonitor cast=${wallpaperRemote.connected} memory=${scene.memoryPressure} fullscreen=$hasFullscreenWindow")
            }
        }
        io.github.lengsukq.opaldesk.ui.DaemonUpgradePrompt(
            canShow = !hasFullscreenWindow && !ui.hasAnyOpenOverlay() && pendingPairing == null,
            onReactivate = {
                val intent = io.github.lengsukq.opaldesk.MainActivity.createLaunchIntent(ctx, fromDesktop = true, openActivation = true)
                runCatching {
                    ctx.startActivity(intent, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY).toBundle())
                }.onFailure { onOpenConsole() }
            },
        )
        OpalAmbientBackdrop(
            modifier = Modifier.fillMaxSize(),
            wallpaperPreset = wallpaperPreset,
            suspendBackdrop = hasFullscreenWindow,
            playVideoWallpaper = !wallpaperRemote.connected && scene.memoryPressure < 2 && !hasFullscreenWindow,
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                WorkspaceCanvasContent(
                    ui = ui,
                    directInputAllowed = directInputAllowed,
                    trayInfo = trayInfo,
                    spotlightController = spotlightController,
                    isExternalMonitor = isExternalMonitor,
                    externalMonitorSummary = externalMonitorSummary,
                    suppressFullscreenExitOverlay = suppressFullscreenExitOverlay,
                    virtualCursorPx = virtualCursorPx,
                    imeActive = imeActive,
                    onToggleSoftKeyboard = onToggleSoftKeyboard,
                    onPickCustomWallpaper = onPickCustomWallpaper,
                    onOpenConsole = onOpenConsole,
                    onOpenConsoleSection = onOpenConsoleSection,
                    onExitDesktop = onExitDesktop,
                )
            }
        }
    }
    }
    }
}

@Composable
private fun BoxWithConstraintsScope.WorkspaceCanvasContent(
    ui: WorkspaceUiState,
    directInputAllowed: Boolean,
    trayInfo: SystemTrayInfo,
    spotlightController: OpalSpotlightController,
    isExternalMonitor: Boolean,
    externalMonitorSummary: String,
    suppressFullscreenExitOverlay: Boolean,
    virtualCursorPx: Offset?,
    imeActive: Boolean,
    onToggleSoftKeyboard: (() -> Unit)?,
    onPickCustomWallpaper: () -> Unit,
    onOpenConsole: () -> Unit,
    onOpenConsoleSection: ((tabIndex: Int, sectionKey: String) -> Unit)?,
    onExitDesktop: () -> Unit,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberDesktopCommandScope()

    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    val extDisplay by io.github.lengsukq.opaldesk.BridgeService.externalDisplayFlow.collectAsState()
    val extSession by ExternalTrackpadBridge.sessionFlow.collectAsState()
    val normalDockVisible by AppPrefs.dockVisibleFlow.collectAsState()
    val normalTopBarVisible by AppPrefs.topBarVisibleFlow.collectAsState()
    val stagePrefs by remember(ctx) { io.github.lengsukq.opaldesk.prefs.StageModePrefs.observe(ctx) }.collectAsState(initial = io.github.lengsukq.opaldesk.prefs.StageModePrefs.current(ctx))
    val dockVisible = stagePrefs.dockVisible(ui.stageRequested, normalDockVisible)
    val topBarVisible = stagePrefs.topVisible(ui.stageRequested, normalTopBarVisible)
    val dockScale by AppPrefs.dockScaleFlow.collectAsState()
    val storedDockCustom by remember(ctx) { DockCustomizationStore.observe(ctx) }.collectAsState()
    val dockCustom = storedDockCustom.copy(orbMode = stagePrefs.dockOrbMode(ui.stageRequested, storedDockCustom.orbMode))
    val profileState by io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.stateFlow.collectAsState()

    val canControlPhoneTrackpad = ExternalTrackpadPolicy.canControlPhoneTrackpad(
        isExternalMonitor = isExternalMonitor,
        remote = remote,
        session = extSession,
    )
    io.github.lengsukq.opaldesk.external.WiredDisplayRotationEffect(isExternalMonitor, extSession, status.connected)

    val canvasW = constraints.maxWidth
    val canvasH = constraints.maxHeight
    val isCompactWidth = maxWidth < 600.dp
    val densityVal = density.density
    val dpiInt = (densityVal * 160f).roundToInt().coerceIn(120, 560)
    val effectiveDockPos = DockCustomizationStore.resolveEffectivePosition(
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
    val effectiveDockInsetDp = dockEdgeInsets.bottom
    val effectiveTopBarDp = TopMenuBarPolicy.resolveEffectiveTopBarDp(topBarVisible)
    val effectiveTopWorkInsetDp = effectiveTopBarDp + dockEdgeInsets.top
    SideEffect {
        ui.windowDockInsets = dockEdgeInsets
        ui.windowTopInsetDp = effectiveTopWorkInsetDp
        WorkspaceTilingInsets.update(ui, canvasW, canvasH, dockEdgeInsets, effectiveTopWorkInsetDp)
    }
    DisposableEffect(ui) {
        onDispose { WorkspaceTilingInsets.clear(ui) }
    }
    val usableHeightDp = (maxHeight - (effectiveTopWorkInsetDp + effectiveDockInsetDp + 24f).dp)
        .coerceAtLeast(180.dp)
    val shortcutRowsPerCol = (usableHeightDp.value / 88f).toInt().coerceIn(3, 8)
    val activeSlot = profileState.activeSavedSlot
    val activeSlotLabel = "${activeSlot.id + 1} · ${activeSlot.name}"
    val fullscreenWin = scene.visibleWindows.firstOrNull { it.isFullscreen }
    val activeDisplayMetrics = remember(isExternalMonitor, remote.connected, remote.fpsX100, extSession.refreshRateHz, extDisplay, status.targetFps, canvasW, canvasH) {
        val hostDisp = runCatching { ctx.display }.getOrNull()
        val actualHz = when {
            remote.connected && remote.fpsX100 > 0 -> (remote.fpsX100 / 100f).roundToInt().coerceAtLeast(24)
            isExternalMonitor && extSession.refreshRateHz > 0 -> extSession.refreshRateHz
            else -> (hostDisp?.mode?.refreshRate ?: hostDisp?.refreshRate ?: 60f).roundToInt().coerceAtLeast(24)
        }
        val maxHz = when {
            remote.connected -> 120
            isExternalMonitor && extDisplay != null && extDisplay!!.supportedModes.isNotEmpty() ->
                extDisplay!!.supportedModes.maxOf { it.refreshRateHz }.coerceAtLeast(actualHz)
            hostDisp?.supportedModes?.isNotEmpty() == true ->
                hostDisp.supportedModes.maxOf { it.refreshRate.roundToInt() }.coerceAtLeast(actualHz)
            else -> actualHz
        }
        actualHz to maxHz
    }
    val displaySummary = when {
        remote.connected -> "${remote.channelLabel} · ${remote.peerName.ifBlank { ctx.getString(R.string.common_peer_device) }} · ${remote.width}×${remote.height} @ ${remote.fpsX100 / 100}Hz"
        externalMonitorSummary.isNotBlank() -> externalMonitorSummary
        else -> ctx.getString(R.string.workspace_canvas_label, canvasW, canvasH, activeDisplayMetrics.first)
    }

    val currentTarget = remember(
        isExternalMonitor,
        remote.connected,
        remote.peerName,
        externalMonitorSummary,
        extDisplay?.name,
        extDisplay?.width,
        extDisplay?.height,
        extDisplay?.nativeWidth,
        extDisplay?.nativeHeight,
        canvasW,
        canvasH,
    ) {
        val extName = if (isExternalMonitor && !remote.connected) {
            extDisplay?.name?.takeIf { it.isNotBlank() }
                ?: externalMonitorSummary.substringBefore("·").trim()
        } else {
            ""
        }
        io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.resolveDisplayTarget(
            isExternalMonitor = isExternalMonitor,
            remoteConnected = remote.connected,
            remotePeerName = remote.peerName,
            externalDisplayName = extName,
            externalWidth = if (isExternalMonitor && !remote.connected) (extDisplay?.width ?: canvasW) else 0,
            externalHeight = if (isExternalMonitor && !remote.connected) (extDisplay?.height ?: canvasH) else 0,
            externalNativeWidth = if (isExternalMonitor && !remote.connected) (extDisplay?.nativeWidth ?: 0) else 0,
            externalNativeHeight = if (isExternalMonitor && !remote.connected) (extDisplay?.nativeHeight ?: 0) else 0,
        )
    }

    // Automatically select & sync the matching profile slot for the active display / cast receiver
    LaunchedEffect(status.connected, currentTarget.key, profileState.autoMatchTargetSlot) {
        if (status.connected && profileState.autoMatchTargetSlot) {
            val prevNative1To1 = io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.workingConfig.externalNative1To1
            val (matched, changed) = io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.autoSelectSlotForTarget(ctx, currentTarget)
            if (changed) {
                BridgeClient.applySlotResolutionForCurrentOutput(
                    slot = matched,
                    ext = extDisplay,
                    remote = remote,
                    previousNative1To1Active = prevNative1To1,
                    restoreNativeIfUnset = false,
                    reason = "workspace_auto_match",
                )
                BridgeClient.syncProfileToDaemonAsync(matched) {
                    Toast.makeText(ctx, ctx.getString(R.string.workspace_auto_slot_toast, matched.id + 1, matched.name), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    StageSlotCoordinator(ui, profileState, status.connected, scene, ctx)

    // Sync physical canvas dimensions, effective DPI & dynamic top/bottom insets with daemon compositor
    LaunchedEffect(status.connected, canvasW, canvasH, dpiInt, dockEdgeInsets, effectiveTopWorkInsetDp) {
        if (status.connected && canvasW >= 360 && canvasH >= 360) {
            BridgeClient.updateCompositorConfigAsync(
                canvasW = canvasW,
                canvasH = canvasH,
                canvasDpi = dpiInt,
                dockInsetDp = effectiveDockInsetDp.roundToInt(),
                topBarInsetDp = effectiveTopWorkInsetDp.roundToInt(),
                leftDockInsetDp = dockEdgeInsets.left.roundToInt(),
                rightDockInsetDp = dockEdgeInsets.right.roundToInt(),
            )
            val activeSlot = io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.stateFlow.value.activeSavedSlot
            if (!ui.autoRestoredOnce && activeSlot.stageWorkspace?.enabled != true && !io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.stateFlow.value.stageRestoreRequested && activeSlot.autoRestoreLayout && scene.windows.isEmpty() && activeSlot.savedLayout.isNotEmpty()) {
                ui.autoRestoredOnce = true
                BridgeClient.restoreSavedLayoutAsync(activeSlot, canvasW, canvasH)
            }
        }
    }

    DockShortcutDragHost(
        ui = ui,
        density = densityVal,
        enabled = dockVisible && fullscreenWin == null,
        desktopEnabled = fullscreenWin == null && !ui.stageRequested,
        canvasW = canvasW,
        canvasH = canvasH,
        dockPosition = effectiveDockPos,
        topBarDp = effectiveTopBarDp,
        windows = scene.windows,
    ) {
    WorkspaceWindowLayer(
        ui = ui,
        directInputAllowed = directInputAllowed,
        trayInfo = trayInfo,
        spotlightController = spotlightController,
        canvasW = canvasW,
        canvasH = canvasH,
        isCompactWidth = isCompactWidth,
        effectiveDockInsetDp = effectiveDockInsetDp,
        topBarVisible = topBarVisible,
        effectiveTopBarDp = effectiveTopBarDp,
        effectiveTopWorkInsetDp = effectiveTopWorkInsetDp,
        activeSlotLabel = activeSlotLabel,
        shortcutRowsPerCol = shortcutRowsPerCol,
        fullscreenWin = fullscreenWin,
        isExternalMonitor = isExternalMonitor,
        suppressFullscreenExitOverlay = suppressFullscreenExitOverlay,
        canControlPhoneTrackpad = canControlPhoneTrackpad,
        imeActive = imeActive,
        onToggleSoftKeyboard = onToggleSoftKeyboard,
        onOpenConsole = onOpenConsole,
    )

    }

    WorkspaceContextMenusHost(
        ui = ui,
        spotlightController = spotlightController,
        canvasW = canvasW,
        canvasH = canvasH,
        densityVal = densityVal,
        effectiveDockInsetDp = effectiveDockInsetDp,
        effectiveTopBarDp = effectiveTopBarDp,
        canControlPhoneTrackpad = canControlPhoneTrackpad,
        onPickCustomWallpaper = onPickCustomWallpaper,
        onOpenConsole = onOpenConsole,
    )

    WorkspaceOverlayHost(
        ui = ui,
        trayInfo = trayInfo,
        canvasW = canvasW,
        canvasH = canvasH,
        maxHeight = maxHeight,
        isCompactWidth = isCompactWidth,
        densityVal = densityVal,
        effectiveDockInsetDp = effectiveDockInsetDp,
        topBarVisible = topBarVisible,
        effectiveTopBarDp = effectiveTopBarDp,
        effectiveTopWorkInsetDp = effectiveTopWorkInsetDp,
        displaySummary = displaySummary,
        actualRefreshHz = activeDisplayMetrics.first,
        maxSupportedRefreshHz = activeDisplayMetrics.second,
        currentTargetKey = currentTarget.key,
        isExternalMonitor = isExternalMonitor,
        hasFullscreenWindow = fullscreenWin != null,
        canControlPhoneTrackpad = canControlPhoneTrackpad,
        virtualCursorPx = virtualCursorPx,
        onPickCustomWallpaper = onPickCustomWallpaper,
        onOpenConsole = onOpenConsole,
        onOpenConsoleSection = onOpenConsoleSection,
        onExitDesktop = onExitDesktop,
    )

    if (ui.showSpotlight) {
        WorkspaceSpotlightHost(
            ui = ui,
            spotlightController = spotlightController,
            canvasW = canvasW,
            canvasH = canvasH,
            densityVal = densityVal,
            effectiveDockInsetDp = effectiveDockInsetDp,
            effectiveTopBarDp = effectiveTopBarDp,
            effectiveTopWorkInsetDp = effectiveTopWorkInsetDp,
            isExternalMonitor = isExternalMonitor,
            canControlPhoneTrackpad = canControlPhoneTrackpad,
            onPickCustomWallpaper = onPickCustomWallpaper,
            onOpenConsole = onOpenConsole,
            onOpenConsoleSection = onOpenConsoleSection,
        )
    }
}

@Composable
private fun WorkspaceSpotlightHost(
    ui: WorkspaceUiState,
    spotlightController: OpalSpotlightController,
    canvasW: Int,
    canvasH: Int,
    densityVal: Float,
    effectiveDockInsetDp: Float,
    effectiveTopBarDp: Float,
    effectiveTopWorkInsetDp: Float,
    isExternalMonitor: Boolean,
    canControlPhoneTrackpad: Boolean,
    onPickCustomWallpaper: () -> Unit,
    onOpenConsole: () -> Unit,
    onOpenConsoleSection: ((tabIndex: Int, sectionKey: String) -> Unit)?,
) {
    val ctx = LocalContext.current
    val desktopCaptureWindow = LocalDesktopCaptureWindow.current
    val scope = rememberDesktopCommandScope()

    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    val extDisplay by io.github.lengsukq.opaldesk.BridgeService.externalDisplayFlow.collectAsState()
    val phoneTrackpadVisible by ExternalTrackpadBridge.phoneTrackpadVisibleFlow.collectAsState()

    val profileState by io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.stateFlow.collectAsState()
    val imeState by BridgeClient.imeStateFlow.collectAsState()
    val trustedPeers by BridgeClient.trustedPeersFlow.collectAsState()
    val themeMode by AppPrefs.themeModeFlow.collectAsState()
    val externalUiScale by AppPrefs.externalUiScaleFlow.collectAsState()
    val normalDockVisible by AppPrefs.dockVisibleFlow.collectAsState()
    val normalTopBarVisible by AppPrefs.topBarVisibleFlow.collectAsState()
    val stagePrefs by remember(ctx) { io.github.lengsukq.opaldesk.prefs.StageModePrefs.observe(ctx) }.collectAsState(initial = io.github.lengsukq.opaldesk.prefs.StageModePrefs.current(ctx))
    val dockVisible = stagePrefs.dockVisible(ui.stageRequested, normalDockVisible)
    val topBarVisible = stagePrefs.topVisible(ui.stageRequested, normalTopBarVisible)
    val globalShortcutsEnabled by AppPrefs.globalShortcutsEnabledFlow.collectAsState()
    val disabledShortcutIds by AppPrefs.disabledShortcutIdsFlow.collectAsState()
    val dexImeDisplayMode by AppPrefs.dexImeDisplayModeFlow.collectAsState()
    val dexLockedImeId by AppPrefs.dexLockedImeIdFlow.collectAsState()
    val autoBridgeImeOnCast by AppPrefs.autoBridgeImeOnCastFlow.collectAsState()
    val audioRouteMode by AppPrefs.audioRouteModeFlow.collectAsState()
    val usbTetherEnabled by AppPrefs.usbTetherCastEnabledFlow.collectAsState()
    val trackpadSens by AppPrefs.trackpadSensitivityFlow.collectAsState()
    val launchCounts by AppPrefs.appLaunchCountsFlow.collectAsState()
    val desktopPkgs by AppPrefs.desktopShortcutsFlow.collectAsState()
    val dockPinnedPkgs by AppPrefs.dockPinnedFlow.collectAsState()
    val spotlightRecents by AppPrefs.spotlightRecentsFlow.collectAsState()
    val notifications by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.notificationsFlow.collectAsState()
    val notifAccessGranted by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.accessGrantedFlow.collectAsState()

    val isCurrentlyDark = OpalPalette.isDark
    val curExtDisplay = extDisplay
    val consoleSpotlightState = buildWorkspaceConsoleSpotlightState(
        ctx = ctx,
        status = status,
        scene = scene,
        remote = remote,
        extDisplay = curExtDisplay,
        profileState = profileState,
        imeState = imeState,
        themeMode = themeMode,
        externalUiScale = externalUiScale,
        trackpadSens = trackpadSens,
        dexImeDisplayMode = dexImeDisplayMode,
        dexLockedImeId = dexLockedImeId,
        autoBridgeImeOnCast = autoBridgeImeOnCast,
        globalShortcutsEnabled = globalShortcutsEnabled,
        disabledShortcutIds = disabledShortcutIds,
        notifAccessGranted = notifAccessGranted,
        audioRouteMode = audioRouteMode,
        usbTetherEnabled = usbTetherEnabled,
        trustedPeerCount = trustedPeers.size,
    )
    val dexSpotlightState = DexSpotlightState(
        openWindowCount = scene.windows.size,
        hasFocusedWindow = scene.focusedWindow != null,
        isExternalMonitor = isExternalMonitor,
        isDarkTheme = isCurrentlyDark,
        dockVisible = dockVisible,
        topBarVisible = topBarVisible,
        hostScreenOff = status.hostScreenOff,
        canControlPhoneTrackpad = canControlPhoneTrackpad,
        phoneTrackpadVisible = phoneTrackpadVisible,
        resolutionEditable = isExternalMonitor || curExtDisplay != null || remote.connected,
        unreadNotificationCount = notifications.size,
    )
    val aggregatedSpotlightItems = remember(
        scene.windows,
        ui.allApps,
        launchCounts,
        dexSpotlightState,
        consoleSpotlightState,
        profileState.slots,
    ) {
        buildWorkspaceSpotlightItems(
            ctx = ctx,
            scene = scene,
            allApps = ui.allApps,
            launchCounts = launchCounts,
            dexSpotlightState = dexSpotlightState,
            consoleSpotlightState = consoleSpotlightState,
        ) + profileState.slots.flatMap { slot ->
            val snapshot = slot.stageWorkspace
            if (snapshot == null || snapshot.groups.isEmpty()) emptyList() else listOf(
                io.github.lengsukq.opaldesk.search.SpotlightItem(
                    id = "workflow:${slot.id}", category = SpotlightCategory.WORKFLOW,
                    title = slot.name, subtitle = snapshot.groups.joinToString(" · ") { it.name },
                    keywords = snapshot.groups.map { it.name }, payload = slot.id.toString(),
                )
            )
        }
    }
    val appsByKey = remember(ui.allApps) { ui.allApps.associateBy { it.appKey } }
    val unifiedDrawerItems = remember(ui.allApps, desktopPkgs, dockPinnedPkgs, launchCounts) {
        val desktopSet = desktopPkgs.toHashSet()
        val dockSet = dockPinnedPkgs.toHashSet()
        ui.allApps.map { app ->
            UnifiedAppItem(
                pkg = app.pkg,
                activityClass = app.activityClass,
                label = app.label,
                openCount = launchCounts[app.appKey] ?: if (app.userId == 0) (launchCounts[app.pkg] ?: 0) else 0,
                isPinnedDesktop = desktopSet.contains(app.appKey),
                isPinnedDock = dockSet.contains(app.appKey),
                userId = app.userId,
                profileType = app.profileType,
            )
        }
    }
    val drag = remember { io.github.lengsukq.opaldesk.ui.SpotlightDragController() }
    val storedDockConfig by remember(ctx) { DockCustomizationStore.observe(ctx) }.collectAsState()
    val dockConfig = storedDockConfig.copy(orbMode = stagePrefs.dockOrbMode(ui.stageRequested, storedDockConfig.orbMode))
    val effectiveDockPosition = DockCustomizationStore.resolveEffectivePosition(
        position = dockConfig.position,
        orbMode = dockConfig.orbMode,
        topBarVisible = topBarVisible,
    )
    val dockBounds = if (dockVisible) SpotlightDropPolicy.dockBounds(canvasW.toFloat(), canvasH.toFloat(), maxOf(76f, effectiveDockInsetDp) * densityVal, effectiveDockPosition) else null
    val grid = ui.desktopDropGrid.takeUnless { ui.stageRequested }
    val isZh = ctx.resources.configuration.locales[0].language == "zh"
    var settling by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<io.github.lengsukq.opaldesk.ui.SpotlightDragItem?>(null) }
    drag.onDrop = { item ->
        if ((item.position - item.start).getDistance() >= 12f * densityVal) {
            when (SpotlightDropPolicy.target(item.position, grid?.bounds, dockBounds)) {
                SpotlightDropTarget.DOCK -> {
                    val pinned = AppPrefs.getDockPinnedPackages(ctx)
                    if (item.appKey in pinned || AppPrefs.toggleDockPin(ctx, item.appKey) == AppPrefs.DockPinResult.ADDED) settling = item
                }
                SpotlightDropTarget.DESKTOP -> if (grid != null) {
                    val (c,r) = grid.cellAt(item.position)
                    io.github.lengsukq.opaldesk.widgets.DesktopPlacementStore.place(ctx,grid.slot,grid.cols,io.github.lengsukq.opaldesk.widgets.DesktopGridShortcutItem.appPlacementKey(item.appKey),c,r)
                    if (item.appKey !in AppPrefs.getDesktopShortcuts(ctx)) AppPrefs.toggleDesktopShortcut(ctx,item.appKey)
                    settling = item
                }
                SpotlightDropTarget.TRASH, SpotlightDropTarget.NONE -> Unit
            }
        }
    }
    androidx.compose.runtime.SideEffect { drag.settling = settling != null }
    LaunchedEffect(settling) { if (settling != null) { delay(180L); ui.showSpotlight = false; settling = null } }
    androidx.compose.runtime.CompositionLocalProvider(io.github.lengsukq.opaldesk.ui.LocalSpotlightDrag provides drag) {
    OpalSpotlightOverlay(
        autoShowKeyboard = false,
        items = aggregatedSpotlightItems,
        recentIds = spotlightRecents,
        placeholder = stringResource(R.string.workspace_spotlight_placeholder),
        quickChips = DexCommandCatalog.QUICK_CHIPS,
        controller = spotlightController,
        iconProvider = { item ->
            val appKey = item.payload
            if ((item.category == SpotlightCategory.RUNNING_WINDOW || item.category == SpotlightCategory.APP) &&
                appKey.isNotBlank()
            ) {
                val (p, u) = io.github.lengsukq.opaldesk.protocol.AppProfileKey.parse(appKey)
                val pType = appsByKey[appKey]?.profileType.orEmpty()
                remember(appKey) { AppCatalogRepository.getAppIcon(ctx, p, u, pType) }
            } else {
                null
            }
        },
        appDrawerContent = { spotlightQuery, drawerModifier ->
            UnifiedAppLauncherPanel(
                items = unifiedDrawerItems,
                searchPlaceholder = stringResource(R.string.taskbar_drawer_search),
                externalQuery = spotlightQuery,
                embedded = true,
                onSelectApp = { item ->
                    val entry = appsByKey[item.appKey]
                        ?: InstalledAppEntry(item.pkg, item.activityClass, item.label, item.userId, item.profileType)
                    ui.showSpotlight = false
                    AppPrefs.recordAppLaunch(ctx, entry.appKey)
                    scope.launch(Dispatchers.IO) {
                        BridgeClient.openWindow(
                            entry.pkg,
                            entry.activityClass,
                            userId = entry.userId,
                        )
                    }
                },

                modifier = drawerModifier,
            )
        },

        onSelectItem = { chosen ->
            if (ui.contextMenuTarget == null) handleWorkspaceSpotlightSelection(
                ctx = ctx,
                scope = scope,
                ui = ui,
                status = status,
                scene = scene,
                remote = remote,
                curExtDisplay = curExtDisplay,
                appsByKey = appsByKey,
                chosen = chosen,
                canvasW = canvasW,
                canvasH = canvasH,
                densityVal = densityVal,
                effectiveDockInsetDp = effectiveDockInsetDp,
                effectiveTopWorkInsetDp = effectiveTopWorkInsetDp,
                isExternalMonitor = isExternalMonitor,
                isCurrentlyDark = isCurrentlyDark,
                dockVisible = dockVisible,
                topBarVisible = topBarVisible,
                phoneTrackpadVisible = phoneTrackpadVisible,
                onPickCustomWallpaper = onPickCustomWallpaper,
                onOpenConsole = onOpenConsole,
                onOpenConsoleSection = onOpenConsoleSection,
                desktopCaptureWindow = desktopCaptureWindow,
            )
        },
        onDismiss = { ui.dismissSpotlightLayer() },
        extraTopInsetDp = effectiveTopBarDp,
        modifier = Modifier.zIndex(10_048f),
    )
    }
    (settling ?: drag.item)?.let { item ->
        SpotlightDropFeedback(item, dockBounds, grid, SpotlightDropPolicy.target(item.position, grid?.bounds, dockBounds), isZh, settling != null)
    }
}
