package io.github.lengsukq.opaldesk.compositor

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore
import io.github.lengsukq.opaldesk.protocol.WindowRect
import kotlin.math.roundToInt

internal val LocalWindowVisualGeometry = staticCompositionLocalOf<WindowVisualGeometryRegistry?> { null }

/** One instance per workspace host. Coordinates are read on demand, including the live GPU layer matrix. */
internal class WindowVisualGeometryRegistry {
    private val nodes = mutableMapOf<Int, LayoutCoordinates>()
    private val contentNodes = mutableMapOf<Int, LayoutCoordinates>()
    var canvasOrigin = Offset.Zero

    fun update(id: Int, coordinates: LayoutCoordinates) { nodes[id] = coordinates }
    fun remove(id: Int) { nodes.remove(id); contentNodes.remove(id) }
    fun updateContent(id: Int, coordinates: LayoutCoordinates) { contentNodes[id] = coordinates }

    /** Use settled renderer geometry, never an estimated header height or animated logical frame. */
    fun directInputBounds(window: CompositorWindow): WindowRect? {
        if (!isSettledForDirectInput(window)) return null
        val node = contentNodes[window.windowId]?.takeIf { it.isAttached } ?: return null
        val a = node.localToRoot(Offset.Zero)
        val b = node.localToRoot(Offset(node.size.width.toFloat(), node.size.height.toFloat()))
        if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite() ||
            kotlin.math.abs(b.x - a.x - node.size.width) > 1f || kotlin.math.abs(b.y - a.y - node.size.height) > 1f) return null
        return WindowRect(a.x.roundToInt(), a.y.roundToInt(), b.x.roundToInt(), b.y.roundToInt()).takeUnless { it.isEmpty }
    }

    fun isSettledForDirectInput(window: CompositorWindow): Boolean {
        if (canvasOrigin != Offset.Zero || WindowCloseMotion.token(window.windowId) != null) return false
        val outer = bounds(window.windowId) ?: return false
        val f = window.frame
        return kotlin.math.abs(outer.left - f.left) <= 1f && kotlin.math.abs(outer.top - f.top) <= 1f &&
            kotlin.math.abs(outer.right - f.right) <= 1f && kotlin.math.abs(outer.bottom - f.bottom) <= 1f
    }

    private fun coordinates(id: Int) = nodes[id]?.takeIf { it.isAttached }

    fun bounds(id: Int): Rect? {
        val node = coordinates(id) ?: return null
        val a = node.localToRoot(Offset.Zero)
        val b = node.localToRoot(Offset(node.size.width.toFloat(), node.size.height.toFloat()))
        if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite()) return null
        return Rect(minOf(a.x,b.x), minOf(a.y,b.y), maxOf(a.x,b.x), maxOf(a.y,b.y))
    }

    fun frameOrLogical(window: CompositorWindow): WindowRect =
        bounds(window.windowId)?.let {
            WindowRect((it.left - canvasOrigin.x).roundToInt(), (it.top - canvasOrigin.y).roundToInt(),
                (it.right - canvasOrigin.x).roundToInt(), (it.bottom - canvasOrigin.y).roundToInt())
        }
            ?: window.frame

    fun dragFrameOrLogical(window: CompositorWindow): WindowRect = frameOrLogical(window).takeIf {
        it.width >= 220 && it.height >= 220
    } ?: window.frame

    fun isOccluded(target: CompositorWindow, localX: Float, localY: Float, visible: List<CompositorWindow>,
        contentHeaderPx: Int? = null): Boolean {
        val contentNode = if (contentHeaderPx != null && target.renderResolutionPinned)
            contentNodes[target.windowId]?.takeIf { it.isAttached } else null
        // During a letterbox layout transition the surface origin is unknown. Fail closed
        // rather than forward a native event to an incorrect underlying window.
        if (contentHeaderPx != null && target.renderResolutionPinned && contentNode == null) return true
        val node = contentNode ?: coordinates(target.windowId)
        val point = node?.localToRoot(Offset(localX, localY - if (contentNode != null) (contentHeaderPx ?: 0) else 0))
        if (point == null || !point.x.isFinite() || !point.y.isFinite()) {
            if (contentHeaderPx != null && target.renderResolutionPinned) return true
            return CompositorGeometry.isPointOccludedByHigherWindow(target, target.frame.left + localX, target.frame.top + localY, visible)
        }
        val pinned = OpalWindowPinStore.currentIds()
        val targetZ = CompositorGeometry.effectiveZOrder(target, pinned)
        return visible.any { other ->
            other.windowId != target.windowId &&
                WindowVisualGeometryPolicy.isHigher(targetZ, target.focused, CompositorGeometry.effectiveZOrder(other, pinned), other.focused) &&
                (bounds(other.windowId) ?: other.frame.toVisualRect().translate(canvasOrigin)).contains(point)
        }
    }
}

internal object WindowVisualGeometryPolicy {
    fun isHigher(targetZ: Int, targetFocused: Boolean, otherZ: Int, otherFocused: Boolean): Boolean =
        otherZ > targetZ || (otherZ == targetZ && otherFocused && !targetFocused)
}

private fun WindowRect.toVisualRect() = Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())

/** Callers supply window-local coordinates, not daemon-space coordinates. */
internal fun WindowVisualGeometryRegistry?.isWindowPointOccluded(
    target: CompositorWindow, localX: Float, localY: Float, visibleWindows: List<CompositorWindow>,
    contentHeaderPx: Int? = null,
): Boolean = this?.isOccluded(target, localX, localY, visibleWindows, contentHeaderPx)
    ?: CompositorGeometry.isPointOccludedByHigherWindow(target, target.frame.left + localX, target.frame.top + localY, visibleWindows)
