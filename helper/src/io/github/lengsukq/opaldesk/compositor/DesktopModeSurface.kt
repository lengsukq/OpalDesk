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

/** Owns desktop-only content, lifecycle and edit operations. Never composed in stage mode. */
@Composable
internal fun DesktopModeSurface(
    ui: WorkspaceUiState,
    trayInfo: SystemTrayInfo,
    spotlightController: OpalSpotlightController,
    canvasW: Int,
    canvasH: Int,
    effectiveDockInsetDp: Float,
    effectiveTopBarDp: Float,
    dockEdgeInsets: DockEdgeInsetsDp,
    isExternalMonitor: Boolean,
    phoneTrackpadVisible: Boolean,
    onOpenConsole: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberDesktopCommandScope()
    val status by BridgeClient.statusFlow.collectAsState()
    val scene by BridgeClient.sceneFlow.collectAsState()
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    val desktopPkgs by AppPrefs.desktopShortcutsFlow.collectAsState()
    val showDesktopGuideIcon by AppPrefs.showDesktopGuideIconFlow.collectAsState()
    val showDesktopDexSettingsIcon by AppPrefs.showDesktopDexSettingsIconFlow.collectAsState()
    val notifications by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.notificationsFlow.collectAsState()
    val notifAccessGranted by io.github.lengsukq.opaldesk.notifications.OpalNotificationStore.accessGrantedFlow.collectAsState()
    val widgetInstances by DesktopWidgetStore.instancesFlow.collectAsState()
    val mediaSnap by io.github.lengsukq.opaldesk.notifications.OpalMediaSessionMonitor.snapshotFlow.collectAsState()
    val audioMgr = remember(ctx) { ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    var isMuted by remember(audioMgr) {
        mutableStateOf(runCatching { audioMgr?.isStreamMute(AudioManager.STREAM_MUSIC) == true }.getOrDefault(false))
    }
    LaunchedEffect(Unit) { DesktopWidgetStore.hydrate(ctx) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { ui.desktopDropGrid = null; ui.isWidgetEditMode = false; ui.showWidgetStore = false; ui.wallpaperMenuPos = null; ui.guideIconMenuPos = null }
    }
    WorkspaceModeBackdrop(ui, stage = false, fullscreen = false)
    val desktopGridShortcuts = remember(status.connected, showDesktopGuideIcon, showDesktopDexSettingsIcon, ui.allApps, desktopPkgs) {
        if (!status.connected) {
            emptyList()
        } else {
            buildDesktopGridShortcuts(
                showGuideIcon = showDesktopGuideIcon,
                showDexSettingsIcon = showDesktopDexSettingsIcon,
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
                    BridgeClient.openWindow(pkg, entry?.activityClass.orEmpty(), userId = entry?.userId ?: 0)
                }
            },
            onSplitLaunchApps = { pkg1, pkg2 ->
                val e1 = ui.allApps.firstOrNull { it.pkg == pkg1 }
                val e2 = ui.allApps.firstOrNull { it.pkg == pkg2 }
                scope.launch(Dispatchers.IO) {
                    BridgeClient.openWindow(pkg1, e1?.activityClass.orEmpty(), userId = e1?.userId ?: 0)
                    delay(180L)
                    BridgeClient.openWindow(pkg2, e2?.activityClass.orEmpty(), userId = e2?.userId ?: 0)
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
                    entry.pkg, entry.activityClass, userId = entry.userId,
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
                DesktopGridShortcutItem.BuiltinDexSettings -> {
                    AppPrefs.setDesktopDexSettingsIconVisible(ctx, false)
                    io.github.lengsukq.opaldesk.widgets.DesktopPlacementStore.remove(ctx, activeSlotId, item.stableKey)
                    Toast.makeText(ctx, ctx.getString(R.string.workspace_dex_settings_hidden_toast), Toast.LENGTH_SHORT).show()
                }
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
