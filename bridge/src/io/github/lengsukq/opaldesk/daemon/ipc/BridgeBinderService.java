package io.github.lengsukq.opaldesk.daemon.ipc;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Surface;

import io.github.lengsukq.opaldesk.daemon.config.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.input.DexImeManager;
import io.github.lengsukq.opaldesk.daemon.input.BetaPeripheralRouter;
import io.github.lengsukq.opaldesk.daemon.input.ExternalMouseRouter;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidDisplayDriver;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.TaskApiAdapter;
import io.github.lengsukq.opaldesk.daemon.stream.OpalCastCompositorBridge;

/**
 * Binder IPC dispatcher for the OpalDesk Universal Compositor, External Display EDID controls,
 * physical mouse display routing, and MacOS OpalCast v1.1 remote streaming.
 */
public final class BridgeBinderService extends Binder {
    final AndroidServices services;
    final DaemonConfig config;
    final HelperClientBridge helperBridge;
    final CompositorEngine compositor;
    final PerDisplayInputRouter inputRouter;
    final ExternalMouseRouter mouseRouter;
    final TaskApiAdapter taskApi;
    final OpalCastCompositorBridge remoteBridge;
    final Runnable shutdownTrigger;
    private final PeerControlTransactions peers;
    private final WindowProfileTransactions profiles;
    private final NativeWindowMouseLifecycle nativeMouseLifecycle = new NativeWindowMouseLifecycle();
    private final io.github.lengsukq.opaldesk.daemon.util.WindowLayerFpsSampler layerFps =
            new io.github.lengsukq.opaldesk.daemon.util.WindowLayerFpsSampler();
    private final io.github.lengsukq.opaldesk.daemon.util.DeviceHardwareSampler hardware =
            new io.github.lengsukq.opaldesk.daemon.util.DeviceHardwareSampler();
    private volatile AndroidDisplayDriver displayDriver;
    volatile DexImeManager imeManager;
    volatile Runnable imePolicySyncTrigger;
    volatile BetaPeripheralRouter betaPeripheralRouter;
    private final VirtualGamepadTransactions gamepad;

    public void bindBetaPeripheralRouter(BetaPeripheralRouter router) {
        this.betaPeripheralRouter = router;
    }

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
        this.gamepad = new VirtualGamepadTransactions(services, compositor);
        peers = new PeerControlTransactions(remoteBridge);
        profiles = new WindowProfileTransactions(config, compositor);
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
        BridgeTransactionPolicy policy = BridgeTransactionPolicy.forCode(code);
        if (policy != null || (code >= 10 && code <= BridgeProtocol.TX_HOST_LINK_PERMISSION)) {
            if (data == null) return false;
            data.enforceInterface(BridgeProtocol.BINDER_DESC);
        }
        if (policy == null) return super.onTransact(code, data, reply, flags);
        if (policy == BridgeTransactionPolicy.PEER) return peers.dispatch(code, data, reply);
        if (policy == BridgeTransactionPolicy.PROFILE) return profiles.dispatch(code, data, reply);

        long windowGrantGeneration = 0L;
        if (policy.requiresGrant) {
            IBinder owner = data.readStrongBinder();
            windowGrantGeneration = data.readLong();
            if (!policy.beginWindow(DesktopOwnership.INSTANCE, owner, windowGrantGeneration)) {
                if (reply != null) reply.writeInt(policy.deniedReply);
                return true;
            }
        }
        try {
        switch (code) {
            case BridgeProtocol.TX_VIRTUAL_GAMEPAD: {
                long identity = Binder.clearCallingIdentity();
                try { return gamepad.dispatch(data, reply, windowGrantGeneration); }
                finally { Binder.restoreCallingIdentity(identity); }
            }
            case BridgeProtocol.TX_GET_DEVICE_HARDWARE: {
                if (reply != null) reply.writeString(hardware.request());
                return true;
            }
            case BridgeProtocol.TX_GET_WINDOW_LAYER_FPS: {
                if (data.dataAvail() < 4) return false;
                int windowId = data.readInt();
                WindowSession w = compositor.getFocusedLiveWindow();
                float fps = -1f;
                if (w != null && w.windowId == windowId && !w.isMinimized()
                        && w.taskId > 0 && w.taskConfirmedDisplayId == w.displayId) {
                    fps = layerFps.request(w.windowId, w.taskId, w.displayId, w.surfaceGeneration, w.pkg);
                }
                if (reply != null) reply.writeFloat(fps);
                return true;
            }
            case BridgeProtocol.TX_MOUSE_CROSSING: {
                // A current renderer grant alone is not enough: forbid local fallback and Cast displays.
                if (reply == null || data.dataAvail() < 16) return false;
                int external = data.readInt(), device = data.readInt(), source = data.readInt();
                String descriptor = data.readString();
                if (data.dataAvail() != 0 || descriptor == null || descriptor.isEmpty()
                        || descriptor.length() > 256 || external <= 0 || device <= 0 || mouseRouter == null
                        || DesktopOwnership.INSTANCE.activePhysicalRendererDisplayId() != external) {
                    reply.writeInt(0);
                    return true;
                }
                boolean castActive = remoteBridge != null && remoteBridge.hasAnyActiveSession();
                long identity = Binder.clearCallingIdentity();
                try {
                    int result = mouseRouter.crossMouse(external, device, descriptor, source, castActive);
                    reply.writeInt(result + 1); // 0 = refused, 1 = host, otherwise displayId + 1
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
                return true;
            }
            case BridgeProtocol.TX_MOUSE_CROSSING_GLOBAL: {
                if (reply == null || data.dataAvail() < 36) return false;
                boolean enable = data.readInt() != 0;
                int external = data.readInt(), device = data.readInt();
                String descriptor = data.readString();
                int side = data.readInt(), hostW = data.readInt(), hostH = data.readInt(),
                        extW = data.readInt(), extH = data.readInt(), offsetPx = data.readInt();
                if (data.dataAvail() != 0 || mouseRouter == null) {
                    reply.writeInt(0);
                    return true;
                }
                if (!enable) {
                    long identity = Binder.clearCallingIdentity();
                    try {
                        mouseRouter.configureGlobalMouseCrossing(false, -1, -1, "", 0, 0, 0, 0, 0, 0, false);
                        reply.writeInt(0);
                    } finally {
                        Binder.restoreCallingIdentity(identity);
                    }
                    return true;
                }
                if (descriptor == null || descriptor.isEmpty() || descriptor.length() > 256
                        || external <= 0 || device <= 0
                        || DesktopOwnership.INSTANCE.activePhysicalRendererDisplayId() != external) {
                    reply.writeInt(0);
                    return true;
                }
                boolean castActive = remoteBridge != null && remoteBridge.hasAnyActiveSession();
                long identity = Binder.clearCallingIdentity();
                try {
                    boolean ok = mouseRouter.configureGlobalMouseCrossing(
                            true, external, device, descriptor, side, hostW, hostH, extW, extH, offsetPx, castActive);
                    reply.writeInt(ok ? 1 : 0);
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
                return true;
            }
            case BridgeProtocol.TX_REMOTE_INPUT_HIT_MAP: {
                int source = data.readInt();
                boolean enabled = data.readInt() != 0;
                if (!enabled) {
                    inputRouter.clearRemoteInputHitMap(windowGrantGeneration);
                } else {
                    int sw = data.readInt(), sh = data.readInt(), wid = data.readInt(), display = data.readInt(), task = data.readInt();
                    String unique = data.readString();
                    int width = data.readInt(), height = data.readInt();
                    String presentation = data.readString();
                    var frame = new io.github.lengsukq.opaldesk.daemon.geometry.DisplayGeometryUtil.IntRect(data.readInt(), data.readInt(), data.readInt(), data.readInt());
                    var surface = new io.github.lengsukq.opaldesk.daemon.geometry.DisplayGeometryUtil.IntRect(data.readInt(), data.readInt(), data.readInt(), data.readInt());
                    var safe = new io.github.lengsukq.opaldesk.daemon.geometry.DisplayGeometryUtil.IntRect(data.readInt(), data.readInt(), data.readInt(), data.readInt());
                    int targetZ = data.readInt();
                    int count = data.readInt();
                    if (count < 0 || count > 64 || data.dataAvail() < count * 28 + 8) {
                        inputRouter.clearRemoteInputHitMap(windowGrantGeneration);
                        if (reply != null) reply.writeInt(0);
                        return true;
                    }
                    var blockers = new java.util.HashMap<Integer, io.github.lengsukq.opaldesk.daemon.geometry.DisplayGeometryUtil.IntRect>();
                    var orders = new java.util.HashMap<Integer, Integer>();
                    var occluders = new java.util.HashSet<Integer>();
                    orders.put(wid, targetZ);
                    for (int i = 0; i < count; i++) {
                        int id = data.readInt();
                        blockers.put(id, new io.github.lengsukq.opaldesk.daemon.geometry.DisplayGeometryUtil.IntRect(data.readInt(), data.readInt(), data.readInt(), data.readInt()));
                        orders.put(id, data.readInt());
                        if (data.readInt() != 0) occluders.add(id);
                    }
                    long sampled = data.readLong();
                    long age = android.os.SystemClock.uptimeMillis() - sampled;
                    if (source > 0 && sw > 0 && sh > 0 && display > 0 && display != source && task > 0
                            && unique != null && !unique.isEmpty() && width > 1 && height > 1
                            && age >= 0 && age < 500 && data.dataAvail() == 0 && blockers.size() == count) {
                        inputRouter.publishRemoteInputHitMap(compositor,
                                new io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap(windowGrantGeneration,
                                        System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500 - age),
                                        source, sw, sh, wid, display, task, unique, width, height, presentation, frame, surface, safe, blockers, orders, occluders));
                    } else inputRouter.clearRemoteInputHitMap(windowGrantGeneration);
                }
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_RESERVE_PHYSICAL_LAUNCH: {
                long reservation = helperBridge.reservePhysicalLaunch(data.readStrongBinder(), data.readInt());
                if (reply != null) reply.writeLong(reservation);
                return true;
            }
            case BridgeProtocol.TX_CANCEL_PHYSICAL_LAUNCH: {
                DesktopOwnership.INSTANCE.cancelPhysicalLaunch(data.readLong());
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_ACQUIRE_DESKTOP_OWNERSHIP: {
                IBinder process = data.readStrongBinder();
                IBinder owner = data.readStrongBinder();
                int remoteDisplayId = data.readInt();
                long reservation = data.readLong();
                int physicalDisplay = data.readInt();
                long token = helperBridge.acquireDesktopOwnership(process, owner, remoteDisplayId, reservation, physicalDisplay);
                if (reply != null) reply.writeLong(token);
                return true;
            }
            case BridgeProtocol.TX_RELEASE_DESKTOP_OWNERSHIP: {
                IBinder owner = data.readStrongBinder();
                long token = data.readLong();
                // An optional display ID denotes a confirmed user exit, never a lifecycle teardown.
                int endCastDisplay = data.dataAvail() >= Integer.BYTES ? data.readInt() : -1;
                boolean ok = DesktopOwnership.INSTANCE.releaseConfirmed(owner, token, () -> {
                    if (mouseRouter != null) mouseRouter.clearMouseCrossing();
                    inputRouter.clearRemoteInputHitMap(token);
                    AndroidDisplayDriver driver = displayDriver;
                    if (driver != null) {
                        for (CompositorEngine.WindowAppTarget target : compositor.getOpenWindowAppTargets()) {
                            driver.watchHostTaskAfterClose(target.pkg, target.userId);
                        }
                    }
                    compositor.detachAllClientSurfaces();
                    if (endCastDisplay > 0 && remoteBridge != null) {
                        int sid = DesktopOwnership.INSTANCE.remoteDesktopSessionForExit(owner, token, endCastDisplay);
                        if (sid > 0) remoteBridge.endDesktopCastByUser(sid, endCastDisplay);
                    }
                });
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_DESKTOP_RENDERER_READY: {
                IBinder owner = data.readStrongBinder();
                long token = data.readLong();
                int actualDisplayId = data.dataAvail() >= 4 ? data.readInt() : -1;
                boolean ok = DesktopOwnership.INSTANCE.rendererReady(owner, token, actualDisplayId);
                if (ok && remoteBridge != null && actualDisplayId > 0) remoteBridge.onWorkspaceRendererReady(actualDisplayId);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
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
                    reply.writeInt(mouseRouter != null ? mouseRouter.getEffectiveMouseTargetMode() : config.getMouseTargetMode());
                    reply.writeInt(mouseRouter != null ? mouseRouter.getBoundMouseCount() : 0);
                    reply.writeInt(mouseRouter != null ? mouseRouter.getConnectedMouseCount() : 0);
                    reply.writeInt(mouseRouter != null ? mouseRouter.getBoundDisplayId() : -1);
                    String blackoutMode = services == null ? null : services.hostBlackoutMode();
                    reply.writeInt(blackoutMode != null ? 1 : 0);
                    reply.writeInt(config.getGlobalCustomDpi());
                    reply.writeInt(config.isRemoteMicEnabled() ? 1 : 0);
                    reply.writeInt(config.isRemoteCameraEnabled() ? 1 : 0);
                    reply.writeInt(config.getAudioRouteMode());
                    reply.writeInt(config.getWindowSupersampleMode());
                    reply.writeInt(config.isForcePhoneSpeaker() ? 1 : 0);
                    // Required by the current IPC version.
                    reply.writeString(io.github.lengsukq.opaldesk.daemon.util.DaemonBuildIdentity.sha256());
                    reply.writeInt(config.getDefaultWindowPreset());
                    reply.writeInt(config.isFollowAppOrientation() ? 1 : 0);
                    reply.writeInt(config.isMouseTouchCompatibility() ? 1 : 0);
                    reply.writeInt(inputRouter.supportsNativeWindowMotion() ? 1 : 0);
                    reply.writeInt(inputRouter.supportsNativeWindowMotion() ? 1 : 0);
                    reply.writeString(blackoutMode); // Optional tail; keep the v4 prefix unchanged.
                }
                return true;
            }
            case BridgeProtocol.TX_PROJECTION_CONNECTOR:
            case BridgeProtocol.TX_PROJECTION_START:
                if (reply != null) OfficialPluginTransactions.projection(code, data, reply, remoteBridge);
                return true;
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_SETTINGS:
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_SETTING_CHANGE:
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_EXPORT_IPV6:
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_VERIFY_MANIFEST:
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_STATE:
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_INSTALL:
            case BridgeProtocol.TX_OFFICIAL_PLUGIN_UNINSTALL:
            case BridgeProtocol.TX_GET_GAMESTREAM_STATE:
            case BridgeProtocol.TX_GAMESTREAM_COMMAND:
                return PluginTransactions.dispatch(this, code, data, reply);
            case BridgeProtocol.TX_HOST_BLACKOUT_DISMISSED: {
                boolean ok = services != null && services.notifyHostBlackoutDismissed(data.readString());
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_SET_PSEUDO_BLACKOUT_MODE: {
                config.setPseudoBlackoutPreferred(data.readInt() != 0);
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_SET_CAST_AUDIO_BITRATE: {
                config.setCastAudioBitrate(data.readInt());
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_RELEASE_LOCAL_INPUT: {
                boolean keysOnly = data.dataAvail() >= 4 && data.readInt() != 0;
                if (keysOnly) inputRouter.releaseAllHeldKeys();
                else inputRouter.releaseLocalInputSequences();
                if (reply != null) reply.writeInt(1);
                return true;
            }
            case BridgeProtocol.TX_PREPARE_WIDGET_ACTION: {
                String provider = data.readString();
                android.content.IntentSender sender = data.readInt() != 0
                        ? android.content.IntentSender.CREATOR.createFromParcel(data) : null;
                int windowId = -1;
                int callerUser = HelperPackageResolver.extractUserIdFromUid(Binder.getCallingUid());
                long identity = Binder.clearCallingIdentity();
                try {
                    if (callerUser >= 0 && sender != null && !DaemonConfig.PackagePolicy.isBlockedWindowPkg(provider)
                            && provider.equals(sender.getCreatorPackage())
                            && HelperPackageResolver.extractUserIdFromUid(sender.getCreatorUid()) == callerUser
                            && io.github.lengsukq.opaldesk.daemon.platform.WidgetIntentKind.isActivity(
                                    services == null ? null : services.iActivityManager, sender)) {
                        windowId = compositor.prepareWidgetActionWindow(provider, callerUser);
                    }
                } catch (RuntimeException unavailable) {
                    // The provider or the original token may have become unavailable.
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
                if (reply != null) reply.writeInt(windowId);
                return true;
            }
            case BridgeProtocol.TX_WORKSPACE_REPLAY:
                return WorkspaceReplayTransactions.dispatch(compositor.workspaceReplay, windowGrantGeneration, data, reply);
            case BridgeProtocol.TX_GET_SCENE_SNAPSHOT: {
                if (reply != null) {
                    reply.writeString(compositor.toSceneJson());
                }
                return true;
            }
            case BridgeProtocol.TX_OPEN_STAGE_WINDOW:
            case BridgeProtocol.TX_RESTORE_WINDOW_INSTANCE:
            case BridgeProtocol.TX_OPEN_INDEPENDENT_WINDOW:
            case BridgeProtocol.TX_OPEN_WINDOW: {
                String pkg = data.readString();
                String cls = data.readString();
                boolean restoring = code == BridgeProtocol.TX_RESTORE_WINDOW_INSTANCE;
                boolean stage = code == BridgeProtocol.TX_OPEN_STAGE_WINDOW;
                if (data.dataAvail() != (restoring ? 28 : stage ? 24 : 20)) return false;
                int left = data.readInt();
                int top = data.readInt();
                int right = data.readInt();
                int bottom = data.readInt();
                int userId = data.readInt();
                int winId;
                if (stage) {
                    int independent = data.readInt();
                    if (independent != 0 && independent != 1) return false;
                    winId = compositor.openStageWindow(pkg, cls, userId, left, top, right, bottom, independent == 1);
                } else if (restoring) {
                    winId = compositor.restoreWindowInstance(pkg, cls, Math.max(0, userId), left, top, right, bottom,
                            data.readInt(), data.readInt() != 0);
                } else {
                    winId = compositor.openOrFocusWindow(pkg, cls, Math.max(0, userId), left, top, right, bottom,
                            code == BridgeProtocol.TX_OPEN_INDEPENDENT_WINDOW);
                }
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
                if (action == BridgeProtocol.WIN_ACTION_CLOSE_VERIFIED) {
                    if (windowGrantGeneration == 0L || data.dataAvail() < 12) return false;
                    int expectedDisplay = data.readInt();
                    int expectedTask = data.readInt();
                    String expectedUnique = data.readString();
                    if (data.dataAvail() != 0) return false;
                    boolean closed = compositor.closeVerifiedWindow(winId, expectedDisplay, expectedTask, expectedUnique);
                    if (closed) inputRouter.releaseAllHeldKeys();
                    if (reply != null) reply.writeInt(closed ? 1 : 0);
                    return true;
                }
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
                        || action == BridgeProtocol.WIN_ACTION_STAGE_PARK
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
            case BridgeProtocol.TX_AUTOMATION_TAP: {
                int windowId = data.readInt();
                int displayId = data.readInt();
                int taskId = data.readInt();
                String uniqueId = data.readString();
                int width = data.readInt();
                int height = data.readInt();
                float x = data.readFloat();
                float y = data.readFloat();
                boolean ok = inputRouter.injectAutomationTap(compositor.getWindowSnapshot(windowId),
                        displayId, taskId, uniqueId, width, height, x, y);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_INJECT_NATIVE_WINDOW_MOTION: {
                int winId = data.readInt();
                int displayId = data.readInt(), taskId = data.readInt();
                String uniqueId = data.readString();
                int width = data.readInt(), height = data.readInt();
                int viewWidth = data.readInt(), viewHeight = data.readInt(), cropTop = data.readInt();
                WindowSession ws = compositor.getWindowSnapshot(winId);
                boolean ok = false;
                // Binder calls are already UID/interface/desktop-grant checked above.
                // Reject oversized parcels and stale/replaced window targets before decoding.
                if (ws != null && ws.isLive() && displayId > 0 && ws.displayId == displayId
                        && ws.taskId == taskId && java.util.Objects.equals(ws.vdUniqueId, uniqueId)
                        && ws.contentWidth == width && ws.contentHeight == height
                        && viewWidth > 1 && viewHeight > 1 && viewWidth <= 32768 && viewHeight <= 32768
                        && data.dataAvail() > 0 && data.dataAvail() <= 262144) {
                    android.view.MotionEvent event = null;
                    String result = "invalid-native-event";
                    try {
                        event = android.view.MotionEvent.CREATOR.createFromParcel(data);
                        if (data.dataAvail() == 0 && inputRouter.isValidNativeWindowMotion(event)) {
                            result = "target-replaced";
                            if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN && !ws.focused) {
                                inputRouter.releaseAllHeldKeys();
                                compositor.performWindowAction(winId, BridgeProtocol.WIN_ACTION_FOCUS, null);
                                ws = compositor.getWindowSnapshot(winId);
                            }
                            if (ws != null && ws.displayId == displayId && ws.taskId == taskId
                                    && java.util.Objects.equals(ws.vdUniqueId, uniqueId)
                                    && ws.contentWidth == width && ws.contentHeight == height) {
                                ok = inputRouter.injectNativeWindowMotion(ws, event, viewWidth, viewHeight, cropTop);
                                result = ok ? "accepted" : "input-router-rejected";
                            }
                        }
                    } catch (RuntimeException malformed) {
                        // Never reinterpret an invalid raw event as a different click.
                        result = "native-dispatch-failed";
                    } finally {
                        if (event != null) {
                            try { nativeMouseLifecycle.resolved(event, winId, displayId, result); }
                            finally { event.recycle(); }
                        }
                    }
                } else {
                    nativeMouseLifecycle.rejectedEnvelope(winId, displayId);
                }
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
                float[] penAxes = null;
                long[] penTimes = null;
                float[] penHistory = null;
                if (data.dataAvail() >= count * 12) {
                    penAxes = new float[count * 3];
                    for (int i = 0; i < penAxes.length; i++) penAxes[i] = data.readFloat();
                    if (data.dataAvail() >= 4) {
                        int history = data.readInt();
                        if (history < 1 || history > 16 || data.dataAvail() != history * 8 + history * count * 24) {
                            if (reply != null) reply.writeInt(0);
                            return true;
                        }
                        penTimes = new long[history];
                        penHistory = new float[history * count * 6];
                        for (int i = 0; i < history; i++) penTimes[i] = data.readLong();
                        for (int i = 0; i < penHistory.length; i++) penHistory[i] = data.readFloat();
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
                        motionFlags, touchMajors, touchMinors, penAxes, penTimes, penHistory);
                if (reply != null) reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case BridgeProtocol.TX_INJECT_NATIVE_WINDOW_KEY: {
                int winId = data.readInt(), displayId = data.readInt(), taskId = data.readInt();
                String uniqueId = data.readString();
                WindowSession ws = compositor.getWindowSnapshot(winId);
                boolean ok = false;
                if (ws != null && ws.isLive() && ws.displayId == displayId && ws.taskId == taskId
                        && java.util.Objects.equals(ws.vdUniqueId, uniqueId)
                        && data.dataAvail() > 0 && data.dataAvail() <= 65536) {
                    try {
                        KeyEvent event = KeyEvent.CREATOR.createFromParcel(data);
                        if (data.dataAvail() == 0) {
                            ok = inputRouter.injectGuardedNativeWindowKey(ws, event, displayId, taskId, uniqueId);
                            if (ok && event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP)
                                compositor.notifyBackSent(winId);
                        }
                    } catch (RuntimeException malformed) { }
                }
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
                boolean ok;
                if (data.dataAvail() >= 8) {
                    int displayId = data.readInt();
                    int taskId = data.readInt();
                    String uniqueId = data.dataAvail() > 0 ? data.readString() : "";
                    ok = inputRouter.injectGuardedWindowKey(ws, action, keyCode, metaState,
                            deviceId, scanCode, repeatCount, displayId, taskId, uniqueId == null ? "" : uniqueId);
                } else {
                    ok = inputRouter.injectWindowKey(ws, action, keyCode, metaState, deviceId, scanCode, repeatCount);
                }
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
            case BridgeProtocol.TX_UPDATE_COMPOSITOR_CONFIG:
            case BridgeProtocol.TX_HOLD_RESOURCE_RECLAIM:
            case BridgeProtocol.TX_CLOSE_ALL_WINDOWS:
            case BridgeProtocol.TX_GET_REMOTE_STREAM_STATUS:
            case BridgeProtocol.TX_SET_WIFI_STREAM_ENABLED:
            case BridgeProtocol.TX_REGENERATE_WIFI_PIN:
            case BridgeProtocol.TX_DISCONNECT_REMOTE_STREAM:
            case BridgeProtocol.TX_ENABLE_CONNECTED_EXTERNAL_DISPLAYS:
            case BridgeProtocol.TX_SET_WIRED_DISPLAY_ROTATION:
            case BridgeProtocol.TX_SET_EXTERNAL_DISPLAY_MODE:
            case BridgeProtocol.TX_UPDATE_DISPLAY_PREFS:
            case BridgeProtocol.TX_SET_BETA_PERIPHERAL_LOCK:
            case BridgeProtocol.TX_GET_BETA_PERIPHERAL_STATE:
            case BridgeProtocol.TX_SET_MOUSE_TARGET:
            case BridgeProtocol.TX_SET_POINTER_SPEED:
            case BridgeProtocol.TX_SET_HOST_SCREEN_POWER:
            case BridgeProtocol.TX_SET_LOCAL_IME_FOCUS:
            case BridgeProtocol.TX_INJECT_REMOTE_TRACKPAD:
            case BridgeProtocol.TX_GET_DAEMON_LOGS:
            case BridgeProtocol.TX_SET_REMOTE_MEDIA_CONFIG:
            case BridgeProtocol.TX_SET_AUDIO_ROUTE_MODE:
            case BridgeProtocol.TX_LAUNCH_EXTERNAL_DESKTOP:
            case BridgeProtocol.TX_SET_DEX_IME_CONFIG:
            case BridgeProtocol.TX_SET_DEX_IME_SESSION_ACTIVE:
            case BridgeProtocol.TX_GET_SYSTEM_IME_STATE:
            case BridgeProtocol.TX_NOTIFY_BRIDGE_IME_EVENT:
            case BridgeProtocol.TX_GET_SECONDARY_USER_APPS:
            case BridgeProtocol.TX_GET_INPUT_BINDINGS:
            case BridgeProtocol.TX_SET_INPUT_BINDINGS:
            case BridgeProtocol.TX_INPUT_BINDING_CAPTURE:
            case BridgeProtocol.TX_SET_FORCE_PHONE_SPEAKER:
            case BridgeProtocol.TX_PREPARE_UNINSTALL:
            case BridgeProtocol.TX_SHUTDOWN:
                return DeviceTransactions.dispatch(this, code, data, reply);
            default:
                return super.onTransact(code, data, reply, flags);
        }
        } finally {
            if (policy.requiresGrant) DesktopOwnership.INSTANCE.endSurface();
        }
    }
}
