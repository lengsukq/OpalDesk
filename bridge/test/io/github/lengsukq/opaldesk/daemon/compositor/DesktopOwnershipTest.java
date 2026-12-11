package io.github.lengsukq.opaldesk.daemon.compositor;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

public class DesktopOwnershipTest {
    @Test public void localAndRemoteAdmissionAreMutuallyExclusive() {
        DesktopOwnership gate = new DesktopOwnership();
        Object local = new Object();
        long token = gate.acquireHelper(local);
        assertTrue(token > 0);
        assertFalse(gate.reserveRemote(7));
        assertEquals(0L, gate.reserveMoonlight());
        assertTrue(gate.releaseConfirmed(local, token, () -> {}));
        assertTrue(gate.reserveRemote(7));
        assertEquals(0L, gate.acquireHelper(local));
        assertTrue(gate.reserveRemote(8)); // existing standalone/desktop coexistence
        gate.finishRemoteSetup(7);
        gate.finishRemoteDisconnect(7);
        assertEquals(0L, gate.acquireHelper(local));
        gate.finishRemoteDisconnect(8);
        assertEquals(0L, gate.acquireHelper(local)); // setup still owns resources
        gate.finishRemoteSetup(8);
        assertTrue(gate.acquireHelper(local) > token);
    }

    @Test public void staleRendererCannotAttachDetachOrReleaseNewOwner() {
        DesktopOwnership gate = new DesktopOwnership();
        Object a = new Object(), b = new Object();
        long first = gate.acquireHelper(a);
        assertTrue(gate.beginSurface(a, first, true));
        assertFalse(gate.releaseConfirmed(a, first, () -> {}));
        assertEquals(0L, gate.acquireHelper(b));
        assertFalse(gate.beginSurface(a, first, false));
        gate.endSurface();
        assertTrue(gate.releaseConfirmed(a, first, () -> {}));
        long second = gate.acquireHelper(b);
        assertTrue(second > first);
        assertTrue(gate.releaseConfirmed(a, first, () -> fail("stale cleanup")));
        assertFalse(gate.beginSurface(a, first, true));
        assertFalse(gate.beginSurface(b, first, false));
        assertTrue(gate.beginSurface(b, second, true));
        gate.endSurface();
    }

    @Test public void remoteRendererRequiresReservedDisplayAndOldDisplayCannotReattach() {
        DesktopOwnership gate = new DesktopOwnership();
        Object remote = new Object();
        assertTrue(gate.reserveRemote(2));
        assertFalse(gate.expectRemoteDisplay(3, 5));
        assertTrue(gate.expectRemoteDisplay(2, 5));
        assertEquals(0L, gate.acquireRemoteRenderer(remote, 6));
        long token = gate.acquireRemoteRenderer(remote, 5);
        assertTrue(token > 0);
        assertTrue(gate.beginSurface(remote, token, true));
        gate.endSurface();
        assertTrue(gate.expectRemoteDisplay(2, 6));
        assertFalse(gate.beginSurface(remote, token, true));
        assertTrue(gate.beginSurface(remote, token, false));
        gate.endSurface();
        assertTrue(gate.releaseConfirmed(remote, token, () -> {}));
        assertTrue(gate.acquireRemoteRenderer(new Object(), 6) > token);
    }

    @Test public void moonlightTokenAndDelayedDisconnectCannotReleaseAnotherSession() {
        DesktopOwnership gate = new DesktopOwnership();
        long token = gate.reserveMoonlight();
        assertTrue(token > 0);
        assertFalse(gate.reserveRemote(1));
        assertFalse(gate.expectMoonlightDisplay(token + 1, 8));
        assertTrue(gate.expectMoonlightDisplay(token, 8));
        gate.releaseMoonlight(token);
        long next = gate.reserveMoonlight();
        assertTrue(next > token);
        gate.releaseMoonlight(token);
        assertEquals(0L, gate.acquireHelper(new Object()));
        gate.releaseMoonlight(next);
        assertTrue(gate.acquireHelper(new Object()) > next);
    }

    @Test public void localAndRemoteRaceHasOneWinner() throws InterruptedException {
        DesktopOwnership gate = new DesktopOwnership();
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        Thread local = new Thread(() -> {
            try { start.await(); if (gate.acquireHelper(new Object()) > 0) wins.incrementAndGet(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        Thread remote = new Thread(() -> {
            try { start.await(); if (gate.reserveRemote(10)) wins.incrementAndGet(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        local.start(); remote.start(); start.countDown();
        local.join(2000); remote.join(2000);
        assertFalse(local.isAlive() || remote.isAlive());
        assertEquals(1, wins.get());
    }

    @Test public void oldRemoteSetupAndDisconnectCannotChangeNewDisplay() {
        DesktopOwnership gate = new DesktopOwnership();
        assertTrue(gate.reserveRemote(1));
        assertTrue(gate.reserveRemote(2));
        assertTrue(gate.expectRemoteDisplay(2, 20));
        assertFalse(gate.expectRemoteDisplay(1, 10));
        gate.finishRemoteDisconnect(1);
        gate.finishRemoteSetup(1);
        assertTrue(gate.acquireRemoteRenderer(new Object(), 20) > 0);
    }

    @Test public void releaseConfirmationIsIdempotentAndWaitsForSurface() {
        DesktopOwnership gate = new DesktopOwnership();
        Object a = new Object();
        long token = gate.acquireHelper(a);
        assertTrue(gate.beginSurface(a, token, true));
        assertFalse(gate.releaseConfirmed(a, token, () -> {}));
        assertFalse(gate.mayLaunchPhysical());
        gate.endSurface();
        assertTrue(gate.releaseConfirmed(a, token, () -> {}));
        Object b = new Object();
        long next = gate.acquireHelper(b);
        assertTrue(gate.releaseConfirmed(a, token, () -> {}));
        assertTrue(gate.beginSurface(b, next, true));
        gate.endSurface();
    }

    @Test public void cleanupFailureDoesNotReleaseAndRetryIsSafe() {
        DesktopOwnership gate = new DesktopOwnership();
        Object a = new Object();
        long token = gate.acquireHelper(a);
        try {
            gate.releaseConfirmed(a, token, () -> { throw new IllegalStateException("detach failed"); });
            fail("cleanup should fail");
        } catch (IllegalStateException expected) {}
        assertFalse(gate.mayLaunchPhysical());
        assertFalse(gate.reserveRemote(1));
        assertFalse(gate.beginSurface(a, token, true));
        assertTrue(gate.releaseConfirmed(a, token, () -> {}));
        assertTrue(gate.mayLaunchPhysical());
    }

    @Test public void rendererReadyRequiresCurrentDisplayAndGeneration() {
        DesktopOwnership gate = new DesktopOwnership();
        Object a = new Object();
        assertTrue(gate.reserveRemote(1));
        assertTrue(gate.expectRemoteDisplay(1, 10));
        long token = gate.acquireRemoteRenderer(a, 10);
        assertFalse(gate.awaitRendererReady(1, 0, 10, 1));
        assertFalse(gate.beginDirectRemoteInput(10, token));
        assertFalse(gate.rendererReady(a, token + 1));
        assertTrue(gate.rendererReady(a, token));
        assertTrue(gate.awaitRendererReady(1, 0, 10, 10));
        assertFalse(gate.beginDirectRemoteInput(11, token));
        assertFalse(gate.beginDirectRemoteInput(10, token + 1));
        assertTrue(gate.beginDirectRemoteInput(10, token));
        gate.endSurface();
        gate.invalidateRemoteDisplay(1, 10);
        assertFalse(gate.beginDirectRemoteInput(10, token));
        assertFalse(gate.awaitRendererReady(1, 0, 10, 1));
        assertFalse(gate.rendererReady(a, token));
    }

    @Test public void predecessorMustFinishSetupAndCleanup() {
        DesktopOwnership gate = new DesktopOwnership();
        assertTrue(gate.reserveRemote(1, true));
        assertTrue(gate.reserveRemote(2, true));
        assertTrue(gate.reserveRemote(3, false));
        assertFalse(gate.awaitRemotePredecessor(1, 1));
        assertFalse(gate.awaitRemotePredecessor(2, 1));
        assertTrue(gate.awaitRemotePredecessor(3, 1));
        gate.finishRemoteDisconnect(1);
        assertFalse(gate.awaitRemotePredecessor(2, 1));
        gate.finishRemoteSetup(1);
        assertTrue(gate.awaitRemotePredecessor(2, 1));
    }

    @Test public void processDeathBlocksNewAdmissionUntilGlobalCleanupCompletes() {
        DesktopOwnership gate = new DesktopOwnership();
        Object a = new Object();
        long token = gate.acquireHelper(a);
        assertTrue(gate.cleanupDeadHelper(() -> {
            assertFalse(gate.mayLaunchPhysical());
            assertFalse(gate.reserveRemote(1));
            assertEquals(0L, gate.acquireHelper(new Object()));
            assertFalse(gate.beginSurface(a, token, false));
        }));
        assertTrue(gate.acquireHelper(new Object()) > token);
    }

    @Test public void physicalReservationBlocksOtherAdmissionAndOnlyMatchingLaunchConsumesIt() {
        DesktopOwnership gate = new DesktopOwnership();
        long reservation = gate.reservePhysicalLaunch(20);
        assertTrue(reservation > 0);
        assertFalse(gate.mayLaunchPhysical());
        assertFalse(gate.reserveRemote(1));
        assertEquals(0L, gate.reserveMoonlight());
        assertEquals(0L, gate.acquireHelper(new Object()));
        assertFalse(gate.canLaunchPhysical(reservation, 21));
        assertEquals(0L, gate.acquireHelper(new Object(), reservation, 21));
        assertTrue(gate.canLaunchPhysical(reservation, 20));
        Object renderer = new Object();
        long grant = gate.acquireHelper(renderer, reservation, 20);
        assertTrue(grant > reservation);
        assertFalse(gate.canLaunchPhysical(reservation, 20));
        assertTrue(gate.releaseConfirmed(renderer, grant, () -> {}));
        long next = gate.reservePhysicalLaunch(20);
        gate.cancelPhysicalLaunch(reservation);
        assertTrue(gate.canLaunchPhysical(next, 20));
        gate.cancelPhysicalLaunch(next);
        assertTrue(gate.mayLaunchPhysical());
    }

    @Test public void idleMaintenanceDoesNotRaceDesktopAdmission() {
        DesktopOwnership gate = new DesktopOwnership();
        assertTrue(gate.beginIdleMaintenance());
        assertEquals(0L, gate.acquireHelper(new Object()));
        assertEquals(0L, gate.reservePhysicalLaunch(20));
        assertFalse(gate.reserveRemote(1));
        gate.endSurface();
        assertTrue(gate.reserveRemote(1));
        assertFalse(gate.beginIdleMaintenance());
    }
}
