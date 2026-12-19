package io.github.lengsukq.opaldesk.external

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Axis-aligned rectangle in logical desktop pixels, shared by the crossing seam geometry
 * and the interactive arrangement preview.
 */
internal data class DisplayPairRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = max(0, right - left)
    val height: Int get() = max(0, bottom - top)
    val isEmpty: Boolean get() = width == 0 || height == 0
}

/** Perpendicular alignment presets relative to the host display. */
internal enum class PairAlignment { START, CENTER, END }

/**
 * Relative placement of one wired external display against the host display.
 *
 * [offsetPx] is the perpendicular displacement of the external display's top-left corner from
 * the host display's top-left corner (in logical desktop pixels along the shared edge axis).
 * Using a signed pixel offset preserves staggered/overhanging drag positions while [resolved]
 * always clamps it to guarantee a traversable crossing seam.
 */
internal data class DisplayPairLayout(
    val side: MonitorSide = MonitorSide.RIGHT,
    val alignment: PairAlignment = PairAlignment.CENTER,
    val offsetPx: Int? = null,
) {
    fun withSide(newSide: MonitorSide): DisplayPairLayout =
        copy(side = newSide, offsetPx = null)

    fun withAlignment(newAlignment: PairAlignment): DisplayPairLayout =
        copy(alignment = newAlignment, offsetPx = null)

    fun serialize(): String =
        if (offsetPx != null) "${side.name}|${alignment.name}|$offsetPx"
        else "${side.name}|${alignment.name}"

    companion object {
        val DEFAULT = DisplayPairLayout(MonitorSide.RIGHT, PairAlignment.CENTER, null)

        fun parse(raw: String?): DisplayPairLayout {
            if (raw.isNullOrBlank()) return DEFAULT
            val parts = raw.trim().split('|')
            if (parts.isEmpty()) return DEFAULT
            val side = MonitorSide.entries.firstOrNull { it.name == parts[0] } ?: return DEFAULT
            val alignment = parts.getOrNull(1)
                ?.let { name -> PairAlignment.entries.firstOrNull { it.name == name } }
                ?: PairAlignment.CENTER
            val offset = parts.getOrNull(2)?.toIntOrNull()
            return DisplayPairLayout(side, alignment, offset)
        }
    }
}

/** Resolved 2-display geometry and exact shared crossing seam in logical desktop pixels. */
internal data class DisplayPairGeometry(
    val side: MonitorSide,
    val hostRect: DisplayPairRect,
    val externalRect: DisplayPairRect,
    val hostSeamStart: Int,
    val hostSeamEnd: Int,
    val externalSeamStart: Int,
    val externalSeamEnd: Int,
    val effectiveOffsetPx: Int,
) {
    val unionBounds: DisplayPairRect
        get() = DisplayPairRect(
            left = min(hostRect.left, externalRect.left),
            top = min(hostRect.top, externalRect.top),
            right = max(hostRect.right, externalRect.right),
            bottom = max(hostRect.bottom, externalRect.bottom),
        )

    val seamLengthPx: Int get() = max(0, hostSeamEnd - hostSeamStart)

    fun isVerticalSeam(): Boolean = side == MonitorSide.LEFT || side == MonitorSide.RIGHT

    fun seamRange(local: Boolean): IntRange =
        if (local) hostSeamStart until hostSeamEnd else externalSeamStart until externalSeamEnd

    fun containsOnSeam(local: Boolean, alongPx: Float, cornerMarginPx: Float): Boolean {
        val start = (if (local) hostSeamStart else externalSeamStart).toFloat()
        val end = (if (local) hostSeamEnd else externalSeamEnd).toFloat()
        val span = end - start
        if (span <= 0f) return false
        val safeCorner = cornerMarginPx.coerceAtMost((span - 1f).coerceAtLeast(0f) / 2f)
        return alongPx >= start + safeCorner && alongPx < end - safeCorner
    }

    /**
     * Maps a pointer crossing coordinate along the shared edge from the source display to the
     * corresponding entry coordinate on the target display, clamped inside the target bounds.
     */
    fun mapTargetPoint(fromLocal: Boolean, alongPx: Float): Pair<Float, Float> {
        val srcStart = if (fromLocal) hostSeamStart else externalSeamStart
        val srcEnd = if (fromLocal) hostSeamEnd else externalSeamEnd
        val dstStart = if (fromLocal) externalSeamStart else hostSeamStart
        val dstEnd = if (fromLocal) externalSeamEnd else hostSeamEnd
        val dstRect = if (fromLocal) externalRect else hostRect
        val dstFace = side.facing(!fromLocal)
        val clampedAlong = alongPx.coerceIn(srcStart.toFloat(), (srcEnd - 1).coerceAtLeast(srcStart).toFloat())
        val mappedAlong = (clampedAlong - srcStart + dstStart)
            .coerceIn(dstStart.toFloat(), (dstEnd - 1).coerceAtLeast(dstStart).toFloat())
        return when (dstFace) {
            MonitorSide.LEFT -> 1f to mappedAlong.coerceIn(0f, (dstRect.height - 1).coerceAtLeast(0).toFloat())
            MonitorSide.RIGHT -> (dstRect.width - 2).coerceAtLeast(0).toFloat() to mappedAlong.coerceIn(0f, (dstRect.height - 1).coerceAtLeast(0).toFloat())
            MonitorSide.ABOVE -> mappedAlong.coerceIn(0f, (dstRect.width - 1).coerceAtLeast(0).toFloat()) to 1f
            MonitorSide.BELOW -> mappedAlong.coerceIn(0f, (dstRect.width - 1).coerceAtLeast(0).toFloat()) to (dstRect.height - 2).coerceAtLeast(0).toFloat()
        }
    }
}

/** Pure JVM-testable geometry and drag/snap calculations for a host + external display pair. */
internal object DisplayPairLayoutPolicy {
    const val MIN_SEAM_OVERLAP_PX = 48
    const val SNAP_THRESHOLD_PX = 64

    fun resolve(
        hostW: Int,
        hostH: Int,
        extW: Int,
        extH: Int,
        layout: DisplayPairLayout,
    ): DisplayPairGeometry {
        val safeHostW = hostW.coerceAtLeast(1)
        val safeHostH = hostH.coerceAtLeast(1)
        val safeExtW = extW.coerceAtLeast(1)
        val safeExtH = extH.coerceAtLeast(1)
        val vertical = layout.side == MonitorSide.LEFT || layout.side == MonitorSide.RIGHT
        val hostSpan = if (vertical) safeHostH else safeHostW
        val extSpan = if (vertical) safeExtH else safeExtW
        val minOverlap = min(MIN_SEAM_OVERLAP_PX, min(hostSpan, extSpan))
        val minOffset = -extSpan + minOverlap
        val maxOffset = hostSpan - minOverlap
        val rawOffset = layout.offsetPx ?: alignedOffset(hostSpan, extSpan, layout.alignment)
        val offset = rawOffset.coerceIn(minOffset, maxOffset)

        val hostRect = DisplayPairRect(0, 0, safeHostW, safeHostH)
        val externalRect = when (layout.side) {
            MonitorSide.LEFT -> DisplayPairRect(-safeExtW, offset, 0, offset + safeExtH)
            MonitorSide.RIGHT -> DisplayPairRect(safeHostW, offset, safeHostW + safeExtW, offset + safeExtH)
            MonitorSide.ABOVE -> DisplayPairRect(offset, -safeExtH, offset + safeExtW, 0)
            MonitorSide.BELOW -> DisplayPairRect(offset, safeHostH, offset + safeExtW, safeHostH + safeExtH)
        }

        val overlapStart = max(0, offset)
        val overlapEnd = min(hostSpan, offset + extSpan)
        val extSeamStart = (overlapStart - offset).coerceIn(0, extSpan)
        val extSeamEnd = (overlapEnd - offset).coerceIn(extSeamStart, extSpan)
        return DisplayPairGeometry(
            side = layout.side,
            hostRect = hostRect,
            externalRect = externalRect,
            hostSeamStart = overlapStart,
            hostSeamEnd = overlapEnd,
            externalSeamStart = extSeamStart,
            externalSeamEnd = extSeamEnd,
            effectiveOffsetPx = offset,
        )
    }

    /**
     * Converts a free 2D drag of the external monitor (starting from [startGeometry]'s external
     * origin plus [dxDesktop]/[dyDesktop]) into the nearest valid adjacent side with alignment snap.
     */
    fun layoutFromDrag(
        hostW: Int,
        hostH: Int,
        extW: Int,
        extH: Int,
        startGeometry: DisplayPairGeometry,
        dxDesktop: Float,
        dyDesktop: Float,
    ): DisplayPairLayout {
        val safeHostW = hostW.coerceAtLeast(1)
        val safeHostH = hostH.coerceAtLeast(1)
        val safeExtW = extW.coerceAtLeast(1)
        val safeExtH = extH.coerceAtLeast(1)

        val proposedLeft = (startGeometry.externalRect.left + dxDesktop).roundToInt()
        val proposedTop = (startGeometry.externalRect.top + dyDesktop).roundToInt()
        val proposedCenterX = proposedLeft + safeExtW / 2f
        val proposedCenterY = proposedTop + safeExtH / 2f

        val hostCenterX = safeHostW / 2f
        val hostCenterY = safeHostH / 2f
        val normX = (proposedCenterX - hostCenterX) / ((safeHostW + safeExtW) / 2f)
        val normY = (proposedCenterY - hostCenterY) / ((safeHostH + safeExtH) / 2f)

        val side = if (abs(normX) >= abs(normY)) {
            if (normX < 0f) MonitorSide.LEFT else MonitorSide.RIGHT
        } else {
            if (normY < 0f) MonitorSide.ABOVE else MonitorSide.BELOW
        }
        val vertical = side == MonitorSide.LEFT || side == MonitorSide.RIGHT
        val hostSpan = if (vertical) safeHostH else safeHostW
        val extSpan = if (vertical) safeExtH else safeExtW
        val proposedOffset = if (vertical) proposedTop else proposedLeft

        val startSnap = alignedOffset(hostSpan, extSpan, PairAlignment.START)
        val centerSnap = alignedOffset(hostSpan, extSpan, PairAlignment.CENTER)
        val endSnap = alignedOffset(hostSpan, extSpan, PairAlignment.END)

        val snapped = listOf(
            PairAlignment.CENTER to centerSnap,
            PairAlignment.START to startSnap,
            PairAlignment.END to endSnap,
        ).filter { (_, pos) -> abs(pos - proposedOffset) <= SNAP_THRESHOLD_PX }
            .minByOrNull { (_, pos) -> abs(pos - proposedOffset) }

        return if (snapped != null) {
            DisplayPairLayout(side = side, alignment = snapped.first, offsetPx = null)
        } else {
            val minOverlap = min(MIN_SEAM_OVERLAP_PX, min(hostSpan, extSpan))
            val clamped = proposedOffset.coerceIn(-extSpan + minOverlap, hostSpan - minOverlap)
            DisplayPairLayout(side = side, alignment = PairAlignment.CENTER, offsetPx = clamped)
        }
    }

    fun alignedOffset(hostSpan: Int, extSpan: Int, alignment: PairAlignment): Int = when (alignment) {
        PairAlignment.START -> 0
        PairAlignment.CENTER -> (hostSpan - extSpan) / 2
        PairAlignment.END -> hostSpan - extSpan
    }
}
