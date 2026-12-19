package io.github.lengsukq.opaldesk.daemon.ipc;

import io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;

import static io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol.*;
import static io.github.lengsukq.opaldesk.daemon.ipc.BridgeTransactionPolicy.*;
import static org.junit.Assert.*;

public class BridgeTransactionPolicyTest {
    @Test public void allDeclaredTransactionsAreRoutedAndHolesStayUnassigned() throws Exception {
        Set<Integer> declared = new HashSet<>();
        for (Field field : BridgeProtocol.class.getDeclaredFields()) {
            if (!field.getName().startsWith("TX_")) continue;
            int code = field.getInt(null);
            assertTrue(field.getName(), declared.add(code));
            assertNotNull(field.getName(), forCode(code));
        }
        for (int code = 0; code <= TX_MOUSE_CROSSING_GLOBAL; ++code) {
            assertEquals("TX " + code, declared.contains(code), forCode(code) != null);
        }
        for (int code : new int[] { -1, 12, 60, 83, 84, Integer.MAX_VALUE }) {
            assertNull("retired or reserved " + code, forCode(code));
        }
    }

    @Test public void windowPrefixIdleAndDenialMatchTheHelperWireContract() {
        Set<Integer> grants = Set.of(TX_ATTACH_WINDOW_SURFACE, TX_DETACH_WINDOW_SURFACE,
                TX_OPEN_WINDOW, TX_OPEN_INDEPENDENT_WINDOW, TX_RESTORE_WINDOW_INSTANCE,
                TX_UPDATE_WINDOW_FRAME, TX_WINDOW_ACTION, TX_CLOSE_ALL_WINDOWS,
                TX_RESIZE_WINDOW_DISPLAY, TX_PREPARE_WIDGET_ACTION, TX_AUTOMATION_TAP,
                TX_INJECT_WINDOW_KEY, TX_INJECT_WINDOW_MOTION, TX_INJECT_NATIVE_WINDOW_KEY,
                TX_INJECT_NATIVE_WINDOW_MOTION, TX_REMOTE_INPUT_HIT_MAP, TX_WORKSPACE_REPLAY, TX_OPEN_STAGE_WINDOW, TX_MOUSE_CROSSING, TX_VIRTUAL_GAMEPAD, TX_MOUSE_CROSSING_GLOBAL);
        Set<Integer> idle = Set.of(TX_OPEN_WINDOW, TX_OPEN_INDEPENDENT_WINDOW, TX_RESTORE_WINDOW_INSTANCE,
                TX_UPDATE_WINDOW_FRAME, TX_WINDOW_ACTION, TX_CLOSE_ALL_WINDOWS);
        Set<Integer> returnsId = Set.of(TX_OPEN_WINDOW, TX_OPEN_INDEPENDENT_WINDOW,
                TX_RESTORE_WINDOW_INSTANCE, TX_PREPARE_WIDGET_ACTION, TX_ATTACH_WINDOW_SURFACE, TX_OPEN_STAGE_WINDOW);
        for (int code = 0; code <= TX_MOUSE_CROSSING_GLOBAL; ++code) {
            BridgeTransactionPolicy policy = forCode(code);
            if (policy == null) continue;
            String name = "TX " + code;
            assertEquals(name, grants.contains(code), policy.requiresGrant);
            assertEquals(name, idle.contains(code), policy.permitsIdle);
            if (policy.requiresGrant) assertEquals(name, returnsId.contains(code) ? -1 : 0, policy.deniedReply);
        }
    }

    @Test public void idleMaintenanceRequiresAnEmptyPairAndAnIdleDesktop() {
        DesktopOwnership gate = new DesktopOwnership();
        Object owner = new Object();
        assertFalse(MAINTENANCE.beginWindow(gate, null, 1));
        assertFalse(MAINTENANCE.beginWindow(gate, owner, 0));
        assertFalse(WINDOW.beginWindow(gate, null, 0));
        assertFalse(WINDOW_ID.beginWindow(gate, null, 0));
        assertFalse(DETACH.beginWindow(gate, null, 0));
        assertTrue(MAINTENANCE_ID.beginWindow(gate, null, 0));
        assertEquals(0, gate.acquireHelper(owner));
        gate.endSurface();
        long generation = gate.acquireHelper(owner);
        assertTrue(generation > 0);
        assertFalse(MAINTENANCE.beginWindow(gate, null, 0));
        assertFalse(WINDOW.beginWindow(gate, owner, generation + 1));
        assertFalse(WINDOW.beginWindow(gate, new Object(), generation));
        assertTrue(WINDOW.beginWindow(gate, owner, generation));
        gate.endSurface();
        assertTrue(gate.releaseConfirmed(owner, generation, () -> {}));
    }

    @Test public void onlyDetachMayUseAnOldDisplayAndNeverAnOldGeneration() {
        DesktopOwnership gate = new DesktopOwnership();
        Object owner = new Object();
        assertTrue(gate.reserveRemote(1));
        assertTrue(gate.expectRemoteDisplay(1, 7));
        long generation = gate.acquireRemoteRenderer(owner, 7);
        assertTrue(generation > 0);
        assertTrue(gate.expectRemoteDisplay(1, 8));
        for (BridgeTransactionPolicy policy : values()) {
            assertFalse(policy.beginWindow(gate, owner, generation + 1));
            if (policy != DETACH) assertFalse(policy.beginWindow(gate, owner, generation));
        }
        assertTrue(forCode(TX_DETACH_WINDOW_SURFACE).beginWindow(gate, owner, generation));
        gate.endSurface();
        assertTrue(gate.releaseConfirmed(owner, generation, () -> {}));
    }

    @Test public void separateControlDomainsNeverConsumeTheDesktopGrantPrefix() {
        for (int code : new int[] { TX_CLIPBOARD_OWNER, TX_SCREENSHOT_CLIP, TX_HOST_LINK_PERMISSION, TX_HOST_SHARE_FILE, TX_HOST_SHARE_LINK,
                TX_HOST_SHARE_TARGETS, TX_GET_TRUSTED_PEERS, TX_REVOKE_TRUSTED_PEER, TX_GET_PENDING_PAIRING,
                TX_RESPOND_PAIRING, TX_SYNC_NOTIFICATIONS, TX_SYNC_MEDIA_STATE, TX_SYNC_CALL_STATE,
                TX_TRIGGER_HOTSPOT, TX_OPEN_USB_REVERSE, TX_CLOSE_USB_REVERSE, TX_USB_REVERSE_STATE }) {
            assertSame("peer TX " + code, PEER, forCode(code));
        }
        for (int code : new int[] { TX_GET_APP_RENDER_RESOLUTION, TX_SET_APP_RENDER_RESOLUTION,
                TX_SET_ADVANCED_DPI_CONFIG, TX_SET_APP_CUSTOM_DPI, TX_SYNC_APP_WINDOW_BOUNDS,
                TX_GET_ADVANCED_CONFIG_STATE }) {
            assertSame("profile TX " + code, PROFILE, forCode(code));
        }
        assertSame(CORE, forCode(TX_OFFICIAL_PLUGIN_STATE));
        assertSame(CORE, forCode(TX_GAMESTREAM_COMMAND));
        assertSame(CORE, forCode(TX_INJECT_REMOTE_TRACKPAD));
    }
}
