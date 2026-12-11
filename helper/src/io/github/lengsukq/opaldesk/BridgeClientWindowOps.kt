package io.github.lengsukq.opaldesk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.Surface
import android.view.MotionEvent
import android.view.KeyEvent
import io.github.lengsukq.opaldesk.external.AirMouseDispatchScope
import io.github.lengsukq.opaldesk.external.AirMouseWindowQueue
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.CompositorSceneParser

@Volatile private var airMouseQueueUsed = false
private val airMouseWindowQueue by lazy { AirMouseWindowQueue { BridgeClient.inputExec.execute(it) } }
internal data class IdleMaintenance(val daemon: android.os.IBinder, val epoch: Long) {
    fun service(): android.os.IBinder? = daemon.takeIf {
        BridgeClient.currentBinderFast() === it && DesktopSessionCoordinator.isIdleEpochCurrent(epoch)
    }
}
private data class AirMoveKey(val service: android.os.IBinder?, val generation: Long, val window: Int, val action: Int,
    val downTime: Long, val buttons: Int)

internal fun discardAirMousePendingWindowMoves() {
    if (airMouseQueueUsed) airMouseWindowQueue.discardPendingMoves()
}

internal fun BridgeClient.refreshSceneSnapshotImpl(): CompositorScene {
    val svc = getService() ?: return _sceneFlow.value
    val json = transact(svc, BridgeProtocol.Tx.GET_SCENE_SNAPSHOT, oneway = false, writeArgs = {}) { reply ->
        reply.readString()
    }
    if (!json.isNullOrBlank()) {
        val parsed = CompositorSceneParser.parse(json)
        _sceneFlow.value = parsed
        return parsed
    }
    return _sceneFlow.value
}

internal fun BridgeClient.fetchSecondaryUserAppsJsonImpl(): String {
    val svc = getService() ?: return "[]"
    return transact(svc, BridgeProtocol.Tx.GET_SECONDARY_USER_APPS, oneway = false, writeArgs = {}) { reply ->
        reply.readString().orEmpty()
    }?.takeIf { it.isNotBlank() } ?: "[]"
}

internal fun BridgeClient.openWindowImpl(
    pkg: String,
    activityClass: String,
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
    userId: Int,
    independent: Boolean = false,
    grant: DesktopRenderGrant? = DesktopSessionCoordinator.commandGrant(),
    idle: IdleMaintenance? = null,
    geometryInstanceSlot: Int? = null,
): Int {
    val safeUserId = userId.coerceAtLeast(0)
    val svc = grant?.takeIf { DesktopSessionCoordinator.isCurrent(it) }?.daemon ?: idle?.service() ?: run {
        OpalLogStore.w("IPC", "openWindow($pkg, u=$safeUserId) aborted: daemon not connected")
        return -1
    }
    val winId = transact(
        svc,
        if (geometryInstanceSlot != null) BridgeProtocol.Tx.RESTORE_WINDOW_INSTANCE
        else if (independent) BridgeProtocol.Tx.OPEN_INDEPENDENT_WINDOW else BridgeProtocol.Tx.OPEN_WINDOW,
        oneway = false,
        writeArgs = { d ->
            d.writeDesktopGrant(grant)
            d.writeString(pkg)
            d.writeString(activityClass)
            d.writeInt(left)
            d.writeInt(top)
            d.writeInt(right)
            d.writeInt(bottom)
            d.writeInt(safeUserId)
            if (geometryInstanceSlot != null) {
                d.writeInt(geometryInstanceSlot)
                d.writeInt(if (independent) 1 else 0)
            }
        },
    ) { it.readInt() } ?: -1
    if (winId > 0) {
        OpalLogStore.i("Window", "openWindow($pkg, u=$safeUserId) -> wid=$winId")
        scheduleWindowLifecycleLogSync(delaysMs = longArrayOf(400L), minIntervalMs = 2000L)
    } else {
        OpalLogStore.w("Window", "openWindow($pkg, u=$safeUserId) failed (wid=$winId)")
    }
    return winId
}

internal fun BridgeClient.attachWindowSurfaceImpl(
    grant: DesktopRenderGrant,
    windowId: Int,
    surface: Surface,
    contentW: Int,
    contentH: Int,
    dpi: Int,
    fps: Float,
): Int {
    val svc = currentBinderFast()?.takeIf { it === grant.daemon } ?: run {
        OpalLogStore.w("Surface", "attachWindowSurface(wid=$windowId) aborted: daemon not connected")
        return -1
    }
    val displayId = transact(
        svc,
        BridgeProtocol.Tx.ATTACH_WINDOW_SURFACE,
        oneway = false,
        writeArgs = { d ->
            d.writeStrongBinder(grant.owner)
            d.writeLong(grant.generation)
            d.writeInt(windowId)
            d.writeInt(contentW)
            d.writeInt(contentH)
            d.writeInt(dpi)
            d.writeInt((fps * 100f).toInt())
            d.writeInt(1)
            surface.writeToParcel(d, 0)
        },
    ) { it.readInt() } ?: -1
    if (displayId > 0) {
        OpalLogStore.i("Surface", "attachWindowSurface wid=$windowId -> displayId=$displayId (${contentW}x${contentH}@${dpi}dpi)")
        scheduleWindowLifecycleLogSync(delaysMs = longArrayOf(280L, 1100L), minIntervalMs = 900L)
    } else {
        OpalLogStore.e("Surface", "attachWindowSurface FAILED wid=$windowId (${contentW}x${contentH}@${dpi}dpi)")
    }
    return displayId
}

internal fun BridgeClient.detachWindowSurfaceImpl(grant: DesktopRenderGrant, windowId: Int, releaseDisplay: Boolean): Boolean {
    val svc = currentBinderFast()?.takeIf { it === grant.daemon } ?: return false
    return transact(
        svc,
        BridgeProtocol.Tx.DETACH_WINDOW_SURFACE,
        oneway = false,
        writeArgs = { d ->
            d.writeStrongBinder(grant.owner)
            d.writeLong(grant.generation)
            d.writeInt(windowId)
            d.writeInt(if (releaseDisplay) 1 else 0)
        },
    ) { it.readInt() != 0 } ?: false
}

internal fun BridgeClient.updateWindowFrameAsyncImpl(
    windowId: Int,
    left: Int,
    top: Int,
    right: Int,
    bottom: Int,
    presentation: String,
) {
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    ioExec.execute {
        updateWindowFrameSync(windowId, left, top, right, bottom, presentation, grant)
    }
}

/** Ordered frame update for stage layout transactions; call off the main thread. */
internal fun BridgeClient.updateWindowFrameSync(windowId: Int, left: Int, top: Int, right: Int, bottom: Int, presentation: String,
    grant: DesktopRenderGrant? = DesktopSessionCoordinator.commandGrant(), idle: IdleMaintenance? = null): Boolean {
        val svc = grant?.takeIf { DesktopSessionCoordinator.isCurrent(it) }?.daemon ?: idle?.service() ?: return false
        return transact(
            svc,
            BridgeProtocol.Tx.UPDATE_WINDOW_FRAME,
            oneway = false,
            writeArgs = { d ->
                d.writeDesktopGrant(grant)
                d.writeInt(windowId)
                d.writeInt(left)
                d.writeInt(top)
                d.writeInt(right)
                d.writeInt(bottom)
                d.writeString(presentation)
            },
        ) { it.readInt() != 0 } ?: false
}

internal fun BridgeClient.resizeWindowDisplayOnewayImpl(windowId: Int, contentW: Int, contentH: Int, dpi: Int) {
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    inputExec.execute {
        val svc = grant.takeIf { DesktopSessionCoordinator.isCurrent(it) }?.daemon ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.RESIZE_WINDOW_DISPLAY,
            oneway = true,
            writeArgs = { d ->
                d.writeDesktopGrant(grant)
                d.writeInt(windowId)
                d.writeInt(contentW)
                d.writeInt(contentH)
                d.writeInt(dpi)
            },
            readReply = { Unit },
        )
    }
}

internal fun BridgeClient.sendWindowActionAsyncImpl(windowId: Int, action: Int) {
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
    if (onMain && action == BridgeProtocol.WinAction.CLOSE) {
        if (io.github.lengsukq.opaldesk.compositor.WindowCloseMotion.begin(setOf(windowId)) { onFailure ->
                ioExec.execute {
                    val success = performWindowActionSync(windowId, action, grant)
                    if (!success) onFailure()
                    refreshSceneSnapshot()
                }
            }) return
    }
    if (onMain && action == BridgeProtocol.WinAction.MINIMIZE) {
        sceneFlow.value.visibleWindows.firstOrNull { it.windowId == windowId }?.let {
            io.github.lengsukq.opaldesk.compositor.WindowExitMotionRegistry.capture(it, action)
        }
    }
    ioExec.execute {
        performWindowActionSync(windowId, action, grant)
    }
}

/** Blocking IPC for ordered workspace transactions; callers must dispatch off the UI thread. */
internal fun BridgeClient.performWindowActionSync(windowId: Int, action: Int,
    grant: DesktopRenderGrant? = DesktopSessionCoordinator.commandGrant(), idle: IdleMaintenance? = null): Boolean {
    val svc = grant?.takeIf { DesktopSessionCoordinator.isCurrent(it) }?.daemon ?: idle?.service() ?: return false
    return transact(
        svc,
        BridgeProtocol.Tx.WINDOW_ACTION,
        oneway = false,
        writeArgs = { d ->
            d.writeDesktopGrant(grant)
            d.writeInt(windowId)
            d.writeInt(action)
        },
    ) { it.readInt() != 0 } ?: false
}

/** Transport the actual Android event, including historical samples and arbitrary axes.
 * The event supplied by View/Compose is borrowed; only the owned copy crosses the executor. */
internal fun BridgeClient.injectNativeWindowMotionOneway(
    window: io.github.lengsukq.opaldesk.protocol.CompositorWindow,
    event: MotionEvent,
    viewWidth: Int,
    viewHeight: Int,
    cropTop: Int,
) {
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    val copy = MotionEvent.obtain(event)
    try {
        if (airMouseQueueUsed) airMouseWindowQueue.breakBatch()
        inputExec.execute {
            try {
                val svc = grant.daemon.takeIf { DesktopSessionCoordinator.isCurrent(grant) } ?: return@execute
                transact(svc, BridgeProtocol.Tx.INJECT_NATIVE_WINDOW_MOTION, oneway = true,
                    writeArgs = { d ->
                        d.writeDesktopGrant(grant)
                        d.writeInt(window.windowId)
                        d.writeInt(window.displayId)
                        d.writeInt(window.taskId)
                        d.writeString(window.displayUniqueId)
                        d.writeInt(window.contentWidth)
                        d.writeInt(window.contentHeight)
                        d.writeInt(viewWidth)
                        d.writeInt(viewHeight)
                        d.writeInt(cropTop)
                        copy.writeToParcel(d, 0)
                    }, readReply = { Unit })
            } finally {
                copy.recycle()
            }
        }
    } catch (e: RuntimeException) {
        copy.recycle()
    }
}

internal fun BridgeClient.injectWindowMotionOnewayImpl(
    windowId: Int,
    action: Int,
    downTime: Long,
    eventTime: Long,
    source: Int,
    buttonState: Int,
    actionButton: Int,
    hScroll: Float,
    vScroll: Float,
    pointerIds: IntArray,
    toolTypes: IntArray,
    xs: FloatArray,
    ys: FloatArray,
    pressures: FloatArray,
    motionFlags: Int = 0,
    touchMajors: FloatArray? = null,
    touchMinors: FloatArray? = null,
    penAxes: FloatArray? = null,
    penHistoryTimes: LongArray? = null,
    penHistorySamples: FloatArray? = null,
) {
    val airMouse = AirMouseDispatchScope.active
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    val expectedBinder = grant.daemon
    val send: () -> Unit = send@ {
        val svc = expectedBinder.takeIf { DesktopSessionCoordinator.isCurrent(grant) } ?: return@send
        val count = pointerIds.size
        if (count <= 0) return@send
        transact(
            svc,
            BridgeProtocol.Tx.INJECT_WINDOW_MOTION,
            oneway = !airMouse,
            writeArgs = { d ->
                d.writeDesktopGrant(grant)
                d.writeInt(windowId)
                d.writeInt(action)
                d.writeLong(downTime)
                d.writeLong(eventTime)
                d.writeInt(source)
                d.writeInt(buttonState)
                d.writeInt(actionButton)
                d.writeFloat(hScroll)
                d.writeFloat(vScroll)
                d.writeInt(count)
                for (i in 0 until count) {
                    d.writeInt(pointerIds[i])
                    d.writeInt(toolTypes[i])
                    d.writeFloat(xs[i])
                    d.writeFloat(ys[i])
                    d.writeFloat(pressures[i])
                }
                d.writeInt(motionFlags)
                for (i in 0 until count) {
                    val major = if (touchMajors != null && i < touchMajors.size) touchMajors[i] else 0f
                    val minor = if (touchMinors != null && i < touchMinors.size) touchMinors[i] else 0f
                    d.writeFloat(major)
                    d.writeFloat(minor)
                }
                if (penAxes != null && penAxes.size == count * 3) {
                    for (axis in penAxes) d.writeFloat(axis)
                    if (penHistoryTimes != null && penHistorySamples != null &&
                        penHistoryTimes.size in 1..16 && penHistorySamples.size == penHistoryTimes.size * count * 6) {
                        d.writeInt(penHistoryTimes.size)
                        for (time in penHistoryTimes) d.writeLong(time)
                        for (sample in penHistorySamples) d.writeFloat(sample)
                    }
                }
            },
            readReply = { Unit },
        )
    }
    if (airMouse) {
        airMouseQueueUsed = true
        val masked = action and MotionEvent.ACTION_MASK
        val key = if (masked == MotionEvent.ACTION_MOVE || masked == MotionEvent.ACTION_HOVER_MOVE)
            AirMoveKey(expectedBinder, grant.generation, windowId, masked, if (masked == MotionEvent.ACTION_MOVE) downTime else 0L, buttonState)
        else null
        airMouseWindowQueue.submit(key, send)
    } else {
        // Preserve the existing oneway path for ordinary mouse/trackpad input.
        if (airMouseQueueUsed) airMouseWindowQueue.breakBatch()
        inputExec.execute(send)
    }
}

/** Preserve original Android key times, source, scan code, flags and repeat count. */
internal fun BridgeClient.injectNativeWindowKeyAsync(
    window: io.github.lengsukq.opaldesk.protocol.CompositorWindow,
    event: KeyEvent,
) {
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    val copy = KeyEvent(event)
    inputExec.execute {
        val svc = grant.takeIf { DesktopSessionCoordinator.isCurrent(it) }?.daemon ?: return@execute
        transact(svc, BridgeProtocol.Tx.INJECT_NATIVE_WINDOW_KEY, oneway = true,
            writeArgs = { d ->
                d.writeDesktopGrant(grant)
                d.writeInt(window.windowId)
                d.writeInt(window.displayId)
                d.writeInt(window.taskId)
                d.writeString(window.displayUniqueId)
                copy.writeToParcel(d, 0)
            }, readReply = { Unit })
    }
}

internal fun BridgeClient.injectWindowKeyAsyncImpl(
    windowId: Int,
    action: Int,
    keyCode: Int,
    metaState: Int,
    deviceId: Int,
    scanCode: Int,
    repeatCount: Int,
    expected: io.github.lengsukq.opaldesk.protocol.CompositorWindow? = null,
) {
    val grant = DesktopSessionCoordinator.commandGrant() ?: return
    inputExec.execute {
        val svc = grant.takeIf { DesktopSessionCoordinator.isCurrent(it) }?.daemon ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.INJECT_WINDOW_KEY,
            oneway = true,
            writeArgs = { d ->
                d.writeDesktopGrant(grant)
                d.writeInt(windowId)
                d.writeInt(action)
                d.writeInt(keyCode)
                d.writeInt(metaState)
                d.writeInt(deviceId)
                d.writeInt(scanCode)
                d.writeInt(repeatCount)
                if (expected != null) {
                    d.writeInt(expected.displayId)
                    d.writeInt(expected.taskId)
                    d.writeString(expected.displayUniqueId)
                }
            },
            readReply = { Unit },
        )
    }
}

internal fun BridgeClient.fetchWindowSnapshotBitmapImpl(windowId: Int, snapshotVer: Long): Bitmap? {
    val cacheKey = "$windowId:$snapshotVer"
    snapshotCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
    val svc = getService() ?: return null
    val bytes = transact(
        svc,
        BridgeProtocol.Tx.GET_WINDOW_SNAPSHOT,
        oneway = false,
        writeArgs = { d -> d.writeInt(windowId) },
    ) { it.createByteArray() }
    if (bytes == null || bytes.isEmpty()) return null
    return try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
            snapshotCache.put(cacheKey, bmp)
        }
    } catch (_: Throwable) {
        null
    }
}

internal fun BridgeClient.updateCompositorConfigAsyncImpl(
    inputBackendMode: Int,
    maxVdCount: Int,
    canvasW: Int,
    canvasH: Int,
    canvasDpi: Int,
    dockInsetDp: Int = -1,
    topBarInsetDp: Int = -1,
    leftDockInsetDp: Int = -1,
    rightDockInsetDp: Int = -1,
    resourceMode: Int = -1,
) {
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.UPDATE_COMPOSITOR_CONFIG,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(inputBackendMode)
                d.writeInt(maxVdCount)
                d.writeInt(canvasW)
                d.writeInt(canvasH)
                d.writeInt(canvasDpi)
                d.writeInt(dockInsetDp)
                d.writeInt(topBarInsetDp)
                d.writeInt(leftDockInsetDp)
                d.writeInt(rightDockInsetDp)
                d.writeInt(resourceMode)
            },
        ) { it.readInt() }
        refreshStatus()
        refreshSceneSnapshot()
    }
}

internal fun BridgeClient.closeAllWindowsAsyncImpl(removeTasks: Boolean) {
    val grant = DesktopSessionCoordinator.commandGrant()
    val daemon = currentBinderFast()
    val idleEpoch = DesktopSessionCoordinator.idleEpoch()
    fun submit(onFailure: () -> Unit) {
        ioExec.execute {
            val svc = daemon?.takeIf { currentBinderFast() === it &&
                (if (grant != null) DesktopSessionCoordinator.isCurrent(grant)
                else idleEpoch != null && DesktopSessionCoordinator.isIdleEpochCurrent(idleEpoch)) }
            if (svc == null) {
                onFailure()
                return@execute
            }
            val result = transact(
                svc,
                BridgeProtocol.Tx.CLOSE_ALL_WINDOWS,
                oneway = false,
                writeArgs = { d -> d.writeDesktopGrant(grant); d.writeInt(if (removeTasks) 1 else 0) },
            ) { it.readInt() }
            if (result != 1) onFailure()
            refreshSceneSnapshot()
        }
    }
    val ids = sceneFlow.value.visibleWindows.map { it.windowId }.toSet()
    if (!io.github.lengsukq.opaldesk.compositor.WindowCloseMotion.begin(ids, closeAll = true, submit = ::submit)) submit {}
}

internal fun BridgeClient.restoreSavedLayoutAsyncImpl(
    profile: io.github.lengsukq.opaldesk.prefs.WorkspaceProfileConfig,
    canvasW: Int,
    canvasH: Int,
    onDone: ((Int) -> Unit)?,
) = restoreLayoutWindowsAsync(
    windows = profile.savedLayout,
    canvasW = canvasW,
    canvasH = canvasH,
    onDone = onDone,
)

internal fun BridgeClient.restoreLayoutWindowsAsync(
    windows: List<io.github.lengsukq.opaldesk.prefs.SavedLayoutWindow>,
    canvasW: Int,
    canvasH: Int,
    onDone: ((Int) -> Unit)? = null,
) {
    if (windows.isEmpty()) {
        if (onDone != null) mainHandler.post { onDone(0) }
        return
    }
    val grant = DesktopSessionCoordinator.commandGrant()
    val idle = if (grant == null) currentBinderFast()?.let { daemon ->
        DesktopSessionCoordinator.idleEpoch()?.let { IdleMaintenance(daemon, it) }
    } else null
    ioExec.execute {
        val w = canvasW.coerceAtLeast(360).toFloat()
        val h = canvasH.coerceAtLeast(360).toFloat()
        var restored = 0
        for (entry in windows.sortedBy { it.zOrder }) {
            if (grant != null && !DesktopSessionCoordinator.isCurrent(grant) || grant == null && idle?.service() == null) break
            val l = (entry.leftRatio * w).toInt()
            val t = (entry.topRatio * h).toInt()
            val r = (entry.rightRatio * w).toInt()
            val b = (entry.bottomRatio * h).toInt()
            val winId = openWindowImpl(entry.pkg, entry.activityClass, l, t, r, b, entry.userId,
                independent = entry.independentTask || entry.geometryInstanceSlot > 0,
                grant = grant, idle = idle, geometryInstanceSlot = entry.geometryInstanceSlot)
            if (winId > 0) {
                // Existing windows also need the explicit saved frame, not merely focus.
                if (!updateWindowFrameSync(winId, l, t, r, b, entry.presentation, grant, idle)) continue
                restored++
                if (entry.minimized) {
                    performWindowActionSync(winId, BridgeProtocol.WinAction.MINIMIZE, grant, idle)
                }
            }
        }
        refreshSceneSnapshot()
        if (onDone != null) mainHandler.post { onDone(restored) }
    }
}

internal fun BridgeClient.fetchDaemonLogsImpl(maxLines: Int): String {
    val svc = getService() ?: return ""
    val logs = transact(
        svc,
        BridgeProtocol.Tx.GET_DAEMON_LOGS,
        oneway = false,
        writeArgs = { d -> d.writeInt(maxLines.coerceIn(20, 500)) },
    ) { it.readString().orEmpty() }.orEmpty()
    if (logs.isNotBlank()) {
        OpalLogStore.updateDaemonLogs(logs)
        lastDaemonLogSyncMs = android.os.SystemClock.uptimeMillis()
    }
    return logs
}

internal fun BridgeClient.syncDaemonLogsThrottledLocked(minIntervalMs: Long, maxLines: Int = 350) {
    val now = android.os.SystemClock.uptimeMillis()
    synchronized(daemonLogSyncLock) {
        if (minIntervalMs > 0L && now - lastDaemonLogSyncMs < minIntervalMs) return
        lastDaemonLogSyncMs = now
    }
    fetchDaemonLogs(maxLines)
}

internal fun BridgeClient.scheduleWindowLifecycleLogSync(delaysMs: LongArray, minIntervalMs: Long) {
    val gen = surfaceLogSyncGen.incrementAndGet()
    delaysMs.forEach { delayMs ->
        mainHandler.postDelayed({
            if (surfaceLogSyncGen.get() != gen || !isBinderAliveFast()) return@postDelayed
            ioExec.execute {
                syncDaemonLogsThrottledLocked(minIntervalMs = minIntervalMs, maxLines = 350)
            }
        }, delayMs)
    }
}

internal fun BridgeClient.fetchDaemonLogsAsyncImpl(maxLines: Int, onDone: ((String) -> Unit)?) {
    ioExec.execute {
        val text = fetchDaemonLogs(maxLines)
        if (onDone != null) mainHandler.post { onDone(text) }
    }
}
