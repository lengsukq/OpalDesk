package io.github.lengsukq.opaldesk

import android.content.Context
import android.os.IBinder
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.external.ResolutionOutputChannel
import io.github.lengsukq.opaldesk.external.SlotResolutionAction
import io.github.lengsukq.opaldesk.external.SlotResolutionEvalInput
import io.github.lengsukq.opaldesk.external.SlotResolutionPolicy
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.prefs.WorkspaceProfileConfig
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.DexImeRuntimeState
import io.github.lengsukq.opaldesk.protocol.DexImeStateParser
import kotlin.math.roundToInt

internal fun BridgeClient.setExternalDisplayModeAsyncImpl(
    displayId: Int,
    width: Int,
    height: Int,
    fps: Float,
    scalingMode: Int,
    onDone: ((Boolean) -> Unit)?,
) {
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_EXTERNAL_DISPLAY_MODE,
                oneway = false,
                writeArgs = { d ->
                    d.writeInt(displayId)
                    d.writeInt(width)
                    d.writeInt(height)
                    d.writeInt((fps * 100f).toInt())
                    d.writeInt(scalingMode)
                },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        if (ok) {
            if (displayId < 0) {
                val activeRemoteId = _remoteStatusFlow.value.desktopDisplayId
                remoteCustomResolutionOverriddenDisplayId =
                    if ((width > 0 || height > 0 || fps > 0f) && activeRemoteId > 0) activeRemoteId else -1
            } else if (displayId > 0) {
                externalNative1To1ActiveDisplayId =
                    if (scalingMode == BridgeProtocol.ExternalScaling.NATIVE_1TO1) displayId else -1
            }
            refreshRemoteStatus()
            refreshStatus()
            BridgeService.requestExternalDisplayRescan(0L)
            BridgeService.requestExternalDisplayRescan(350L)
        }
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.setHostScreenPowerAsyncImpl(screenOn: Boolean, onDone: ((Boolean) -> Unit)?) {
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_HOST_SCREEN_POWER,
                oneway = false,
                writeArgs = { d -> d.writeInt(if (screenOn) 1 else 0) },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        refreshStatus()
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.tryWakeHostScreenFromKeyEventImpl(event: android.view.KeyEvent): Boolean {
    if (!_statusFlow.value.hostScreenOff) return false
    val isWakeKey = when (event.keyCode) {
        android.view.KeyEvent.KEYCODE_VOLUME_UP,
        android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
        android.view.KeyEvent.KEYCODE_POWER,
        android.view.KeyEvent.KEYCODE_WAKEUP -> true
        else -> false
    }
    if (!isWakeKey) return false
    if (event.action == android.view.KeyEvent.ACTION_DOWN) {
        setHostScreenPowerAsync(true)
    }
    return true
}

internal fun BridgeClient.updateDisplayPrefsAsyncImpl(
    targetFps: Int,
    windowDpiScalePct: Int,
    windowSupersampleMode: Int,
) {
    ProfileConfigStore.persistWorkingDisplayPrefs(
        ctx = appContext,
        targetFps = targetFps,
        windowDpiScalePct = windowDpiScalePct,
    )
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.UPDATE_DISPLAY_PREFS,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(targetFps)
                d.writeInt(windowDpiScalePct)
                if (windowSupersampleMode >= 0) {
                    d.writeInt(windowSupersampleMode)
                }
            },
        ) { it.readInt() }
        refreshStatus()
        refreshSceneSnapshot()
    }
}

internal fun BridgeClient.launchExternalDesktopOnDisplayAsyncImpl(
    displayId: Int,
    isWireless: Boolean,
    onDone: ((Boolean) -> Unit)?,
) {
    if (displayId <= 0) {
        if (onDone != null) mainHandler.post { onDone(false) }
        return
    }
    ioExec.execute {
        val svc = getService()
        val ok = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.LAUNCH_EXTERNAL_DESKTOP,
                oneway = false,
                writeArgs = { d ->
                    d.writeInt(displayId)
                    d.writeInt(if (isWireless) 1 else 0)
                },
            ) { it.readInt() != 0 } ?: false
        } else {
            false
        }
        if (onDone != null) mainHandler.post { onDone(ok) }
    }
}

internal fun BridgeClient.setGlobalCustomDpiAsyncImpl(ctx: Context?, globalCustomDpi: Int) {
    bindAppContext(ctx)
    val updated = ProfileConfigStore.setWorkingGlobalCustomDpi(globalCustomDpi)
    val gen = globalDpiGen.incrementAndGet()
    dpiExec.execute {
        if (globalDpiGen.get() != gen) return@execute
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_ADVANCED_DPI_CONFIG,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(updated.globalCustomDpi)
                d.writeInt(0)
                d.writeString("")
            },
        ) { it.readInt() }
        if (globalDpiGen.get() == gen) {
            refreshStatus()
            refreshSceneSnapshot()
        }
    }
}

internal fun BridgeClient.setAppCustomDpiAsyncImpl(ctx: Context?, pkg: String, customDpi: Int) {
    bindAppContext(ctx)
    val clamped = ProfileConfigStore.clampDpiOrAuto(customDpi)
    ProfileConfigStore.setWorkingAppCustomDpi(pkg, clamped)
    val gen = globalDpiGen.incrementAndGet()
    appDpiGenByPkg[pkg] = gen
    dpiExec.execute {
        if (appDpiGenByPkg[pkg] != gen) return@execute
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_APP_CUSTOM_DPI,
            oneway = false,
            writeArgs = { d ->
                d.writeString(pkg)
                d.writeInt(clamped)
            },
        ) { it.readInt() }
        if (appDpiGenByPkg[pkg] == gen) {
            refreshSceneSnapshot()
        }
    }
}

internal fun BridgeClient.syncProfileToDaemonAsyncImpl(
    profile: WorkspaceProfileConfig,
    onDone: (() -> Unit)?,
) {
    ioExec.execute {
        val svc = getService()
        if (svc != null) {
            syncProfileToDaemonSync(svc, profile)
            refreshStatus()
            refreshSceneSnapshot()
        }
        if (onDone != null) mainHandler.post(onDone)
    }
}

internal fun BridgeClient.dispatchSlotResolutionAction(
    targetDisplayId: Int,
    action: SlotResolutionAction,
    slotId: Int,
    reason: String,
) {
    when (action) {
        is SlotResolutionAction.ApplyCustom -> {
            OpalLogStore.i(
                "Slots",
                "Applying Slot ${slotId + 1} custom resolution ${action.spec.width}x${action.spec.height}@${action.spec.fps}Hz " +
                    "(scaling=${action.scalingMode}) [$reason]",
            )
            setExternalDisplayModeAsync(
                displayId = targetDisplayId,
                width = action.spec.width,
                height = action.spec.height,
                fps = action.spec.fps.toFloat(),
                scalingMode = action.scalingMode,
            )
        }
        is SlotResolutionAction.ApplyNative1To1 -> {
            OpalLogStore.i(
                "Slots",
                "Applying Slot ${slotId + 1} 1:1 native ${action.nativeWidth}x${action.nativeHeight} [$reason]",
            )
            setExternalDisplayModeAsync(
                displayId = targetDisplayId,
                width = action.nativeWidth,
                height = action.nativeHeight,
                fps = 0f,
                scalingMode = BridgeProtocol.ExternalScaling.NATIVE_1TO1,
            )
        }
        is SlotResolutionAction.AutoNormalizeNative -> {
            OpalLogStore.i(
                "Slots",
                "Auto-normalizing displayId=$targetDisplayId to native ${action.nativeWidth}x${action.nativeHeight} [$reason]",
            )
            setExternalDisplayModeAsync(
                displayId = targetDisplayId,
                width = action.nativeWidth,
                height = action.nativeHeight,
                fps = 0f,
                scalingMode = BridgeProtocol.ExternalScaling.SMART_AUTO,
            )
        }
        is SlotResolutionAction.RestoreNative -> {
            OpalLogStore.i(
                "Slots",
                "Restoring native/negotiated resolution for Slot ${slotId + 1} (scaling=${action.scalingMode}) [$reason]",
            )
            setExternalDisplayModeAsync(
                displayId = targetDisplayId,
                width = 0,
                height = 0,
                fps = 0f,
                scalingMode = action.scalingMode,
            )
        }
        SlotResolutionAction.NoOp -> Unit
    }
}

internal fun BridgeClient.applySlotResolutionForCurrentOutputImpl(
    slot: WorkspaceProfileConfig,
    ext: BridgeService.ExternalDisplayInfo?,
    remote: io.github.lengsukq.opaldesk.protocol.RemoteStreamStatus,
    previousNative1To1Active: Boolean,
    restoreNativeIfUnset: Boolean,
    reason: String,
) {
    if (!_statusFlow.value.connected) return
    when {
        ext != null -> {
            val action = SlotResolutionPolicy.evaluate(
                SlotResolutionEvalInput(
                    channel = ResolutionOutputChannel.EXTERNAL_DISPLAY,
                    slot = slot,
                    currentWidth = ext.width,
                    currentHeight = ext.height,
                    currentFps = ext.refreshRateHz,
                    nativeWidth = ext.nativeWidth,
                    nativeHeight = ext.nativeHeight,
                    isCustomSizeOverride = ext.isCustomSizeOverride,
                    previousNative1To1Active = previousNative1To1Active ||
                        externalNative1To1ActiveDisplayId == ext.displayId,
                    hasAnisotropyDistortion = ext.hasAnisotropyDistortion,
                    mirrorCollapsed = ext.logicalMirrorCollapsed,
                    restoreNativeIfUnset = restoreNativeIfUnset,
                ),
            )
            dispatchSlotResolutionAction(
                targetDisplayId = ext.displayId,
                action = action,
                slotId = slot.id,
                reason = "${reason}_ext",
            )
        }
        remote.hasActiveDesktopCast -> {
            val curHz = (remote.fpsX100 / 100f).roundToInt().coerceAtLeast(24)
            val isOverridden = remoteCustomResolutionOverriddenDisplayId > 0 &&
                remoteCustomResolutionOverriddenDisplayId == remote.desktopDisplayId
            val action = SlotResolutionPolicy.evaluate(
                SlotResolutionEvalInput(
                    channel = ResolutionOutputChannel.REMOTE_CAST,
                    slot = slot,
                    currentWidth = remote.width,
                    currentHeight = remote.height,
                    currentFps = curHz,
                    isCustomSizeOverride = isOverridden,
                    restoreNativeIfUnset = restoreNativeIfUnset,
                ),
            )
            dispatchSlotResolutionAction(
                targetDisplayId = -1,
                action = action,
                slotId = slot.id,
                reason = "${reason}_cast",
            )
        }
    }
}

internal fun BridgeClient.switchProfileSlotAndApplyDisplayAsyncImpl(
    ctx: Context?,
    slotId: Int,
    onDone: ((WorkspaceProfileConfig) -> Unit)?,
) {
    bindAppContext(ctx)
    val previousSlot = ProfileConfigStore.workingConfig
    val loaded = ProfileConfigStore.loadSlot(ctx, slotId)
    val ext = BridgeService.externalDisplayFlow.value
    val remote = _remoteStatusFlow.value

    applySlotResolutionForCurrentOutputImpl(
        slot = loaded,
        ext = ext,
        remote = remote,
        previousNative1To1Active = previousSlot.externalNative1To1,
        restoreNativeIfUnset = true,
        reason = "manual_switch",
    )

    syncProfileToDaemonAsyncImpl(loaded) {
        onDone?.invoke(loaded)
    }
}

internal fun BridgeClient.syncProfileToDaemonSync(
    svc: IBinder,
    profile: WorkspaceProfileConfig,
) {
    transact(
        svc,
        BridgeProtocol.Tx.UPDATE_COMPOSITOR_CONFIG,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(profile.inputBackendMode)
            d.writeInt(profile.maxVdCount)
            d.writeInt(-1)
            d.writeInt(-1)
            d.writeInt(-1)
        },
    ) { it.readInt() }
    transact(
        svc,
        BridgeProtocol.Tx.UPDATE_DISPLAY_PREFS,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(profile.targetFps)
            d.writeInt(profile.windowDpiScalePct)
        },
    ) { it.readInt() }
    transact(
        svc,
        BridgeProtocol.Tx.SYNC_APP_WINDOW_BOUNDS,
        oneway = false,
        writeArgs = { d -> d.writeString(profile.formatAppBoundsForDaemon()) },
    ) { it.readInt() }
    transact(
        svc,
        BridgeProtocol.Tx.SET_ADVANCED_DPI_CONFIG,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(profile.globalCustomDpi)
            d.writeInt(1)
            d.writeString(profile.formatAppDpisForDaemon())
        },
    ) { it.readInt() }
}

internal fun BridgeClient.pullDaemonWindowBoundsSyncImpl() {
    val svc = getService() ?: return
    val json = transact(svc, BridgeProtocol.Tx.GET_ADVANCED_CONFIG_STATE, oneway = false, writeArgs = {}) {
        it.readString().orEmpty()
    }
    ProfileConfigStore.mergeDaemonBoundsIntoWorking(json)
}

internal fun BridgeClient.pullDaemonWindowBoundsAsyncImpl(onDone: (() -> Unit)?) {
    ioExec.execute {
        pullDaemonWindowBoundsSync()
        if (onDone != null) mainHandler.post(onDone)
    }
}

internal data class PendingExternalMouseTarget(
    val mode: Int,
    val externalDisplayId: Int,
)

internal fun BridgeClient.replayPendingMouseTargetsSync(svc: IBinder) {
    if (localDesktopMousePinned) {
        transact(svc, BridgeProtocol.Tx.SET_MOUSE_TARGET, oneway = false, writeArgs = { d ->
            d.writeInt(BridgeProtocol.MouseTarget.PIN_LOCAL_DISPLAY0)
            d.writeInt(-1)
        }) { it.readInt() }
    }
    val pendingExt = pendingExternalMouseTarget
    if (pendingExt != null && pendingExt.externalDisplayId > android.view.Display.DEFAULT_DISPLAY) {
        transact(svc, BridgeProtocol.Tx.SET_MOUSE_TARGET, oneway = false, writeArgs = { d ->
            d.writeInt(pendingExt.mode)
            d.writeInt(pendingExt.externalDisplayId)
        }) { it.readInt() }
    }
}

internal fun BridgeClient.setMouseTargetAsyncImpl(
    targetMode: Int,
    externalDisplayId: Int,
    onDone: ((Int) -> Unit)?,
) {
    pendingExternalMouseTarget = if (
        externalDisplayId > android.view.Display.DEFAULT_DISPLAY &&
        targetMode != BridgeProtocol.MouseTarget.RELEASE_EXTERNAL
    ) {
        PendingExternalMouseTarget(targetMode, externalDisplayId)
    } else {
        null
    }
    ioExec.execute {
        val svc = getService()
        val bound = if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_MOUSE_TARGET,
                oneway = false,
                writeArgs = { d ->
                    d.writeInt(targetMode)
                    d.writeInt(externalDisplayId)
                },
            ) { r ->
                r.readInt()
                if (r.dataAvail() >= 4) r.readInt() else 0
            } ?: 0
        } else {
            0
        }
        refreshStatus()
        refreshDexImeState()
        if (onDone != null) mainHandler.post { onDone(bound) }
    }
}

internal fun BridgeClient.setLocalDesktopMousePinAsyncImpl(pinned: Boolean) {
    localDesktopMousePinned = pinned
    val mode = if (pinned) {
        BridgeProtocol.MouseTarget.PIN_LOCAL_DISPLAY0
    } else {
        BridgeProtocol.MouseTarget.UNPIN_LOCAL_DISPLAY0
    }
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_MOUSE_TARGET,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(mode)
                d.writeInt(-1)
            },
        ) { it.readInt() }
        refreshDexImeState()
    }
}

internal fun BridgeClient.releaseExternalMouseRoutingAsyncImpl() {
    pendingExternalMouseTarget = null
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_MOUSE_TARGET,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(BridgeProtocol.MouseTarget.RELEASE_EXTERNAL)
                d.writeInt(-1)
            },
        ) { it.readInt() }
        refreshStatus()
        refreshDexImeState()
    }
}

internal fun BridgeClient.onHostTaskRemovedImpl(hasPhysicalExternal: Boolean) {
    localDesktopMousePinned = false
    if (!hasPhysicalExternal) pendingExternalMouseTarget = null
    ioExec.execute {
        val svc = getService() ?: return@execute
        if (_statusFlow.value.hostScreenOff && !_remoteStatusFlow.value.connected && !hasPhysicalExternal) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_HOST_SCREEN_POWER,
                oneway = false,
                writeArgs = { d -> d.writeInt(1) },
            ) { it.readInt() }
        }
        val releaseMode = if (!hasPhysicalExternal && !_remoteStatusFlow.value.connected) {
            BridgeProtocol.MouseTarget.RELEASE_EXTERNAL
        } else {
            BridgeProtocol.MouseTarget.UNPIN_LOCAL_DISPLAY0
        }
        transact(
            svc,
            BridgeProtocol.Tx.SET_MOUSE_TARGET,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(releaseMode)
                d.writeInt(-1)
            },
        ) { it.readInt() }
        refreshStatus()
    }
}

internal fun BridgeClient.setPointerSpeedAsyncImpl(sensitivity: Float) {
    inputExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_POINTER_SPEED,
            oneway = true,
            writeArgs = { d -> d.writeFloat(sensitivity) },
            readReply = { Unit },
        )
    }
}

internal fun BridgeClient.sendLocalImeFocus(
    focused: Boolean,
    hostDisplayId: Int,
    oneway: Boolean,
    onAck: (() -> Unit)?,
) {
    inputExec.execute {
        val svc = getService()
        if (svc != null) {
            transact(
                svc,
                BridgeProtocol.Tx.SET_LOCAL_IME_FOCUS,
                oneway = oneway,
                writeArgs = { d ->
                    d.writeInt(if (focused) 1 else 0)
                    d.writeInt(hostDisplayId.coerceAtLeast(0))
                },
                readReply = { r -> if (!oneway && r.dataAvail() >= 4) r.readInt() else 1 },
            )
        }
        if (onAck != null) {
            mainHandler.post(onAck)
        }
    }
}

internal fun BridgeClient.syncDexImeConfigSync(svc: IBinder, ctx: Context) {
    val displayMode = AppPrefs.getDexImeDisplayMode(ctx)
    val lockedIme = AppPrefs.getDexLockedImeId(ctx)
    val muteOnCast = AppPrefs.isMuteHostImeOnCastEnabled(ctx)
    val hardKbd = AppPrefs.getHardKbdSoftImeMode(ctx)
    val autoBridgeCast = AppPrefs.isAutoBridgeImeOnCastEnabled(ctx)
    transact(svc, BridgeProtocol.Tx.SET_DEX_IME_CONFIG, oneway = false, writeArgs = { d ->
        d.writeInt(displayMode)
        d.writeString(lockedIme)
        d.writeInt(if (muteOnCast) 1 else 0)
        d.writeInt(hardKbd)
        d.writeInt(if (autoBridgeCast) 1 else 0)
    }) { r ->
        r.readInt()
        if (r.dataAvail() > 0) r.readString()
    }
}

internal fun BridgeClient.setDexImeConfigAsyncImpl(
    ctx: Context?,
    displayMode: Int,
    lockedImeId: String,
    muteHostOnCast: Boolean,
    showWithHardKbd: Int,
    autoBridgeImeOnCast: Boolean,
    onDone: ((ok: Boolean, activeImeId: String) -> Unit)?,
) {
    if (ctx != null) {
        AppPrefs.setDexImeDisplayMode(ctx, displayMode)
        AppPrefs.setDexLockedImeId(ctx, lockedImeId)
        AppPrefs.setMuteHostImeOnCastEnabled(ctx, muteHostOnCast)
        AppPrefs.setHardKbdSoftImeMode(ctx, showWithHardKbd)
        AppPrefs.setAutoBridgeImeOnCastEnabled(ctx, autoBridgeImeOnCast)
    }
    ioExec.execute {
        val svc = getService()
        if (svc == null) {
            if (onDone != null) mainHandler.post { onDone(false, "") }
            return@execute
        }
        val result = transact(svc, BridgeProtocol.Tx.SET_DEX_IME_CONFIG, oneway = false, writeArgs = { d ->
            d.writeInt(displayMode)
            d.writeString(lockedImeId.trim())
            d.writeInt(if (muteHostOnCast) 1 else 0)
            d.writeInt(showWithHardKbd)
            d.writeInt(if (autoBridgeImeOnCast) 1 else 0)
        }) { r ->
            val ok = r.readInt() != 0
            val activeIme = if (r.dataAvail() > 0) r.readString().orEmpty() else ""
            ok to activeIme
        }
        refreshDexImeState()
        if (onDone != null) {
            mainHandler.post { onDone(result?.first == true, result?.second.orEmpty()) }
        }
    }
}

internal fun BridgeClient.setDexImeSessionActiveImpl(tag: String, active: Boolean) {
    val wasActive = activeDexSessionTags.isNotEmpty()
    if (active) {
        activeDexSessionTags.add(tag)
    } else {
        activeDexSessionTags.remove(tag)
    }
    val nowActive = activeDexSessionTags.isNotEmpty()
    if (wasActive == nowActive) return
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(svc, BridgeProtocol.Tx.SET_DEX_IME_SESSION_ACTIVE, oneway = false, writeArgs = { d ->
            d.writeInt(if (nowActive) 1 else 0)
        }) { it.readInt() }
        refreshDexImeState()
    }
}

internal fun BridgeClient.refreshDexImeStateImpl(): DexImeRuntimeState {
    val svc = getService()
    if (svc == null) {
        val empty = DexImeRuntimeState()
        _imeStateFlow.value = empty
        return empty
    }
    val json = transact(svc, BridgeProtocol.Tx.GET_SYSTEM_IME_STATE, oneway = false, writeArgs = {}) { r ->
        r.readString().orEmpty()
    }
    return DexImeStateParser.parse(json).also { _imeStateFlow.value = it }
}

internal fun BridgeClient.refreshDexImeStateAsyncImpl(onDone: ((DexImeRuntimeState) -> Unit)?) {
    ioExec.execute {
        val state = refreshDexImeState()
        if (onDone != null) mainHandler.post { onDone(state) }
    }
}

internal fun BridgeClient.notifyBridgeImeEventAsyncImpl(
    eventType: Int,
    imeDisplayId: Int,
    inputType: Int,
    pkg: String,
    onYieldResult: ((String) -> Unit)?,
) {
    inputExec.execute {
        val svc = getService()
        if (svc == null) {
            if (onYieldResult != null) mainHandler.post { onYieldResult("") }
            return@execute
        }
        val oneway = onYieldResult == null && eventType != BridgeProtocol.BridgeImeEvent.YIELD_TO_DISPLAY0
        val yieldedImeId = transact(
            svc,
            BridgeProtocol.Tx.NOTIFY_BRIDGE_IME_EVENT,
            oneway = oneway,
            writeArgs = { d ->
                d.writeInt(eventType)
                d.writeInt(imeDisplayId)
                d.writeInt(inputType)
                d.writeString(pkg)
            },
        ) { r ->
            if (!oneway) {
                r.readInt()
                if (r.dataAvail() > 0) r.readString().orEmpty() else ""
            } else {
                ""
            }
        }.orEmpty()
        if (eventType == BridgeProtocol.BridgeImeEvent.YIELD_TO_DISPLAY0) {
            ioExec.execute { refreshDexImeState() }
        }
        if (onYieldResult != null) {
            mainHandler.post { onYieldResult(yieldedImeId) }
        }
    }
}
