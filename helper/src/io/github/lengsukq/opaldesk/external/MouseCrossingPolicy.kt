package io.github.lengsukq.opaldesk.external

import kotlin.math.abs

/** Order matches the four physical directions in MouseCrossingSettings, not layout direction. */
internal enum class MonitorSide {
    LEFT, RIGHT, ABOVE, BELOW;

    fun facing(local: Boolean): MonitorSide = if (local) this else when (this) {
        LEFT -> RIGHT
        RIGHT -> LEFT
        ABOVE -> BELOW
        BELOW -> ABOVE
    }
}

/**
 * All samples are *display* logical pixels. Window-local coordinates would incorrectly trigger
 * from a split-screen console or an inset dialog. Time is monotonic Android uptime.
 */
internal class MouseCrossingPolicy(
    private val side: MonitorSide,
    private var layout: DisplayPairLayout = DisplayPairLayout(side),
) {
    private var armed = false
    private var last = -1L
    private var edgeSince = -1L
    private var tangent = 0f
    private var blockedUntil = 0L
    private var pendingTarget: Pair<Float, Float>? = null

    fun updateLayout(newLayout: DisplayPairLayout) {
        layout = newLayout
        cancel()
    }

    /** Mapped entry point on the destination display from the last committed crossing, if known. */
    var lastTargetPoint: Pair<Float, Float>? = null
        private set

    fun cancel() {
        armed = false
        last = -1L
        edgeSince = -1L
        pendingTarget = null
    }

    /** Returns true just once per approach: the owner schedules one delayed check, not a polling loop. */
    fun hover(
        local: Boolean,
        width: Int,
        height: Int,
        x: Float,
        y: Float,
        now: Long,
        otherWidth: Int = -1,
        otherHeight: Int = -1,
    ): Boolean {
        if (width < 100 || height < 100 || !x.isFinite() || !y.isFinite()
            || x < 0 || y < 0 || x >= width || y >= height || now < blockedUntil) {
            cancel()
            return false
        }
        if (now < last || now - last > APPROACH_GAP_MS) cancel()
        last = now
        val face = side.facing(local)
        val verticalEdge = face == MonitorSide.LEFT || face == MonitorSide.RIGHT
        val along = if (verticalEdge) y else x
        val extent = if (verticalEdge) height else width
        val distance = when (face) {
            MonitorSide.LEFT -> x
            MonitorSide.RIGHT -> width - 1f - x
            MonitorSide.ABOVE -> y
            MonitorSide.BELOW -> height - 1f - y
        }
        if (distance >= REARM_PX) {
            armed = true
            edgeSince = -1L
            pendingTarget = null
            return false
        }
        val geometry = if (otherWidth >= 100 && otherHeight >= 100) {
            val hostW = if (local) width else otherWidth
            val hostH = if (local) height else otherHeight
            val extW = if (local) otherWidth else width
            val extH = if (local) otherHeight else height
            DisplayPairLayoutPolicy.resolve(hostW, hostH, extW, extH, layout.copy(side = side))
        } else null
        val insideSeam = if (geometry != null) {
            geometry.containsOnSeam(local, along, CORNER_PX)
        } else {
            along >= CORNER_PX && along < extent - CORNER_PX
        }
        if (!insideSeam || distance > EDGE_PX && edgeSince >= 0) {
            cancel()
            return false
        }
        if (edgeSince >= 0 && abs(along - tangent) > SLIDE_PX) cancel()
        if (!armed || distance > EDGE_PX || edgeSince >= 0) return false
        edgeSince = now
        tangent = along
        pendingTarget = geometry?.mapTargetPoint(local, along)
        return true
    }

    fun commit(now: Long): Boolean {
        if (edgeSince < 0 || now - edgeSince !in DWELL_MS..MAX_DWELL_MS) return false
        lastTargetPoint = pendingTarget
        cancel()
        blockedUntil = now + COOLDOWN_MS
        return true
    }

    companion object {
        const val DWELL_MS = 160L
        private const val MAX_DWELL_MS = 420L
        private const val COOLDOWN_MS = 360L
        private const val APPROACH_GAP_MS = 300L
        private const val EDGE_PX = 2f
        private const val CORNER_PX = 24f
        private const val SLIDE_PX = 12f
        private const val REARM_PX = 26f
    }
}
