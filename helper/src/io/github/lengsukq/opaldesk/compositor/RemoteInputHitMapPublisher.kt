package io.github.lengsukq.opaldesk.compositor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.DesktopRenderGrant
import io.github.lengsukq.opaldesk.DesktopSessionCoordinator
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.writeDesktopGrant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The renderer owns overlay visibility and actual surface geometry. Publish only a short lease;
 * no per-input IPC and no independent copy of the desktop's z-order. */
@Composable
internal fun PublishRemoteInputHitMap(grant: DesktopRenderGrant?, window: CompositorWindow?,
    desktopWidth: Int, desktopHeight: Int, geometry: WindowVisualGeometryRegistry, safeBounds: WindowRect,
    blockers: List<CompositorWindow>, pinnedIds: Set<Int>, enabled: Boolean) {
    LaunchedEffect(grant, window?.windowId, window?.displayId, window?.taskId, window?.displayUniqueId,
        window?.contentWidth, window?.contentHeight, window?.frame, window?.presentation,
        window?.zOrder, desktopWidth, desktopHeight, geometry, safeBounds,
        blockers.map { Triple(it.windowId, it.frame, it.zOrder) }, pinnedIds, enabled) {
        if (!enabled || grant == null || grant.remoteDisplayId <= 0 || window == null ||
            desktopWidth <= 0 || desktopHeight <= 0) return@LaunchedEffect
        var published = false
        suspend fun publish(target: CompositorWindow?, bounds: WindowRect? = null) {
            val sampleTime = android.os.SystemClock.uptimeMillis()
            withContext(Dispatchers.IO) {
                if (!DesktopSessionCoordinator.isCurrent(grant)) return@withContext
                BridgeClient.transact(grant.daemon, BridgeProtocol.Tx.REMOTE_INPUT_HIT_MAP, false, { p ->
                    p.writeDesktopGrant(grant)
                    p.writeInt(grant.remoteDisplayId)
                    p.writeInt(if (target != null) 1 else 0)
                    if (target != null && bounds != null) {
                        p.writeInt(desktopWidth); p.writeInt(desktopHeight)
                        p.writeInt(target.windowId); p.writeInt(target.displayId); p.writeInt(target.taskId)
                        p.writeString(target.displayUniqueId)
                        p.writeInt(target.contentWidth); p.writeInt(target.contentHeight)
                        p.writeString(target.presentation)
                        for (rect in listOf(target.frame, bounds, safeBounds)) {
                            p.writeInt(rect.left); p.writeInt(rect.top); p.writeInt(rect.right); p.writeInt(rect.bottom)
                        }
                        p.writeInt(target.zOrder)
                        val targetZ = CompositorGeometry.effectiveZOrder(target, pinnedIds)
                        p.writeInt(blockers.size)
                        for (other in blockers) {
                            p.writeInt(other.windowId)
                            val rect = other.frame
                            p.writeInt(rect.left); p.writeInt(rect.top); p.writeInt(rect.right); p.writeInt(rect.bottom)
                            p.writeInt(other.zOrder)
                            p.writeInt(if (CompositorGeometry.effectiveZOrder(other, pinnedIds) >= targetZ) 1 else 0)
                        }
                        p.writeLong(sampleTime)
                    }
                }) { it.readInt() }
            }
        }
        try {
            while (DesktopSessionCoordinator.isCurrent(grant)) {
                val bounds = geometry.directInputBounds(window)
                if (bounds != null && blockers.size <= 64 && blockers.all(geometry::isSettledForDirectInput) &&
                    LiveWindowPreviewRegistry.isExactInputSurface(window.windowId, grant.remoteDisplayId, bounds)) {
                    published = true
                    publish(window, bounds)
                } else if (published) {
                    publish(null)
                    published = false
                }
                delay(150)
            }
        } finally {
            if (published) withContext(NonCancellable) { publish(null) }
        }
    }
}
