package io.github.lengsukq.opaldesk.cast

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.ui.NativeImeBridgeView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerCastInputBridgeTest {

    @Test
    fun dispatchPeerCastKeyEventBypassesForwardingWhileAppPickerIsOpen() {
        var superCalled = false
        val consumed = dispatchPeerCastKeyEvent(
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE),
            connected = true,
            imeVisible = false,
            hardwareImeFocused = true,
            showAppPicker = true,
            client = null,
            superDispatch = {
                superCalled = true
                true
            },
        )
        assertTrue(consumed)
        assertTrue("Keys while RemoteAppPickerModal is open must route to superDispatch", superCalled)
    }

    @Test
    fun shouldCommitSegmentDirectlyHonorsRemoteAsciiDirectCommitFlag() {
        assertTrue(NativeImeBridgeView.shouldCommitSegmentDirectly("hello world", preferDirectCommitForAscii = true))
        assertFalse(NativeImeBridgeView.shouldCommitSegmentDirectly("hello world", preferDirectCommitForAscii = false))
        assertTrue(NativeImeBridgeView.shouldCommitSegmentDirectly("你好世界", preferDirectCommitForAscii = false))
        assertTrue(NativeImeBridgeView.shouldCommitSegmentDirectly("a".repeat(65), preferDirectCommitForAscii = false))
        assertFalse(NativeImeBridgeView.shouldCommitSegmentDirectly("", preferDirectCommitForAscii = true))
    }
}
