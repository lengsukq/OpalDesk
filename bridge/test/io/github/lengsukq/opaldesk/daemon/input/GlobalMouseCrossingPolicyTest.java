package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.Test;

import static org.junit.Assert.*;

public class GlobalMouseCrossingPolicyTest {
    @Test public void crossesAcrossSharedSeamAndMapsTargetPoint() {
        GlobalMouseCrossingPolicy policy = new GlobalMouseCrossingPolicy();
        GlobalMouseCrossingPolicy.SeamConfig cfg = new GlobalMouseCrossingPolicy.SeamConfig(
                5, GlobalMouseCrossingPolicy.SIDE_ABOVE, 1600, 1000, 2560, 1440, -480);
        policy.configure(cfg, 0);

        // Approach from interior.
        assertNull(policy.evaluate(0, 800f, 500f, false, 10L));
        // Hit top edge: dwell starts.
        assertNull(policy.evaluate(0, 800f, 0f, false, 20L));
        assertTrue(policy.hasPendingDwell());
        // Too early.
        assertNull(policy.evaluate(0, 800f, 0f, false, 179L));
        // Dwell satisfied.
        GlobalMouseCrossingPolicy.Decision decision = policy.evaluate(0, 800f, 0f, false, 180L);
        assertNotNull(decision);
        assertEquals(0, decision.sourceDisplayId);
        assertEquals(5, decision.targetDisplayId);
        assertEquals(1280f, decision.targetX, 0.5f);
        assertEquals(1438f, decision.targetY, 0.5f);
    }

    @Test public void suppressesCrossingDuringDragAndOutsideStaggeredSeam() {
        GlobalMouseCrossingPolicy policy = new GlobalMouseCrossingPolicy();
        GlobalMouseCrossingPolicy.SeamConfig cfg = new GlobalMouseCrossingPolicy.SeamConfig(
                3, GlobalMouseCrossingPolicy.SIDE_RIGHT, 1000, 800, 1000, 800, 400);
        policy.configure(cfg, 0);

        // Outside shared seam (y=200 < 400).
        assertNull(policy.evaluate(0, 500f, 200f, false, 10L));
        assertNull(policy.evaluate(0, 999f, 200f, false, 20L));
        assertNull(policy.evaluate(0, 999f, 200f, false, 200L));

        // Inside shared seam, but button held (dragging).
        assertNull(policy.evaluate(0, 500f, 600f, false, 300L));
        assertNull(policy.evaluate(0, 999f, 600f, true, 310L));
        assertNull(policy.evaluate(0, 999f, 600f, true, 490L));
        assertFalse(policy.hasPendingDwell());
    }

    @Test public void enforcesCooldownAndFreshInteriorApproachAfterSwitch() {
        GlobalMouseCrossingPolicy policy = new GlobalMouseCrossingPolicy();
        GlobalMouseCrossingPolicy.SeamConfig cfg = new GlobalMouseCrossingPolicy.SeamConfig(
                7, GlobalMouseCrossingPolicy.SIDE_RIGHT, 1000, 800, 1000, 800, 0);
        policy.configure(cfg, 0);

        assertNull(policy.evaluate(0, 500f, 400f, false, 1L));
        assertNull(policy.evaluate(0, 999f, 400f, false, 10L));
        assertNotNull(policy.evaluate(0, 999f, 400f, false, 170L));

        // During cooldown, cannot immediately bounce back even from interior.
        assertNull(policy.evaluate(7, 400f, 400f, false, 200L));
        assertNull(policy.evaluate(7, 0f, 400f, false, 210L));
        assertNull(policy.evaluate(7, 0f, 400f, false, 380L));

        // After cooldown, staying at the edge still requires moving away into interior first.
        assertNull(policy.evaluate(7, 0f, 400f, false, 600L));
        assertNull(policy.evaluate(7, 0f, 400f, false, 780L));
        assertNull(policy.evaluate(7, 40f, 400f, false, 790L));
        assertNull(policy.evaluate(7, 0f, 400f, false, 800L));
        assertNotNull(policy.evaluate(7, 0f, 400f, false, 960L));
    }

    @Test public void rejectsInvalidCoordinatesAndUnknownDisplays() {
        GlobalMouseCrossingPolicy policy = new GlobalMouseCrossingPolicy();
        GlobalMouseCrossingPolicy.SeamConfig cfg = new GlobalMouseCrossingPolicy.SeamConfig(
                2, GlobalMouseCrossingPolicy.SIDE_LEFT, 1000, 800, 1000, 800, 0);
        policy.configure(cfg, 0);

        assertNull(policy.evaluate(99, 500f, 400f, false, 10L));
        assertNull(policy.evaluate(0, Float.NaN, 400f, false, 20L));
        assertNull(policy.evaluate(0, -1f, 400f, false, 30L));
        assertNull(policy.evaluate(0, 1000f, 400f, false, 40L));
    }
}
