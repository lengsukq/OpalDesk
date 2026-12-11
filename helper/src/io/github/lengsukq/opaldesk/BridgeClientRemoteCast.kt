package io.github.lengsukq.opaldesk

import android.content.Context
import android.os.IBinder
import android.widget.Toast
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.external.ResolutionOutputChannel
import io.github.lengsukq.opaldesk.external.SlotResolutionEvalInput
import io.github.lengsukq.opaldesk.external.SlotResolutionPolicy
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.PairingJsonParser
import io.github.lengsukq.opaldesk.protocol.PendingPairingRequest
import io.github.lengsukq.opaldesk.protocol.RemoteStreamStatus
import io.github.lengsukq.opaldesk.protocol.TrustedPeerEntry
import kotlin.math.roundToInt

internal fun BridgeClient.refreshRemoteStatusImpl(requireFresh: Boolean = false): RemoteStreamStatus {
    val svc = getService()
    if (svc == null) {
        val empty = RemoteStreamStatus()
        _remoteStatusFlow.value = empty
        lastAutoResAppliedRemoteDisplayId = -1
        remoteCustomResolutionOverriddenDisplayId = -1
        return empty
    }
    return transact(svc, BridgeProtocol.Tx.GET_REMOTE_STREAM_STATUS, oneway = false, writeArgs = {}) { r ->
        RemoteStreamStatus(
            connected = r.readInt() != 0,
            sinkType = r.readInt(),
            peerName = r.readString().orEmpty(),
            width = r.readInt(),
            height = r.readInt(),
            fpsX100 = r.readInt(),
            bitrateKbps = r.readInt(),
            wifiEnabled = r.readInt() != 0,
            wifiPort = r.readInt(),
            certFingerprint = r.readString().orEmpty(),
            activeSessionPermanent = r.readInt() != 0,
            trustedCount = r.readInt(),
            lanIp = r.readString().orEmpty(),
            desktopDisplayId = if (r.dataAvail() >= 4) r.readInt() else -1,
            usbTetherIp = if (r.dataAvail() > 0) r.readString().orEmpty() else "",
            usbTetherInterface = if (r.dataAvail() > 0) r.readString().orEmpty() else "",
            tlsBindScope = if (r.dataAvail() >= 4) r.readInt() else BridgeProtocol.TlsBindScope.ALL,
            activeStandalonePackages = if (r.dataAvail() > 0) {
                r.readString().orEmpty()
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            } else {
                emptySet()
            },
            publicIpv6Address = if (r.dataAvail() > 0) r.readString().orEmpty() else "",
            publicIpv6Invite = if (r.dataAvail() > 0) r.readString().orEmpty() else "",
            moonlightEnabled = if (r.dataAvail() >= 4) r.readInt() != 0 else false,
            moonlightActive = if (r.dataAvail() >= 4) r.readInt() != 0 else false,
            publicIpv6PluginAvailable = if (r.dataAvail() >= 4) r.readInt() != 0 else true,
        )
    }?.also { st ->
        _remoteStatusFlow.value = st
        if (!requireFresh) {
            maybeAutoApplyCustomResolutionToRemote(st)
            io.github.lengsukq.opaldesk.cast.BleNearbyService.onRemoteStatusUpdated(st)
        }
    } ?: if (requireFresh) RemoteStreamStatus() else _remoteStatusFlow.value
}

internal fun BridgeClient.usbReverseState(secret: String): Int {
    val svc = getService() ?: return -1
    return transact(svc, BridgeProtocol.Tx.USB_REVERSE_STATE, oneway = false,
        writeArgs = { it.writeString(secret) }) { r -> r.readInt() } ?: -1
}

internal class UsbReverseEndpoint(val port: Int, val fingerprint: String, val secret: String)

internal fun BridgeClient.openUsbReverse(owner: IBinder): UsbReverseEndpoint? {
    val svc = getService() ?: return null
    return transact(svc, BridgeProtocol.Tx.OPEN_USB_REVERSE, oneway = false,
        writeArgs = { it.writeStrongBinder(owner) }) { r ->
        val port = r.readInt()
        val fingerprint = r.readString().orEmpty()
        val secret = r.readString().orEmpty()
        if (port in 1024..65535 &&
            io.github.lengsukq.opaldesk.net.UsbAdbReceiverLaunch.validFingerprint(fingerprint) &&
            io.github.lengsukq.opaldesk.net.UsbAdbReceiverLaunch.validSecret(secret)) {
            UsbReverseEndpoint(port, fingerprint, secret)
        } else null
    }
}

internal fun BridgeClient.closeUsbReverse(secret: String) {
    val svc = getService() ?: return
    transact(svc, BridgeProtocol.Tx.CLOSE_USB_REVERSE, oneway = false,
        writeArgs = { it.writeString(secret) }) { r -> r.readInt() }
    refreshRemoteStatus()
}

internal fun BridgeClient.notifyHostBlackoutDismissedAsyncImpl(token: String) {
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(svc, BridgeProtocol.Tx.HOST_BLACKOUT_DISMISSED, oneway = false, writeArgs = { d ->
            d.writeString(token)
        }) { it.readInt() }
        refreshStatus()
    }
}

internal fun BridgeClient.setPseudoBlackoutModeAsyncImpl(ctx: Context?, enabled: Boolean) {
    bindAppContext(ctx)
    io.github.lengsukq.opaldesk.prefs.CastAndCompanionPrefs.setPseudoBlackoutMode(ctx, enabled)
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(svc, BridgeProtocol.Tx.SET_PSEUDO_BLACKOUT_MODE, oneway = false, writeArgs = { d ->
            d.writeInt(if (enabled) 1 else 0)
        }) { it.readInt() }
    }
}

internal fun BridgeClient.setCastAudioBitrateAsyncImpl(ctx: Context?, bitrate: Int) {
    bindAppContext(ctx)
    val prefs = io.github.lengsukq.opaldesk.prefs.CastAndCompanionPrefs
    prefs.setCastAudioBitrate(ctx, bitrate)
    val normalized = prefs.castAudioBitrateFlow.value
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(svc, BridgeProtocol.Tx.SET_CAST_AUDIO_BITRATE, oneway = false, writeArgs = { d ->
            d.writeInt(normalized)
        }) { it.readInt() }
    }
}

private fun BridgeClient.maybeAutoApplyCustomResolutionToRemote(st: RemoteStreamStatus) {
    if (!st.hasActiveDesktopCast || st.desktopDisplayId <= 0) {
        lastAutoResAppliedRemoteDisplayId = -1
        remoteCustomResolutionOverriddenDisplayId = -1
        return
    }
    if (st.desktopDisplayId == lastAutoResAppliedRemoteDisplayId) return
    lastAutoResAppliedRemoteDisplayId = st.desktopDisplayId
    val ctx = appContext ?: return
    ProfileConfigStore.hydrate(ctx)
    val storeState = ProfileConfigStore.stateFlow.value
    val activeSlot = if (storeState.autoMatchTargetSlot) {
        val target = ProfileConfigStore.resolveDisplayTarget(
            isExternalMonitor = false,
            remoteConnected = true,
            remotePeerName = st.peerName,
        )
        val (matched, changed) = ProfileConfigStore.autoSelectSlotForTarget(ctx, target)
        if (changed) {
            OpalLogStore.i(
                "Slots",
                "Auto-matched OpalCast peer '${st.peerName}' (${target.key}) -> Slot ${matched.id + 1} '${matched.name}'",
            )
            syncProfileToDaemonAsync(matched)
        }
        matched
    } else {
        storeState.workingConfig
    }
    val curHz = (st.fpsX100 / 100f).roundToInt().coerceAtLeast(24)
    val action = SlotResolutionPolicy.evaluate(
        SlotResolutionEvalInput(
            channel = ResolutionOutputChannel.REMOTE_CAST,
            slot = activeSlot,
            currentWidth = st.width,
            currentHeight = st.height,
            currentFps = curHz,
            restoreNativeIfUnset = false,
        ),
    )
    dispatchSlotResolutionAction(
        targetDisplayId = -1,
        action = action,
        slotId = activeSlot.id,
        reason = "remote_connect",
    )
}

internal fun BridgeClient.setWifiStreamEnabledAsyncImpl(
    enabled: Boolean,
    port: Int,
    bindScope: Int,
    onDone: (() -> Unit)?,
) {
    ioExec.execute {
        val svc = getService()
        var failure: String? = if (enabled) "engine_unavailable" else null
        if (svc != null) {
            val result = transact(
                svc,
                BridgeProtocol.Tx.SET_WIFI_STREAM_ENABLED,
                oneway = false,
                writeArgs = { d ->
                    d.writeInt(if (enabled) 1 else 0)
                    d.writeInt(port)
                    d.writeInt(bindScope)
                },
            ) { r ->
                val active = r.readInt() != 0
                r.readInt()
                r.readString()
                if (r.dataAvail() >= 4) r.readInt()
                val error = if (r.dataAvail() > 0) r.readString().orEmpty() else ""
                active to error
            }
            failure = if (enabled && result?.first != true) {
                result?.second?.takeIf { it.isNotEmpty() } ?: "listener_failed"
            } else null
            refreshRemoteStatus()
            refreshPendingPairing()
        }
        val error = failure
        mainHandler.post {
            if (error != null) {
                OpalLogStore.w("WifiShare", "enable_failed reason=$error")
                appContext?.let { ctx ->
                    val message = when (error) {
                        "permission_denied" -> R.string.wifi_share_error_permission
                        "port_in_use" -> R.string.wifi_share_error_port
                        "usb_tether_missing" -> R.string.wifi_share_error_usb
                        "engine_unavailable" -> R.string.wifi_share_error_engine
                        else -> R.string.wifi_share_error_generic
                    }
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                }
            }
            onDone?.invoke()
        }
    }
}

internal fun BridgeClient.refreshTrustedPeersImpl(): List<TrustedPeerEntry> {
    val svc = getService()
    if (svc == null) {
        _trustedPeersFlow.value = emptyList()
        return emptyList()
    }
    val json = transact(svc, BridgeProtocol.Tx.GET_TRUSTED_PEERS, oneway = false, writeArgs = {}) { r ->
        r.readString().orEmpty()
    } ?: "[]"
    return PairingJsonParser.parseTrustedPeers(json).also { _trustedPeersFlow.value = it }
}

internal fun BridgeClient.refreshPendingPairingImpl(): PendingPairingRequest? {
    val svc = getService()
    if (svc == null) {
        _pendingPairingFlow.value = null
        return null
    }
    val json = transact(svc, BridgeProtocol.Tx.GET_PENDING_PAIRING, oneway = false, writeArgs = {}) { r ->
        r.readString().orEmpty()
    } ?: ""
    return PairingJsonParser.parsePending(json).also { _pendingPairingFlow.value = it }
}

internal fun BridgeClient.findReversePairingImpl(proof: String): PendingPairingRequest? {
    if (!proof.matches(Regex("[0-9a-f]{32}"))) return null
    val svc = getService() ?: return null
    val json = transact(svc, BridgeProtocol.Tx.GET_PENDING_PAIRING, oneway = false,
        writeArgs = { it.writeString(proof) }) { it.readString().orEmpty() } ?: return null
    return PairingJsonParser.parsePending(json)?.takeIf { it.requiresQrProof }
}

internal fun BridgeClient.respondToPairingAsyncImpl(
    requestId: String,
    decision: Int,
    ctx: Context?,
    qrProof: String,
    onDone: ((Boolean) -> Unit)?,
) {
    if (ctx != null) {
        BridgeService.updatePairingNotification(ctx, null)
    }
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.RESPOND_PAIRING,
                oneway = false,
                writeArgs = { d ->
                    d.writeString(requestId)
                    d.writeInt(decision)
                    if (qrProof.isNotEmpty()) d.writeString(qrProof)
                },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        val nextPending = refreshPendingPairing()
        if (ctx != null) {
            BridgeService.updatePairingNotification(ctx, nextPending)
        }
        refreshTrustedPeers()
        refreshRemoteStatus()
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.revokeTrustedPeerAsyncImpl(clientId: String, onDone: ((Boolean) -> Unit)?) {
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.REVOKE_TRUSTED_PEER,
                oneway = false,
                writeArgs = { d -> d.writeString(clientId) },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        refreshTrustedPeers()
        refreshRemoteStatus()
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.disconnectRemoteStreamAsyncImpl() {
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(svc, BridgeProtocol.Tx.DISCONNECT_REMOTE_STREAM, oneway = false, writeArgs = {}) { it.readInt() }
        refreshRemoteStatus()
    }
}

internal fun BridgeClient.setRemoteMediaConfigAsyncImpl(
    ctx: Context?,
    micEnabled: Boolean,
    cameraEnabled: Boolean,
    onDone: ((Boolean) -> Unit)?,
) {
    bindAppContext(ctx)
    val curStatus = _statusFlow.value
    val canUseRootCamera = curStatus.connected && curStatus.rootEnhanced
    if (cameraEnabled && !canUseRootCamera) {
        AppPrefs.setRemoteCameraEnabled(ctx, false)
        if (onDone != null) mainHandler.post { onDone(false) }
        return
    }
    val effectiveCamera = cameraEnabled && canUseRootCamera
    AppPrefs.setRemoteMicEnabled(ctx, micEnabled)
    AppPrefs.setRemoteCameraEnabled(ctx, effectiveCamera)
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_REMOTE_MEDIA_CONFIG,
                oneway = false,
                writeArgs = { d ->
                    d.writeInt(if (micEnabled) 1 else 0)
                    d.writeInt(if (effectiveCamera) 1 else 0)
                },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        if (svc != null) {
            val updated = refreshStatus()
            if (!updated.rootEnhanced && effectiveCamera) {
                AppPrefs.setRemoteCameraEnabled(ctx, false)
            }
        }
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.setAudioRouteModeAsyncImpl(
    ctx: Context?,
    mode: Int,
    onDone: ((Boolean) -> Unit)?,
) {
    bindAppContext(ctx)
    val clamped = mode.coerceIn(
        BridgeProtocol.AudioRoute.ALL_TO_DEX,
        BridgeProtocol.AudioRoute.SPLIT_BY_APP,
    )
    AppPrefs.setAudioRouteMode(ctx, clamped)
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_AUDIO_ROUTE_MODE,
                oneway = false,
                writeArgs = { d -> d.writeInt(clamped) },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        if (svc != null) {
            refreshStatus()
        }
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.syncAudioPrefsOnConnectSync(svc: IBinder, ctx: Context) {
    AppPrefs.hydrateFlows(ctx)
    transact(svc, BridgeProtocol.Tx.SET_CAST_AUDIO_BITRATE, oneway = false, writeArgs = { d ->
        d.writeInt(io.github.lengsukq.opaldesk.prefs.CastAndCompanionPrefs.castAudioBitrateFlow.value)
    }) { it.readInt() }
    transact(svc, BridgeProtocol.Tx.SET_PSEUDO_BLACKOUT_MODE, oneway = false, writeArgs = { d ->
        d.writeInt(if (io.github.lengsukq.opaldesk.prefs.CastAndCompanionPrefs.pseudoBlackoutFlow.value) 1 else 0)
    }) { it.readInt() }
    val audioMode = AppPrefs.getAudioRouteMode(ctx)
    transact(svc, BridgeProtocol.Tx.SET_AUDIO_ROUTE_MODE, oneway = false, writeArgs = { d ->
        d.writeInt(audioMode)
    }) { it.readInt() }
    val forceSpeaker = AppPrefs.isForcePhoneSpeakerEnabled(ctx)
    transact(svc, BridgeProtocol.Tx.SET_FORCE_PHONE_SPEAKER, oneway = false, writeArgs = { d ->
        d.writeInt(if (forceSpeaker) 1 else 0)
        d.writeInt(1)
        d.writeInt(if (AppPrefs.preferLocalAudioFlow.value) 1 else 0)
    }) { it.readInt() }
}

internal fun BridgeClient.setForcePhoneSpeakerAsyncImpl(
    ctx: Context?,
    enabled: Boolean,
    persist: Boolean,
    onDone: ((Boolean) -> Unit)?,
) {
    bindAppContext(ctx)
    if (persist) {
        AppPrefs.setForcePhoneSpeakerEnabled(ctx, enabled)
    }
    val preferLocal = AppPrefs.preferLocalAudioFlow.value
    val requestedBinder = currentBinderFast()
    val originGrant = DesktopSessionCoordinator.commandGrant()
    desktopControlExec.execute {
        val svc = requestedBinder?.takeIf { currentBinderFast() === it && DesktopSessionCoordinator.isControlOriginCurrent(originGrant) }
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_FORCE_PHONE_SPEAKER,
                oneway = false,
                writeArgs = { d ->
                    d.writeInt(if (enabled) 1 else 0)
                    d.writeInt(if (persist) 1 else 0)
                    d.writeInt(if (preferLocal) 1 else 0)
                },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        if (svc != null) refreshStatus()
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.injectRemoteTrackpadOnewayImpl(
    action: Int,
    x: Float,
    y: Float,
    hScroll: Float,
    vScroll: Float,
    buttonState: Int,
) {
    inputExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.INJECT_REMOTE_TRACKPAD,
            oneway = true,
            writeArgs = { d ->
                d.writeInt(action)
                d.writeFloat(x)
                d.writeFloat(y)
                d.writeFloat(hScroll)
                d.writeFloat(vScroll)
                d.writeInt(buttonState)
            },
            readReply = { Unit },
        )
    }
}

internal fun BridgeClient.syncNotificationsAsyncImpl(json: String) {
    if (json.isBlank()) return
    companionSyncExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SYNC_NOTIFICATIONS,
            oneway = false,
            writeArgs = { d -> d.writeString(json) },
        ) { it.readInt() }
    }
}

internal fun BridgeClient.syncMediaStateAsyncImpl(json: String) {
    if (json.isBlank()) return
    companionSyncExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SYNC_MEDIA_STATE,
            oneway = false,
            writeArgs = { d -> d.writeString(json) },
        ) { it.readInt() }
    }
}

internal fun BridgeClient.syncCallStateAsyncImpl(callStateJson: String) {
    if (callStateJson.isBlank()) return
    companionSyncExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SYNC_CALL_STATE,
            oneway = false,
            writeArgs = { d -> d.writeString(callStateJson) },
        ) { it.readInt() }
    }
}

internal fun BridgeClient.triggerHotspotSyncImpl(clientId: String, nonceHex: String, hmacHex: String): String {
    val svc = getService()
        ?: return """{"status":"error","ssid":"","gatewayIp":"","port":0,"message":"OpalDesk 多窗引擎未连接"}"""
    return transact(
        svc,
        BridgeProtocol.Tx.TRIGGER_HOTSPOT,
        oneway = false,
        writeArgs = { d ->
            d.writeString(clientId)
            d.writeString(nonceHex)
            d.writeString(hmacHex)
        },
    ) { r ->
        r.readString().orEmpty()
    }?.takeIf { it.isNotBlank() }
        ?: """{"status":"error","ssid":"","gatewayIp":"","port":0,"message":"热点触发 IPC 通信失败"}"""
}
