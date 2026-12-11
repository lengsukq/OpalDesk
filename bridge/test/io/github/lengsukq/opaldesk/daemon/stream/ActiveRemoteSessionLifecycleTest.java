package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import static org.junit.Assert.*;

public class ActiveRemoteSessionLifecycleTest {
    private OpalCastCompositorBridge.ActiveRemoteSession session() {
        return new OpalCastCompositorBridge.ActiveRemoteSession(1, 1, false, false, "", "", 0, "");
    }

    @Test public void transitionWaitsForInFlightInput() throws Exception {
        var s = session();
        s.displayId = 10;
        var started = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        Thread transition = new Thread(() -> {
            started.countDown();
            s.beginGeometryTransition();
            entered.countDown();
        });
        synchronized (s.inputStateLock) {
            transition.start();
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(entered.await(50, java.util.concurrent.TimeUnit.MILLISECONDS));
            assertNotNull(s.readInputGeometry());
        }
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
        transition.join(2000);
        assertNull(s.readInputGeometry());
        s.endGeometryTransition();
        assertNotNull(s.readInputGeometry());
    }

    @Test public void geometryIsStableAndInvalidatedByTransition() {
        OpalCastCompositorBridge.ActiveRemoteSession s = session();
        s.displayId = 10;
        s.vdUniqueId = "display-10";
        s.width = 1920;
        s.height = 1080;
        var first = s.readInputGeometry();
        assertNotNull(first);
        assertSame(first, s.readInputGeometry());
        s.beginGeometryTransition();
        s.beginGeometryTransition();
        s.width = 3840;
        s.height = 2160;
        assertNull(s.readInputGeometry());
        assertFalse(s.isInputGeometryCurrent(first));
        s.endGeometryTransition();
        assertNull(s.readInputGeometry());
        s.endGeometryTransition();
        var second = s.readInputGeometry();
        assertTrue(second.generation > first.generation);
        assertEquals(3840, second.streamWidth);
        assertEquals(2160, second.targetHeight);
        assertEquals(1920, second.mapX(1920), 0.001);
        s.claimResourceCleanup();
        assertFalse(s.isInputGeometryCurrent(second));
        assertNull(s.readInputGeometry());
    }

    @Test public void mirrorSnapshotSeparatesStreamAndLogicalDimensions() {
        OpalCastCompositorBridge.ActiveRemoteSession s = session();
        s.displayMode = OpalCastProtocol.DISPLAY_MODE_MIRROR;
        s.width = 1080;
        s.height = 1920;
        s.mirrorSourceWidth = 1440;
        s.mirrorSourceHeight = 2560;
        s.mirrorRotation = 1;
        var g = s.readInputGeometry();
        assertEquals(0, g.displayId);
        assertEquals(1, g.rotation);
        assertEquals(720f, g.mapX(540), .001f);
        assertEquals(1280f, g.mapY(960), .001f);
    }

    @Test public void transportClosedBeforeCleanupStillReleasesExactlyOnce() {
        OpalCastCompositorBridge.ActiveRemoteSession s = session();
        s.closed = true;
        assertTrue(s.claimResourceCleanup());
        assertTrue(s.closed);
        assertFalse(s.claimResourceCleanup());
    }

    @Test public void cleanupCanAlsoCloseAnUncommittedSession() {
        OpalCastCompositorBridge.ActiveRemoteSession s = session();
        assertTrue(s.claimResourceCleanup());
        assertTrue(s.closed);
        assertFalse(s.claimResourceCleanup());
    }

    @Test public void heldKeyKeepsOriginalTargetAcrossFocusChangeAndRepeat() {
        OpalCastCompositorBridge.ActiveRemoteSession s = session();
        OpalCastCompositorBridge.HeldKeyTarget first =
                new OpalCastCompositorBridge.HeldKeyTarget(29, 1, 10, "first", 800, 600, 101);
        s.rememberHeldKeyTarget(first);
        s.rememberHeldKeyTarget(new OpalCastCompositorBridge.HeldKeyTarget(29, 2, 11, "second", 800, 600, 102));
        assertSame(first, s.getHeldKeyTarget(29));
        s.forgetHeldKeyTarget(29);
        assertNull(s.getHeldKeyTarget(29));
        s.closed = true;
        s.rememberHeldKeyTarget(first);
        assertNull(s.getHeldKeyTarget(29));
    }
}
