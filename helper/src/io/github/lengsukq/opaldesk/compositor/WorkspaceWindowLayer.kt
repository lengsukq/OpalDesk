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
import androidx.compose.runtime.LaunchedEffect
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
    val scope = rememberCoroutineScope()

    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    val phoneTrackpadVisible by ExternalTrackpadBridge.phoneTrackpadVisibleFlow.collectAsState()
    val desktopPkgs by AppPrefs.desktopShortcutsFlow.collectAsState()
    val dockPinnedPkgs by AppPrefs.dockPinnedFlow.collectAsState()
    val dockVisible by AppPrefs.dockVisibleFlow.collectAsState()
    val dockOpacity by AppPrefs.dockOpacityFlow.collectAsState()
    val dockScale by AppPrefs.dockScaleFlow.collectAsState()
    val dockCustom by remember(ctx) { io.github.lengsukq.opaldesk.prefs.DockCustomizationStore.observe(ctx) }.collectAsState()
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
        autoHide = dockCustom.autoHide,
        orbMode = dockCustom.orbMode,
        position = effectiveDockPos,
    )
    val showDesktopGuideIcon by AppPrefs.showDesktopGuideIconFlow.collectAsState()
    val notifications by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.notificationsFlow.collectAsState()
    val notifAccessGranted by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.accessGrantedFlow.collectAsState()
    val doNotDisturb by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.doNotDisturbFlow.collectAsState()
    val pinnedWindowIds by io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.pinnedIdsFlow.collectAsState()
    val widgetInstances by DesktopWidgetStore.instancesFlow.collectAsState()
    val mediaSnap by io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.snapshotFlow.collectAsState()
    val audioMgr = remember(ctx) { ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    var isMuted by remember(audioMgr) {
        mutableStateOf(runCatching { audioMgr?.isStreamMute(AudioManager.STREAM_MUSIC) == true }.getOrDefault(false))
    }
    LaunchedEffect(Unit) {
        DesktopWidgetStore.hydrate(ctx)
        io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.ensureStartedIfPermitted(ctx)
    }
    LaunchedEffect(scene.windows.size, notifAccessGranted) {
        io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.ensureStartedIfPermitted(ctx)
    }

    // Desktop wallpaper: single tap dismisses popovers; right-click or touchscreen long-press opens desktop/wallpaper menu
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onTapOrContextAction(
                ui.showSpotlight, ui.showAppDrawer, ui.showExposeOverview, ui.showControlCenter,
                ui.showDpiPopover, ui.showResolutionModal, ui.showShortcutsPopover, ui.showFeatureGuide,
                ui.showDexSettings, ui.showFaqModal,
                ui.contextMenuTarget, ui.guideIconMenuPos, ui.wallpaperMenuPos,
                onPrimaryTap = { ui.dexSettingsFocused = false; ui.dismissAllPopovers() },
                onContextAction = { pos ->
                    ui.dismissAllPopovers()
                    ui.wallpaperMenuPos = pos
                },
            ),
    )

    LaunchedEffect(fullscreenWin) { if (fullscreenWin != null) ui.desktopDropGrid = null }
    // Unified Desktop Liquid Glass Widget & App Shortcut Grid Layer (above wallpaper, below live app windows)
    if (fullscreenWin == null) {
        val desktopGridShortcuts = remember(status.connected, showDesktopGuideIcon, ui.allApps, desktopPkgs) {
            if (!status.connected) {
                emptyList()
            } else {
                buildDesktopGridShortcuts(
                    showGuideIcon = showDesktopGuideIcon,
                    allApps = ui.allApps,
                    desktopAppKeys = desktopPkgs,
                )
            }
        }
        val mediaArtwork = remember(mediaSnap.artworkBase64) {
            if (mediaSnap.artworkBase64.isBlank()) {
                null
            } else {
                runCatching {
                    val bytes = Base64.decode(mediaSnap.artworkBase64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }.getOrNull()
            }
        }
        val widgetMediaSnapshot = remember(mediaSnap, mediaArtwork, notifAccessGranted) {
            WidgetMediaSnapshot(
                title = mediaSnap.title,
                artist = mediaSnap.artist,
                appName = mediaSnap.appLabel,
                isPlaying = mediaSnap.playing,
                hasSession = mediaSnap.active,
                artworkBitmap = mediaArtwork,
                needsNotificationAccess = !notifAccessGranted && !mediaSnap.active,
            )
        }
        val widgetWorkstationSnapshot = remember(trayInfo, status, remote, scene.visibleWindows.size, isMuted, isExternalMonitor) {
            val connLabel = when {
                remote.connected -> remote.peerName.ifBlank { remote.channelLabel }
                isExternalMonitor -> "External"
                status.connected -> "Connected"
                else -> "Offline"
            }
            WidgetWorkstationSnapshot(
                batteryPercent = trayInfo.batteryPct,
                isCharging = trayInfo.charging,
                isConnected = status.connected,
                connectionLabel = connLabel,
                activeWindowCount = scene.visibleWindows.size,
                isPhoneScreenOff = status.hostScreenOff,
                isMuted = isMuted,
            )
        }
        val widgetNotifications = remember(notifications) {
            notifications.take(12).map { item ->
                WidgetNotificationItem(
                    key = item.key,
                    appName = item.appLabel.ifBlank { item.packageName },
                    title = item.title,
                    text = item.text,
                    timestampMs = item.postTimeMs,
                )
            }
        }
        val widgetAppShortcuts = remember(ui.allApps) {
            ui.allApps.distinctBy { it.pkg }.map { entry ->
                val bmp = runCatching { AppCatalogRepository.getCachedIcon(entry.pkg, entry.userId)?.asAndroidBitmap() }.getOrNull()
                WidgetAppShortcut(packageName = entry.pkg, label = entry.label, iconBitmap = bmp)
            }
        }
        val widgetCallbacks = remember(ctx, scope, ui, audioMgr, status.hostScreenOff, phoneTrackpadVisible, canvasW, canvasH, effectiveDockInsetDp) {
            DesktopWidgetCallbacks(
                onMediaPrev = {
                    if (!io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.handleRemoteAction("previous", 0L)) {
                        ControlCenterActions.dispatchMediaKey(audioMgr, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                    }
                },
                onMediaPlayPause = {
                    if (!io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.handleRemoteAction("toggle", 0L)) {
                        ControlCenterActions.dispatchMediaKey(audioMgr, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    }
                },
                onMediaNext = {
                    if (!io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.handleRemoteAction("next", 0L)) {
                        ControlCenterActions.dispatchMediaKey(audioMgr, KeyEvent.KEYCODE_MEDIA_NEXT)
                    }
                },
                onTogglePhoneScreenOff = { toggleHostScreenPowerAction(ctx, screenOn = status.hostScreenOff) },
                onOpenTrackpad = { togglePhoneTrackpadAction(ctx, phoneTrackpadVisible, onOpenConsole) },
                onToggleMute = {
                    runCatching {
                        audioMgr?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
                        isMuted = audioMgr?.isStreamMute(AudioManager.STREAM_MUSIC) == true
                    }
                },
                onOpenControlCenter = {
                    ui.dismissAllPopovers()
                    ui.controlCenterAnchor = PopoverAnchorSource.DOCK
                    ui.controlCenterInitialTab = 0
                    ui.showControlCenter = true
                },
                onCopyText = { text ->
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("OpalDesk", text))
                        Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
                    }
                },
                onReadClipboard = {
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                    }.getOrNull()
                },
                onLaunchApp = { pkg ->
                    val entry = ui.allApps.firstOrNull { it.pkg == pkg }
                    AppPrefs.recordAppLaunch(ctx, entry?.appKey ?: pkg)
                    scope.launch(Dispatchers.IO) {
                        BridgeClient.openWindow(pkg, entry?.activityClass.orEmpty(), BridgeProtocol.Profile.AUTO, userId = entry?.userId ?: 0)
                    }
                },
                onSplitLaunchApps = { pkg1, pkg2 ->
                    val e1 = ui.allApps.firstOrNull { it.pkg == pkg1 }
                    val e2 = ui.allApps.firstOrNull { it.pkg == pkg2 }
                    scope.launch(Dispatchers.IO) {
                        BridgeClient.openWindow(pkg1, e1?.activityClass.orEmpty(), BridgeProtocol.Profile.AUTO, userId = e1?.userId ?: 0)
                        delay(180L)
                        BridgeClient.openWindow(pkg2, e2?.activityClass.orEmpty(), BridgeProtocol.Profile.AUTO, userId = e2?.userId ?: 0)
                    }
                },
                onUpdateWidgetConfig = { id, json -> DesktopWidgetStore.updateWidgetConfig(ctx, id, json) },
                onOpenSpotlight = {
                    ui.dismissAllPopovers()
                    spotlightController.resetSelection()
                    ui.showSpotlight = true
                },
                onOpenWidgetStore = {
                    ui.dismissAllPopovers()
                    ui.showWidgetStore = true
                },
                onToggleWidgetEditMode = {
                    ui.dismissAllPopovers()
                    ui.isWidgetEditMode = !ui.isWidgetEditMode
                },
                onOpenNotifications = {
                    ui.dismissAllPopovers()
                    ui.notificationCenterAnchor = PopoverAnchorSource.DOCK
                    ui.showNotificationCenter = true
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.refreshAccessState(ctx)
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.requestSync()
                },
                onOpenNotificationAccess = {
                    io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.openNotificationAccessSettings(ctx)
                },
                onOpenSettings = { ui.openDexSettings(io.github.lengsukq.opaldesk.settings.DexSettingsCategory.APPEARANCE) },
            )
        }
        DesktopWidgetHostLayer(
            instances = widgetInstances,
            isEditMode = ui.isWidgetEditMode,
            mediaSnapshot = widgetMediaSnapshot,
            workstationSnapshot = widgetWorkstationSnapshot,
            notifications = widgetNotifications,
            appShortcuts = widgetAppShortcuts,
            callbacks = widgetCallbacks,
            desktopShortcuts = desktopGridShortcuts,
            onOpenDexSettings = {
                ui.openDexSettings(io.github.lengsukq.opaldesk.settings.DexSettingsCategory.APPEARANCE)
            },
            onOpenGuide = {
                ui.dismissAllPopovers()
                ui.showFeatureGuide = true
            },
            onContextGuide = { rootPos ->
                ui.dismissAllPopovers()
                ui.guideIconMenuPos = rootPos
            },
            onLaunchDesktopApp = { entry ->
                ui.dismissAllPopovers()
                AppPrefs.recordAppLaunch(ctx, entry.appKey)
                scope.launch(Dispatchers.IO) {
                    BridgeClient.openWindow(
                        entry.pkg, entry.activityClass, BridgeProtocol.Profile.AUTO, userId = entry.userId,
                    )
                }
            },
            onContextDesktopApp = { appKey, rootPos ->
                ui.dismissAllPopovers()
                val running = scene.windows.firstOrNull { it.appKey == appKey }
                ui.contextMenuTarget = Triple(appKey, running, rootPos)
            },
            onRemoveDesktopShortcut = { item ->
                val activeSlotId = DesktopWidgetStore.activeSlotIdFlow.value
                when (item) {
                    DesktopGridShortcutItem.BuiltinDexSettings -> Unit
                    DesktopGridShortcutItem.BuiltinGuide -> {
                        AppPrefs.setDesktopGuideIconVisible(ctx, false)
                        io.github.lengsukq.opaldesk.widgets.DesktopPlacementStore.remove(ctx, activeSlotId, item.stableKey)
                        Toast.makeText(ctx, ctx.getString(R.string.workspace_guide_hidden_toast), Toast.LENGTH_SHORT).show()
                    }
                    is DesktopGridShortcutItem.App -> {
                        if (AppPrefs.removeDesktopShortcut(ctx, item.entry.appKey)) {
                            io.github.lengsukq.opaldesk.widgets.DesktopPlacementStore.remove(ctx, activeSlotId, item.stableKey)
                            Toast.makeText(ctx, ctx.getString(R.string.workspace_desktop_unpinned), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onEnterEditMode = { ui.isWidgetEditMode = true },
            onExitEditMode = { ui.isWidgetEditMode = false },
            onOpenWidgetStore = {
                ui.dismissAllPopovers()
                ui.showWidgetStore = true
            },
            onMoveWidget = { id, col, row -> DesktopWidgetStore.moveWidget(ctx, id, col, row) },
            onResizeWidget = { id, colSpan, rowSpan -> DesktopWidgetStore.resizeWidget(ctx, id, colSpan, rowSpan) },
            onRemoveWidget = { id -> DesktopWidgetStore.removeWidget(ctx, id) },
            onResetDefaults = { DesktopWidgetStore.resetToDefaults(ctx) },
            onDropGridChanged = { ui.desktopDropGrid = it },
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = (effectiveTopBarDp + dockEdgeInsets.top + 10f).dp,
                    bottom = (dockEdgeInsets.bottom + 10f).dp,
                    start = (dockEdgeInsets.left + 10f).dp,
                    end = (dockEdgeInsets.right + 10f).dp,
                ),
        )
    }

    // Edge/corner snap frosted-glass preview frame
    ui.snapPreviewRect?.let { snapRect ->
        Box(
            modifier = Modifier
                .offset { IntOffset(snapRect.left, snapRect.top) }
                .size(
                    width = with(density) { snapRect.width.toDp() },
                    height = with(density) { snapRect.height.toDp() },
                )
                .clip(RoundedCornerShape(14.dp))
                .background(OpalPalette.AccentBlue.copy(alpha = 0.20f))
                .border(1.5.dp, OpalPalette.AccentBlue.copy(alpha = 0.78f), RoundedCornerShape(14.dp)),
        )
    }

    // Live Z-ordered macOS Compositor Windows:
    // Keep composition order STABLE by windowId so AndroidView(TextureView) never detaches
    // or desyncs AndroidViewsHandler hit-testing on focus changes; drive draw & touch order via zIndex!
    val stableWindows = remember(scene.visibleWindows) {
        scene.visibleWindows.sortedBy { it.windowId }
    }
    val appLabels = remember(ui.allApps) { ui.allApps.associate { it.appKey to it.label } }
    for (win in stableWindows) {
        key(win.windowId) {
            val displayTitle = rememberWindowAppTitle(win, appLabels[win.appKey])
            CompositorWindowFrameNode(
                window = if (win.title == displayTitle) win else win.copy(title = displayTitle),
                canvasW = canvasW,
                canvasH = canvasH,
                dockInsetDp = effectiveDockInsetDp,
                topBarDp = effectiveTopWorkInsetDp,
                occludedByFullscreen = (fullscreenWin != null && win.windowId != fullscreenWin.windowId),
                onSnapPreviewChanged = { ui.snapPreviewRect = it },
                onWindowInteraction = { ui.dexSettingsFocused = false },
                onOpenAppDpi = {
                    ui.dismissAllPopovers()
                    ui.editingAppDpiTarget = win.pkg to displayTitle
                },
                onOpenHeaderMenu = ui::openWindowHeaderMenu,
                topCropPreviewDp = ui.appTopCropPreviewFor(win.pkg),
                modifier = Modifier.zIndex(CompositorGeometry.effectiveZOrder(win, pinnedWindowIds).toFloat()),
            )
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
            onToggleAppDrawer = {
                val next = !ui.showAppDrawer
                ui.dismissAllPopovers()
                ui.showAppDrawer = next
            },
            onToggleExpose = {
                val next = !ui.showExposeOverview
                ui.dismissAllPopovers()
                ui.showExposeOverview = next
            },
            onToggleTilingPopover = {
                val next = !ui.showTilingPopover
                ui.dismissAllPopovers()
                ui.showTilingPopover = next
            },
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

    // Bottom/Edge Floating Liquid Frosted Glass Dock (hidden during true app fullscreen or when disabled)
    if (fullscreenWin == null && dockVisible) {
        DesktopDockOrbHost(
            allApps = ui.allApps,
            dockPinnedPkgs = dockPinnedPkgs,
            windows = scene.windows,
            canvasW = canvasW,
            canvasH = canvasH,
            showAppDrawer = ui.showAppDrawer,
            showExpose = ui.showExposeOverview,
            showSpotlight = ui.showSpotlight,
            showControlCenter = ui.showControlCenter,
            showNotificationCenter = ui.showNotificationCenter,
            dexSettingsRunning = ui.dexSettingsRunning,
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
            onToggleAppDrawer = {
                val next = !ui.showAppDrawer
                ui.dismissAllPopovers()
                ui.showAppDrawer = next
            },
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
                val next = !ui.showExposeOverview
                ui.dismissAllPopovers()
                ui.showExposeOverview = next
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
            modifier = Modifier.zIndex(10_010f),
        )
    } else if (fullscreenWin == null && TopMenuBarPolicy.shouldShowHiddenDockPill(dockVisible, topBarVisible)) {
        HiddenDockQuickPill(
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
    modifier: Modifier = Modifier,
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
    }
}
