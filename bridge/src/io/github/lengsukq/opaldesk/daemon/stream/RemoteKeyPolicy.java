package io.github.lengsukq.opaldesk.daemon.stream;

import android.view.KeyEvent;

/** Conservative fast path; desktop shortcuts and IME controls remain renderer-owned. */
final class RemoteKeyPolicy {
    private RemoteKeyPolicy() {}
    static boolean isDirectTextKey(int code, int meta) {
        return meta == 0 && ((code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z)
                || (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9));
    }
}
