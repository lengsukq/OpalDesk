package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeMotionTransportRegressionTest {
    @Test fun castProtocolInputsUseWindowEventGenerationWithoutChangingPhysicalInput() {
        assertTrue(isRemoteProtocolInput(true, -1, false))
        assertTrue(isRemoteProtocolInput(true, 0, false))
        assertTrue(isRemoteProtocolInput(true, 42, true))
        assertFalse(isRemoteProtocolInput(true, 42, false))
        assertFalse(isRemoteProtocolInput(false, -1, false))
        for (strict in listOf(false, true)) {
            assertTrue(selectWindowMotionTransport(strict, true, false) == WindowMotionTransport.COMPATIBILITY)
            assertTrue(selectWindowMotionTransport(strict, false, true) == WindowMotionTransport.NATIVE)
        }
    }
    @Test fun systemModeDoesNotReconstructUnavailableOriginalInput() {
        assertTrue(selectWindowMotionTransport(true, false, true) == WindowMotionTransport.NATIVE)
        assertTrue(selectWindowMotionTransport(true, false, false) == WindowMotionTransport.BLOCKED)
        assertTrue(selectWindowMotionTransport(true, true, false) == WindowMotionTransport.COMPATIBILITY)
        assertTrue(selectWindowMotionTransport(false, false, false) == WindowMotionTransport.COMPATIBILITY)
    }

    @Test fun blockedContactCannotBecomeCompatibilityMidGesture() {
        val state = WindowHoverInputState()
        assertTrue(state.selectContactTransport(0, 100, WindowMotionTransport.BLOCKED, true) == WindowMotionTransport.BLOCKED)
        assertTrue(state.selectContactTransport(2, 100, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.BLOCKED)
        assertTrue(state.selectContactTransport(1, 100, WindowMotionTransport.NATIVE) == WindowMotionTransport.BLOCKED)
        assertTrue(state.selectContactTransport(2, 100, WindowMotionTransport.NATIVE, true) == WindowMotionTransport.BLOCKED)
        assertTrue(state.selectContactTransport(0, 200, WindowMotionTransport.NATIVE, true) == WindowMotionTransport.NATIVE)
    }
    @Test fun nativeTransportRemainsSelectedThroughMultitouchAndModeChanges() {
        val state = WindowHoverInputState()
        assertTrue(state.selectContactTransport(0, 100, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertTrue(state.hasNativeContact(100))
        assertTrue(state.selectContactTransport(5, 100, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertTrue(state.selectContactTransport(2, 100, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertTrue(state.selectContactTransport(6, 100, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertTrue(state.selectContactTransport(1, 100, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertFalse(state.hasNativeContact(100))
        assertFalse(state.selectContactTransport(2, 100, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
    }

    @Test fun compatibilityContactCannotSwitchToNativeUntilNextDown() {
        val state = WindowHoverInputState()
        assertFalse(state.selectContactTransport(0, 100, WindowMotionTransport.COMPATIBILITY) == WindowMotionTransport.NATIVE)
        assertFalse(state.selectContactTransport(2, 100, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertFalse(state.selectContactTransport(3, 100, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertTrue(state.selectContactTransport(0, 200, WindowMotionTransport.NATIVE) == WindowMotionTransport.NATIVE)
        assertFalse(state.hasNativeContact(100))
        assertTrue(state.hasNativeContact(200))
    }

    @Test fun duplicateGenericDeliveryDoesNotSuppressDifferentDevicesOrActions() {
        val state = WindowHoverInputState()
        assertTrue(state.claimRawGeneric(8, 100, 3, 0, 1))
        assertFalse(state.claimRawGeneric(8, 100, 3, 1, 1))
        assertTrue(state.claimRawGeneric(8, 100, 3, 0, 1))
        assertTrue(state.claimRawGeneric(8, 100, 3, 1, 2))
        assertTrue(state.claimRawGeneric(7, 100, 3, 0, 0))
        assertTrue(state.claimRawGeneric(7, 100, 4, 1, 0))
        assertTrue(state.claimRawGeneric(7, 101, 4, 1, 0))
    }
}
