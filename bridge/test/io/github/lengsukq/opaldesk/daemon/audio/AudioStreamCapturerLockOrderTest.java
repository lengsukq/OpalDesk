package io.github.lengsukq.opaldesk.daemon.audio;

import io.github.lengsukq.opaldesk.daemon.stream.OpalCastProtocol;

import org.junit.Test;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class AudioStreamCapturerLockOrderTest {

    @Test
    public void stateChangeCallbackInvokedStrictlyOutsideInternalLock() {
        final AudioStreamCapturer[] ref = new AudioStreamCapturer[1];
        AtomicBoolean lockHeldDuringCallback = new AtomicBoolean(false);
        AtomicInteger callbackCount = new AtomicInteger(0);

        AudioStreamCapturer capturer = new AudioStreamCapturer(null, new AudioStreamCapturer.AudioListener() {
            @Override
            public void onAudioConfig(OpalCastProtocol.AudioConfig config, long timestampUs) {}

            @Override
            public void onAudioFrame(byte[] aacAu, long timestampUs) {}

            @Override
            public void onAudioStateChanged(boolean active) {
                callbackCount.incrementAndGet();
                if (ref[0] != null && ref[0].isLockHeldByCurrentThread()) {
                    lockHeldDuringCallback.set(true);
                }
            }
        });
        ref[0] = capturer;

        // In JVM unit tests AudioRecord is unimplemented -> start() fails gracefully and notifies inactive.
        assertFalse(capturer.start(false, Collections.emptyList()));
        assertEquals(1, callbackCount.get());
        assertFalse("onAudioStateChanged MUST NOT execute while AudioStreamCapturer.lock is held (AB-BA deadlock guard)",
                lockHeldDuringCallback.get());
    }
}
