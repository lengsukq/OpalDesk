package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

/**
 * Orthogonal single-source-of-truth resolver for VirtualDisplay {@code DisplayImePolicy} and
 * host soft-keyboard fallback probes.
 *
 * <p>Core rule: an active desktop display renders its IME locally inside the trusted VirtualDisplay
 * ({@code DISPLAY_IME_POLICY_LOCAL = 0}) whenever using the silent cast bridge IME, explicitly
 * locking a system IME (such as WeType), using a physical external monitor/keyboard, or explicitly
 * selecting {@code ALWAYS_LOCAL}. It falls back to Phone Display 0 only when explicitly requested
 * ({@code FALLBACK_HOST}), when untrusted, or when running an unbridged/unlocked remote or pure
 * phone-touchscreen session.
 */
public final class ImeDisplayPolicyResolver {

    private ImeDisplayPolicyResolver() {
    }

    /**
     * Returns {@code true} when the user has explicitly locked a non-bridge Android IME
     * (for example WeType or Gboard) rather than relying on Auto / OpalDeskImeService.
     */
    public static boolean hasLockedSystemIme(DaemonConfig config) {
        if (config == null) {
            return false;
        }
        String locked = config.getDexLockedImeId();
        if (locked == null) {
            return false;
        }
        String trimmed = locked.trim();
        return !trimmed.isEmpty() && !BridgeProtocol.isManagedOpalImeId(trimmed);
    }

    public static int resolveWindowDisplayImePolicy(
            boolean hasPhysicalKeyboard,
            boolean remoteDesktopActive,
            boolean displayIsTrusted,
            int dexImeDisplayMode,
            boolean muteHostImeOnCast,
            boolean hasPhysicalExternalDisplay,
            boolean bridgeImeActive,
            int showImeWithHardKeyboard,
            boolean lockedSystemIme) {
        if (!displayIsTrusted) {
            return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
        }
        if (bridgeImeActive) {
            return BridgeProtocol.DISPLAY_IME_POLICY_LOCAL;
        }
        if (dexImeDisplayMode == BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST) {
            return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
        }
        if (dexImeDisplayMode == BridgeProtocol.DEX_IME_DISPLAY_ALWAYS_LOCAL || lockedSystemIme) {
            return BridgeProtocol.DISPLAY_IME_POLICY_LOCAL;
        }
        if (remoteDesktopActive) {
            return muteHostImeOnCast
                    ? BridgeProtocol.DISPLAY_IME_POLICY_LOCAL
                    : BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
        }
        if (hasPhysicalExternalDisplay || hasPhysicalKeyboard) {
            return BridgeProtocol.DISPLAY_IME_POLICY_LOCAL;
        }
        return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
    }

    public static int resolveRemoteOuterDisplayImePolicy(
            int dexImeDisplayMode,
            boolean muteHostImeOnCast,
            boolean displayIsTrusted,
            boolean bridgeImeActive,
            boolean lockedSystemIme) {
        if (!displayIsTrusted) {
            return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
        }
        if (bridgeImeActive) {
            return BridgeProtocol.DISPLAY_IME_POLICY_LOCAL;
        }
        if (dexImeDisplayMode == BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST) {
            return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
        }
        if (dexImeDisplayMode == BridgeProtocol.DEX_IME_DISPLAY_ALWAYS_LOCAL
                || lockedSystemIme
                || muteHostImeOnCast) {
            return BridgeProtocol.DISPLAY_IME_POLICY_LOCAL;
        }
        return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
    }

    public static boolean shouldRunFallbackImeProbe(
            boolean localImeActive,
            boolean hasPhysicalKeyboard,
            boolean remoteDesktopActive,
            int dexImeDisplayMode,
            boolean hasPhysicalExternalDisplay,
            boolean bridgeImeActive,
            boolean lastTapWasTouch,
            int showImeWithHardKeyboardMode,
            boolean lockedSystemIme) {
        if (bridgeImeActive || localImeActive) {
            return false;
        }
        if (dexImeDisplayMode == BridgeProtocol.DEX_IME_DISPLAY_ALWAYS_LOCAL) {
            return false;
        }
        if (dexImeDisplayMode == BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST) {
            return true;
        }
        if (lockedSystemIme) {
            return false;
        }
        if (remoteDesktopActive) {
            return true;
        }
        if (hasPhysicalExternalDisplay) {
            return false;
        }
        return !hasPhysicalKeyboard
                || showImeWithHardKeyboardMode == BridgeProtocol.HARD_KBD_SOFT_IME_SHOW
                || (showImeWithHardKeyboardMode != BridgeProtocol.HARD_KBD_SOFT_IME_HIDE
                        && lastTapWasTouch);
    }
}
