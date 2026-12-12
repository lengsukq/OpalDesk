package io.github.lengsukq.opaldesk.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.BridgeService
import io.github.lengsukq.opaldesk.DesktopSessionCoordinator
import io.github.lengsukq.opaldesk.DesktopSessionPolicy
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.cast.OpalPeerCastMutex
import io.github.lengsukq.opaldesk.cast.OpalPeerDiscovery
import io.github.lengsukq.opaldesk.cast.PeerFloatingAppService
import io.github.lengsukq.opaldesk.cast.UsbTetherPeerDetector
import io.github.lengsukq.opaldesk.external.ExternalDisplayTransport
import io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge
import io.github.lengsukq.opaldesk.external.WirelessDisplayHelper
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.DaemonStatus
import io.github.lengsukq.opaldesk.protocol.RemoteStreamStatus

/**
 * Tab 0: Workstation Home — focal Hero Stage + 2-column Quick Bento + Compact Interconnect card
 * (active sessions & discovered peers stay immediately visible while secondary manual IP, Web QR,
 * and trusted peers tuck cleanly into collapsible sub-rows) + Quick Slot Switcher.
 */
@Composable
fun ConsoleDashboardTab(
    status: DaemonStatus,
    scene: CompositorScene,
    remote: RemoteStreamStatus,
    extDisplay: BridgeService.ExternalDisplayInfo?,
    detectedExtDisplays: List<BridgeService.ExternalDisplayInfo> = emptyList(),
    needsLocalNetworkPerm: Boolean = false,
    onRequestLocalNetworkPerm: () -> Unit = {},
    onEnterLocalDesktop: () -> Unit,
    onEnterLandscapeMirrorDesktop: () -> Unit = onEnterLocalDesktop,
    onOpenRemoteTrackpad: () -> Unit,
    onOpenExternalOrTrackpad: (Int) -> Unit,
    onProjectSpecificDisplay: (Int, ExternalDisplayTransport, Boolean) -> Unit = { id, _, _ ->
        onOpenExternalOrTrackpad(id)
    },
    onConnectPeerCast: (String, Int, String) -> Unit,
    onOpenFloatingAppPicker: (String, Int, String) -> Unit,
    onOpenActivation: () -> Unit,
    onOpenFaq: () -> Unit = {},
    onRequestCompleteExit: () -> Unit,
    currentVersion: String = "",
    navController: ConsoleNavigationController? = null,
) {
    val ctx = LocalContext.current
    val extSession by ExternalTrackpadBridge.sessionFlow.collectAsState()
    val heldSession by DesktopSessionCoordinator.leaseMode.collectAsState()
    val sessionPhase by DesktopSessionCoordinator.phase.collectAsState()
    val localEntryAllowed = sessionPhase != io.github.lengsukq.opaldesk.DesktopSessionPhase.STOPPING &&
        sessionPhase != io.github.lengsukq.opaldesk.DesktopSessionPhase.RECOVERING &&
        DesktopSessionPolicy.canEnterLocal(DesktopSessionCoordinator.resolve(remote, extSession, heldSession))
    val peerRole by OpalPeerCastMutex.roleFlow.collectAsState()
    val discoveredPeers by OpalPeerDiscovery.discoveredPeersFlow.collectAsState()
    val trustedPeers by BridgeClient.trustedPeersFlow.collectAsState()
    val activeFloating by PeerFloatingAppService.activeFlow.collectAsState()
    val usbTetherEnabled by AppPrefs.usbTetherCastEnabledFlow.collectAsState()
    val usbTetherPeers by UsbTetherPeerDetector.peersFlow.collectAsState()
    val usbTetherScanning by UsbTetherPeerDetector.scanningFlow.collectAsState()

    var castModeTab by remember { mutableIntStateOf(if (remote.wifiEnabled || remote.connected) 1 else 0) }
    var wifiBusy by remember { mutableStateOf(false) }

    // Ensure Spotlight jumps to sub-sections automatically switch to the right Interconnect sub-tab
    LaunchedEffect(navController?.highlightedSectionKey, navController?.highlightPulseSeq) {
        when (navController?.highlightedSectionKey) {
            ConsoleSectionKeys.MANUAL_CONNECT -> castModeTab = 0
            ConsoleSectionKeys.TRUSTED_PEERS -> castModeTab = 1
        }
    }
    LaunchedEffect(navController?.expandedSections) {
        val exp = navController?.expandedSections ?: return@LaunchedEffect
        if (ConsoleSectionKeys.MANUAL_CONNECT in exp && castModeTab != 0 &&
            navController.highlightedSectionKey == ConsoleSectionKeys.MANUAL_CONNECT
        ) {
            castModeTab = 0
        } else if (ConsoleSectionKeys.TRUSTED_PEERS in exp && castModeTab != 1 &&
            navController.highlightedSectionKey == ConsoleSectionKeys.TRUSTED_PEERS
        ) {
            castModeTab = 1
        }
    }

    val physicalExtActive = extSession.isPhysicalActive
    val hasPhysicalExt = extDisplay != null || physicalExtActive
    val activeExtDisplayId = extSession.displayId.takeIf { it > 0 } ?: (extDisplay?.displayId ?: -1)
    val activeExtSummary = extSession.summary.ifBlank {
        extDisplay?.let { "${it.name} · ${it.width}×${it.height} @ ${it.refreshRateHz}Hz" }.orEmpty()
    }

    fun toggleWifiShare() {
        if (!status.connected) {
            onOpenActivation()
            return
        }
        if (wifiBusy) return
        val enable = !remote.isLanShareActive
        if (enable) {
            val check = OpalPeerCastMutex.validateEnableSending(peerRole.isReceiving, peerRole.peerName)
            if (!check.allowed) {
                Toast.makeText(ctx, check.reason, Toast.LENGTH_LONG).show()
                return
            }
        }
        wifiBusy = true
        BridgeClient.setWifiStreamEnabledAsync(enable, DEFAULT_OPAL_CAST_PORT, BridgeProtocol.TlsBindScope.ALL) {
            wifiBusy = false
            val latest = BridgeClient.remoteStatusFlow.value
            OpalPeerDiscovery.syncAdvertise(ctx, latest.isLanShareActive, latest.wifiPort, latest.certFingerprint)
            if (latest.wifiEnabled) castModeTab = 1
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val stage = hostSessionStage(status.connected, remote.connected, remote.hasActiveDesktopCast,
            physicalExtActive, status.restartRequired)
        HostSessionHero(
            stage = stage, status = status, remote = remote, extDisplay = extDisplay,
            localEntryAllowed = localEntryAllowed,
            wireless = extSession.isWirelessDisplay, displaySummary = activeExtSummary,
            windowCount = scene.windows.size, nav = navController, onActivation = onOpenActivation,
            onEnter = onEnterLocalDesktop, onRemoteTrackpad = onOpenRemoteTrackpad,
            onPhysicalTrackpad = { onOpenExternalOrTrackpad(activeExtDisplayId) },
            onProject = { extDisplay?.let { onOpenExternalOrTrackpad(it.displayId) } },
            onDisconnect = { BridgeClient.disconnectRemoteStreamAsync() },
            onShowDesktop = {
                scene.visibleWindows.forEach { BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.MINIMIZE) }
            },
        )

        // Urgent touch-blocked callout ONLY shown on Home if input injection is actually blocked
        if (status.connected && status.injectStatus == BridgeProtocol.InputBackend.STATUS_BLOCKED) {
            TouchInputTroubleshootingTipCard(
                ctx = ctx,
                inputBlocked = true,
            )
        }

        if (status.restartRequired && stage != HostSessionStage.REACTIVATE) {
            UpgradeReactivateTipCard(status.connected, onOpenActivation, restartRequired = true)
        }

        ConsoleSectionTitle(stringResource(R.string.console_home_connections))
        HostQuickActionPair(
            modifier = Modifier.fillMaxWidth()
                .consoleSearchAnchor(navController, ConsoleSectionKeys.QUICK_TILES, shape = RoundedCornerShape(22.dp)),
            first = { tileModifier ->
                val isWirelessExt = extSession.isWirelessDisplay || (extDisplay?.isWirelessDisplay == true)
                DashboardBentoTile(
                    title = when {
                        isWirelessExt -> stringResource(R.string.dash_tile_wireless_tv)
                        hasPhysicalExt -> stringResource(R.string.dash_tile_ext_monitor)
                        else -> stringResource(R.string.dash_tile_ext_or_tv)
                    },
                    subtitle = when {
                        physicalExtActive -> stringResource(R.string.dash_tile_ext_active_sub)
                        extDisplay != null && extDisplay.isWirelessDisplay -> stringResource(R.string.dash_tile_tv_ready_sub, extDisplay.name)
                        extDisplay != null -> stringResource(R.string.dash_tile_ext_ready_sub, extDisplay.width, extDisplay.height)
                        else -> stringResource(R.string.dash_tile_ext_idle_sub)
                    },
                    badgeText = stringResource(if (hasPhysicalExt) R.string.common_connected else R.string.dash_tile_cast_badge),
                    accent = if (hasPhysicalExt) OpalPalette.AccentEmerald else OpalPalette.AccentBlue,
                    active = hasPhysicalExt,
                    iconKind = 0,
                    onClick = {
                        if (hasPhysicalExt && status.connected) {
                            onOpenExternalOrTrackpad(activeExtDisplayId)
                        } else if (!status.connected) {
                            onOpenActivation()
                        } else {
                            WirelessDisplayHelper.openSystemWirelessCastSettings(ctx)
                        }
                    },
                    modifier = tileModifier,
                )
            },
            second = { tileModifier ->
                val sharingOn = status.connected && remote.isLanShareActive && !peerRole.isReceiving
                val usbOnlyOn = usbTetherEnabled && status.connected && remote.isUsbTetherOnlyMode && !peerRole.isReceiving
                DashboardBentoTile(
                    title = stringResource(R.string.dash_tile_wireless_share),
                    subtitle = when {
                        peerRole.isReceiving -> stringResource(R.string.dash_tile_receiving_sub)
                        sharingOn -> if (remote.lanIp.isNotEmpty()) "${remote.lanIp}:${if (remote.wifiPort > 0) remote.wifiPort else DEFAULT_OPAL_CAST_PORT}" else stringResource(R.string.dash_tile_share_on_sub)
                        usbOnlyOn -> stringResource(R.string.dash_tile_usb_only_sub)
                        else -> stringResource(R.string.dash_tile_share_idle_sub)
                    },
                    badgeText = when {
                        peerRole.isReceiving -> stringResource(R.string.dash_tile_receiving_badge)
                        sharingOn -> stringResource(R.string.common_enabled)
                        usbOnlyOn -> stringResource(R.string.dash_tile_usb_badge)
                        else -> stringResource(R.string.common_disabled)
                    },
                    accent = if (sharingOn || usbOnlyOn) OpalPalette.AccentEmerald else OpalPalette.AccentCyan,
                    active = sharingOn || usbOnlyOn,
                    iconKind = 1,
                    onClick = ::toggleWifiShare,
                    modifier = tileModifier,
                )
            },
        )
        // 3. Compact Cross-Device Interconnect Card
        ConsoleInterconnectCard(
            status = status,
            remote = remote,
            extDisplay = extDisplay,
            detectedExtDisplays = detectedExtDisplays,
            peerRole = peerRole,
            discoveredPeers = discoveredPeers,
            trustedPeers = trustedPeers,
            activeFloating = activeFloating,
            usbTetherEnabled = usbTetherEnabled,
            usbTetherPeers = usbTetherPeers,
            usbTetherScanning = usbTetherScanning,
            needsLocalNetworkPerm = needsLocalNetworkPerm,
            castModeTab = castModeTab,
            onSelectCastModeTab = { castModeTab = it },
            wifiBusy = wifiBusy,
            onSetWifiBusy = { wifiBusy = it },
            navController = navController,
            onRequestLocalNetworkPerm = onRequestLocalNetworkPerm,
            onEnterLandscapeMirrorDesktop = onEnterLandscapeMirrorDesktop,
            onProjectSpecificDisplay = onProjectSpecificDisplay,
            onConnectPeerCast = onConnectPeerCast,
            onOpenFloatingAppPicker = onOpenFloatingAppPicker,
            onOpenActivation = onOpenActivation,
        )

        ConsoleSectionTitle(stringResource(R.string.console_group_desktop))
        // 4. Compact Quick Slot Switcher Card
        MacGlassSectionCard(
            modifier = Modifier.consoleSearchAnchor(navController, ConsoleSectionKeys.SLOTS_QUICK),
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 12.dp),
        ) {
            QuickSlotSwitcherStrip(
                compact = true,
                showRestoreButton = status.connected,
                canvasW = status.canvasWidth.coerceAtLeast(1080),
                canvasH = status.canvasHeight.coerceAtLeast(720),
            )
        }

        ConsoleSectionTitle(stringResource(R.string.console_group_home_help))
        if (!status.restartRequired) {
            UpgradeReactivateTipCard(status.connected, onOpenActivation)
        }
        MacGlassSectionCard(
            modifier = Modifier.fillMaxWidth()
                .clip(OpalShapes.card)
                .clickable(role = Role.Button, onClick = onOpenFaq),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OpalText(stringResource(R.string.dash_faq_entry_title), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                OpalText(stringResource(R.string.dash_faq_entry_sub), fontSize = 12.sp, color = OpalPalette.TextSecondary)
            }
        }

        // Version and community belong with Help, not next to the main launch action.
        HostConsoleFooterMeta(currentVersion = currentVersion, onCommunity = { joinOpalDeskQqGroup(ctx) })

        // 6. Frosted Glass Exit Card
        MacGlassSectionCard(
            modifier = Modifier.fillMaxWidth(),
            accentBorder = OpalPalette.AccentDanger.copy(alpha = 0.28f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(OpalPalette.AccentDanger.copy(alpha = if (OpalPalette.isDark) 0.16f else 0.09f))
                        .clickable(role = Role.Button, onClick = onRequestCompleteExit)
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalText(
                        text = stringResource(R.string.dash_complete_exit_btn),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OpalPalette.AccentDanger,
                    )
                }
                OpalText(
                    text = stringResource(R.string.dash_complete_exit_sub),
                    fontSize = 11.5.sp,
                    color = OpalPalette.TextMuted,
                )
            }
        }
    }
}


/** Use the available window width, not the device orientation. Keep the same focus order when stacked. */
@Composable
internal fun HostQuickActionPair(
    modifier: Modifier,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier) {
        if (stackHostActions(maxWidth.value, LocalDensity.current.fontScale)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        }
    }
}

internal fun stackHostActions(availableWidthDp: Float, fontScale: Float): Boolean =
    availableWidthDp < 340f * fontScale.coerceAtLeast(1f)
