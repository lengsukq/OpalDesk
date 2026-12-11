package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.Test;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import static org.junit.Assert.*;

public class RemoteInputHitMapTest {
    @Test public void lowerWindowDoesNotBlockFocusedSurfaceButHigherWindowDoes() {
        RemoteInputHitMap a = hit();
        var frames = java.util.Map.of(3, new IntRect(700, 300, 1100, 700));
        var rawOrders = java.util.Map.of(a.windowId, 5, 3, 2);
        RemoteInputHitMap below = new RemoteInputHitMap(a.generation, a.expiresAtNanos, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, a.surface, a.safe, frames, rawOrders, java.util.Set.of());
        RemoteInputHitMap above = new RemoteInputHitMap(a.generation, a.expiresAtNanos, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, a.surface, a.safe, frames, rawOrders, java.util.Set.of(3));
        assertTrue(below.hitsContent(999, 10, 1920, 1080, 900, 400));
        assertFalse(above.hitsContent(999, 10, 1920, 1080, 900, 400));
        assertTrue(below.matchesLayer(3, 2));
        assertFalse(below.matchesLayer(3, 6));
        assertFalse(below.sameTarget(above));
    }
    @Test public void overlapIsReservedForDesktopRegardlessOfZOrder() {
        RemoteInputHitMap a = hit();
        RemoteInputHitMap blocked = new RemoteInputHitMap(a.generation, a.expiresAtNanos, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, a.surface, a.safe,
                java.util.Collections.singletonMap(3, new IntRect(700, 300, 1100, 700)));
        assertTrue(blocked.hitsContent(999, 10, 1920, 1080, 400, 400));
        assertFalse(blocked.hitsContent(999, 10, 1920, 1080, 900, 400));
        assertFalse(blocked.hitsContent(999, 10, 1920, 1080, 690, 400));
        assertFalse(a.sameTarget(blocked));
    }
    private RemoteInputHitMap hit() {
        IntRect all = new IntRect(0, 0, 1920, 1080);
        return new RemoteInputHitMap(123, 1000, 10, 1920, 1080, 2, 11, 21, "virtual:11", 1280, 720, "FULLSCREEN", all, all, all);
    }
    @Test public void heartbeatRenewalDoesNotRetargetAnActiveContact() {
        RemoteInputHitMap a = hit();
        RemoteInputHitMap renewed = new RemoteInputHitMap(a.generation, 2000, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, a.surface, a.safe);
        assertTrue(a.sameTarget(renewed));
        assertFalse(a.sameTarget(new RemoteInputHitMap(a.generation + 1, 2000, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, a.surface, a.safe)));
        assertFalse(a.sameTarget(new RemoteInputHitMap(a.generation, 2000, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId + 1, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, a.surface, a.safe)));
        assertFalse(a.sameTarget(new RemoteInputHitMap(a.generation, 2000, a.desktopDisplay,
                a.desktopWidth, a.desktopHeight, a.windowId, a.displayId, a.taskId, a.uniqueId,
                a.width, a.height, a.presentation, a.frame, new IntRect(1, 0, 1920, 1080), a.safe)));
    }
    @Test public void floatingWindowUsesContentOriginAndExcludesChrome() {
        RemoteInputHitMap hit = new RemoteInputHitMap(123, 1000, 10, 1920, 1080, 2, 11, 21,
                "virtual:11", 1280, 720, "FLOATING", new IntRect(300, 100, 1100, 600),
                new IntRect(300, 150, 1100, 600), new IntRect(0, 80, 1920, 1000));
        assertTrue(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 700, 375));
        assertEquals(640f, hit.mapX(700), 0.01f);
        assertEquals(360f, hit.mapY(375), 0.01f);
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 700, 125));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 305, 375));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 1300, 375));
    }
    @Test public void onlyUnpressedInteriorWheelHits() {
        RemoteInputHitMap hit = hit();
        assertTrue(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 960, 540));
        assertFalse(hit.hitsScroll(1000, 10, 1920, 1080, 8, 0, 960, 540));
        assertFalse(hit.hitsScroll(999, 11, 1920, 1080, 8, 0, 960, 540));
        assertFalse(hit.hitsScroll(999, 10, 1080, 1920, 8, 0, 960, 540));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 0, 0, 960, 540));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 1, 960, 540));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 5, 540));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, 960, 1070));
        assertFalse(hit.hitsScroll(999, 10, 1920, 1080, 8, 0, Float.NaN, 540));
    }
    @Test public void mapDesktopPixelsToAppPixels() {
        assertEquals(640f, hit().mapX(960), 0.01f);
        assertEquals(360f, hit().mapY(540), 0.01f);
    }
}
