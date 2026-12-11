package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import org.junit.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class NativeMotionPassThroughRegressionTest {
    @Test public void nativeInputUsesOriginalEventAndOnlyTheSystemBackend() {
        DaemonConfig config = new DaemonConfig();
        config.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, -1, -1, -1, -1);
        Object original = new Object();
        AtomicInteger system = new AtomicInteger(), uhid = new AtomicInteger();
        InputFallbackDispatcher dispatcher = new InputFallbackDispatcher(config, new InputFallbackDispatcher.BackendAdapter() {
            @Override public boolean isSystemInjectorAvailable() { return true; }
            @Override public boolean injectViaSystem(Object event, int display) {
                assertSame(original, event);
                assertEquals(20, display);
                system.incrementAndGet();
                return true;
            }
            @Override public boolean injectViaUhid(Object event, int display, String uid, int w, int h) {
                uhid.incrementAndGet(); return true;
            }
        });
        assertTrue(dispatcher.dispatchPinned(original, 20, "virtual:20", 1280, 720, false));
        assertEquals(1, system.get());
        assertEquals(0, uhid.get());
    }
    @Test public void mouseWheelAndHoverDoNotRequireContactButEdgesDo() {
        for (int action : new int[]{7, 8, 9, 10}) {
            assertTrue(NativeMotionPolicy.isSupportedAction(action));
            assertTrue(NativeMotionPolicy.isIndependentGeneric(action));
            assertFalse(NativeMotionPolicy.isTerminal(action));
        }
        for (int action : new int[]{0, 1, 2, 3, 5, 6, 11, 12}) {
            assertTrue(NativeMotionPolicy.isSupportedAction(action));
            assertFalse(NativeMotionPolicy.isIndependentGeneric(action));
        }
        assertTrue(NativeMotionPolicy.isButtonEdge(11));
        assertTrue(NativeMotionPolicy.isButtonEdge(12));
        assertTrue(NativeMotionPolicy.isTerminal(1));
        assertTrue(NativeMotionPolicy.isTerminal(3));
        assertFalse(NativeMotionPolicy.isSupportedAction(4));
        assertFalse(NativeMotionPolicy.isSupportedAction(13));
    }

    @Test public void pinnedNativeContinuationNeverSwitchesToUhidAfterSystemRejects() {
        DaemonConfig config = new DaemonConfig();
        config.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, -1, -1, -1, -1);
        AtomicInteger system = new AtomicInteger(), uhid = new AtomicInteger();
        InputFallbackDispatcher dispatcher = new InputFallbackDispatcher(config, new InputFallbackDispatcher.BackendAdapter() {
            @Override public boolean isSystemInjectorAvailable() { return true; }
            @Override public boolean injectViaSystem(Object event, int display) { system.incrementAndGet(); return false; }
            @Override public boolean injectViaUhid(Object event, int display, String uid, int w, int h) {
                uhid.incrementAndGet(); return true;
            }
        });
        Object event = new Object();
        assertFalse(dispatcher.dispatchPinned(event, 20, "virtual:20", 1280, 720, false));
        assertEquals(1, system.get());
        assertEquals(0, uhid.get());
        assertTrue(dispatcher.dispatchPinned(event, 20, "virtual:20", 1280, 720, true));
        assertEquals(1, system.get());
        assertEquals(1, uhid.get());
    }
}
