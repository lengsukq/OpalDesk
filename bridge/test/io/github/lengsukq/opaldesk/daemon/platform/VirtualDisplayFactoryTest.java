package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.contract.DisplayContract;

import org.junit.Test;

import java.lang.reflect.Method;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

public class VirtualDisplayFactoryTest {

    @Test
    public void actualTrustFlagsOverrideRequestOnlyWhenAvailable() {
        int mask = 0x80;
        assertFalse(VirtualDisplayFactory.resolveTrustedFlags(0x01, mask, true));
        assertTrue(VirtualDisplayFactory.resolveTrustedFlags(0x81, mask, false));
        assertTrue(VirtualDisplayFactory.resolveTrustedFlags(null, mask, true));
        assertFalse(VirtualDisplayFactory.resolveTrustedFlags(null, mask, false));
        assertTrue(VirtualDisplayFactory.resolveTrustedFlags(0, 0, true));
    }

    public static final class FakeConfig {}

    public static final class FakeMediaProjection {}

    public static final class FakeHandler {}

    public static final class FakeCallback {}

    public static final class Api34DisplayManager {
        public Object createVirtualDisplay(FakeConfig config) { return null; }
        public Object createVirtualDisplay(FakeConfig config, FakeHandler h, FakeCallback cb) { return null; }
    }

    public static final class Api33DisplayManager {
        public Object createVirtualDisplay(FakeConfig config, FakeHandler h, FakeCallback cb) { return null; }
    }

    public static final class Api31DisplayManager {
        public Object createVirtualDisplay(FakeMediaProjection mp, FakeConfig config, FakeCallback cb, FakeHandler h) { return null; }
    }

    public static final class LegacyOnlyDisplayManager {
        public Object createVirtualDisplay(String name, int w, int h, int dpi, Object surf, int flags) { return null; }
    }

    public static final class AcceptingConfigBuilder {
        boolean ignoreActivitySizeRestrictions;

        public AcceptingConfigBuilder setIgnoreActivitySizeRestrictions(boolean enabled) {
            ignoreActivitySizeRestrictions = enabled;
            return this;
        }
    }

    public static final class RejectingConfigBuilder {
        public RejectingConfigBuilder setIgnoreActivitySizeRestrictions(boolean enabled) {
            throw new IllegalArgumentException("unsupported");
        }
    }

    @Test
    public void prefersOneArgOverloadOnApi34Plus() {
        VirtualDisplayFactory.ResolvedCreateMethod resolved =
                VirtualDisplayFactory.resolveCreateMethod(Api34DisplayManager.class, FakeConfig.class);
        assertEquals(VirtualDisplayFactory.CreateMode.CONFIG_1_ARG, resolved.mode);
        assertNotNull(resolved.method);
        assertEquals(1, resolved.method.getParameterCount());
    }

    @Test
    public void fallsBackToThreeArgOverloadOnApi33() {
        VirtualDisplayFactory.ResolvedCreateMethod resolved =
                VirtualDisplayFactory.resolveCreateMethod(Api33DisplayManager.class, FakeConfig.class);
        assertEquals(VirtualDisplayFactory.CreateMode.CONFIG_3_ARG, resolved.mode);
        assertNotNull(resolved.method);
        assertEquals(3, resolved.method.getParameterCount());
    }

    @Test
    public void fallsBackToFourArgOverloadOnApi30To32() {
        VirtualDisplayFactory.ResolvedCreateMethod resolved =
                VirtualDisplayFactory.resolveCreateMethod(Api31DisplayManager.class, FakeConfig.class);
        assertEquals(VirtualDisplayFactory.CreateMode.CONFIG_4_ARG, resolved.mode);
        assertNotNull(resolved.method);
        assertEquals(4, resolved.method.getParameterCount());
    }

    @Test
    public void fallsBackToLegacySixArgWhenConfigOverloadUnavailable() {
        VirtualDisplayFactory.ResolvedCreateMethod resolved =
                VirtualDisplayFactory.resolveCreateMethod(LegacyOnlyDisplayManager.class, FakeConfig.class);
        assertEquals(VirtualDisplayFactory.CreateMode.LEGACY_6_ARG, resolved.mode);
        assertNull(resolved.method);

        VirtualDisplayFactory.ResolvedCreateMethod noConfig =
                VirtualDisplayFactory.resolveCreateMethod(Api34DisplayManager.class, null);
        assertEquals(VirtualDisplayFactory.CreateMode.LEGACY_6_ARG, noConfig.mode);
    }

    @Test
    public void alwaysUnlockedCandidateAddsDisplayGroupFlagsFromAndroid13() {
        int dcor = DisplayContract.VD_FLAG_DESTROY_CONTENT_ON_REMOVAL;
        int[] base = new int[]{
                DisplayContract.VD_FLAGS_TRUSTED_FOCUS | dcor,
                DisplayContract.VD_FLAGS_TRUSTED_FOCUS,
                DisplayContract.VD_FLAGS_BASE_PUBLIC
        };
        int lockFlags = DisplayContract.VD_FLAG_OWN_DISPLAY_GROUP
                | DisplayContract.VD_FLAG_ALWAYS_UNLOCKED;
        assertEquals(base[0] | lockFlags,
                VirtualDisplayFactory.alwaysUnlockedCandidateFlags(base, 33));
        assertEquals(base[0] | lockFlags,
                VirtualDisplayFactory.alwaysUnlockedCandidateFlags(base, 37));
    }

    @Test
    public void alwaysUnlockedCandidateRequiresAndroid13() {
        int[] base = new int[]{DisplayContract.VD_FLAGS_TRUSTED_FOCUS};
        assertEquals(-1, VirtualDisplayFactory.alwaysUnlockedCandidateFlags(base, 32));
        assertEquals(-1, VirtualDisplayFactory.alwaysUnlockedCandidateFlags(base, 30));
    }

    @Test
    public void alwaysUnlockedCandidateIsNotDuplicated() {
        int lockFlags = DisplayContract.VD_FLAG_OWN_DISPLAY_GROUP
                | DisplayContract.VD_FLAG_ALWAYS_UNLOCKED;
        int[] alreadyPreferred = new int[]{
                DisplayContract.VD_FLAGS_TRUSTED_FOCUS | lockFlags,
                DisplayContract.VD_FLAGS_TRUSTED_FOCUS
        };
        assertEquals(alreadyPreferred[0],
                VirtualDisplayFactory.alwaysUnlockedCandidateFlags(alreadyPreferred, 33));
        assertEquals(alreadyPreferred[0],
                VirtualDisplayFactory.alwaysUnlockedCandidateFlags(alreadyPreferred, 37));
        assertEquals(-1, VirtualDisplayFactory.alwaysUnlockedCandidateFlags(null, 33));
        assertEquals(-1, VirtualDisplayFactory.alwaysUnlockedCandidateFlags(new int[0], 33));
    }

    @Test
    public void ignoreActivitySizeRestrictionsAppliesWhenSetterExists() throws Exception {
        AcceptingConfigBuilder builder = new AcceptingConfigBuilder();
        Method setter = AcceptingConfigBuilder.class.getMethod(
                "setIgnoreActivitySizeRestrictions", boolean.class);

        assertTrue(VirtualDisplayFactory.applyIgnoreActivitySizeRestrictions(setter, builder, "OpalWin-1"));
        assertTrue(builder.ignoreActivitySizeRestrictions);
    }

    @Test
    public void ignoreActivitySizeRestrictionsIsOptionalAndFailureCannotBlockCreation() throws Exception {
        AcceptingConfigBuilder builder = new AcceptingConfigBuilder();
        assertFalse(VirtualDisplayFactory.applyIgnoreActivitySizeRestrictions(null, builder, "OpalWin-1"));
        assertFalse(builder.ignoreActivitySizeRestrictions);

        Method setter = RejectingConfigBuilder.class.getMethod(
                "setIgnoreActivitySizeRestrictions", boolean.class);
        assertFalse(VirtualDisplayFactory.applyIgnoreActivitySizeRestrictions(
                setter, new RejectingConfigBuilder(), "OpalWin-1"));
    }
}
