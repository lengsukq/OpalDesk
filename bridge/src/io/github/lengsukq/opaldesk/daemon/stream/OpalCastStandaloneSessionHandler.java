package io.github.lengsukq.opaldesk.daemon.stream;

import android.hardware.display.VirtualDisplay;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Surface;

import io.github.lengsukq.opaldesk.daemon.BridgeBuildConfig;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.input.ExternalMouseRouter;
import io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver;
import io.github.lengsukq.opaldesk.daemon.input.MouseRoutingPolicy;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidDisplayDriver;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.UserProfileAppPolicy;
import io.github.lengsukq.opaldesk.daemon.platform.VirtualDisplayFactory;
import io.github.lengsukq.opaldesk.daemon.sink.RemoteStreamSink;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/**
 * Handles OpalCast session setup and teardown across desktop, mirror, standalone-app,
 * companion, and app-catalog session roles, including VirtualDisplay creation and cleanup.
 */
final class OpalCastStandaloneSessionHandler {
    interface SessionCallbacks {
        boolean isSessionStillAlive(int sessionId);
        boolean commitSessionIfAlive(int sessionId, OpalCastCompositorBridge.ActiveRemoteSession session);
        void onSyncRemoteImeImmediate();
        void onRegisterMirrorListener();
        void onUnregisterMirrorListener();
        void onRefreshHostTopApp();
        void onPushDeviceState(OpalCastCompositorBridge.ActiveRemoteSession session);
        void onPushCompanionSnapshots(int sessionId, boolean requestSyncIfEmpty);
        void onCompositorWindowsChanged();
        void onRemoteStateChanged();
        void onEncoderFailed(OpalCastCompositorBridge.ActiveRemoteSession session);
    }

    private final AndroidServices services;
    private final DaemonConfig config;
    private final CompositorEngine compositor;
    private final AndroidDisplayDriver displayDriver;
    private final PerDisplayInputRouter inputRouter;
    private final ExternalMouseRouter mouseRouter;
    private final RemoteStreamServer server;
    private final RemoteMediaDevicesCoordinator mediaDevices;
    private final Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions;
    private final IntSupplier desktopSessionIdSupplier;
    private final BooleanSupplier localHostTextFieldFocusedSupplier;
    private final BooleanSupplier bridgeImeActiveSupplier;
    private final SessionCallbacks callbacks;

    OpalCastStandaloneSessionHandler(
            AndroidServices services,
            DaemonConfig config,
            CompositorEngine compositor,
            AndroidDisplayDriver displayDriver,
            PerDisplayInputRouter inputRouter,
            ExternalMouseRouter mouseRouter,
            RemoteStreamServer server,
            RemoteMediaDevicesCoordinator mediaDevices,
            Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions,
            IntSupplier desktopSessionIdSupplier,
            BooleanSupplier localHostTextFieldFocusedSupplier,
            BooleanSupplier bridgeImeActiveSupplier,
            SessionCallbacks callbacks) {
        this.services = services;
        this.config = config;
        this.compositor = compositor;
        this.displayDriver = displayDriver;
        this.inputRouter = inputRouter;
        this.mouseRouter = mouseRouter;
        this.server = server;
        this.mediaDevices = mediaDevices;
        this.sessions = sessions;
        this.desktopSessionIdSupplier = desktopSessionIdSupplier;
        this.localHostTextFieldFocusedSupplier = localHostTextFieldFocusedSupplier;
        this.bridgeImeActiveSupplier = bridgeImeActiveSupplier;
        this.callbacks = callbacks;
    }

    static int[] desktopVdCandidates() {
        int dcor = BridgeProtocol.VD_FLAG_DESTROY_CONTENT_ON_REMOVAL;
        return new int[]{
                BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | dcor,
                BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS,
                BridgeProtocol.VD_FLAGS_BASE_PUBLIC | dcor,
                BridgeProtocol.VD_FLAGS_BASE_PUBLIC
        };
    }

    static int[] standaloneVdCandidates() {
        int dcor = BridgeProtocol.VD_FLAG_DESTROY_CONTENT_ON_REMOVAL;
        return new int[]{
                BridgeProtocol.VD_FLAGS_TRUSTED_IME | dcor,
                BridgeProtocol.VD_FLAGS_TRUSTED_IME,
                BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | dcor,
                BridgeProtocol.VD_FLAGS_BASE_PUBLIC | dcor,
                BridgeProtocol.VD_FLAGS_BASE_PUBLIC
        };
    }

    void releaseVirtualDisplayResources(
            VirtualDisplay vd, int oldDisplayId, boolean standalone, String appPackage, boolean removeTasks) {
        if (vd == null) return;
        try {
        if (removeTasks && oldDisplayId > 0) {
            List<Integer> allTids = displayDriver.findAllTaskIdsOnDisplay(oldDisplayId);
            if (allTids != null && !allTids.isEmpty()) {
                for (Integer tid : allTids) {
                    if (tid != null && tid > 0) {
                        displayDriver.removeTask(tid);
                    }
                }
            } else {
                String expectedPkg = standalone ? appPackage : BridgeBuildConfig.HELPER_PACKAGE;
                int topTid = displayDriver.findTopTaskIdOnDisplay(oldDisplayId, expectedPkg);
                if (topTid > 0) {
                    displayDriver.removeTask(topTid);
                }
            }
        }
        } finally {
            try { vd.setSurface(null); } catch (RuntimeException ignored) {}
            try { vd.release(); } catch (RuntimeException ignored) {}
            if (oldDisplayId > 0) {
                inputRouter.releaseDisplayResources(oldDisplayId);
            }
        }
    }

    void detachAndReleaseSessionVirtualDisplay(OpalCastCompositorBridge.ActiveRemoteSession s, boolean removeTasks) {
        VirtualDisplay oldVd;
        int oldId;
        synchronized (s.lock) {
            oldVd = s.vd;
            oldId = s.displayId;
            s.vd = null;
            s.displayId = -1;
            s.vdUniqueId = "";
        }
        io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE.invalidateRemoteDisplay(s.sessionId, oldId);
        releaseVirtualDisplayResources(oldVd, oldId, s.standalone, s.appPackage, removeTasks);
    }

    boolean bindVirtualDisplayMetadata(OpalCastCompositorBridge.ActiveRemoteSession s, VirtualDisplay vd) {
        Display disp = vd.getDisplay();
        int dispId = disp.getDisplayId();
        String uid = VirtualDisplayFactory.getUniqueId(disp);
        if (uid == null || uid.isEmpty()) {
            uid = services.getDisplayUniqueId(dispId);
        }
        synchronized (s.lock) {
            // A disconnect can occur while the new display's unique ID is queried.
            // Never attach a new resource after the session has been closed.
            if (s.closed) return false;
            s.vd = vd;
            s.displayId = dispId;
            s.vdUniqueId = uid != null ? uid : "";
            return true;
        }
    }

    static final class MirrorSource {
        final int width, height, dpi, rotation;
        final String uid;
        MirrorSource(int width, int height, int dpi, int rotation, String uid) {
            this.width = width; this.height = height; this.dpi = dpi; this.rotation = rotation;
            this.uid = uid != null ? uid : "";
        }
        boolean matches(OpalCastCompositorBridge.ActiveRemoteSession s) {
            return width == s.mirrorSourceWidth && height == s.mirrorSourceHeight
                    && dpi == s.mirrorSourceDpi && rotation == s.mirrorRotation && uid.equals(s.mirrorTargetUniqueId);
        }
        void apply(OpalCastCompositorBridge.ActiveRemoteSession s) {
            synchronized (s.lock) {
                if (s.closed) return;
                s.mirrorSourceWidth = width; s.mirrorSourceHeight = height; s.mirrorSourceDpi = dpi;
                s.mirrorRotation = rotation; s.mirrorTargetUniqueId = uid;
            }
        }
    }

    MirrorSource readPrimaryMirrorSource(int[] d0State) {
        int d0W = (d0State != null && d0State.length >= 4 && d0State[0] > 0) ? d0State[0] : 1080;
        int d0H = (d0State != null && d0State.length >= 4 && d0State[1] > 0) ? d0State[1] : 1920;
        int d0Dpi = (d0State != null && d0State.length >= 4 && d0State[2] > 0) ? d0State[2] : 420;
        int d0Rot = (d0State != null && d0State.length >= 4) ? DisplayGeometryUtil.normalizeRotation(d0State[3]) : 0;
        String d0Uid = services.getDisplayUniqueId(Display.DEFAULT_DISPLAY);
        return new MirrorSource(d0W, d0H, d0Dpi, d0Rot, d0Uid);
    }

    void populatePrimaryMirrorState(OpalCastCompositorBridge.ActiveRemoteSession s, int[] d0State) {
        readPrimaryMirrorSource(d0State).apply(s);
    }

    boolean launchRemoteDesktopHost(int displayId, int sessionId) {
        final var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        if (!ownership.expectRemoteDisplay(sessionId, displayId)) {
            System.err.println("OPALDESK_REMOTE_HOST_ADMISSION_DENIED displayId=" + displayId);
            return false;
        }
        boolean ok = launchAndAwaitRenderer(displayId, sessionId, 0);
        System.out.println("OPALDESK_REMOTE_HOST_LAUNCH displayId=" + displayId + " ok=" + ok);
        return ok;
    }

    boolean launchMoonlightDesktopHost(int displayId, long token) {
        if (!io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE.expectMoonlightDisplay(token, displayId)) return false;
        return launchAndAwaitRenderer(displayId, -1, token);
    }

    private boolean launchAndAwaitRenderer(int displayId, int sessionId, long moonlightToken) {
        final var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!ownership.isExpected(sessionId, moonlightToken, displayId)) return false;
            if (services.launchExternalDesktopHost(displayId, false, false)
                    && ownership.awaitRendererReady(sessionId, moonlightToken, displayId, 5000)) return true;
            System.err.println("OPALDESK_RENDERER_READY_TIMEOUT displayId=" + displayId + " attempt=" + attempt);
        }
        return false;
    }

    int[] resolveStandaloneStreamSpec(String appPkg, int reqW, int reqH, int requestedDpi) {
        int customDpi = config.resolveEffectiveCustomDpi(appPkg);
        if (customDpi > 0) {
            int[] aligned = DisplayGeometryUtil.alignForEncoder(reqW, reqH, 8);
            return new int[]{aligned[0], aligned[1], customDpi};
        }
        int[] hostMetrics = services.getPrimaryDisplayMetrics();
        int hostW = (hostMetrics != null && hostMetrics.length >= 3 && hostMetrics[0] > 0)
                ? hostMetrics[0] : config.getCanvasWidth();
        int hostH = (hostMetrics != null && hostMetrics.length >= 3 && hostMetrics[1] > 0)
                ? hostMetrics[1] : config.getCanvasHeight();
        int hostDpi = (hostMetrics != null && hostMetrics.length >= 3 && hostMetrics[2] > 0)
                ? hostMetrics[2] : config.getCanvasDpi();
        return DisplayGeometryUtil.resolveStandaloneStreamSpec(
                reqW, reqH, requestedDpi, hostW, hostH, hostDpi, config.resolveEffectiveWindowScalePct(appPkg));
    }

    void setupSession(int sessionId, int sinkType, OpalCastProtocol.HelloMsg hello) {
        boolean mirror = hello != null && !hello.isStandaloneApp() && !hello.isCompanion()
                && !hello.isAppCatalog() && hello.displayMode == OpalCastProtocol.DISPLAY_MODE_MIRROR;
        if (mirror && !services.beginMirrorCapture()) {
            server.disconnectSession(sessionId, "host_blackout_restore_failed");
            return;
        }
        try {
            setupSessionInternal(sessionId, sinkType, hello);
        } finally {
            if (mirror) services.endMirrorCapture();
        }
    }

    private void setupSessionInternal(int sessionId, int sinkType, OpalCastProtocol.HelloMsg hello) {
        if (!callbacks.isSessionStillAlive(sessionId)) {
            return;
        }
        if (hello != null && hello.isAppCatalog()) {
            System.out.println("OPALDESK_REMOTE_CATALOG_SESSION_READY sid=" + sessionId);
            return;
        }
        if (hello != null && hello.isCompanion()) {
            setupCompanionSession(sessionId, sinkType, hello);
            return;
        }
        boolean standalone = hello.isStandaloneApp();
        OpalCastCompositorBridge.ActiveRemoteSession s = new OpalCastCompositorBridge.ActiveRemoteSession(
                sessionId, sinkType, standalone, false,
                hello.appPackage, hello.appActivity, hello.appUserId, hello.clientPlatform);

        // Configure geometry, encoder sink, and VirtualDisplay completely outside s.lock so a
        // concurrent disconnect on the socket reader thread never blocks behind MediaCodec/Binder IPC.
        configureInitialGeometry(s, standalone, hello);
        if (!callbacks.isSessionStillAlive(sessionId)) return;

        RemoteStreamSink sink = createAndStartSink(s, sessionId, sinkType);
        if (sink == null) return;
        if (!callbacks.isSessionStillAlive(sessionId)) {
            try { sink.stop(); } catch (RuntimeException ignored) {}
            return;
        }

        VirtualDisplay vd = createSessionVirtualDisplay(s, sessionId, standalone, sink);
        if (vd == null || vd.getDisplay() == null) {
            if (vd != null) {
                try { vd.release(); } catch (RuntimeException ignored) {}
            }
            try { sink.stop(); } catch (RuntimeException ignored) {}
            server.disconnectSession(sessionId, "virtual_display_failed");
            return;
        }
        if (!bindVirtualDisplayMetadata(s, vd)) {
            releaseVirtualDisplayResources(vd, vd.getDisplay().getDisplayId(), s.standalone, s.appPackage, !s.isMirror());
            closeSessionResources(s);
            return;
        }
        s.clipboard = createSessionClipboard(sessionId, s, standalone);
        s.fileReceiver = new FileTransferReceiver((transferId, status, pathOrError) ->
                server.sendFileTransferAck(sessionId, transferId, status, pathOrError));
        s.fileReceiver.setResumeOwner(hello.clientId);
        s.audioRequested = hello.audioEnabled;

        if (!callbacks.commitSessionIfAlive(sessionId, s)) {
            System.out.println("OPALDESK_REMOTE_SESSION_SETUP_ABORTED_DISCONNECTED sid=" + sessionId);
            closeSessionResources(s);
            return;
        }

        // Sync remote IME BEFORE applying display windowing & launching the hosted Activity so
        // bridgeImeActive is already authoritative on frame 1 (no stale initial FALLBACK policy).
        callbacks.onSyncRemoteImeImmediate();
        if (s.closed) return;

        if (!s.isMirror()) {
            int remoteImePolicy = ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                    config.getDexImeDisplayMode(), config.isMuteHostImeOnCast(),
                    s.vdTrusted, bridgeImeActiveSupplier.getAsBoolean(),
                    ImeDisplayPolicyResolver.hasLockedSystemIme(config));
            services.configureVirtualDisplayWindowing(s.displayId, remoteImePolicy);
        }
        if (s.closed) return;

        if (!standalone) {
            if (s.isMirror()) {
                if (mouseRouter != null) mouseRouter.releaseToLocal();
                callbacks.onRegisterMirrorListener();
            } else {
                if (!launchRemoteDesktopHost(s.displayId, sessionId)) {
                    // The session has been committed; disconnect owns its resource cleanup.
                    server.disconnectSession(sessionId, "desktop_launch_failed");
                    return;
                }
                if (!s.closed && mouseRouter != null) {
                    mouseRouter.setMouseTarget(config.getMouseTargetMode(), s.displayId);
                }
            }
        } else if (!s.appPackage.isEmpty()) {
            config.recordAppLaunch(s.appPackage);
            int taskId = displayDriver.launchOrMoveFullscreenApp(
                    s.appPackage, s.appActivity, s.appUserId, s.displayId, -1);
            if (taskId <= 0) {
                server.disconnectSession(sessionId, "app_launch_failed");
                return;
            }
            // A positive task ID can come from the legacy recent-task fallback.
            // Only reject a confirmed wrong-display placement, not an unavailable OEM query.
            int targetTask = displayDriver.findTopTaskIdOnDisplay(s.displayId, s.appPackage, s.appUserId);
            for (int retry = 0; retry < 5 && targetTask <= 0 && !s.closed; retry++) {
                android.os.SystemClock.sleep(100L);
                targetTask = displayDriver.findTopTaskIdOnDisplay(s.displayId, s.appPackage, s.appUserId);
            }
            if (s.closed) return;
            if (targetTask <= 0) {
                int actualDisplay = displayDriver.inspectTaskDisplayId(taskId);
                System.err.println("OPALDESK_REMOTE_APP_TASK_UNVERIFIED sid=" + sessionId
                        + " taskId=" + taskId + " actualDisplay=" + actualDisplay + " expected=" + s.displayId);
                if (actualDisplay >= 0 && actualDisplay != s.displayId) {
                    server.disconnectSession(sessionId, "app_launched_on_wrong_display");
                    return;
                }
            }
            callbacks.onCompositorWindowsChanged();
        } else {
            server.disconnectSession(sessionId, "app_package_missing");
            return;
        }
        if (s.closed) return;

        mediaDevices.reconcileAudioOwner();
        if (s.closed) return;

        ClipboardSyncService clip = s.clipboard;
        if (clip != null) {
            clip.onSessionStarted();
        }
        if (!standalone) {
            callbacks.onRefreshHostTopApp();
        }
        if (s.closed) return;

        callbacks.onPushDeviceState(s);
        if (!standalone && hello.companionEvents) {
            callbacks.onPushCompanionSnapshots(sessionId, true);
        }
        callbacks.onRemoteStateChanged();
        s.setupComplete = true;
        if (s.sink != null && !s.sink.isActive()) {
            callbacks.onEncoderFailed(s);
            return;
        }
        System.out.println("OPALDESK_REMOTE_SESSION_READY sid=" + sessionId
                + " role=" + (standalone ? "standalone" : (s.isMirror() ? "mirror" : "desktop"))
                + " displayId=" + s.displayId + " " + s.width + "x" + s.height + "@" + s.fps
                + " vdUid=" + s.vdUniqueId);
    }

    private void setupCompanionSession(int sessionId, int sinkType, OpalCastProtocol.HelloMsg hello) {
        OpalCastCompositorBridge.ActiveRemoteSession comp = new OpalCastCompositorBridge.ActiveRemoteSession(
                sessionId, sinkType, false, true, "", "", 0, hello.clientPlatform);
        comp.width = 0;
        comp.height = 0;
        comp.dpi = 0;
        comp.fps = 0f;
        comp.bitrateKbps = 0;
        comp.audioRequested = false;
        comp.clipboard = new ClipboardSyncService(new ClipboardSyncService.ClipboardHost() {
            @Override public void sendClipboardPush(long seq, String text) {
                server.sendClipboardPush(sessionId, seq, text);
            }
            @Override public void sendClipboardImagePush(long seq, byte[] pngData) {
                server.sendClipboardImagePush(sessionId, seq, pngData);
            }
            @Override public void triggerPasteKey() {
            }
        }, null, true);
        comp.fileReceiver = new FileTransferReceiver((transferId, status, pathOrError) ->
                server.sendFileTransferAck(sessionId, transferId, status, pathOrError));
        comp.fileReceiver.setResumeOwner(hello.clientId);
        if (!callbacks.commitSessionIfAlive(sessionId, comp)) {
            closeSessionResources(comp);
            return;
        }
        ClipboardSyncService clip = comp.clipboard;
        if (clip != null && !comp.closed) {
            clip.onSessionStarted();
        }
        if (comp.closed) return;
        callbacks.onRefreshHostTopApp();
        callbacks.onPushDeviceState(comp);
        callbacks.onPushCompanionSnapshots(sessionId, true);
        System.out.println("OPALDESK_REMOTE_COMPANION_SESSION_READY sid=" + sessionId
                + " sinkType=" + sinkType);
    }

    private void configureInitialGeometry(
            OpalCastCompositorBridge.ActiveRemoteSession s,
            boolean standalone,
            OpalCastProtocol.HelloMsg hello) {
        if (standalone) {
            int[] spec = resolveStandaloneStreamSpec(s.appPackage, hello.width, hello.height, hello.dpi);
            s.width = spec[0];
            s.height = spec[1];
            s.dpi = spec[2];
            s.displayMode = OpalCastProtocol.DISPLAY_MODE_DEX;
        } else {
            int[] aligned = DisplayGeometryUtil.alignForEncoder(hello.width, hello.height, 8);
            s.dexWidth = aligned[0];
            s.dexHeight = aligned[1];
            s.dexDpi = DisplayGeometryUtil.clampDpi(hello.dpi, s.dexWidth, s.dexHeight);
            s.dexRequestedBitrateKbps = hello.bitrateKbps;
            s.initialWidth = s.dexWidth;
            s.initialHeight = s.dexHeight;
            s.initialDpi = s.dexDpi;
            boolean wantMirror = (hello.displayMode == OpalCastProtocol.DISPLAY_MODE_MIRROR);
            if (wantMirror) {
                int[] d0 = services.getPrimaryDisplayState();
                populatePrimaryMirrorState(s, d0);
                int[] mSpec = DisplayGeometryUtil.computeMirrorStreamSpec(
                        s.mirrorSourceWidth, s.mirrorSourceHeight, s.mirrorSourceDpi,
                        Math.max(s.dexWidth, s.dexHeight), 8);
                s.width = mSpec[0];
                s.height = mSpec[1];
                s.dpi = mSpec[2];
                s.displayMode = OpalCastProtocol.DISPLAY_MODE_MIRROR;
            } else {
                s.width = s.dexWidth;
                s.height = s.dexHeight;
                s.dpi = s.dexDpi;
                s.displayMode = OpalCastProtocol.DISPLAY_MODE_DEX;
            }
        }
        float nativeFps = DisplayGeometryUtil.clampFps(hello.fps > 0 ? hello.fps : 60f, 60f);
        s.requestedNativeFps = nativeFps;
        int cfgFps = config.getTargetFps();
        s.fps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : nativeFps, nativeFps);
        s.codecPref = "h264".equalsIgnoreCase(hello.preferredCodec)
                ? RemoteStreamSink.CODEC_PREF_H264
                : "av1".equalsIgnoreCase(hello.preferredCodec)
                ? (hello.av1FallbackHevc ? RemoteStreamSink.CODEC_PREF_AV1_HEVC : RemoteStreamSink.CODEC_PREF_AV1)
                : RemoteStreamSink.CODEC_PREF_AUTO_HEVC;
        int reqBitrate = s.isMirror() ? 0 : hello.bitrateKbps;
        s.bitrateKbps = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                reqBitrate, s.width, s.height, s.fps, s.codecPref, s.sinkType);
    }

    private RemoteStreamSink createAndStartSink(
            OpalCastCompositorBridge.ActiveRemoteSession s, int sessionId, int sinkType) {
        RemoteStreamSink sink = new RemoteStreamSink(sinkType, new RemoteStreamSink.FrameListener() {
            @Override public void onVideoConfig(OpalCastProtocol.VideoConfig cfg, long tsUs) {
                server.sendVideoConfig(sessionId, cfg, tsUs);
            }
            @Override public void onVideoFrame(byte[] annexB, int flags, long tsUs) {
                server.sendVideoFrame(sessionId, annexB, flags, tsUs);
            }
            @Override public void onVideoFrame(
                    byte[] annexB, int length, int flags, long tsUs, Consumer<byte[]> onRelease) {
                server.sendVideoFrame(sessionId, annexB, length, flags, tsUs, onRelease);
            }
            @Override public void onEncoderError(String reason) {
                System.err.println("OPALDESK_REMOTE_ENC_ERR sid=" + sessionId + ": " + reason);
            }
            @Override public void onEncoderRuntimeError(String reason) {
                onEncoderError(reason);
                if (s.setupComplete && !s.closed) callbacks.onEncoderFailed(s);
            }
            @Override public void onFirstVideoFrame() {
                System.out.println("OPALDESK_REMOTE_VIDEO_FIRST_FRAME sid=" + sessionId);
            }
        });
        sink.setMaxBitrateKbps(OpalCastCompositorBridge.resolveMaxBitrateKbpsForSink(sinkType));
        sink.setRepeatPreviousFrameAfterUs(
                RemoteStreamSink.resolveRepeatPreviousFrameAfterUs(s.clientPlatform, s.fps));
        int startRot = s.isMirror() ? s.mirrorRotation : 0;
        Surface codecSurf = sink.startOrReconfigure(
                s.width, s.height, s.dpi, s.fps, s.bitrateKbps,
                s.codecPref, s.displayMode, startRot);
        if (codecSurf == null) {
            server.disconnectSession(sessionId, "encoder_start_failed");
            return null;
        }
        s.sink = sink;
        s.width = sink.getWidth();
        s.height = sink.getHeight();
        s.dpi = sink.getDpi();
        s.fps = sink.getFps();
        server.updateSessionTargetFps(sessionId, s.fps);
        if (s.standalone) {
            s.initialWidth = s.width;
            s.initialHeight = s.height;
            s.initialDpi = s.dpi;
        } else if (!s.isMirror()) {
            s.dexWidth = s.width;
            s.dexHeight = s.height;
            s.dexDpi = s.dpi;
            s.initialWidth = s.width;
            s.initialHeight = s.height;
            s.initialDpi = s.dpi;
        }
        return sink;
    }

    private VirtualDisplay createSessionVirtualDisplay(
            OpalCastCompositorBridge.ActiveRemoteSession s,
            int sessionId,
            boolean standalone,
            RemoteStreamSink sink) {
        Surface codecSurf = sink.getInputSurface();
        VirtualDisplay vd = null;
        if (s.isMirror()) {
            vd = VirtualDisplayFactory.createMirrorDisplay(
                    services.displayManager, "OpalDesk-Mirror",
                    s.width, s.height, s.dpi, Display.DEFAULT_DISPLAY, codecSurf);
            if (vd == null || vd.getDisplay() == null) {
                System.err.println("OPALDESK_REMOTE_MIRROR_START_FALLBACK_DEX sid=" + sessionId);
                s.displayMode = OpalCastProtocol.DISPLAY_MODE_DEX;
                s.width = s.dexWidth;
                s.height = s.dexHeight;
                s.dpi = s.dexDpi;
                s.bitrateKbps = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                        s.dexRequestedBitrateKbps, s.width, s.height, s.fps, s.codecPref, s.sinkType);
                codecSurf = sink.startOrReconfigure(
                        s.width, s.height, s.dpi, s.fps, s.bitrateKbps,
                        s.codecPref, OpalCastProtocol.DISPLAY_MODE_DEX, 0);
                if (codecSurf == null) {
                    sink.stop();
                    server.disconnectSession(sessionId, "encoder_start_failed");
                    return null;
                }
                s.width = sink.getWidth();
                s.height = sink.getHeight();
                s.dpi = sink.getDpi();
                s.dexWidth = s.width;
                s.dexHeight = s.height;
                s.dexDpi = s.dpi;
            }
        }
        if (!s.isMirror()) {
            // Standalone VirtualDisplays always live on standard DisplayManager (never on the
            // temporary camera VirtualDevice) so toggling/closing remote camera never destroys them.
            String vdName = standalone
                    ? ("OpalDesk-App-" + UserProfileAppPolicy.formatAppKey(s.appPackage, s.appUserId))
                    : "OpalDesk-Remote";
            int[] candidates = standalone ? standaloneVdCandidates() : desktopVdCandidates();
            int[] chosenFlags = new int[1];
            vd = VirtualDisplayFactory.createWithFlagFallback(
                    services.displayManager, vdName, s.width, s.height, s.dpi, candidates, 0f, codecSurf, chosenFlags);
            s.vdTrusted = VirtualDisplayFactory.resolveTrusted(vd,
                    (chosenFlags[0] & BridgeProtocol.VD_FLAG_TRUSTED) != 0);
        }
        return vd;
    }

    private ClipboardSyncService createSessionClipboard(
            int sessionId, OpalCastCompositorBridge.ActiveRemoteSession s, boolean standalone) {
        return new ClipboardSyncService(new ClipboardSyncService.ClipboardHost() {
            @Override public void sendClipboardPush(long seq, String text) {
                server.sendClipboardPush(sessionId, seq, text);
            }
            @Override public void sendClipboardImagePush(long seq, byte[] pngData) {
                server.sendClipboardImagePush(sessionId, seq, pngData);
            }
            @Override public void triggerPasteKey() {
                int ctrl = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                if (!s.standalone && !s.isMirror() && !localHostTextFieldFocusedSupplier.getAsBoolean()) {
                    WindowSession focused = compositor.getFocusedLiveWindow();
                    if (focused != null) {
                        inputRouter.injectWindowKey(focused, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, ctrl);
                        inputRouter.injectWindowKey(focused, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, ctrl);
                        return;
                    }
                }
                int targetDisplayId = s.inputTargetDisplayId();
                if (targetDisplayId < 0) return;
                inputRouter.injectRawKeyToDisplay(
                        targetDisplayId, s.inputTargetUniqueId(), s.inputTargetWidth(), s.inputTargetHeight(),
                        KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, ctrl);
                inputRouter.injectRawKeyToDisplay(
                        targetDisplayId, s.inputTargetUniqueId(), s.inputTargetWidth(), s.inputTargetHeight(),
                        KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, ctrl);
            }
        }, null, !standalone);
    }

    void closeSessionResources(OpalCastCompositorBridge.ActiveRemoteSession s) {
        if (s == null) return;
        s.mediaQueue.close();
        ClipboardSyncService clip;
        FileTransferReceiver fr;
        VirtualDisplay oldVd;
        int oldDisplayId;
        RemoteStreamSink oldSink;
        boolean wasMirror;
        synchronized (s.lock) {
            if (!s.claimResourceCleanup()) return;
            clip = s.clipboard;
            s.clipboard = null;
            fr = s.fileReceiver;
            s.fileReceiver = null;
            oldVd = s.vd;
            oldDisplayId = s.displayId;
            s.vd = null;
            s.displayId = -1;
            s.vdUniqueId = "";
            oldSink = s.sink;
            s.sink = null;
            wasMirror = s.isMirror();
        }
        int deskSid = desktopSessionIdSupplier.getAsInt();
        if (!s.standalone && !s.companion && (deskSid == s.sessionId || deskSid < 0)) {
            callbacks.onUnregisterMirrorListener();
        }
        if (clip != null) {
            try { clip.onSessionEnded(); } catch (RuntimeException ignored) {}
        }
        if (fr != null) {
            try { fr.onSessionEnded(); } catch (RuntimeException ignored) {}
        }
        try {
            io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE.invalidateRemoteDisplay(s.sessionId, oldDisplayId);
            releaseVirtualDisplayResources(oldVd, oldDisplayId, s.standalone, s.appPackage, !wasMirror);
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_REMOTE_VD_RELEASE_WARN: " + e);
        } finally {
            if (oldSink != null) {
                try { oldSink.stop(); } catch (RuntimeException ignored) {}
            }
        }
    }
}
