package io.github.lengsukq.opaldesk.external

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayPairLayoutTest {
    @Test fun resolvesCenteredAndStaggeredSeamsAcrossMismatchedDisplays() {
        val centeredAbove = DisplayPairLayoutPolicy.resolve(
            hostW = 1600, hostH = 1000, extW = 2560, extH = 1440,
            layout = DisplayPairLayout(MonitorSide.ABOVE, PairAlignment.CENTER),
        )
        assertEquals(0, centeredAbove.hostSeamStart)
        assertEquals(1600, centeredAbove.hostSeamEnd)
        assertEquals(480, centeredAbove.externalSeamStart)
        assertEquals(2080, centeredAbove.externalSeamEnd)
        assertEquals(480f to 1438f, centeredAbove.mapTargetPoint(fromLocal = true, alongPx = 0f))
        assertEquals(1280f to 1438f, centeredAbove.mapTargetPoint(fromLocal = true, alongPx = 800f))
        assertEquals(800f to 1f, centeredAbove.mapTargetPoint(fromLocal = false, alongPx = 1280f))

        // Stagger external display right by 900px so only 700px overlaps along the seam.
        val staggeredRight = DisplayPairLayoutPolicy.resolve(
            hostW = 1600, hostH = 1000, extW = 2560, extH = 1440,
            layout = DisplayPairLayout(MonitorSide.ABOVE, PairAlignment.CENTER, offsetPx = 900),
        )
        assertEquals(900, staggeredRight.hostSeamStart)
        assertEquals(1600, staggeredRight.hostSeamEnd)
        assertEquals(0, staggeredRight.externalSeamStart)
        assertEquals(700, staggeredRight.externalSeamEnd)
        assertFalse(staggeredRight.containsOnSeam(local = true, alongPx = 300f, cornerMarginPx = 24f))
        assertTrue(staggeredRight.containsOnSeam(local = true, alongPx = 1100f, cornerMarginPx = 24f))
        assertFalse(staggeredRight.containsOnSeam(local = false, alongPx = 1200f, cornerMarginPx = 24f))
        assertEquals(100f to 1438f, staggeredRight.mapTargetPoint(fromLocal = true, alongPx = 1000f))
    }

    @Test fun clampsExcessiveOffsetToPreserveMinimumOverlap() {
        val far = DisplayPairLayoutPolicy.resolve(
            hostW = 1000, hostH = 800, extW = 1200, extH = 900,
            layout = DisplayPairLayout(MonitorSide.RIGHT, PairAlignment.CENTER, offsetPx = 5000),
        )
        assertEquals(DisplayPairLayoutPolicy.MIN_SEAM_OVERLAP_PX, far.seamLengthPx)
        assertEquals(800 - DisplayPairLayoutPolicy.MIN_SEAM_OVERLAP_PX, far.hostSeamStart)
        assertEquals(800, far.hostSeamEnd)
    }

    @Test fun dragChangesSideAndSnapsAlignment() {
        val start = DisplayPairLayoutPolicy.resolve(
            hostW = 1000, hostH = 800, extW = 1000, extH = 800,
            layout = DisplayPairLayout(MonitorSide.RIGHT, PairAlignment.CENTER),
        )
        val movedAbove = DisplayPairLayoutPolicy.layoutFromDrag(
            hostW = 1000, hostH = 800, extW = 1000, extH = 800,
            startGeometry = start, dxDesktop = -990f, dyDesktop = -810f,
        )
        assertEquals(MonitorSide.ABOVE, movedAbove.side)
        assertEquals(PairAlignment.CENTER, movedAbove.alignment)
        assertEquals(null, movedAbove.offsetPx)

        val staggered = DisplayPairLayoutPolicy.layoutFromDrag(
            hostW = 1000, hostH = 800, extW = 1000, extH = 800,
            startGeometry = start, dxDesktop = -650f, dyDesktop = -820f,
        )
        assertEquals(MonitorSide.ABOVE, staggered.side)
        assertEquals(350, staggered.offsetPx)
    }

    @Test fun serializesAndParsesRoundTripAndFallsBackOnInvalidInput() {
        val custom = DisplayPairLayout(MonitorSide.LEFT, PairAlignment.END, offsetPx = -240)
        assertEquals(custom, DisplayPairLayout.parse(custom.serialize()))
        val preset = DisplayPairLayout(MonitorSide.BELOW, PairAlignment.START)
        assertEquals(preset, DisplayPairLayout.parse(preset.serialize()))
        assertEquals(DisplayPairLayout.DEFAULT, DisplayPairLayout.parse("BAD|DATA"))
        assertEquals(DisplayPairLayout.DEFAULT, DisplayPairLayout.parse(null))
    }
}
