package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeMotionTransportRegressionTest {
    @Test fun nativeTransportRemainsSelectedThroughMultitouchAndModeChanges() {
        val state = WindowHoverInputState()
        assertTrue(state.selectNativeContact(0, 100, true))
        assertTrue(state.hasNativeContact(100))
        assertTrue(state.selectNativeContact(5, 100, false))
        assertTrue(state.selectNativeContact(2, 100, false))
        assertTrue(state.selectNativeContact(6, 100, false))
        assertTrue(state.selectNativeContact(1, 100, false))
        assertFalse(state.hasNativeContact(100))
        assertFalse(state.selectNativeContact(2, 100, true))
    }

    @Test fun compatibilityContactCannotSwitchToNativeUntilNextDown() {
        val state = WindowHoverInputState()
        assertFalse(state.selectNativeContact(0, 100, false))
        assertFalse(state.selectNativeContact(2, 100, true))
        assertFalse(state.selectNativeContact(3, 100, true))
        assertTrue(state.selectNativeContact(0, 200, true))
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
