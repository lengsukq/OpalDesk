package io.github.lengsukq.opaldesk.daemon.ipc;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Surface;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.WindowProfileStore;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.input.DexImeManager;
import io.github.lengsukq.opaldesk.daemon.input.ExternalMouseRouter;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidDisplayDriver;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.HotspotController;
import io.github.lengsukq.opaldesk.daemon.platform.TaskApiAdapter;
import io.github.lengsukq.opaldesk.daemon.stream.OpalCastCompositorBridge;
import io.github.lengsukq.opaldesk.daemon.stream.RemoteStreamServer;
import io.github.lengsukq.opaldesk.daemon.util.DaemonLogBuffer;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Binder IPC dispatcher for the OpalDesk Universal Compositor, External Display EDID controls,
 * physical mouse display routing, and MacOS OpalCast v1.1 remote streaming.
 */
public final class BridgeBinderService extends Binder {
    private static final long HOTSPOT_IPC_TIMEOUT_MS = 8_000L;

    private final AndroidServices services;
    private final DaemonConfig config;
    private final HelperClientBridge helperBridge;
    private final CompositorEngine compositor;
    private final PerDisplayInputRouter inputRouter;
    private final ExternalMouseRouter mouseRouter;
    private final TaskApiAdapter taskApi;
    private final OpalCastCompositorBridge remoteBridge;
    private final Runnable shutdownTrigger;
    private final ExecutorService hotspotExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OpalBinderHotspot");
        t.setDaemon(true);
        return t;
    });
    private volatile AndroidDisplayDriver displayDriver;
    private volatile DexImeManager imeManager;
    private volatile Runnable imePolicySyncTrigger;

    public BridgeBinderService(
            AndroidServices services,
            DaemonConfig config,
            HelperClientBridge helperBridge,
            CompositorEngine compositor,
            PerDisplayInputRouter inputRouter,
            ExternalMouseRouter mouseRouter,
            TaskApiAdapter taskApi,
            OpalCastCompositorBridge remoteBridge,
            Runnable shutdownTrigger) {
        this.services = services;
        this.config = config;
        this.helperBridge = helperBridge;
        this.compositor = compositor;
        this.inputRouter = inputRouter;
        this.mouseRouter = mouseRouter;
        this.taskApi = taskApi;
        this.remoteBridge = remoteBridge;
        this.shutdownTrigger = shutdownTrigger;
        attachInterface(null, BridgeProtocol.BINDER_DESC);
    }

    public void bindImeControls(
            AndroidDisplayDriver displayDriver,
            DexImeManager imeManager,
            Runnable imePolicySyncTrigger) {
        this.displayDriver = displayDriver;
        this.imeManager = imeManager;
        this.imePolicySyncTrigger = imePolicySyncTrigger;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            if (reply != null) reply.writeString(BridgeProtocol.BINDER_DESC);
            return true;
        }
        if (!helperBridge.isTrustedCaller(Binder.getCallingUid())) {
            int callerUid = Binder.getCallingUid();
            System.err.println("OPALDESK_BINDER_REJECTED uid=" + callerUid + " code=" + code);
            throw new SecurityException("Untrusted OpalDesk caller uid=" + callerUid);
        }
        if (code >= 10 && code <= 99) {
            if (data == null) return false;
            data.enforceInterface(BridgeProtocol.BINDER_DESC);
        }

        switch (code) {
            case BridgeProtocol.TX_GET_DAEMON_STATUS: {
                if (reply != null) {
                    reply.writeInt(BridgeProtocol.PROTOCOL_VERSION);
                    reply.writeInt(android.os.Process.myUid());
                    reply.writeInt(inputRouter.getLastInjectStatus());
                    reply.writeInt(config.getInputBackendMode());
                    reply.writeInt(compositor.getActiveDisplayCount());
                    reply.writeInt(compositor.getEffectiveMaxDisplays());
                    reply.writeInt(compositor.getWindowCount());
                    reply.writeInt(config.isRootEnhanced() ? 1 : 0);
                    reply.writeInt(config.getCanvasWidth());
                    reply.writeInt(config.getCanvasHeight());
                    reply.writeInt(config.getCanvasDpi());
                    reply.writeInt(config.getTargetFps());
                    reply.writeInt(config.getWindowDpiScalePct());
                    reply.writeInt(config.getMouseTargetMode());
                    reply.writeInt(mouseRouter != null ? mouseRouter.getBoundMouseCount() : 0);
                    reply.writeInt(mouseRouter != null ? mouseRouter.getConnectedMouseCount() : 0);
                    reply.writeInt(mouseRouter != null ? mouseRouter.getBoundDisplayId() : -1);
                    reply.writeInt(services != null && services.isHostScreenOff() ? 1 : 0);
                    reply.writeInt(config.getGlobalCustomDpi());
                    reply.writeInt(config.isRemoteMicEnabled() ? 1 : 0);
                    reply.writeInt(config.isRemoteCameraEnabled() ? 1 : 0);
                    reply.writeInt(config.getAudioRouteMode());
                    reply.writeInt(config.getWindowSupersampleMode());
                    reply.writeInt(config.isForcePhoneSpeaker() ? 1 : 0);
                }
                return true;
            }
            case BridgeProtocol.TX_GET_SCENE_SNAPSHOT: {
                if (reply != null) {
                    reply.writeString(compositor.toSceneJson());
                }
                return true;
            }
            case BridgeProtocol.TX_OPEN_WINDOW: {
                String pkg = data.readString();
                String cls = data.readString();
                int profileCode = data.readInt();
                int left = data.readInt();
                int top = data.readInt();
                int right = data.readInt();
                int bottom = data.readInt();
                int userId = (data.dataAvail() >= 4) ? Math.max(0, data.readInt()) : 0;
                int winId = compositor.openOrFocusWindow(pkg, cls, userId, profileCode, left, top, right, bottom);
                if (reply != null) reply.writeInt(winId);
                return true;
            }
            case BridgeProtocol.TX_ATTACH_WINDOW_SURFACE: {
                int winId = data.readInt();
                int cw = data.readInt();
                int ch = data.readInt();
                int dpi = data.readInt();
                int fpsX100 = data.readInt();
                Surface surf = (data.readInt() != 0) ? Surface.CREATOR.createFromParcel(data) : null;
                float fps = (fpsX100 > 0) ? (fpsX100 / 100.0f) : 60.0f;
                int displayId = compositor.attachWindowSurface(winId, surf, cw, ch, dpi, fps);
                if (reply != null) reply.writeInt(displayId);
                return true;
            }
            case BridgeProtocol.TX_DETACH_WINDOW_SURFACE: {
                int winId = data.readInt();
                boolean releaseDisplay = data.readInt() != 0;
                if (releaseDisplay) {
                    WindowSession ws = compositor.getWindowSnapshot(winId);
                    if (ws != null && ws.taskId > 0) {
                        byte[] snap = taskApi.captureTaskSnapshotJpeg(ws.taskId);
                        compositor.updateCachedSnapshot(winId, snap);
                    }
                }
                boolean ok = compositor.detachWindowSurface(winId, releaseDisplay);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_UPDATE_WINDOW_FRAME: {
                int winId = data.readInt();
                int left = data.readInt();
                int top = data.readInt();
                int right = data.readInt();
                int bottom = data.readInt();
                String pres = data.readString();
                boolean ok = compositor.updateWindowFrame(winId, left, top, right, bottom, pres);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_RESIZE_WINDOW_DISPLAY: {
                int winId = data.readInt();
                int cw = data.readInt();
                int ch = data.readInt();
                int dpi = data.readInt();
                boolean ok = compositor.resizeWindowDisplay(winId, cw, ch, dpi);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_WINDOW_ACTION: {
                int winId = data.readInt();
                int action = data.readInt();
                WindowSession ws = compositor.getWindowSnapshot(winId);
                if (action == BridgeProtocol.WIN_ACTION_SEND_BACK) {
                    boolean ok = inputRouter.sendBackToWindow(ws);
                    if (ok && ws != null) {
                        compositor.notifyBackSent(ws.windowId);
                    }
                    if (reply != null) reply.writeInt(ok ? 1 : 0);
                    return true;
                }
                if (action == BridgeProtocol.WIN_ACTION_FOCUS
                        || action == BridgeProtocol.WIN_ACTION_MINIMIZE
                        || action == BridgeProtocol.WIN_ACTION_CLOSE) {
                    inputRouter.releaseAllHeldKeys();
                }
                byte[] preSnap = null;
                if (action == BridgeProtocol.WIN_ACTION_MINIMIZE && ws != null && ws.taskId > 0) {
                    preSnap = taskApi.captureTaskSnapshotJpeg(ws.taskId);
                }
                boolean ok = compositor.performWindowAction(winId, action, preSnap);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_INJECT_WINDOW_MOTION: {
                int winId = data.readInt();
                int action = data.readInt();
                long downTime = data.readLong();
                long eventTime = data.readLong();
                int source = data.readInt();
                int buttonState = data.readInt();
                int actionButton = data.readInt();
                float hScroll = data.readFloat();
                float vScroll = data.readFloat();
                int count = Math.max(0, Math.min(10, data.readInt()));
                if (count <= 0) {
                    if (reply != null) reply.writeInt(0);
                    return true;
                }
                int[] ids = new int[count];
                int[] toolTypes = new int[count];
                float[] xs = new float[count];
                float[] ys = new float[count];
                float[] pressures = new float[count];
                for (int i = 0; i < count; i++) {
                    ids[i] = data.readInt();
                    toolTypes[i] = data.readInt();
                    xs[i] = data.readFloat();
                    ys[i] = data.readFloat();
                    pressures[i] = data.readFloat();
                }
                int motionFlags = (data.dataAvail() >= 4) ? data.readInt() : 0;
                float[] touchMajors = null;
                float[] touchMinors = null;
                if (data.dataAvail() >= count * 8) {
                    touchMajors = new float[count];
                    touchMinors = new float[count];
                    for (int i = 0; i < count; i++) {
                        touchMajors[i] = data.readFloat();
                        touchMinors[i] = data.readFloat();
                    }
                }
                WindowSession ws = compositor.getWindowSnapshot(winId);
                if ((action & android.view.MotionEvent.ACTION_MASK) == android.view.MotionEvent.ACTION_DOWN
                        && ws != null && !ws.focused) {
                    inputRouter.releaseAllHeldKeys();
                    compositor.performWindowAction(winId, BridgeProtocol.WIN_ACTION_FOCUS, null);
                    ws = compositor.getWindowSnapshot(winId);
                }
                boolean ok = inputRouter.injectWindowMotion(
                        ws, action, downTime, eventTime, source, buttonState, actionButton,
                        hScroll, vScroll, ids, toolTypes, xs, ys, pressures,
                        motionFlags, touchMajors, touchMinors);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_INJECT_WINDOW_KEY: {
                int winId = data.readInt();
                int action = data.readInt();
                int keyCode = data.readInt();
                int metaState = data.readInt();
                int deviceId = (data.dataAvail() >= 4) ? data.readInt() : KeyCharacterMap.VIRTUAL_KEYBOARD;
                int scanCode = (data.dataAvail() >= 4) ? data.readInt() : 0;
                int repeatCount = (data.dataAvail() >= 4) ? data.readInt() : 0;
                WindowSession ws = compositor.getWindowSnapshot(winId);
                boolean ok = inputRouter.injectWindowKey(ws, action, keyCode, metaState, deviceId, scanCode, repeatCount);
                if (ok && ws != null && keyCode == KeyEvent.KEYCODE_BACK && action == KeyEvent.ACTION_UP) {
                    compositor.notifyBackSent(ws.windowId);
                }
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_GET_WINDOW_SNAPSHOT: {
                int winId = data.readInt();
                byte[] snap = compositor.getHibernatedSnapshotBytes(winId);
                if (snap == null) {
                    WindowSession ws = compositor.getWindowSnapshot(winId);
                    if (ws != null && ws.taskId > 0) {
                        snap = taskApi.captureTaskSnapshotJpeg(ws.taskId);
                        compositor.updateCachedSnapshot(winId, snap);
                    }
                }
                if (reply != null) reply.writeByteArray(snap != null ? snap : new byte[0]);
                return true;
            }
            case BridgeProtocol.TX_UPDATE_COMPOSITOR_CONFIG: {
                int inputMode = data.readInt();
                int maxVd = data.readInt();
                int canvasW = data.readInt();
                int canvasH = data.readInt();
                int canvasDpi = data.readInt();
                int dockInsetDp = (data.dataAvail() >= 4) ? data.readInt() : -1;
                int topBarInsetDp = (data.dataAvail() >= 4) ? data.readInt() : -1;
                int prevInputMode = config.getInputBackendMode();
                int prevMaxVd = config.getMaxActiveDisplays();
                config.updateRuntimeConfig(inputMode, maxVd, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp);
                if (maxVd >= DaemonConfig.MIN_MAX_VD && maxVd <= DaemonConfig.HARD_MAX_VD) {
                    compositor.setConfiguredMaxDisplays(config.getMaxActiveDisplays());
                }
                int nextInputMode = config.getInputBackendMode();
                int nextMaxVd = config.getMaxActiveDisplays();
                int status = (inputMode >= BridgeProtocol.INPUT_BACKEND_AUTO
                        && inputMode <= BridgeProtocol.INPUT_BACKEND_UHID
                        && (nextInputMode != prevInputMode || nextInputMode == BridgeProtocol.INPUT_BACKEND_UHID))
                        ? inputRouter.onInputBackendConfigChanged(nextInputMode)
                        : inputRouter.getLastInjectStatus();
                if (nextInputMode != prevInputMode || nextMaxVd != prevMaxVd) {
                    System.out.println("OPALDESK_CFG_UPDATE inputMode=" + prevInputMode + "->" + nextInputMode
                            + " injectStatus=" + status + " maxVd=" + prevMaxVd + "->" + nextMaxVd);
                }
                if (reply != null) reply.writeInt(status);
                return true;
            }
            case BridgeProtocol.TX_CLOSE_ALL_WINDOWS: {
                boolean removeTasks = data.readInt() != 0;
                System.out.println("OPALDESK_CLOSE_ALL_WINDOWS removeTasks=" + removeTasks);
                compositor.closeAllWindows(removeTasks);
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_GET_REMOTE_STREAM_STATUS: {
                OpalCastCompositorBridge.RemoteStatusSnapshot st = (remoteBridge != null)
                        ? remoteBridge.getStatusSnapshot()
                        : new OpalCastCompositorBridge.RemoteStatusSnapshot(false, 0, "", 0, 0, 0, 0, false, 0, "", false, 0, "", -1);
                if (reply != null) {
                    reply.writeInt(st.connected ? 1 : 0);
                    reply.writeInt(st.sinkType);
                    reply.writeString(st.peerName);
                    reply.writeInt(st.width);
                    reply.writeInt(st.height);
                    reply.writeInt(st.fpsX100);
                    reply.writeInt(st.bitrateKbps);
                    reply.writeInt(st.wifiEnabled ? 1 : 0);
                    reply.writeInt(st.wifiPort);
                    reply.writeString(st.certFingerprint);
                    reply.writeInt(st.activeSessionPermanent ? 1 : 0);
                    reply.writeInt(st.trustedCount);
                    reply.writeString(st.lanIp);
                    reply.writeInt(st.desktopDisplayId);
                    reply.writeString(st.usbTetherIp);
                    reply.writeString(st.usbTetherInterface);
                    reply.writeInt(st.tlsBindScope);
                    reply.writeString(st.standalonePackagesCsv);
                }
                return true;
            }
            case BridgeProtocol.TX_SET_WIFI_STREAM_ENABLED: {
                boolean enable = data.readInt() != 0;
                int port = data.readInt();
                int bindScope = (data.dataAvail() >= 4)
                        ? data.readInt()
                        : BridgeProtocol.TLS_BIND_SCOPE_ALL;
                RemoteStreamServer.WifiConfigStatus st = (remoteBridge != null)
                        ? remoteBridge.configureWifi(enable, port, bindScope)
                        : new RemoteStreamServer.WifiConfigStatus(false, 0, "", BridgeProtocol.TLS_BIND_SCOPE_ALL);
                System.out.println("OPALDESK_WIFI_STREAM_CFG reqEnable=" + enable
                        + " scope=" + bindScope + " effective=" + st.enabled
                        + " effScope=" + st.bindScope + " port=" + st.port);
                if (reply != null) {
                    reply.writeInt(st.enabled ? 1 : 0);
                    reply.writeInt(st.port);
                    reply.writeString(st.certFingerprint);
                    reply.writeInt(st.bindScope);
                }
                return true;
            }
            case BridgeProtocol.TX_REGENERATE_WIFI_PIN: {
                // Legacy no-op: static 6-digit PIN pairing has been replaced by interactive consent.
                if (reply != null) {
                    reply.writeString("");
                }
                return true;
            }
            case BridgeProtocol.TX_DISCONNECT_REMOTE_STREAM: {
                if (remoteBridge != null) remoteBridge.disconnectActiveClient();
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SET_WIRED_DISPLAY_ROTATION: {
                int displayId = data.readInt();
                int rotation = data.readInt();
                boolean remoteDisplay = remoteBridge != null && remoteBridge.hasActiveDesktopSession()
                        && displayId == remoteBridge.getActiveDesktopDisplayId();
                boolean ok = !remoteDisplay && services != null
                        && services.setWiredDisplayRotation(displayId, rotation);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SET_EXTERNAL_DISPLAY_MODE: {
                int displayId = data.readInt();
                int reqW = data.readInt();
                int reqH = data.readInt();
                int fpsX100 = data.readInt();
                int scalingMode = (data.dataAvail() >= 4)
                        ? data.readInt()
                        : BridgeProtocol.EXTERNAL_SCALING_SMART_AUTO;
                float reqFps = fpsX100 / 100f;
                boolean ok;
                if (remoteBridge != null && remoteBridge.hasActiveDesktopSession()
                        && (displayId <= 0 || displayId == remoteBridge.getActiveDesktopDisplayId())) {
                    ok = remoteBridge.reconfigureActiveDesktop(reqW, reqH, reqFps);
                } else {
                    ok = services != null
                            && services.setExternalDisplayMode(displayId, reqW, reqH, reqFps, scalingMode);
                }
                System.out.println("OPALDESK_EXT_DISPLAY_MODE displayId=" + displayId
                        + " req=" + reqW + "x" + reqH + "@" + reqFps
                        + " scaling=" + scalingMode + " ok=" + ok);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_UPDATE_DISPLAY_PREFS: {
                int targetFps = data.readInt();
                int dpiScalePct = data.readInt();
                int reqSupersample = (data.dataAvail() >= 4) ? data.readInt() : -1;
                int prevFps = config.getTargetFps();
                int prevDpi = config.getWindowDpiScalePct();
                int prevSupersample = config.getWindowSupersampleMode();
                config.updateDisplayPrefs(targetFps, dpiScalePct, reqSupersample);
                int nextFps = config.getTargetFps();
                int nextDpi = config.getWindowDpiScalePct();
                int nextSupersample = config.getWindowSupersampleMode();
                if (nextDpi != prevDpi || nextSupersample != prevSupersample) {
                    compositor.reapplyWindowDpiScale();
                }
                if (nextFps != prevFps) {
                    boolean remoteActive = remoteBridge != null && remoteBridge.hasActiveDesktopSession();
                    int boundExtId = (mouseRouter != null) ? mouseRouter.getBoundDisplayId() : -1;
                    float autoFallback;
                    if (remoteActive) {
                        autoFallback = remoteBridge.getActiveNativeFps();
                    } else if (services != null && boundExtId > 0) {
                        autoFallback = services.getDisplayRefreshRate(boundExtId);
                    } else if (services != null) {
                        autoFallback = services.getDisplayRefreshRate(android.view.Display.DEFAULT_DISPLAY);
                    } else {
                        autoFallback = 60f;
                    }
                    compositor.reapplyTargetFps(autoFallback);
                    if (remoteActive) {
                        remoteBridge.applyTargetFpsIfActive(nextFps);
                    } else if (services != null && boundExtId > 0 && nextFps > 0) {
                        services.setExternalDisplayRefreshRate(boundExtId, (float) nextFps);
                    }
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SET_MOUSE_TARGET: {
                int targetMode = data.readInt();
                int externalDisplayId = data.readInt();
                int boundCount = (mouseRouter != null)
                        ? mouseRouter.setMouseTarget(targetMode, externalDisplayId)
                        : 0;
                if (reply != null) {
                    reply.writeInt(1);
                    reply.writeInt(boundCount);
                }
                return true;
            }
            case BridgeProtocol.TX_SET_POINTER_SPEED: {
                float sensitivity = data.readFloat();
                boolean ok = mouseRouter != null && mouseRouter.applyHardwarePointerSpeed(sensitivity);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SET_HOST_SCREEN_POWER: {
                boolean screenOn = data.readInt() != 0;
                boolean ok = services != null && services.setPrimaryPhysicalDisplayPower(screenOn);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SET_LOCAL_IME_FOCUS: {
                boolean focused = data.readInt() != 0;
                int hostDisplayId = (data.dataAvail() >= 4)
                        ? data.readInt()
                        : android.view.Display.DEFAULT_DISPLAY;
                int remoteDispId = (remoteBridge != null) ? remoteBridge.getActiveDesktopDisplayId() : -1;
                boolean isRemoteHostDisplay = (remoteDispId > 0 && hostDisplayId == remoteDispId);
                if (inputRouter != null) {
                    if (remoteDispId <= 0 || !isRemoteHostDisplay) {
                        inputRouter.setLocalImeActive(focused);
                    }
                }
                if (remoteBridge != null) {
                    if (isRemoteHostDisplay) {
                        remoteBridge.setLocalHostTextFieldFocused(focused);
                    } else if (!focused && remoteDispId <= 0) {
                        remoteBridge.setLocalHostTextFieldFocused(false);
                    }
                }
                if (focused && services != null) {
                    int targetDisplay = (hostDisplayId >= 0)
                            ? hostDisplayId
                            : android.view.Display.DEFAULT_DISPLAY;
                    services.focusDisplay(targetDisplay);
                } else if (!focused && services != null && mouseRouter != null && mouseRouter.isHostMouseDisplayAnchored()) {
                    WindowSession focusedWin = compositor.getFocusedLiveWindow();
                    if (focusedWin != null && focusedWin.displayId > 0) {
                        services.focusDisplay(focusedWin.displayId);
                    }
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_GET_TRUSTED_PEERS: {
                String json = (remoteBridge != null) ? remoteBridge.getTrustedPeersJson() : "[]";
                if (reply != null) reply.writeString(json);
                return true;
            }
            case BridgeProtocol.TX_REVOKE_TRUSTED_PEER: {
                String clientId = data.readString();
                boolean ok = remoteBridge != null && remoteBridge.revokeTrustedClient(clientId);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_GET_PENDING_PAIRING: {
                String json = (remoteBridge != null) ? remoteBridge.getPendingPairingJson() : "";
                if (reply != null) reply.writeString(json);
                return true;
            }
            case BridgeProtocol.TX_RESPOND_PAIRING: {
                String requestId = data.readString();
                int decision = data.readInt();
                boolean ok = remoteBridge != null && remoteBridge.respondToPairing(requestId, decision);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_INJECT_REMOTE_TRACKPAD: {
                int action = data.readInt();
                float x = data.readFloat();
                float y = data.readFloat();
                float hScroll = data.readFloat();
                float vScroll = data.readFloat();
                int buttonState = data.readInt();
                boolean ok = remoteBridge != null
                        && remoteBridge.injectHostTrackpadEvent(action, x, y, hScroll, vScroll, buttonState);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_GET_DAEMON_LOGS: {
                int maxLines = data.readInt();
                String logs = DaemonLogBuffer.snapshotTail(maxLines);
                if (reply != null) reply.writeString(logs);
                return true;
            }
            case BridgeProtocol.TX_SET_ADVANCED_DPI_CONFIG: {
                int globalCustomDpi = data.readInt();
                boolean replaceAppDpis = data.readInt() != 0;
                String appDpisRaw = data.readString();
                config.setGlobalCustomDpi(globalCustomDpi);
                if (replaceAppDpis) {
                    config.replaceAllAppCustomDpis(WindowProfileStore.parseAppDpisPayload(appDpisRaw));
                }
                compositor.reapplyWindowDpiScale();
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SET_APP_CUSTOM_DPI: {
                String pkg = data.readString();
                int customDpi = data.readInt();
                config.setAppCustomDpi(pkg, customDpi);
                compositor.reapplyAppDpi(pkg);
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SYNC_APP_WINDOW_BOUNDS: {
                String boundsRaw = data.readString();
                config.replaceAllWindowBounds(WindowProfileStore.parseAppBoundsPayload(boundsRaw));
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_GET_ADVANCED_CONFIG_STATE: {
                if (reply != null) reply.writeString(config.toAdvancedStateJson());
                return true;
            }
            case BridgeProtocol.TX_SET_REMOTE_MEDIA_CONFIG: {
                boolean micEnabled = data.readInt() != 0;
                boolean cameraEnabled = data.readInt() != 0;
                boolean prevMic = config.isRemoteMicEnabled();
                boolean prevCamera = config.isRemoteCameraEnabled();
                boolean accepted = config.setRemoteMediaConfig(micEnabled, cameraEnabled);
                boolean effectiveCamera = config.isRemoteCameraEnabled();
                if (remoteBridge != null) {
                    remoteBridge.applyRemoteMediaPolicy(
                            micEnabled,
                            effectiveCamera,
                            micEnabled && !prevMic,
                            effectiveCamera && !prevCamera);
                }
                if (reply != null) reply.writeInt(accepted ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SET_AUDIO_ROUTE_MODE: {
                int mode = data.readInt();
                config.setAudioRouteMode(mode);
                if (remoteBridge != null) {
                    remoteBridge.applyAudioRouteMode(config.getAudioRouteMode());
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_LAUNCH_EXTERNAL_DESKTOP: {
                int displayId = data.readInt();
                boolean isWireless = data.readInt() != 0;
                boolean ok = services != null && services.launchExternalDesktopOnDisplay(displayId, isWireless);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SET_DEX_IME_CONFIG: {
                int displayMode = data.readInt();
                String lockedImeId = data.readString();
                boolean muteHostOnCast = data.readInt() != 0;
                int showWithHardKbd = (data.dataAvail() >= 4)
                        ? data.readInt()
                        : BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
                boolean autoBridgeOnCast = (data.dataAvail() >= 4)
                        ? (data.readInt() != 0)
                        : config.isAutoBridgeImeOnCast();
                config.updateDexImeConfig(displayMode, lockedImeId, muteHostOnCast, showWithHardKbd, autoBridgeOnCast);
                DexImeManager mgr = this.imeManager;
                if (mgr != null) {
                    mgr.onConfigUpdated();
                }
                Runnable sync = this.imePolicySyncTrigger;
                if (sync != null) {
                    sync.run();
                }
                String activeIme = (mgr != null) ? mgr.getCurrentDefaultImeIdSafe() : "";
                System.out.println("OPALDESK_DEX_IME_CFG mode=" + config.getDexImeDisplayMode()
                        + " locked=" + config.getDexLockedImeId()
                        + " muteCast=" + config.isMuteHostImeOnCast()
                        + " hardKbd=" + config.getShowImeWithHardKeyboard()
                        + " autoBridgeCast=" + config.isAutoBridgeImeOnCast()
                        + " activeIme=" + activeIme);
                if (reply != null) {
                    reply.writeInt(1);
                    reply.writeString(activeIme);
                }
                return true;
            }
            case BridgeProtocol.TX_SET_DEX_IME_SESSION_ACTIVE: {
                boolean active = data.readInt() != 0;
                DexImeManager mgr = this.imeManager;
                if (mgr != null) {
                    mgr.setClientDexSessionActive(active);
                }
                Runnable sync = this.imePolicySyncTrigger;
                if (sync != null) {
                    sync.run();
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_GET_SYSTEM_IME_STATE: {
                DexImeManager mgr = this.imeManager;
                boolean physKbd = mouseRouter != null && mouseRouter.hasPhysicalKeyboard();
                boolean physExt = mouseRouter != null && mouseRouter.hasPhysicalExternalDisplay();
                boolean remoteDesktop = remoteBridge != null && remoteBridge.hasActiveDesktopSession();
                boolean bridgeImeActive = mgr != null && mgr.isBridgeImeConfiguredOrActive();
                boolean lockedSystemIme = io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver.hasLockedSystemIme(config);
                int effPolicy = io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver.resolveWindowDisplayImePolicy(
                        physKbd,
                        remoteDesktop,
                        true,
                        config.getDexImeDisplayMode(),
                        config.isMuteHostImeOnCast(),
                        physExt,
                        bridgeImeActive,
                        config.getShowImeWithHardKeyboard(),
                        lockedSystemIme);
                String json = (mgr != null) ? mgr.toStateJson(effPolicy, physKbd) : "{}";
                if (reply != null) reply.writeString(json);
                return true;
            }
            case BridgeProtocol.TX_NOTIFY_BRIDGE_IME_EVENT: {
                int evtType = data.readInt();
                int imeDisplayId = data.readInt();
                int inputType = data.readInt();
                String pkg = data.readString();
                DexImeManager mgr = this.imeManager;
                String yieldedImeId = "";
                if (evtType == BridgeProtocol.BRIDGE_IME_EVT_YIELD_TO_DISPLAY0) {
                    boolean localDesktopPinned = mouseRouter != null && mouseRouter.isLocalDesktopPinned();
                    boolean hostScreenOff = services != null && services.isHostScreenOff();
                    if (!localDesktopPinned && !hostScreenOff && mgr != null) {
                        yieldedImeId = mgr.yieldToDisplay0OriginalIme();
                        Runnable sync = this.imePolicySyncTrigger;
                        if (sync != null && !yieldedImeId.isEmpty()) {
                            sync.run();
                        }
                    }
                } else if (evtType == BridgeProtocol.BRIDGE_IME_EVT_SHOW_REQUESTED) {
                    boolean handledRemote = remoteBridge != null
                            && remoteBridge.onBridgeImeShowRequested(imeDisplayId, pkg != null ? pkg : "", inputType);
                    if (!handledRemote) {
                        WindowSession focused = compositor.getFocusedLiveWindow();
                        if (focused != null && focused.isLive()
                                && (imeDisplayId <= 0 || focused.displayId == imeDisplayId)) {
                            int hostType = io.github.lengsukq.opaldesk.daemon.input.ImmsDumpInspector
                                    .sanitizeHostInputType(inputType);
                            helperBridge.pushImeRequest(focused.windowId, true, hostType);
                        }
                    }
                } else if (evtType == BridgeProtocol.BRIDGE_IME_EVT_HIDE_OR_FINISH) {
                    boolean handledRemote = remoteBridge != null
                            && remoteBridge.onBridgeImeHideRequested(imeDisplayId, pkg != null ? pkg : "");
                    if (!handledRemote) {
                        WindowSession focused = compositor.getFocusedLiveWindow();
                        if (focused != null && (imeDisplayId <= 0 || focused.displayId == imeDisplayId)) {
                            helperBridge.pushImeRequest(focused.windowId, false, 0);
                        }
                    }
                }
                if (reply != null) {
                    reply.writeInt(1);
                    reply.writeString(yieldedImeId != null ? yieldedImeId : "");
                }
                return true;
            }
            case BridgeProtocol.TX_SYNC_NOTIFICATIONS: {
                String notifJson = data.readString();
                if (remoteBridge != null && notifJson != null && !notifJson.isEmpty()) {
                    remoteBridge.onNotificationsSyncedFromHelper(notifJson);
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SYNC_MEDIA_STATE: {
                String mediaJson = data.readString();
                if (remoteBridge != null && mediaJson != null && !mediaJson.isEmpty()) {
                    remoteBridge.onMediaStateSyncedFromHelper(mediaJson);
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SYNC_CALL_STATE: {
                String callJson = data.readString();
                if (remoteBridge != null && callJson != null && !callJson.isEmpty()) {
                    remoteBridge.onCallStateSyncedFromHelper(callJson);
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_TRIGGER_HOTSPOT: {
                String clientId = data.readString();
                String nonceHex = data.readString();
                String hmacHex = data.readString();
                String resultJson = executeHotspotTriggerBounded(clientId, nonceHex, hmacHex);
                if (reply != null) reply.writeString(resultJson);
                return true;
            }
            case BridgeProtocol.TX_GET_SECONDARY_USER_APPS: {
                String json = (services != null)
                        ? services.querySecondaryUserLaunchableAppsJson()
                        : "[]";
                if (reply != null) reply.writeString(json);
                return true;
            }
            case BridgeProtocol.TX_GET_INPUT_BINDINGS: {
                if (reply != null) reply.writeString(config.getInputBindingsJson());
                return true;
            }
            case BridgeProtocol.TX_SET_INPUT_BINDINGS: {
                String rulesJson = data.readString();
                String normalized = config.setInputBindingsJson(rulesJson);
                if (remoteBridge != null) {
                    remoteBridge.reloadInputBindings(normalized);
                }
                if (reply != null) {
                    reply.writeInt(1);
                    reply.writeString(normalized);
                }
                return true;
            }
            case BridgeProtocol.TX_INPUT_BINDING_CAPTURE: {
                int op = data.readInt();
                String captured = "";
                boolean active = false;
                if (remoteBridge != null) {
                    if (op == BridgeProtocol.INPUT_CAPTURE_OP_START) remoteBridge.setInputBindingCaptureMode(true);
                    else if (op == BridgeProtocol.INPUT_CAPTURE_OP_STOP) remoteBridge.setInputBindingCaptureMode(false);
                    else if (op == BridgeProtocol.INPUT_CAPTURE_OP_POLL) captured = remoteBridge.pollLastCapturedInputEventJson();
                    active = remoteBridge.isInputBindingCaptureMode();
                }
                if (reply != null) {
                    reply.writeInt(active ? 1 : 0);
                    reply.writeString(captured);
                }
                return true;
            }
            case BridgeProtocol.TX_SET_FORCE_PHONE_SPEAKER: {
                boolean enable = data.readInt() != 0;
                boolean persist = (data.dataAvail() >= 4) ? (data.readInt() != 0) : true;
                boolean preferLocal = (data.dataAvail() >= 4) ? (data.readInt() != 0) : config.isPreferLocalAudio();
                if (persist) config.setHostAudioPreference(enable, preferLocal);
                // Persist the preference independently of the current display lifetime.
                // A daemon reconnect without an external monitor must not force global speaker audio.
                boolean hasPhysicalDisplay = mouseRouter != null && mouseRouter.hasPhysicalExternalDisplay();
                boolean ok = false;
                if (services != null) {
                    if (enable && preferLocal && !hasPhysicalDisplay) {
                        ok = services.setForcePhoneSpeaker(false, true);
                    } else {
                        ok = services.setForcePhoneSpeaker(enable, preferLocal);
                    }
                }
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SHUTDOWN: {
                System.out.println("OPALDESK_SHUTDOWN_REQUESTED");
                shutdownTrigger.run();
                if (reply != null) reply.writeInt(1);
                new Thread(() -> {
                    SystemClock.sleep(150L);
                    System.exit(0);
                }, "OpalBinderExit").start();
                return true;
            }
            default:
                return super.onTransact(code, data, reply, flags);
        }
    }

    private String executeHotspotTriggerBounded(String clientId, String nonceHex, String hmacHex) {
        if (remoteBridge == null) {
            return HotspotController.HotspotResult.unauthorized(RemoteStreamServer.DEFAULT_WIFI_PORT).toJson();
        }
        Future<String> future = hotspotExecutor.submit(
                () -> remoteBridge.triggerHotspotForBleClient(clientId, nonceHex, hmacHex));
        try {
            return future.get(HOTSPOT_IPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            System.err.println("OPALDESK_HOTSPOT_IPC_TIMEOUT ms=" + HOTSPOT_IPC_TIMEOUT_MS);
            return new HotspotController.HotspotResult(
                    HotspotController.STATUS_NEEDS_USER_TOGGLE,
                    "",
                    "",
                    RemoteStreamServer.DEFAULT_WIFI_PORT,
                    HotspotController.MSG_NEEDS_USER_TOGGLE).toJson();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return new HotspotController.HotspotResult(
                    HotspotController.STATUS_NEEDS_USER_TOGGLE,
                    "",
                    "",
                    RemoteStreamServer.DEFAULT_WIFI_PORT,
                    HotspotController.MSG_NEEDS_USER_TOGGLE).toJson();
        } catch (ExecutionException | RuntimeException e) {
            System.err.println("OPALDESK_HOTSPOT_IPC_ERR: " + e.getMessage());
            return new HotspotController.HotspotResult(
                    HotspotController.STATUS_NEEDS_USER_TOGGLE,
                    "",
                    "",
                    RemoteStreamServer.DEFAULT_WIFI_PORT,
                    HotspotController.MSG_NEEDS_USER_TOGGLE).toJson();
        }
    }
}
