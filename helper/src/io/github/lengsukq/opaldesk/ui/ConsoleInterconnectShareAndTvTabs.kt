package io.github.lengsukq.opaldesk.ui

import android.content.Context
import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lengsukq.opaldesk.net.Ipv6QrScanActivity
import io.github.lengsukq.opaldesk.protocol.PendingPairingRequest
import kotlinx.coroutines.launch
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.lengsukq.opaldesk.net.Ipv6PairingLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.HostShareTarget
import io.github.lengsukq.opaldesk.hostShareTargets
import io.github.lengsukq.opaldesk.setHostRemoteLinksAllowed
import io.github.lengsukq.opaldesk.BridgeService
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.cast.OpalPeerCastMutex
import io.github.lengsukq.opaldesk.cast.UsbAdbSenderController
import io.github.lengsukq.opaldesk.cast.OpalPeerDiscovery
import io.github.lengsukq.opaldesk.cast.UsbTetherGatewayPolicy
import io.github.lengsukq.opaldesk.external.ExternalDisplayPolicy
import io.github.lengsukq.opaldesk.external.ExternalDisplayTransport
import io.github.lengsukq.opaldesk.external.WirelessDisplayHelper
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.DaemonStatus
import io.github.lengsukq.opaldesk.protocol.RemoteStreamStatus
import io.github.lengsukq.opaldesk.protocol.TrustedPeerEntry
import io.github.lengsukq.opaldesk.web.WebActivationPolicy

@Composable
internal fun InterconnectShareTab(
    ctx: Context,
    status: DaemonStatus,
    remote: RemoteStreamStatus,
    peerRole: OpalPeerCastMutex.CastRoleState,
    trustedPeers: List<TrustedPeerEntry>,
    usbTetherEnabled: Boolean,
    wifiBusy: Boolean,
    onSetWifiBusy: (Boolean) -> Unit,
    showWebCastQr: Boolean,
    onToggleWebCastQr: () -> Unit,
    trustedPeersExpanded: Boolean,
    onToggleTrustedPeers: () -> Unit,
    navController: ConsoleNavigationController?,
) {
    OpalSwitchRow(
        title = stringResource(R.string.interconnect_share_switch_title),
        subtitle = when {
            peerRole.isReceiving -> stringResource(R.string.interconnect_share_sub_receiving)
            remote.isLanShareActive -> stringResource(R.string.interconnect_share_sub_active)
            remote.isUsbTetherOnlyMode -> stringResource(R.string.interconnect_share_sub_usb_only)
            else -> stringResource(R.string.interconnect_share_sub_idle)
        },
        checked = remote.isLanShareActive && !peerRole.isReceiving,
        onCheckedChange = { enable ->
            if (!status.connected || wifiBusy) return@OpalSwitchRow
            if (enable) {
                val check = OpalPeerCastMutex.validateEnableSending(peerRole.isReceiving, peerRole.peerName)
                if (!check.allowed) {
                    Toast.makeText(ctx, check.reason, Toast.LENGTH_LONG).show()
                    return@OpalSwitchRow
                }
            }
            onSetWifiBusy(true)
            BridgeClient.setWifiStreamEnabledAsync(enable, DEFAULT_OPAL_CAST_PORT, BridgeProtocol.TlsBindScope.ALL) {
                onSetWifiBusy(false)
                val latest = BridgeClient.remoteStatusFlow.value
                OpalPeerDiscovery.syncAdvertise(ctx, latest.isLanShareActive, latest.wifiPort, latest.shortCertFingerprint)
            }
        },
    )

    if (status.connected && remote.isLanShareActive && !peerRole.isReceiving) {
        Spacer(Modifier.height(8.dp))
        LanShareEndpointCard(
            ctx = ctx,
            remote = remote,
            showWebCastQr = showWebCastQr,
            onToggleWebCastQr = onToggleWebCastQr,
        )
        Spacer(Modifier.height(8.dp))
        ReversePairingScanButton(ctx)
    }

    Spacer(Modifier.height(9.dp))
    val usbAdb by UsbAdbSenderController.state.collectAsState()
    val usbAdbSubtitle = when (usbAdb.phase) {
        UsbAdbSenderController.Phase.OFF -> R.string.usb_adb_idle
        UsbAdbSenderController.Phase.WAITING -> R.string.usb_adb_wait
        UsbAdbSenderController.Phase.MULTIPLE -> R.string.usb_adb_multiple
        UsbAdbSenderController.Phase.PERMISSION -> R.string.usb_adb_permission
        UsbAdbSenderController.Phase.AUTHORIZING -> R.string.usb_adb_authorizing
        UsbAdbSenderController.Phase.OPENING -> R.string.usb_adb_opening
        UsbAdbSenderController.Phase.RECEIVING -> R.string.usb_adb_receiving
        UsbAdbSenderController.Phase.CONNECTED -> R.string.usb_adb_connected
        UsbAdbSenderController.Phase.NO_RECEIVER -> R.string.usb_adb_no_receiver
        UsbAdbSenderController.Phase.LAUNCH_FAILED -> R.string.usb_adb_launch_failed
        UsbAdbSenderController.Phase.ERROR -> R.string.usb_adb_error
    }
    OpalSwitchRow(
        title = stringResource(R.string.usb_adb_title),
        subtitle = stringResource(usbAdbSubtitle),
        checked = usbAdb.enabled,
        enabled = usbAdb.enabled || (status.connected && !peerRole.isReceiving),
        onCheckedChange = { UsbAdbSenderController.setEnabled(ctx, it) },
    )
    if (usbAdb.enabled) {
        OpalSwitchRow(
            title = stringResource(R.string.usb_adb_mirror_title),
            subtitle = stringResource(R.string.usb_adb_mirror_subtitle),
            checked = usbAdb.mirror,
            onCheckedChange = { UsbAdbSenderController.setMirror(ctx, it) },
        )
    }

    if (usbTetherEnabled && status.connected && !peerRole.isReceiving) {
        Spacer(Modifier.height(9.dp))
        UsbTetherSenderChannelCard(
            ctx = ctx,
            remote = remote,
            peerRole = peerRole,
            wifiBusy = wifiBusy,
            onSetWifiBusy = onSetWifiBusy,
        )
    }

    if (navController != null) {
        Spacer(Modifier.height(9.dp))
        OpalButton(
            label = stringResource(R.string.nav_header_plugins_title),
            compact = true, filled = false, modifier = Modifier.fillMaxWidth(),
            onClick = { navController.selectedTab = 4 },
        )
    }

    Spacer(Modifier.height(9.dp))
    TrustedPeersCollapsible(
        ctx = ctx,
        connected = status.connected,
        trustedPeers = trustedPeers,
        expanded = trustedPeersExpanded,
        onToggle = onToggleTrustedPeers,
        navController = navController,
    )
}

@Composable
private fun ReversePairingScanButton(ctx: Context) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<Pair<PendingPairingRequest, String>?>(null) }
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val raw = result.data?.getStringExtra(Ipv6QrScanActivity.EXTRA_RESULT)
        if (result.resultCode == Activity.RESULT_OK && Ipv6QrScanActivity.isReverseQr(raw)) {
            val proof = raw!!.substringAfterLast('/')
            busy = true
            scope.launch {
                // The desktop may display the QR while its TLS HELLO is still in flight.
                val request = withContext(Dispatchers.IO) {
                    var match: PendingPairingRequest? = null
                    repeat(10) {
                        match = BridgeClient.findReversePairing(proof)
                        if (match != null) return@withContext match
                        delay(500)
                    }
                    match
                }
                busy = false
                if (request != null) scanned = request to proof
                else Toast.makeText(ctx, ctx.getString(R.string.interconnect_reverse_invalid), Toast.LENGTH_LONG).show()
            }
        }
    }
    OpalButton(
        label = stringResource(R.string.interconnect_reverse_scan),
        compact = true, filled = false, accent = OpalPalette.AccentBlue,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            scanner.launch(Intent(ctx, Ipv6QrScanActivity::class.java).apply {
                putExtra(Ipv6QrScanActivity.EXTRA_REVERSE, true)
                putExtra(Ipv6QrScanActivity.EXTRA_HINT, ctx.getString(R.string.interconnect_reverse_scan_hint))
                putExtra(Ipv6QrScanActivity.EXTRA_ERROR, ctx.getString(R.string.interconnect_ipv6_camera_error))
            })
        },
    )
    scanned?.let { (request, proof) ->
        Dialog(onDismissRequest = { scanned = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            PairingConsentModal(request, qrProof = proof, onResolved = { scanned = null })
        }
    }
}

@Composable
internal fun PublicIpv6QrCard(remote: RemoteStreamStatus, domain: String? = null) {
    var expanded by remember { mutableStateOf(false) }
    // Refresh the current address and expiring one-use invitation only while showing the QR.
    LaunchedEffect(expanded) {
        while (expanded) {
            withContext(Dispatchers.IO) { BridgeClient.refreshRemoteStatus() }
            delay(2_000)
        }
    }
    val link = if (domain == null) {
        Ipv6PairingLink.build(remote.publicIpv6Address, remote.wifiPort, remote.certFingerprint, remote.publicIpv6Invite)
    } else {
        Ipv6PairingLink.buildDomain(domain, remote.wifiPort, remote.certFingerprint, remote.publicIpv6Invite)
    }
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(OpalPalette.ChipFill).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OpalButton(
            label = stringResource(if (expanded) R.string.common_collapse else if (domain != null) R.string.ddns_show_qr else R.string.interconnect_ipv6_show_qr),
            compact = true, filled = false, accent = OpalPalette.AccentBlue,
            modifier = Modifier.fillMaxWidth(),
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            OpalText(text = stringResource(if (domain != null) R.string.ddns_qr_hint else R.string.interconnect_ipv6_qr_hint), fontSize = 11.sp, color = OpalPalette.TextMuted)
            if (link.isNotBlank()) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    OpalQrCodeCard(content = link, qrSize = 220.dp)
                }
            } else {
                OpalText(text = stringResource(R.string.interconnect_public_ipv6_unavailable), fontSize = 11.sp, color = OpalPalette.TextMuted)
            }
        }
    }
}

@Composable
private fun LanShareEndpointCard(
    ctx: Context,
    remote: RemoteStreamStatus,
    showWebCastQr: Boolean,
    onToggleWebCastQr: () -> Unit,
) {
    val port = if (remote.wifiPort > 0) remote.wifiPort else DEFAULT_OPAL_CAST_PORT
    val endpoint = if (remote.lanIp.isNotEmpty()) "${remote.lanIp}:$port" else ":$port"
    val webCastUrl = if (remote.lanIp.isNotEmpty()) {
        WebActivationPolicy.buildWebCastUrl(remote.lanIp, port)
    } else {
        WebActivationPolicy.DEFAULT_WEB_CAST_URL
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderSubtle, RoundedCornerShape(14.dp))
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        CopyableInfoLine(ctx, stringResource(R.string.interconnect_lan_address), endpoint)
        if (remote.shortCertFingerprint.isNotEmpty()) {
            CopyableInfoLine(ctx, stringResource(R.string.interconnect_tls_fingerprint), remote.shortCertFingerprint)
        }
        CopyableInfoLine(ctx, stringResource(R.string.interconnect_web_cast_url), webCastUrl)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onToggleWebCastQr)
                .padding(vertical = 3.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = stringResource(R.string.interconnect_web_qr_title),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = OpalPalette.AccentBlue,
            )
            OpalText(
                text = stringResource(if (showWebCastQr) R.string.common_collapse else R.string.common_expand),
                fontSize = 11.sp,
                color = OpalPalette.TextSecondary,
            )
        }
        AnimatedVisibility(
            visible = showWebCastQr,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalQrCodeCard(content = webCastUrl, qrSize = 160.dp)
                }
                OpalText(
                    text = stringResource(R.string.interconnect_web_qr_hint),
                    fontSize = 11.sp,
                    color = OpalPalette.TextMuted,
                )
            }
        }
    }
}

@Composable
private fun UsbTetherSenderChannelCard(
    ctx: Context,
    remote: RemoteStreamStatus,
    peerRole: OpalPeerCastMutex.CastRoleState,
    wifiBusy: Boolean,
    onSetWifiBusy: (Boolean) -> Unit,
) {
    val usbState = UsbTetherGatewayPolicy.resolveSenderShareState(remote, featureEnabled = true)
    val port = if (remote.wifiPort > 0) remote.wifiPort else DEFAULT_OPAL_CAST_PORT

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(OpalPalette.ChipFill)
            .border(
                0.85.dp,
                if (usbState == UsbTetherGatewayPolicy.SenderShareState.USB_ONLY_ACTIVE) {
                    OpalPalette.AccentCyan.copy(alpha = 0.55f)
                } else {
                    OpalPalette.BorderSubtle
                },
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OpalText(text = stringResource(R.string.interconnect_usb_channel_title), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                OpalStatusBadge(label = "Beta", color = OpalPalette.AccentAmber)
            }
            val (statusLabel, statusColor) = when (usbState) {
                UsbTetherGatewayPolicy.SenderShareState.USB_ONLY_ACTIVE -> stringResource(R.string.interconnect_usb_status_only) to OpalPalette.AccentEmerald
                UsbTetherGatewayPolicy.SenderShareState.REUSING_LAN_SHARE -> stringResource(R.string.interconnect_usb_status_reuse) to OpalPalette.AccentEmerald
                UsbTetherGatewayPolicy.SenderShareState.USB_READY_IDLE -> stringResource(R.string.interconnect_usb_status_ready) to OpalPalette.AccentCyan
                else -> stringResource(R.string.interconnect_usb_status_none) to OpalPalette.TextMuted
            }
            OpalStatusBadge(label = statusLabel, color = statusColor)
        }
        OpalText(
            text = UsbTetherGatewayPolicy.BETA_DISCLAIMER,
            fontSize = 11.sp,
            color = OpalPalette.TextMuted,
            lineHeight = 15.sp,
        )

        if (usbState == UsbTetherGatewayPolicy.SenderShareState.NO_USB_INTERFACE) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpalButton(
                    label = stringResource(R.string.interconnect_usb_open_settings),
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentBlue,
                    onClick = { openTetherSettings(ctx) },
                    modifier = Modifier.weight(1.3f),
                )
                OpalButton(
                    label = stringResource(R.string.interconnect_usb_recheck),
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentCyan,
                    onClick = { Thread({ BridgeClient.refreshRemoteStatus() }, "OpalUsbRefresh").start() },
                    modifier = Modifier.weight(0.8f),
                )
            }
            return@Column
        }

        val ifaceTag = remote.usbTetherInterface.ifBlank { "usb" }
        CopyableInfoLine(ctx, stringResource(R.string.interconnect_usb_addr_label, ifaceTag), "${remote.usbTetherIp}:$port")

        if (usbState == UsbTetherGatewayPolicy.SenderShareState.REUSING_LAN_SHARE) {
            OpalText(
                text = stringResource(R.string.interconnect_usb_reuse_hint),
                fontSize = 11.5.sp,
                color = OpalPalette.TextSecondary,
                lineHeight = 16.sp,
            )
            return@Column
        }

        OpalSwitchRow(
            title = stringResource(R.string.interconnect_usb_only_title),
            subtitle = stringResource(R.string.interconnect_usb_only_sub),
            checked = usbState == UsbTetherGatewayPolicy.SenderShareState.USB_ONLY_ACTIVE,
            onCheckedChange = { enableUsbOnly ->
                if (wifiBusy) return@OpalSwitchRow
                if (enableUsbOnly) {
                    val check = OpalPeerCastMutex.validateEnableSending(peerRole.isReceiving, peerRole.peerName)
                    if (!check.allowed) {
                        Toast.makeText(ctx, check.reason, Toast.LENGTH_LONG).show()
                        return@OpalSwitchRow
                    }
                }
                onSetWifiBusy(true)
                val scope = if (enableUsbOnly) {
                    BridgeProtocol.TlsBindScope.USB_TETHER_ONLY
                } else {
                    BridgeProtocol.TlsBindScope.ALL
                }
                BridgeClient.setWifiStreamEnabledAsync(enableUsbOnly, DEFAULT_OPAL_CAST_PORT, scope) {
                    onSetWifiBusy(false)
                    val latest = BridgeClient.remoteStatusFlow.value
                    OpalPeerDiscovery.syncAdvertise(ctx, latest.isLanShareActive, latest.wifiPort, latest.shortCertFingerprint)
                    if (enableUsbOnly && !latest.isUsbTetherOnlyMode) {
                        Toast.makeText(
                            ctx,
                            ctx.getString(R.string.interconnect_usb_bind_failed),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            },
        )
        if (usbState == UsbTetherGatewayPolicy.SenderShareState.USB_ONLY_ACTIVE &&
            remote.shortCertFingerprint.isNotEmpty()
        ) {
            CopyableInfoLine(ctx, stringResource(R.string.interconnect_tls_fingerprint), remote.shortCertFingerprint)
        }
    }
}

@Composable
private fun TrustedPeersCollapsible(
    ctx: Context,
    connected: Boolean,
    trustedPeers: List<TrustedPeerEntry>,
    expanded: Boolean,
    onToggle: () -> Unit,
    navController: ConsoleNavigationController?,
) {
    val shape = RoundedCornerShape(13.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .consoleSearchAnchor(navController, ConsoleSectionKeys.TRUSTED_PEERS, shape = shape)
            .clip(shape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderHairline, shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                OpalText(
                    text = stringResource(R.string.interconnect_trusted_title),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.TextPrimary,
                )
                OpalText(
                    text = stringResource(R.string.interconnect_trusted_count, trustedPeers.size),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (trustedPeers.isNotEmpty()) OpalPalette.AccentEmerald else OpalPalette.TextMuted,
                )
            }
            OpalText(
                text = stringResource(if (expanded) R.string.common_collapse else R.string.common_expand),
                fontSize = 11.sp,
                color = OpalPalette.TextSecondary,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 11.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                when {
                    !connected -> OpalText(
                        text = stringResource(R.string.interconnect_trusted_need_engine),
                        fontSize = 11.5.sp,
                        color = OpalPalette.TextMuted,
                    )
                    trustedPeers.isEmpty() -> OpalText(
                        text = stringResource(R.string.interconnect_trusted_empty),
                        fontSize = 11.5.sp,
                        color = OpalPalette.TextMuted,
                        lineHeight = 16.sp,
                    )
                    else -> {
                        HostRemoteLinkPermissionRow(ctx)
                        if (trustedPeers.size >= 2) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                OpalButton(
                                    label = stringResource(R.string.interconnect_revoke_all),
                                    accent = OpalPalette.AccentDanger,
                                    filled = false,
                                    compact = true,
                                    onClick = {
                                        BridgeClient.revokeTrustedPeerAsync("*") {
                                            Toast.makeText(ctx, ctx.getString(R.string.interconnect_revoked_all_toast), Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )
                            }
                        }
                        trustedPeers.forEach { peer ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(OpalPalette.GlassPopover.copy(alpha = 0.55f))
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    OpalText(text = peer.clientName, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                    OpalText(
                                        text = peer.clientId,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = OpalPalette.TextMuted,
                                        maxLines = 1,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                OpalButton(
                                    label = stringResource(R.string.interconnect_revoke),
                                    accent = OpalPalette.AccentDanger,
                                    filled = false,
                                    compact = true,
                                    onClick = {
                                        BridgeClient.revokeTrustedPeerAsync(peer.clientId) {
                                            Toast.makeText(ctx, ctx.getString(R.string.interconnect_revoked_one_toast, peer.clientName), Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HostRemoteLinkPermissionRow(ctx: Context) {
    val scope = rememberCoroutineScope()
    OpalButton(label = stringResource(R.string.host_link_permissions), filled = false, compact = true, onClick = {
        scope.launch {
            val targets = withContext(Dispatchers.IO) { BridgeClient.hostShareTargets() }
            if (targets.isEmpty()) {
                Toast.makeText(ctx, R.string.host_share_no_device, Toast.LENGTH_SHORT).show(); return@launch
            }
            android.app.AlertDialog.Builder(ctx).setTitle(R.string.host_link_permissions)
                .setMessage(R.string.host_link_permissions_hint)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    android.app.AlertDialog.Builder(ctx).setTitle(R.string.host_link_permissions)
                        .setMultiChoiceItems(targets.map { "${it.name} · ${it.id.takeLast(8)}" }.toTypedArray(),
                            targets.map { it.remoteLinksAllowed }.toBooleanArray()) { _, index, allowed ->
                            scope.launch {
                                val success = withContext(Dispatchers.IO) { BridgeClient.setHostRemoteLinksAllowed(targets[index], allowed) }
                                if (!success) Toast.makeText(ctx, R.string.host_share_no_device, Toast.LENGTH_SHORT).show()
                            }
                        }.setPositiveButton(android.R.string.ok, null).show()
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
    })
}

@Composable
internal fun InterconnectTvCastTab(
    ctx: Context,
    status: DaemonStatus,
    extDisplay: BridgeService.ExternalDisplayInfo?,
    detectedExtDisplays: List<BridgeService.ExternalDisplayInfo>,
    onOpenActivation: () -> Unit,
    onEnterLandscapeMirrorDesktop: () -> Unit,
    onProjectSpecificDisplay: (Int, ExternalDisplayTransport, Boolean) -> Unit,
) {
    val tvCandidates = detectedExtDisplays.ifEmpty { listOfNotNull(extDisplay) }
    if (tvCandidates.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            tvCandidates.forEach { disp ->
                val transportLbl = WirelessDisplayHelper.formatTransportLabel(disp.transport)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(13.dp))
                        .background(OpalPalette.ChipFill)
                        .border(0.8.dp, OpalPalette.AccentEmerald.copy(alpha = 0.35f), RoundedCornerShape(13.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        OpalText(
                            text = "${disp.name} · $transportLbl",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        OpalText(
                            text = "Display #${disp.displayId} · ${disp.width}×${disp.height} @ ${disp.refreshRateHz}Hz",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OpalPalette.AccentEmerald,
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OpalButton(
                        label = stringResource(R.string.interconnect_project_dex),
                        accent = OpalPalette.AccentEmerald,
                        compact = true,
                        onClick = {
                            if (!status.connected) {
                                onOpenActivation()
                            } else {
                                onProjectSpecificDisplay(
                                    disp.displayId,
                                    disp.transport,
                                    ExternalDisplayPolicy.shouldForcePresentationForManualLaunch(
                                        disp.transport,
                                        disp.isPresentationCapable,
                                    ),
                                )
                            }
                        },
                    )
                }
            }
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(13.dp))
                .background(OpalPalette.ChipFill)
                .padding(horizontal = 13.dp, vertical = 10.dp),
        ) {
            OpalText(
                text = stringResource(R.string.interconnect_tv_empty),
                fontSize = 12.sp,
                color = OpalPalette.TextSecondary,
                lineHeight = 16.5.sp,
            )
        }
    }

    Spacer(Modifier.height(9.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        OpalButton(
            label = stringResource(R.string.interconnect_open_miracast),
            accent = OpalPalette.AccentBlue,
            compact = true,
            onClick = { WirelessDisplayHelper.openSystemWirelessCastSettings(ctx) },
            modifier = Modifier.weight(1f),
        )
        OpalButton(
            label = stringResource(R.string.interconnect_landscape_mirror),
            accent = OpalPalette.AccentCyan,
            filled = false,
            compact = true,
            onClick = {
                if (!status.connected) {
                    onOpenActivation()
                } else {
                    onEnterLandscapeMirrorDesktop()
                }
            },
            modifier = Modifier.weight(1f),
        )
    }

    Spacer(Modifier.height(7.dp))
    OpalText(
        text = stringResource(R.string.interconnect_tv_tips),
        fontSize = 11.sp,
        color = OpalPalette.TextMuted,
        lineHeight = 15.5.sp,
    )
}
