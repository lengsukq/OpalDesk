package io.github.lengsukq.opaldesk.daemon.stream;

import android.view.KeyEvent;
import org.junit.Test;
import static org.junit.Assert.*;

public class GameStreamDirectKeyPolicyTest {
    @Test public void onlyUnmodifiedTextKeysBypassDesktop() {
        assertTrue(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_A, 0));
        assertTrue(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_9, 0));
        assertFalse(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON));
        assertFalse(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON));
        assertFalse(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_ESCAPE, 0));
        assertFalse(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_BACK, 0));
        assertFalse(RemoteKeyPolicy.isDirectTextKey(KeyEvent.KEYCODE_SHIFT_LEFT, 0));
    }
}
