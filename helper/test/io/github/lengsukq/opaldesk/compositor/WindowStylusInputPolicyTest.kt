package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowStylusInputPolicyTest {
    @Test
    fun nativeParcelRouteDoesNotSwitchMidGesture() {
        val s = WindowHoverInputState()
        assertTrue(s.selectContactTransport(0, 100L, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertTrue(s.hasNativeContact(100L))
        assertTrue(s.selectContactTransport(5, 100L, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertTrue(s.selectContactTransport(2, 100L, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertFalse(s.selectContactTransport(1, 99L, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertTrue(s.selectContactTransport(1, 100L, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertFalse(s.hasNativeContact(100L))
        assertFalse(s.selectContactTransport(0, 200L, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertFalse(s.selectContactTransport(2, 200L, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertFalse(s.selectContactTransport(3, 200L, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
    }

    @Test
    fun rawScrollIsDeduplicatedAcrossNativeAndCompatibilityObservers() {
        val s = WindowHoverInputState()
        assertTrue(s.claimRawGeneric(8, 100L, 3, 0, 1))
        assertFalse(s.claimRawGeneric(8, 100L, 3, 1, 1))
        assertTrue(s.claimRawGeneric(8, 100L, 3, 0, 1))
        assertTrue(s.claimRawGeneric(8, 100L, 3, 1, 2))
        assertTrue(s.claimRawGeneric(7, 102L, 3, 0, 0))
        assertTrue(s.claimRawGeneric(7, 103L, 3, 0, 0))
    }
    @Test
    fun nativeContactsKeepSourceByDefaultWithoutChangingMouseOrLegacyHover() {
        val p = WindowStylusInputPolicy
        val finger = intArrayOf(p.TOOL_TYPE_FINGER)
        val pen = intArrayOf(p.TOOL_TYPE_STYLUS)
        val mixed = intArrayOf(p.TOOL_TYPE_FINGER, p.TOOL_TYPE_STYLUS)
        assertEquals(p.SOURCE_TOUCHSCREEN, p.resolveNativeContactCandidate(false, finger, p.SOURCE_TOUCHSCREEN, false, false))
        assertEquals(p.SOURCE_STYLUS, p.resolveNativeContactCandidate(false, pen, p.SOURCE_STYLUS, false, false))
        assertEquals(p.SOURCE_TOUCHSCREEN, p.resolveNativeContactCandidate(false, mixed, p.SOURCE_TOUCHSCREEN, false, false))
        assertEquals(p.SOURCE_MOUSE, p.resolveNativeContactCandidate(true, finger, p.SOURCE_TOUCHSCREEN, false, false))
        assertEquals(p.SOURCE_STYLUS or p.SOURCE_TOUCHSCREEN, p.resolveNativeContactCandidate(false, pen, p.SOURCE_STYLUS, true, false))
        assertEquals(p.SOURCE_STYLUS, p.resolveNativeContactCandidate(false, pen, p.SOURCE_STYLUS, true, true))
        val state = WindowHoverInputState()
        assertEquals(p.SOURCE_STYLUS, state.resolveContactSource(0, 10L, p.SOURCE_STYLUS))
        assertEquals(p.SOURCE_STYLUS, state.resolveContactSource(5, 10L, p.SOURCE_TOUCHSCREEN))
        assertEquals(p.SOURCE_STYLUS, state.resolveContactSource(6, 10L, p.SOURCE_TOUCHSCREEN))
        assertEquals(p.SOURCE_STYLUS, state.resolveContactSource(p.ACTION_CANCEL, 10L, p.SOURCE_TOUCHSCREEN))
        assertEquals(p.SOURCE_TOUCHSCREEN, state.resolveContactSource(0, 20L, p.SOURCE_TOUCHSCREEN))
    }

    @Test
    fun mixedContactKeepsSourceUntilGestureEndsAndHoverIsIndependent() {
        val state = WindowHoverInputState()
        val finger = WindowStylusInputPolicy.SOURCE_TOUCHSCREEN
        val pen = WindowStylusInputPolicy.SOURCE_STYLUS
        assertEquals(finger, state.resolveContactSource(0, 100L, finger))
        assertEquals(finger, state.resolveContactSource(5, 100L, pen))
        assertEquals(pen, state.resolveContactSource(WindowStylusInputPolicy.ACTION_HOVER_MOVE, 110L, pen))
        assertEquals(finger, state.resolveContactSource(2, 100L, pen))
        assertEquals(finger, state.resolveContactSource(1, 100L, pen))
        assertEquals(pen, state.resolveContactSource(0, 120L, pen))
    }

    @Test
    fun reentryDoesNotThrottleFirstHoverAndScrollIsDeduplicated() {
        val state = WindowHoverInputState()
        assertTrue(state.tryClaimHover(false, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 100L))
        assertTrue(state.tryClaimHover(false, WindowStylusInputPolicy.ACTION_HOVER_EXIT, 101L))
        assertTrue(state.tryClaimHover(false, WindowStylusInputPolicy.ACTION_HOVER_ENTER, 102L))
        assertTrue(state.tryClaimHover(false, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 103L))
        assertTrue(state.tryClaimScroll(200L))
        assertFalse(state.tryClaimScroll(200L))
        assertTrue(state.tryClaimScroll(201L))
    }

    @Test
    fun hoverExitAndEnterNeverDropOnMatchingMoveTimestamp() {
        val state = WindowHoverInputState()

        assertTrue(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_ENTER, 100L))
        assertTrue(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 100L))
        assertFalse(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 108L))
        assertTrue(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 116L))

        // Critical regression guard: HOVER_EXIT at the exact same timestamp as HOVER_MOVE must not be dropped.
        assertTrue(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_EXIT, 116L))
        // Duplicate HOVER_EXIT from a second dispatch pass at the exact same timestamp is deduplicated.
        assertFalse(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_EXIT, 116L))
        // Subsequent HOVER_ENTER on re-entry is delivered even on the same millisecond.
        assertTrue(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_ENTER, 116L))
    }

    @Test
    fun mouseAndStylusHoverThrottlesAreIndependent() {
        val state = WindowHoverInputState()

        assertTrue(state.tryClaimHover(isStylus = false, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 200L))
        assertTrue(state.tryClaimHover(isStylus = true, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 205L))
        assertFalse(state.tryClaimHover(isStylus = false, WindowStylusInputPolicy.ACTION_HOVER_MOVE, 210L))
    }

    @Test
    fun resolveMotionSourcePreservesTouchscreenForStylusAndEraser() {
        assertEquals(
            WindowStylusInputPolicy.SOURCE_TOUCHSCREEN,
            WindowStylusInputPolicy.resolveMotionSource(
                isMouse = false,
                toolTypes = intArrayOf(WindowStylusInputPolicy.TOOL_TYPE_FINGER),
            ),
        )
        val expectedCombined =
            WindowStylusInputPolicy.SOURCE_TOUCHSCREEN or WindowStylusInputPolicy.SOURCE_STYLUS
        assertEquals(
            expectedCombined,
            WindowStylusInputPolicy.resolveMotionSource(
                isMouse = false,
                toolTypes = intArrayOf(WindowStylusInputPolicy.TOOL_TYPE_STYLUS),
            ),
        )
        assertEquals(
            expectedCombined,
            WindowStylusInputPolicy.resolveMotionSource(
                isMouse = false,
                toolTypes = intArrayOf(
                    WindowStylusInputPolicy.TOOL_TYPE_FINGER,
                    WindowStylusInputPolicy.TOOL_TYPE_STYLUS,
                ),
            ),
        )
        assertEquals(
            expectedCombined,
            WindowStylusInputPolicy.resolveMotionSource(
                isMouse = false,
                toolTypes = intArrayOf(
                    WindowStylusInputPolicy.TOOL_TYPE_FINGER,
                    WindowStylusInputPolicy.TOOL_TYPE_ERASER,
                ),
            ),
        )
        assertEquals(
            WindowStylusInputPolicy.SOURCE_MOUSE,
            WindowStylusInputPolicy.resolveMotionSource(
                isMouse = true,
                toolTypes = intArrayOf(WindowStylusInputPolicy.TOOL_TYPE_MOUSE),
            ),
        )
    }

    @Test
    fun sanitizeForwardedMotionFlagsPreservesOnlyCanceled() {
        val flagObscured = 0x1
        val flagPartiallyObscured = 0x2
        val raw = WindowStylusInputPolicy.FLAG_CANCELED or flagObscured or flagPartiallyObscured or Int.MIN_VALUE
        assertEquals(
            WindowStylusInputPolicy.FLAG_CANCELED,
            WindowStylusInputPolicy.sanitizeForwardedMotionFlags(raw),
        )
        assertEquals(
            0,
            WindowStylusInputPolicy.sanitizeForwardedMotionFlags(flagObscured or flagPartiallyObscured),
        )
    }

    @Test
    fun scaleTouchAxisForDisplayScalesActiveContactAndZerosNonContact() {
        assertEquals(
            18f,
            WindowStylusInputPolicy.scaleTouchAxisForDisplay(
                rawAxis = 12f,
                toolType = WindowStylusInputPolicy.TOOL_TYPE_FINGER,
                actionMasked = 0, // ACTION_DOWN
                avgScale = 1.5f,
            ),
            0.001f,
        )
        assertEquals(
            4f,
            WindowStylusInputPolicy.scaleTouchAxisForDisplay(
                rawAxis = 2f,
                toolType = WindowStylusInputPolicy.TOOL_TYPE_STYLUS,
                actionMasked = 2, // ACTION_MOVE
                avgScale = 2.0f,
            ),
            0.001f,
        )
        assertEquals(
            0f,
            WindowStylusInputPolicy.scaleTouchAxisForDisplay(
                rawAxis = 12f,
                toolType = WindowStylusInputPolicy.TOOL_TYPE_FINGER,
                actionMasked = WindowStylusInputPolicy.ACTION_UP,
                avgScale = 1.5f,
            ),
            0.001f,
        )
        assertEquals(
            0f,
            WindowStylusInputPolicy.scaleTouchAxisForDisplay(
                rawAxis = 12f,
                toolType = WindowStylusInputPolicy.TOOL_TYPE_MOUSE,
                actionMasked = 0,
                avgScale = 1.5f,
            ),
            0.001f,
        )
    }
}
