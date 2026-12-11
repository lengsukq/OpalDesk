package io.github.lengsukq.opaldesk.daemon.stream;

import android.view.MotionEvent;
import io.github.lengsukq.opaldesk.daemon.input.MouseRoutingPolicy;
import io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot;
import org.junit.Test;

import static io.github.lengsukq.opaldesk.daemon.stream.OpalCastProtocol.*;
import static org.junit.Assert.*;

public class OpalCastPointerOwnershipTest {
    private static OpalCastInputAdapter.ButtonEdge edge(int held, int reported, int changed, boolean down) {
        return OpalCastInputAdapter.ButtonEdge.of(held, reported, changed, down);
    }

    @Test public void remoteMouseContactCannotCrossDisplayIdentityOrResize() {
        var s = session();
        s.mouseOwner = 1;
        s.mouseTargetDisplayId = 10;
        s.mouseTargetUniqueId = "original";
        s.mouseTargetWidth = 1280;
        s.mouseTargetHeight = 720;
        assertTrue(OpalCastInputAdapter.PointerState.matchesMouseTarget(s,
                new DisplayGeometrySnapshot(1, 10, "original", 1280, 720, 1280, 720, 320, 0, 60)));
        assertFalse(OpalCastInputAdapter.PointerState.matchesMouseTarget(s,
                new DisplayGeometrySnapshot(2, 10, "replacement", 1280, 720, 1280, 720, 320, 0, 60)));
        assertFalse(OpalCastInputAdapter.PointerState.matchesMouseTarget(s,
                new DisplayGeometrySnapshot(3, 10, "original", 1920, 1080, 1920, 1080, 320, 0, 60)));
        assertFalse(OpalCastInputAdapter.PointerState.matchesMouseTarget(s,
                new DisplayGeometrySnapshot(4, 11, "original", 1280, 720, 1280, 720, 320, 0, 60)));
    }

    @Test public void primaryMiddleChordHasExactlyOneDownAndUpAndCarriesChangedButton() {
        int p = BUTTON_PRIMARY, m = BUTTON_TERTIARY;
        var down = edge(0, p, p, true);
        var add = edge(down.next, p | m, m, true);
        var remove = edge(add.next, p, m, false);
        var up = edge(remove.next, 0, p, false);
        assertArrayEquals(new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP}, new int[] {
                down.motionAction, add.motionAction, remove.motionAction, up.motionAction});
        assertFalse(down.isChord()); assertTrue(add.isChord()); assertTrue(remove.isChord()); assertFalse(up.isChord());
        assertEquals(m, add.changed); assertEquals(m, remove.changed);
        assertEquals(p | m, OpalCastInputAdapter.PointerState.routedMouseButtons(add.motionAction, add.next, false));
        assertEquals(p, OpalCastInputAdapter.PointerState.routedMouseButtons(remove.motionAction, remove.next, false));
        assertEquals(0, up.next);
        assertEquals(p, down.changed);
        assertEquals(m, add.changed);
        assertEquals(m, remove.changed);
        assertEquals(p, up.changed);
    }

    @Test public void uhidKeepsPrimaryTouchAliveWhileMiddleIsHeldAndDoesNotInventBack() {
        int p = BUTTON_PRIMARY, m = BUTTON_TERTIARY;
        int move = MotionEvent.ACTION_MOVE;
        int addOrDrag = OpalCastInputAdapter.PointerState.routedMouseButtons(move, p | m, true);
        assertEquals(p, addOrDrag);
        assertTrue(MouseRoutingPolicy.shouldMapPrimaryMouseClickToTouch(move, true, addOrDrag, true));
        assertFalse(MouseRoutingPolicy.shouldMapPrimaryMouseClickToTouch(move, true, addOrDrag, false));
        var right = edge(0, BUTTON_SECONDARY, BUTTON_SECONDARY, true);
        assertEquals(MotionEvent.ACTION_DOWN, right.motionAction);
        assertEquals(BUTTON_SECONDARY, OpalCastInputAdapter.PointerState.routedMouseButtons(right.motionAction, right.next, true));
        assertEquals(MotionEvent.ACTION_UP, edge(right.next, 0, BUTTON_SECONDARY, false).motionAction);
    }

    @Test public void duplicatesMissingEdgesAndConsumedKeysDoNotLoseOrAdoptButtons() {
        int p = BUTTON_PRIMARY, m = BUTTON_TERTIARY;
        assertNull(edge(p, p, p, true));
        assertNull(edge(p, p, m, false));
        assertNull(edge(0, 0, p, false));
        assertNull(edge(0, 0, 0, true));
        assertNull(edge(p, p | m, 0, true));
        assertNull(edge(p | m, p, 0, false));
        assertNull(edge(p | m, 0, 0, false));
        assertNull(edge(p | m, 0, p | m, false));
        // A separate binding consumed the secondary button; do not claim it via an aggregate report.
        assertEquals(p, edge(0, p | BUTTON_SECONDARY, p, true).next);
        assertEquals(0, edge(p, BUTTON_SECONDARY, p, false).next);
    }

    private static OpalCastCompositorBridge.ActiveRemoteSession session() {
        var s = new OpalCastCompositorBridge.ActiveRemoteSession(1, 1, false, false, "", "", 0, "");
        s.displayId = 10;
        return s;
    }

    private static OpalCastProtocol.TouchEventMsg frame(int action, int index, int... ids) {
        var pointers = new OpalCastProtocol.TouchPointer[ids.length];
        for (int i = 0; i < ids.length; i++) pointers[i] = new OpalCastProtocol.TouchPointer(ids[i], ids[i] + 10f, ids[i] + 20f, 1f);
        return new OpalCastProtocol.TouchEventMsg(action, index, pointers);
    }

    private static boolean accepts(OpalCastCompositorBridge.ActiveRemoteSession s, int action, int index, int... ids) {
        return OpalCastInputAdapter.PointerState.matchesTouchContacts(s, frame(action, index, ids));
    }

    private static void dispatch(OpalCastCompositorBridge.ActiveRemoteSession s, int action, int index,
            boolean backendAccepted, long at, int... ids) {
        var msg = frame(action, index, ids);
        assertTrue(OpalCastInputAdapter.PointerState.matchesTouchContacts(s, msg));
        if (OpalCastInputAdapter.PointerState.updateTouchOwnership(s, action, s.readInputGeometry(), at, backendAccepted)) {
            for (int i = 0; i < ids.length; i++) OpalCastInputAdapter.PointerState.recordPoint(s, msg, i, msg.pointers[i].x, msg.pointers[i].y);
        }
    }

    @Test public void rejectedInitialDownOwnsNothingAndAllowsNextDown() {
        var s = session();
        dispatch(s, TOUCH_DOWN, 0, false, 42, 7);
        assertTrue(s.activeTouchPointers.isEmpty());
        assertEquals(-1, s.touchTargetDisplayId);
        assertEquals(0, s.touchDownTimeMs);
        assertFalse(s.touchCancelPending);
        assertFalse(accepts(s, TOUCH_MOVE, 0, 7));
        assertFalse(accepts(s, TOUCH_UP, 0, 7));
        dispatch(s, TOUCH_DOWN, 0, true, 51, 2);
        assertEquals(51, s.touchDownTimeMs);
        assertEquals(10, s.touchTargetDisplayId);
    }

    @Test public void threeFingersSurviveReorderedPointerArraysAndNonContiguousIds() {
        var s = session();
        dispatch(s, TOUCH_DOWN, 0, true, 100, 7);
        dispatch(s, TOUCH_POINTER_DOWN, 0, true, 110, 2, 7);
        dispatch(s, TOUCH_POINTER_DOWN, 1, true, 120, 2, 19, 7);
        dispatch(s, TOUCH_MOVE, 0, true, 130, 19, 7, 2);
        dispatch(s, TOUCH_POINTER_UP, 1, true, 140, 19, 7, 2);
        assertFalse(s.activeTouchPointers.containsKey(7));
        assertEquals(java.util.Set.of(19, 2), s.activeTouchPointers.keySet());
        assertFalse(accepts(s, TOUCH_MOVE, 0, 2, 2)); // duplicate replacing a real contact
        assertFalse(accepts(s, TOUCH_MOVE, 0, 7, 2)); // released ID cannot quietly rejoin
        assertFalse(accepts(s, TOUCH_UP, 0, 2)); // cannot prematurely end the two-finger stream
        dispatch(s, TOUCH_POINTER_UP, 0, true, 150, 2, 19);
        assertEquals(100, s.touchDownTimeMs);
        dispatch(s, TOUCH_UP, 0, true, 160, 19);
        assertTrue(s.activeTouchPointers.isEmpty());
        assertEquals(-1, s.touchTargetDisplayId);
        assertEquals(0, s.touchDownTimeMs);
    }

    @Test public void rejectedMiddleLiftCancelsOriginalContactsAndQuarantinesTheRemainingTail() {
        var s = session();
        dispatch(s, TOUCH_DOWN, 0, true, 100, 7);
        dispatch(s, TOUCH_POINTER_DOWN, 1, true, 110, 7, 2);
        dispatch(s, TOUCH_POINTER_DOWN, 1, true, 120, 7, 19, 2);
        var held = new java.util.LinkedHashMap<>(s.activeTouchPointers);
        dispatch(s, TOUCH_POINTER_UP, 1, false, 130, 2, 7, 19);
        assertEquals(held, s.activeTouchPointers); // unchanged IDs and exact coordinate snapshots
        assertTrue(s.touchCancelPending);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.BooleanSupplier cancel = () -> {
            assertEquals(held, s.activeTouchPointers);
            assertEquals(100, s.touchDownTimeMs); assertEquals(10, s.touchTargetDisplayId);
            return attempts.incrementAndGet() > 2;
        };
        // The immediate cancellation was rejected; do not retry at MOVE frequency.
        assertFalse(OpalCastInputAdapter.PointerState.cancelOwnedTouch(s, cancel, false));
        for (int action : new int[] {TOUCH_MOVE, TOUCH_POINTER_UP, TOUCH_POINTER_DOWN}) {
            assertFalse(OpalCastInputAdapter.PointerState.resumeAfterCancellation(s, action, s.readInputGeometry(), cancel));
        }
        assertEquals(1, attempts.get());
        assertFalse(accepts(s, TOUCH_MOVE, 0, 2, 19));
        assertFalse(OpalCastInputAdapter.PointerState.resumeAfterCancellation(s, TOUCH_UP, s.readInputGeometry(), cancel));
        assertTrue(s.touchCancelPending);
        assertTrue(OpalCastInputAdapter.PointerState.resumeAfterCancellation(s, TOUCH_DOWN, s.readInputGeometry(), cancel));
        dispatch(s, TOUCH_DOWN, 0, true, 160, 3);
        assertFalse(accepts(s, TOUCH_MOVE, 0, 2, 19)); // delayed old frame cannot target new gesture
        assertEquals(160, s.touchDownTimeMs);
        assertEquals(java.util.Set.of(3), s.activeTouchPointers.keySet());
    }

    @Test public void rejectedAdditionalFingerNeverOwnsThatIdAndSuccessfulImmediateCancelAllowsFreshDown() {
        var s = session();
        dispatch(s, TOUCH_DOWN, 0, true, 1, 9);
        dispatch(s, TOUCH_POINTER_DOWN, 0, false, 2, 3, 9);
        assertTrue(OpalCastInputAdapter.PointerState.cancelOwnedTouch(s, () -> {
            assertEquals(java.util.Set.of(9), s.activeTouchPointers.keySet());
            assertArrayEquals(new float[]{19, 29}, s.activeTouchPointers.get(9), 0f);
            return true;
        }, false));
        assertFalse(accepts(s, TOUCH_MOVE, 0, 9, 3));
        dispatch(s, TOUCH_DOWN, 0, true, 3, 3);
        assertEquals(3, s.touchDownTimeMs);
    }

    @Test public void rejectedMovePreservesCoordinatesWithoutEnteringQuarantine() {
        var s = session();
        dispatch(s, TOUCH_DOWN, 0, true, 1, 9);
        var coordinates = s.activeTouchPointers.get(9);
        dispatch(s, TOUCH_MOVE, 0, false, 2, 9);
        assertSame(coordinates, s.activeTouchPointers.get(9));
        assertFalse(s.touchCancelPending);
        assertTrue(accepts(s, TOUCH_MOVE, 0, 9));
    }

    @Test public void changedDisplayDoesNotReceiveStaleRetryAndTeardownReleasesTheOriginalSnapshotExactlyOnce() {
        var s = session();
        dispatch(s, TOUCH_DOWN, 0, true, 1, 9);
        dispatch(s, TOUCH_POINTER_DOWN, 1, true, 2, 9, 3);
        dispatch(s, TOUCH_POINTER_UP, 1, false, 3, 9, 3);
        var changed = new DisplayGeometrySnapshot(9, 12, "other", 1280, 720, 1280, 720, 320, 0, 60);
        assertFalse(OpalCastInputAdapter.PointerState.resumeAfterCancellation(s, TOUCH_DOWN, changed, () -> { throw new AssertionError(); }));
        assertFalse(OpalCastInputAdapter.PointerState.cancelOwnedTouch(s, () -> {
            assertEquals(10, s.touchTargetDisplayId);
            assertEquals(java.util.Set.of(9, 3), s.activeTouchPointers.keySet());
            return false;
        }, true)); // session is terminal, do not retain the stale record
        assertTrue(s.activeTouchPointers.isEmpty());
        assertFalse(s.touchCancelPending);
        assertEquals(-1, s.touchTargetDisplayId);
        assertTrue(OpalCastInputAdapter.PointerState.cancelOwnedTouch(s, () -> { throw new AssertionError(); }, true));
    }
}
