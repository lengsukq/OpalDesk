package io.github.lengsukq.opaldesk.daemon.ipc;

import io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership;

import static io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol.*;

/**
 * Static routing and grant contract, applied only after caller and descriptor checks.
 * Grant-bearing requests start with (owner Binder, generation long). A successful
 * begin is balanced once in the dispatcher's finally, including malformed requests.
 * No per-event objects, lambdas or lookups in mutable collections.
 */
enum BridgeTransactionPolicy {
    CORE, PEER, PROFILE,
    WINDOW(false, 0), WINDOW_ID(false, -1),
    MAINTENANCE(true, 0), MAINTENANCE_ID(true, -1),
    DETACH(false, 0);

    final boolean requiresGrant;
    final boolean permitsIdle;
    // An invalid ID is -1; a failed boolean operation is 0.
    final int deniedReply;

    BridgeTransactionPolicy() {
        requiresGrant = false;
        permitsIdle = false;
        deniedReply = 0;
    }

    BridgeTransactionPolicy(boolean permitsIdle, int deniedReply) {
        requiresGrant = true;
        this.permitsIdle = permitsIdle;
        this.deniedReply = deniedReply;
    }

    boolean beginWindow(DesktopOwnership ownership, Object owner, long generation) {
        if (!requiresGrant) return false;
        if (permitsIdle && owner == null && generation == 0) return ownership.beginIdleMaintenance();
        // The previous renderer may still detach its own surface after a display handoff.
        return ownership.beginSurface(owner, generation, this != DETACH);
    }

    /** Explicit allowlist: a new operation must opt into a grant / dispatch policy. */
    static BridgeTransactionPolicy forCode(int code) {
        switch (code) {
            case TX_OPEN_WINDOW:
            case TX_OPEN_INDEPENDENT_WINDOW:
            case TX_RESTORE_WINDOW_INSTANCE:
                return MAINTENANCE_ID;
            case TX_UPDATE_WINDOW_FRAME:
            case TX_WINDOW_ACTION:
            case TX_CLOSE_ALL_WINDOWS:
                return MAINTENANCE;
            case TX_OPEN_STAGE_WINDOW:
            case TX_PREPARE_WIDGET_ACTION:
            case TX_ATTACH_WINDOW_SURFACE:
                return WINDOW_ID;
            case TX_DETACH_WINDOW_SURFACE:
                return DETACH;
            case TX_RESIZE_WINDOW_DISPLAY:
            case TX_AUTOMATION_TAP:
            case TX_INJECT_WINDOW_KEY:
            case TX_INJECT_WINDOW_MOTION:
            case TX_INJECT_NATIVE_WINDOW_MOTION:
            case TX_INJECT_NATIVE_WINDOW_KEY:
            case TX_WORKSPACE_REPLAY:
            case TX_MOUSE_CROSSING:
            case TX_MOUSE_CROSSING_GLOBAL:
            case TX_VIRTUAL_GAMEPAD:
            case TX_REMOTE_INPUT_HIT_MAP:
                return WINDOW;
            case TX_GET_TRUSTED_PEERS:
            case TX_REVOKE_TRUSTED_PEER:
            case TX_GET_PENDING_PAIRING:
            case TX_RESPOND_PAIRING:
            case TX_HOST_LINK_PERMISSION:
            case TX_HOST_SHARE_LINK:
            case TX_HOST_SHARE_TARGETS:
            case TX_HOST_SHARE_FILE:
            case TX_CLIPBOARD_OWNER:
            case TX_SCREENSHOT_CLIP:
            case TX_SYNC_NOTIFICATIONS:
            case TX_SYNC_MEDIA_STATE:
            case TX_SYNC_CALL_STATE:
            case TX_TRIGGER_HOTSPOT:
            case TX_OPEN_USB_REVERSE:
            case TX_CLOSE_USB_REVERSE:
            case TX_USB_REVERSE_STATE:
                return PEER;
            case TX_SET_ADVANCED_DPI_CONFIG:
            case TX_SET_APP_CUSTOM_DPI:
            case TX_SYNC_APP_WINDOW_BOUNDS:
            case TX_GET_ADVANCED_CONFIG_STATE:
            case TX_GET_APP_RENDER_RESOLUTION:
            case TX_SET_APP_RENDER_RESOLUTION:
                return PROFILE;
            case TX_GET_DAEMON_STATUS:
            case TX_GET_SCENE_SNAPSHOT:
            case TX_GET_WINDOW_SNAPSHOT:
            case TX_UPDATE_COMPOSITOR_CONFIG:
            case TX_GET_REMOTE_STREAM_STATUS:
            case TX_SET_WIFI_STREAM_ENABLED:
            case TX_REGENERATE_WIFI_PIN:
            case TX_DISCONNECT_REMOTE_STREAM:
            case TX_SET_EXTERNAL_DISPLAY_MODE:
            case TX_UPDATE_DISPLAY_PREFS:
            case TX_SET_MOUSE_TARGET:
            case TX_SET_POINTER_SPEED:
            case TX_SET_HOST_SCREEN_POWER:
            case TX_SET_LOCAL_IME_FOCUS:
            case TX_INJECT_REMOTE_TRACKPAD:
            case TX_GET_DAEMON_LOGS:
            case TX_SET_REMOTE_MEDIA_CONFIG:
            case TX_SET_AUDIO_ROUTE_MODE:
            case TX_SET_CAST_AUDIO_BITRATE:
            case TX_SET_PSEUDO_BLACKOUT_MODE:
            case TX_HOST_BLACKOUT_DISMISSED:
            case TX_SET_BETA_PERIPHERAL_LOCK:
            case TX_GET_BETA_PERIPHERAL_STATE:
            case TX_GET_GAMESTREAM_STATE:
            case TX_GAMESTREAM_COMMAND:
            case TX_PROJECTION_CONNECTOR:
            case TX_PROJECTION_START:
            case TX_OFFICIAL_PLUGIN_STATE:
            case TX_OFFICIAL_PLUGIN_INSTALL:
            case TX_OFFICIAL_PLUGIN_UNINSTALL:
            case TX_OFFICIAL_PLUGIN_VERIFY_MANIFEST:
            case TX_OFFICIAL_PLUGIN_SETTINGS:
            case TX_OFFICIAL_PLUGIN_SETTING_CHANGE:
            case TX_OFFICIAL_PLUGIN_EXPORT_IPV6:
            case TX_ACQUIRE_DESKTOP_OWNERSHIP:
            case TX_RELEASE_DESKTOP_OWNERSHIP:
            case TX_DESKTOP_RENDERER_READY:
            case TX_RESERVE_PHYSICAL_LAUNCH:
            case TX_CANCEL_PHYSICAL_LAUNCH:
            case TX_LAUNCH_EXTERNAL_DESKTOP:
            case TX_SET_DEX_IME_CONFIG:
            case TX_SET_DEX_IME_SESSION_ACTIVE:
            case TX_GET_SYSTEM_IME_STATE:
            case TX_NOTIFY_BRIDGE_IME_EVENT:
            case TX_GET_SECONDARY_USER_APPS:
            case TX_GET_WINDOW_LAYER_FPS:
            case TX_GET_DEVICE_HARDWARE:
            case TX_GET_INPUT_BINDINGS:
            case TX_SET_INPUT_BINDINGS:
            case TX_INPUT_BINDING_CAPTURE:
            case TX_SET_FORCE_PHONE_SPEAKER:
            case TX_SET_WIRED_DISPLAY_ROTATION:
            case TX_ENABLE_CONNECTED_EXTERNAL_DISPLAYS:
            case TX_HOLD_RESOURCE_RECLAIM:
            case TX_RELEASE_LOCAL_INPUT:
            case TX_PREPARE_UNINSTALL:
            case TX_SHUTDOWN:
                return CORE;
            default:
                return null;
        }
    }
}
