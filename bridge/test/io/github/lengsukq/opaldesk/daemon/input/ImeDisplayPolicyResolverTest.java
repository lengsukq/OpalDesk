package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ImeDisplayPolicyResolverTest {

    private static final String WETYPE_ID = "com.tencent.wetype/.plugin.hld.WxHldService";

    @Test
    public void lockedSystemImeKeepsCastDesktopAndWindowsLocalInAutoMode() {
        // Reproduces OPALDESK-2T: user explicitly locks WeType while remoteDesktopActive=true
        // under default AUTO mode (muteHost=false, bridgeImeActive=false).
        // Both OpalWin-* and OpalDesk-Remote must keep DISPLAY_IME_POLICY_LOCAL (0) instead of
        // jumping back to Android phone Display 0.
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_LOCAL,
                ImeDisplayPolicyResolver.resolveWindowDisplayImePolicy(
                        false,
                        true,
                        true,
                        BridgeProtocol.DEX_IME_DISPLAY_AUTO,
                        false,
                        false,
                        false,
                        BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM,
                        true));
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_LOCAL,
                ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                        BridgeProtocol.DEX_IME_DISPLAY_AUTO,
                        false,
                        true,
                        false,
                        true));

        // While locked WeType runs natively LOCAL inside window/cast display, fallback probe
        // must stay disabled so it does not steal focus back to Display 0.
        assertFalse(ImeDisplayPolicyResolver.shouldRunFallbackImeProbe(
                false,
                false,
                true,
                BridgeProtocol.DEX_IME_DISPLAY_AUTO,
                false,
                false,
                true,
                BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM,
                true));
    }

    @Test
    public void explicitFallbackHostOverridesEvenWhenSystemImeIsLocked() {
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY,
                ImeDisplayPolicyResolver.resolveWindowDisplayImePolicy(
                        true,
                        true,
                        true,
                        BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST,
                        false,
                        true,
                        false,
                        BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM,
                        true));
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY,
                ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                        BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST,
                        false,
                        true,
                        false,
                        true));
        assertTrue(ImeDisplayPolicyResolver.shouldRunFallbackImeProbe(
                false,
                true,
                true,
                BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST,
                true,
                false,
                false,
                BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM,
                true));
    }

    @Test
    public void untrustedDisplayAlwaysFallsBackAndBridgeImeAlwaysStaysLocal() {
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY,
                ImeDisplayPolicyResolver.resolveWindowDisplayImePolicy(
                        false, true, false, BridgeProtocol.DEX_IME_DISPLAY_AUTO, true, true, true, 0, true));
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY,
                ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                        BridgeProtocol.DEX_IME_DISPLAY_ALWAYS_LOCAL, true, false, true, true));

        // Built-in OpalDeskImeService stays LOCAL even when FALLBACK_HOST was chosen previously.
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_LOCAL,
                ImeDisplayPolicyResolver.resolveWindowDisplayImePolicy(
                        false, true, true, BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST, false, false, true, 0, false));
        assertEquals(
                BridgeProtocol.DISPLAY_IME_POLICY_LOCAL,
                ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                        BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST, false, true, true, false));
    }

    @Test
    public void detectsExplicitSystemImeLockWithoutConfusingBuiltInBridge() throws Exception {
        File tmpDir = Files.createTempDirectory("opal_ime_lock_check").toFile();
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir, "v2.conf"), new File(tmpDir, "profiles.conf"));

        assertFalse(ImeDisplayPolicyResolver.hasLockedSystemIme(null));
        assertFalse(ImeDisplayPolicyResolver.hasLockedSystemIme(cfg));

        cfg.updateDexImeConfig(
                BridgeProtocol.DEX_IME_DISPLAY_AUTO,
                BridgeProtocol.OPALDESK_BRIDGE_IME_ID,
                false,
                BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM,
                true);
        assertFalse(ImeDisplayPolicyResolver.hasLockedSystemIme(cfg));

        cfg.updateDexImeConfig(
                BridgeProtocol.DEX_IME_DISPLAY_AUTO,
                WETYPE_ID,
                false,
                BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM,
                true);
        assertTrue(ImeDisplayPolicyResolver.hasLockedSystemIme(cfg));
    }
}
