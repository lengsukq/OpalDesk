package io.github.lengsukq.opaldesk.external

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalDisplayStabilityPolicyTest {

    @Test
    fun `detects vendor-managed desktop display group flags while preserving clean AOSP flags`() {
        // Motorola Ready For external HDMI flags observed in OPALDESK-2Z: 0x3001cb
        assertTrue(ExternalDisplayStabilityTracker.hasVendorManagedDesktopGroupFlags(0x3001cb))

        // Standard AOSP Pixel desktop display flags (PRESENTATION | TRUSTED | SYS_DEC | OWN_GROUP)
        val cleanAospDesktopFlags = ExternalDisplayPolicy.FLAG_PRESENTATION or 0x0040 or 0x0080 or 0x0100
        assertFalse(ExternalDisplayStabilityTracker.hasVendorManagedDesktopGroupFlags(cleanAospDesktopFlags))

        // Private displays or displays lacking FLAG_PRESENTATION never trigger Presentation mode
        assertFalse(
            ExternalDisplayStabilityTracker.hasVendorManagedDesktopGroupFlags(
                0x3001cb or ExternalDisplayPolicy.FLAG_PRIVATE,
            ),
        )
        assertFalse(
            ExternalDisplayStabilityTracker.hasVendorManagedDesktopGroupFlags(
                0x3001cb and ExternalDisplayPolicy.FLAG_PRESENTATION.inv(),
            ),
        )
    }

    @Test
    fun `latches standard presentation fallback when direct extended display tears down rapidly`() {
        var nowMs = 10_000L
        val tracker = ExternalDisplayStabilityTracker(clockMs = { nowMs }, flapWindowMs = 15_000L)

        // Clean wired monitor starts in Direct Extended mode
        assertFalse(
            tracker.shouldPreferPresentation(
                transport = ExternalDisplayTransport.WIRED,
                projectionModePref = ExternalDisplayPolicy.PROJECTION_MODE_AUTO,
                isPresentationCapable = true,
                displayFlags = 0x1cb,
            ),
        )

        tracker.onDirectExtendedStarted(displayId = 33)
        nowMs += 657L
        assertTrue(tracker.onExternalDisplayRemoved(displayId = 33))
        assertTrue(tracker.isPresentationFallbackLatched())

        // Subsequent re-enumerated displayId=34 automatically switches to standard Presentation
        assertTrue(
            tracker.shouldPreferPresentation(
                transport = ExternalDisplayTransport.WIRED,
                projectionModePref = ExternalDisplayPolicy.PROJECTION_MODE_AUTO,
                isPresentationCapable = true,
                displayFlags = 0x1cb,
            ),
        )

        // Displays lacking FLAG_PRESENTATION still safely refuse Presentation to avoid InvalidDisplayException
        assertFalse(
            tracker.shouldPreferPresentation(
                transport = ExternalDisplayTransport.WIRED,
                projectionModePref = ExternalDisplayPolicy.PROJECTION_MODE_AUTO,
                isPresentationCapable = false,
                displayFlags = 0x3001c3,
            ),
        )
    }

    @Test
    fun `normal user exit or late unplug does not falsely latch presentation fallback`() {
        var nowMs = 1_000L
        val tracker = ExternalDisplayStabilityTracker(clockMs = { nowMs }, flapWindowMs = 15_000L)

        tracker.onDirectExtendedStarted(displayId = 4)
        tracker.onDirectExtendedEndedNormally(displayId = 4)
        nowMs += 200L
        assertFalse(tracker.onExternalDisplayRemoved(displayId = 4))
        assertFalse(tracker.isPresentationFallbackLatched())

        tracker.onDirectExtendedStarted(displayId = 5)
        nowMs += 25_000L
        assertFalse(tracker.onExternalDisplayRemoved(displayId = 5))
        assertFalse(tracker.isPresentationFallbackLatched())
    }
}
