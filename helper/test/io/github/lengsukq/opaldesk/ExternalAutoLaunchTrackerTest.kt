package io.github.lengsukq.opaldesk

import io.github.lengsukq.opaldesk.external.ExternalAutoLaunchTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalAutoLaunchTrackerTest {
    @Test
    fun unrelatedVirtualDisplayRemovalDoesNotInvalidatePhysicalLaunch() {
        val tracker = ExternalAutoLaunchTracker()
        val token = tracker.beginLaunch(22, false)
        tracker.onDisplayRemoved(99)
        assertTrue(tracker.isLaunchTokenActive(22, token))
        assertFalse(tracker.isLaunchTokenActive(99, token))
        tracker.onNoPrimaryExternalDisplay()
        assertTrue(tracker.isLaunchTokenActive(22, token))
        assertEquals(-1L, tracker.beginLaunch(22, false))
        tracker.onDisplayRemoved(22)
        assertFalse(tracker.isLaunchTokenActive(22, token))
        assertTrue(tracker.shouldAutoProject(22, true))
    }

    @Test
    fun `user dismissal suppresses subsequent auto-projection and invalidates in-flight tokens until display removed`() {
        val tracker = ExternalAutoLaunchTracker()

        assertTrue(tracker.shouldAutoProject(primaryDisplayId = 2, autoExternalEnabled = true))
        val firstToken = tracker.beginLaunch(displayId = 2, userInitiated = false)
        assertTrue(firstToken > 0L)
        assertTrue(tracker.isLaunchTokenActive(displayId = 2, token = firstToken))
        assertFalse(tracker.shouldAutoProject(primaryDisplayId = 2, autoExternalEnabled = true))

        // User taps Exit DeX -> blocks auto relaunch & invalidates in-flight async/delayed tokens
        tracker.markUserDismissed(displayId = 2)
        assertFalse(tracker.isLaunchTokenActive(displayId = 2, token = firstToken))
        assertFalse(tracker.shouldAutoProject(primaryDisplayId = 2, autoExternalEnabled = true))
        assertEquals(-1L, tracker.beginLaunch(displayId = 2, userInitiated = false))

        // Brief no-primary scan must NOT wipe out explicit user dismissal
        tracker.onNoPrimaryExternalDisplay()
        assertFalse(tracker.shouldAutoProject(primaryDisplayId = 2, autoExternalEnabled = true))

        // Unplugging the external monitor (onDisplayRemoved) resets dismissal for next plug-in
        tracker.onDisplayRemoved(displayId = 2)
        assertTrue(tracker.shouldAutoProject(primaryDisplayId = 2, autoExternalEnabled = true))
    }

    @Test
    fun `manual launch from MainActivity clears user dismissal and escalation without dismiss keeps token active`() {
        val tracker = ExternalAutoLaunchTracker()

        // Manual launch starts projection on displayId=3
        val manualToken = tracker.beginLaunch(displayId = 3, userInitiated = true)
        assertTrue(manualToken > 0L)
        assertTrue(tracker.isLaunchTokenActive(displayId = 3, token = manualToken))
        // Escalation captures currentLaunchToken without dismissing -> token remains active
        assertEquals(manualToken, tracker.currentLaunchToken())
        assertTrue(tracker.isLaunchTokenActive(displayId = 3, token = tracker.currentLaunchToken()))

        // User dismisses while connected -> auto-relaunch blocked
        tracker.markUserDismissed(displayId = 3)
        assertFalse(tracker.isLaunchTokenActive(displayId = 3, token = manualToken))
        assertFalse(tracker.shouldAutoProject(primaryDisplayId = 3, autoExternalEnabled = true))

        // Explicit manual launch from MainActivity overrides dismissal and records active display
        val relaunchToken = tracker.beginLaunch(displayId = 3, userInitiated = true)
        assertTrue(relaunchToken > manualToken)
        assertTrue(tracker.isLaunchTokenActive(displayId = 3, token = relaunchToken))
        // Already projected from MainActivity -> background auto scan doesn't double launch
        assertFalse(tracker.shouldAutoProject(primaryDisplayId = 3, autoExternalEnabled = true))
    }

    @Test
    fun `markUserDismissed with unresolved displayId falls back to lastProjectedDisplayId`() {
        val tracker = ExternalAutoLaunchTracker()
        tracker.beginLaunch(displayId = 4, userInitiated = false)

        tracker.markUserDismissed(displayId = 0)
        assertEquals(4, tracker.snapshotDismissedDisplayId())
        assertFalse(tracker.shouldAutoProject(primaryDisplayId = 4, autoExternalEnabled = true))
    }
}
