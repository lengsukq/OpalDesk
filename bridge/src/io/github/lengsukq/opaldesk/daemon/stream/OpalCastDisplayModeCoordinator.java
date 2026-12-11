package io.github.lengsukq.opaldesk.daemon.stream;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.input.ExternalMouseRouter;
import io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver;
import io.github.lengsukq.opaldesk.daemon.input.MouseRoutingPolicy;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.VirtualDisplayFactory;
import io.github.lengsukq.opaldesk.daemon.sink.RemoteStreamSink;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * Coordinates DeX vs. Mirror display mode switching, mirror orientation tracking,
 * and live resolution/DPI/FPS/bitrate reconfiguration for active OpalCast sessions.
 */
final class OpalCastDisplayModeCoordinator {
    private final AndroidServices services;
    private final DaemonConfig config;
    private final ExternalMouseRouter mouseRouter;
    private final RemoteStreamServer server;
    private final RemoteMediaDevicesCoordinator mediaDevices;
    private final Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions;
    private final IntSupplier desktopSessionIdSupplier;
    private final BooleanSupplier bridgeImeActiveSupplier;
    private final ExecutorService worker;
    private final Consumer<OpalCastCompositorBridge.ActiveRemoteSession> pushDeviceState;
    private final Runnable notifyRemoteStateChanged;
    private final OpalCastStandaloneSessionHandler sessionHandler;
    private volatile Consumer<OpalCastCompositorBridge.ActiveRemoteSession> releaseHeldInput = s -> {};

    private final Object mirrorListenerLock = new Object();
    private DisplayManager.DisplayListener mirrorDisplayListener;

    OpalCastDisplayModeCoordinator(
            AndroidServices services,
            DaemonConfig config,
            ExternalMouseRouter mouseRouter,
            RemoteStreamServer server,
            RemoteMediaDevicesCoordinator mediaDevices,
            Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions,
            IntSupplier desktopSessionIdSupplier,
            BooleanSupplier bridgeImeActiveSupplier,
            ExecutorService worker,
            Consumer<OpalCastCompositorBridge.ActiveRemoteSession> pushDeviceState,
            Runnable notifyRemoteStateChanged,
            OpalCastStandaloneSessionHandler sessionHandler) {
        this.services = services;
        this.config = config;
        this.mouseRouter = mouseRouter;
        this.server = server;
        this.mediaDevices = mediaDevices;
        this.sessions = sessions;
        this.desktopSessionIdSupplier = desktopSessionIdSupplier;
        this.bridgeImeActiveSupplier = bridgeImeActiveSupplier;
        this.worker = worker;
        this.pushDeviceState = pushDeviceState;
        this.notifyRemoteStateChanged = notifyRemoteStateChanged;
        this.sessionHandler = sessionHandler;
    }

    void setReleaseHeldInputConsumer(Consumer<OpalCastCompositorBridge.ActiveRemoteSession> consumer) {
        this.releaseHeldInput = (consumer != null) ? consumer : s -> {};
    }

    boolean reconfigureActiveDesktop(int reqW, int reqH, float reqFps) {
        int sid = desktopSessionIdSupplier.getAsInt();
        OpalCastCompositorBridge.ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        if (s == null || s.closed) return false;
        boolean resetToNative = (reqW <= 0 && reqH <= 0 && reqFps <= 0f);
        int targetW = resetToNative ? s.initialWidth : (reqW > 0 ? reqW : s.width);
        int targetH = resetToNative ? s.initialHeight : (reqH > 0 ? reqH : s.height);
        int targetDpi;
        if (resetToNative) {
            targetDpi = s.initialDpi;
        } else if (reqW > 0 && reqH > 0 && (reqW != s.width || reqH != s.height)) {
            int shortEdge = Math.min(targetW, targetH);
            targetDpi = Math.max(160, Math.min(440, Math.round(shortEdge * 160f / 720f)));
        } else {
            targetDpi = s.dpi;
        }
        int fpsX100 = resetToNative
                ? Math.round(s.requestedNativeFps * 100f)
                : (reqFps > 0f ? Math.round(reqFps * 100f) : Math.round(s.fps * 100f));
        OpalCastProtocol.ResizeConfig cfg = new OpalCastProtocol.ResizeConfig(
                targetW, targetH, targetDpi, fpsX100, 0,
                OpalCastProtocol.DISPLAY_MODE_UNCHANGED, 0xFF);
        s.mediaQueue.submit(worker, () -> reconfigureSession(s, cfg));
        return true;
    }

    void switchDesktopDisplayMode(OpalCastCompositorBridge.ActiveRemoteSession s, int targetMode) {
        if (s == null || s.standalone) return;
        int normalized = (targetMode == OpalCastProtocol.DISPLAY_MODE_MIRROR)
                ? OpalCastProtocol.DISPLAY_MODE_MIRROR
                : OpalCastProtocol.DISPLAY_MODE_DEX;
        synchronized (s.mediaTransitionLock) {
            int curMode;
            synchronized (s.lock) {
                if (s.closed || s.sink == null) return;
                curMode = s.displayMode;
            }
            if (curMode == normalized) {
                pushDeviceState.accept(s);
                return;
            }
            switchModeWithInputReset(s, normalized, s.fps);
        }
    }

    private void switchModeWithInputReset(OpalCastCompositorBridge.ActiveRemoteSession s, int mode, float fps) {
        s.beginGeometryTransition();
        try {
            releaseHeldInput.accept(s);
            if (mode == OpalCastProtocol.DISPLAY_MODE_MIRROR) switchToMirrorMode(s, fps);
            else switchToDexMode(s, fps);
        } finally {
            s.endGeometryTransition();
        }
    }

    private void switchToMirrorMode(OpalCastCompositorBridge.ActiveRemoteSession s, float fps) {
        if (!services.beginMirrorCapture()) {
            pushDeviceState.accept(s);
            return;
        }
        try {
            switchToMirrorModeInternal(s, fps);
        } finally {
            services.endMirrorCapture();
        }
    }

    private void switchToMirrorModeInternal(OpalCastCompositorBridge.ActiveRemoteSession s, float fps) {
        RemoteStreamSink sink;
        int dexW, dexH, codecPref, sinkType;
        synchronized (s.lock) {
            if (s.closed || s.sink == null) return;
            sink = s.sink;
            dexW = s.dexWidth;
            dexH = s.dexHeight;
            codecPref = s.codecPref;
            sinkType = s.sinkType;
        }
        int[] d0 = services.getPrimaryDisplayState();
        OpalCastStandaloneSessionHandler.MirrorSource source = sessionHandler.readPrimaryMirrorSource(d0);
        int[] mSpec = DisplayGeometryUtil.computeMirrorStreamSpec(
                source.width, source.height, source.dpi,
                Math.max(dexW, dexH), 8);
        int mirrorBitrate = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                0, mSpec[0], mSpec[1], fps, codecPref, sinkType);
        final boolean[] vdSwapped = new boolean[]{false};

        boolean ok = sink.reconfigureAndSwap(
                mSpec[0], mSpec[1], mSpec[2], fps, mirrorBitrate,
                codecPref, OpalCastProtocol.DISPLAY_MODE_MIRROR, source.rotation,
                (newSurface, alignedW, alignedH, alignedDpi) -> {
                    sessionHandler.detachAndReleaseSessionVirtualDisplay(s, true);
                    if (s.closed) throw new IllegalStateException("session closed during mirror switch");
                    VirtualDisplay mirrorVd = VirtualDisplayFactory.createMirrorDisplay(
                            services.displayManager, "OpalDesk-Mirror",
                            alignedW, alignedH, alignedDpi, Display.DEFAULT_DISPLAY, newSurface);
                    if (mirrorVd != null && mirrorVd.getDisplay() != null) {
                        boolean aborted = false;
                        synchronized (s.lock) {
                            if (s.closed) {
                                aborted = true;
                            } else {
                                s.displayMode = OpalCastProtocol.DISPLAY_MODE_MIRROR;
                                s.width = alignedW;
                                s.height = alignedH;
                                s.dpi = alignedDpi;
                                s.fps = sink.getFps();
                                s.bitrateKbps = mirrorBitrate;
                            }
                        }
                        if (aborted || !sessionHandler.bindVirtualDisplayMetadata(s, mirrorVd)) {
                            sessionHandler.releaseVirtualDisplayResources(
                                    mirrorVd, mirrorVd.getDisplay().getDisplayId(), s.standalone, s.appPackage, false);
                        } else {
                            source.apply(s);
                            vdSwapped[0] = true;
                        }
                    } else if (mirrorVd != null) {
                        try { mirrorVd.release(); } catch (RuntimeException ignored) {}
                    }
                    if (!vdSwapped[0]) throw new IllegalStateException("mirror display attachment failed");
                });

        if (s.closed) return;
        if (!ok || !vdSwapped[0]) {
            System.err.println("OPALDESK_REMOTE_MODE_SWITCH_FAILED sid=" + s.sessionId + " target=MIRROR");
            if (s.vd == null) {
                restoreDexDisplay(s, s.fps);
            }
            if (!s.closed) {
                pushDeviceState.accept(s);
                notifyRemoteStateChanged.run();
            }
            return;
        }

        if (mouseRouter != null) {
            mouseRouter.releaseToLocal();
        }
        services.focusDisplay(Display.DEFAULT_DISPLAY);
        mediaDevices.syncAudioRoutingForMode(true);
        server.updateSessionTargetFps(s.sessionId, s.fps);
        server.updateSessionTargetBitrateKbps(s.sessionId, s.bitrateKbps);
        registerMirrorDisplayListener();
        if (!s.closed) {
            pushDeviceState.accept(s);
            notifyRemoteStateChanged.run();
        }
        System.out.println("OPALDESK_REMOTE_MODE_SWITCH sid=" + s.sessionId
                + " mode=MIRROR stream=" + s.width + "x" + s.height + "@" + s.dpi
                + " d0=" + s.mirrorSourceWidth + "x" + s.mirrorSourceHeight + " rot=" + s.mirrorRotation
                + " vdDisplayId=" + s.displayId);
    }

    private void switchToDexMode(OpalCastCompositorBridge.ActiveRemoteSession s, float fps) {
        unregisterMirrorDisplayListener();
        restoreDexDisplay(s, fps);
        if (!s.closed) {
            pushDeviceState.accept(s);
            notifyRemoteStateChanged.run();
        }
    }

    private void restoreDexDisplay(OpalCastCompositorBridge.ActiveRemoteSession s, float fps) {
        RemoteStreamSink sink;
        int targetW, targetH, targetDpi, dexReqBitrate, codecPref, sinkType;
        synchronized (s.lock) {
            if (s.closed || s.sink == null) return;
            sink = s.sink;
            targetW = s.dexWidth > 0 ? s.dexWidth : s.initialWidth;
            targetH = s.dexHeight > 0 ? s.dexHeight : s.initialHeight;
            targetDpi = s.dexDpi > 0 ? s.dexDpi : s.initialDpi;
            dexReqBitrate = s.dexRequestedBitrateKbps;
            codecPref = s.codecPref;
            sinkType = s.sinkType;
        }
        int dexBitrate = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                dexReqBitrate, targetW, targetH, fps, codecPref, sinkType);
        final boolean[] vdSwapped = new boolean[]{false};

        boolean ok = sink.reconfigureAndSwap(
                targetW, targetH, targetDpi, fps, dexBitrate,
                codecPref, OpalCastProtocol.DISPLAY_MODE_DEX, 0,
                (newSurface, alignedW, alignedH, alignedDpi) -> {
                    boolean wasDex = !s.isMirror();
                    sessionHandler.detachAndReleaseSessionVirtualDisplay(s, wasDex);
                    if (s.closed) throw new IllegalStateException("session closed during desktop switch");
                    int[] chosenFlags = new int[1];
                    VirtualDisplay dexVd = VirtualDisplayFactory.createWithFlagFallback(
                            services.displayManager, "OpalDesk-Remote",
                            alignedW, alignedH, alignedDpi,
                            OpalCastStandaloneSessionHandler.desktopVdCandidates(), 0f, newSurface, chosenFlags);
                    if (dexVd != null && dexVd.getDisplay() != null) {
                        boolean trusted = VirtualDisplayFactory.resolveTrusted(dexVd,
                                (chosenFlags[0] & BridgeProtocol.VD_FLAG_TRUSTED) != 0);
                        boolean aborted = false;
                        synchronized (s.lock) {
                            if (s.closed) {
                                aborted = true;
                            } else {
                                s.vdTrusted = trusted;
                                s.displayMode = OpalCastProtocol.DISPLAY_MODE_DEX;
                                s.width = alignedW;
                                s.height = alignedH;
                                s.dpi = alignedDpi;
                                s.dexWidth = alignedW;
                                s.dexHeight = alignedH;
                                s.dexDpi = alignedDpi;
                                s.fps = sink.getFps();
                                s.bitrateKbps = dexBitrate;
                            }
                        }
                        if (aborted || !sessionHandler.bindVirtualDisplayMetadata(s, dexVd)) {
                            sessionHandler.releaseVirtualDisplayResources(
                                    dexVd, dexVd.getDisplay().getDisplayId(), s.standalone, s.appPackage, true);
                        } else {
                            int remoteImePolicy = ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                                    config.getDexImeDisplayMode(), config.isMuteHostImeOnCast(),
                                    trusted, bridgeImeActiveSupplier.getAsBoolean(),
                                    ImeDisplayPolicyResolver.hasLockedSystemIme(config));
                            services.configureVirtualDisplayWindowing(s.displayId, remoteImePolicy);
                            vdSwapped[0] = true;
                        }
                    } else if (dexVd != null) {
                        try { dexVd.release(); } catch (RuntimeException ignored) {}
                    }
                    if (!vdSwapped[0]) throw new IllegalStateException("desktop display attachment failed");
                });

        if (s.closed) return;
        if (!ok || !vdSwapped[0]) {
            System.err.println("OPALDESK_REMOTE_MODE_SWITCH_FAILED sid=" + s.sessionId + " target=DEX");
            if (s.vd == null) {
                server.disconnectSession(s.sessionId, "virtual_display_switch_failed");
            } else if (s.isMirror()) {
                registerMirrorDisplayListener();
            }
            return;
        }
        if (!sessionHandler.launchRemoteDesktopHost(s.displayId, s.sessionId)) {
            server.disconnectSession(s.sessionId, "desktop_launch_failed");
            return;
        }
        if (!s.closed && mouseRouter != null) {
            mouseRouter.setMouseTarget(config.getMouseTargetMode(), s.displayId);
        }
        if (!s.closed) {
            mediaDevices.syncAudioRoutingForMode(false);
            server.updateSessionTargetFps(s.sessionId, s.fps);
            server.updateSessionTargetBitrateKbps(s.sessionId, s.bitrateKbps);
        }
        System.out.println("OPALDESK_REMOTE_MODE_SWITCH sid=" + s.sessionId
                + " mode=DEX size=" + s.width + "x" + s.height + "@" + s.dpi
                + " displayId=" + s.displayId);
    }

    void registerMirrorDisplayListener() {
        if (services.displayManager == null) return;
        synchronized (mirrorListenerLock) {
            if (mirrorDisplayListener != null) return;
            DisplayManager.DisplayListener listener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}
                @Override public void onDisplayRemoved(int displayId) {}
                @Override public void onDisplayChanged(int displayId) {
                    if (displayId != Display.DEFAULT_DISPLAY) return;
                    int sid = desktopSessionIdSupplier.getAsInt();
                    OpalCastCompositorBridge.ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
                    if (s != null && !s.closed && s.isMirror()) {
                        s.mediaQueue.submit(worker, () -> syncMirrorOrientationIfChanged(s));
                    }
                }
            };
            try {
                Looper mainLooper = Looper.getMainLooper();
                Handler handler = (mainLooper != null) ? new Handler(mainLooper) : null;
                services.displayManager.registerDisplayListener(listener, handler);
                mirrorDisplayListener = listener;
            } catch (RuntimeException e) {
                System.err.println("OPALDESK_MIRROR_LISTENER_WARN: " + e.getMessage());
            }
        }
    }

    void unregisterMirrorDisplayListener() {
        DisplayManager.DisplayListener old;
        synchronized (mirrorListenerLock) {
            old = mirrorDisplayListener;
            mirrorDisplayListener = null;
        }
        if (old != null && services.displayManager != null) {
            try {
                services.displayManager.unregisterDisplayListener(old);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void syncMirrorOrientationIfChanged(OpalCastCompositorBridge.ActiveRemoteSession s) {
        synchronized (s.mediaTransitionLock) {
            if (s.closed || !s.isMirror() || s.sink == null || s.vd == null) return;
            var source = sessionHandler.readPrimaryMirrorSource(services.getPrimaryDisplayState());
            if (source.matches(s) && s.sink.isActive()) return;
            // Use the same transaction as an explicit resize; never publish mirror metadata early.
            reconfigureSession(s, new OpalCastProtocol.ResizeConfig(
                    0, 0, 0, 0, 0, OpalCastProtocol.DISPLAY_MODE_UNCHANGED, 0xFF));
        }
    }

    void recoverFailedEncoder(OpalCastCompositorBridge.ActiveRemoteSession s) {
        synchronized (s.mediaTransitionLock) {
            while (!s.closed && s.sink != null && !s.sink.isActive()) {
                if (s.vd == null) {
                    server.disconnectSession(s.sessionId, "video_display_missing");
                    return;
                }
                if (++s.encoderRecoveryAttempts > 2) {
                    server.disconnectSession(s.sessionId, "video_encoder_failed");
                    return;
                }
                boolean reduced = s.encoderRecoveryAttempts > 1;
                boolean tryHevc = !reduced && s.sink.getCodecId() == OpalCastProtocol.VIDEO_CODEC_AV1
                        && s.codecPref == RemoteStreamSink.CODEC_PREF_AV1_HEVC;
                s.codecPref = tryHevc ? RemoteStreamSink.CODEC_PREF_AUTO_HEVC : RemoteStreamSink.CODEC_PREF_H264;
                int w = s.isMirror() ? s.dexWidth : s.width;
                int h = s.isMirror() ? s.dexHeight : s.height;
                if (reduced) {
                    float scale = Math.min(1f, 1920f / Math.max(w, h));
                    w = Math.max(8, Math.round(w * scale));
                    h = Math.max(8, Math.round(h * scale));
                }
                float fps = Math.min(s.fps, reduced ? 30f : 60f);
                System.out.println("OPALDESK_REMOTE_ENCODER_RECOVERY sid=" + s.sessionId
                        + " attempt=" + s.encoderRecoveryAttempts + " " + w + "x" + h + "@" + fps);
                reconfigureSession(s, new OpalCastProtocol.ResizeConfig(
                        w, h, s.dpi, Math.round(fps * 100f), 0,
                        OpalCastProtocol.DISPLAY_MODE_UNCHANGED, 0xFF));
            }
        }
    }

    void reconfigureSession(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.ResizeConfig cfg) {
        reconfigureSession(s, cfg, false);
    }

    void downgradeAv1Session(OpalCastCompositorBridge.ActiveRemoteSession s) {
        synchronized (s.mediaTransitionLock) {
            if (s.closed || s.sink == null || s.sink.getCodecId() != OpalCastProtocol.VIDEO_CODEC_AV1) return;
            s.codecPref = s.codecPref == RemoteStreamSink.CODEC_PREF_AV1_HEVC
                    ? RemoteStreamSink.CODEC_PREF_AUTO_HEVC : RemoteStreamSink.CODEC_PREF_H264;
            System.out.println("OPALDESK_AV1_RECEIVER_FALLBACK sid=" + s.sessionId);
            reconfigureSession(s, new OpalCastProtocol.ResizeConfig(
                    0, 0, s.dpi, Math.round(s.fps * 100f), s.bitrateKbps,
                    OpalCastProtocol.DISPLAY_MODE_UNCHANGED, 0xFF), true);
        }
    }

    private void reconfigureSession(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.ResizeConfig cfg,
                                    boolean forceEncoder) {
        synchronized (s.mediaTransitionLock) {
            RemoteStreamSink sink;
            VirtualDisplay vd;
            int curMode;
            float nextFps;
            synchronized (s.lock) {
                if (s.closed || s.sink == null || s.vd == null) return;
                sink = s.sink;
                vd = s.vd;
                curMode = s.displayMode;
                nextFps = (cfg.fpsX100 > 0) ? DisplayGeometryUtil.clampFps(cfg.fpsX100 / 100f, s.fps) : s.fps;

                if (!s.standalone) {
                    if (cfg.width > 0 && cfg.height > 0) {
                        int[] alignedDex = DisplayGeometryUtil.alignForEncoder(cfg.width, cfg.height, 8);
                        s.dexWidth = alignedDex[0];
                        s.dexHeight = alignedDex[1];
                        if (cfg.dpi > 0) {
                            s.dexDpi = DisplayGeometryUtil.clampDpi(cfg.dpi, s.dexWidth, s.dexHeight);
                        }
                    } else if (cfg.dpi > 0) {
                        s.dexDpi = DisplayGeometryUtil.clampDpi(cfg.dpi, s.dexWidth, s.dexHeight);
                    }
                    if (cfg.bitrateKbps > 0) {
                        s.dexRequestedBitrateKbps = cfg.bitrateKbps;
                    }
                }
            }

            if (!s.standalone
                    && (cfg.displayMode == OpalCastProtocol.DISPLAY_MODE_DEX
                            || cfg.displayMode == OpalCastProtocol.DISPLAY_MODE_MIRROR)
                    && cfg.displayMode != curMode) {
                switchModeWithInputReset(s, cfg.displayMode, nextFps);
                return;
            }

            int nextW, nextH, nextDpi, nextBitrate;
            int nextMode = s.displayMode;
            int nextRot = 0;
            final OpalCastStandaloneSessionHandler.MirrorSource mirrorSource = s.isMirror()
                    ? sessionHandler.readPrimaryMirrorSource(services.getPrimaryDisplayState()) : null;

            if (s.standalone) {
                int reqW = cfg.width > 0 ? cfg.width : s.width;
                int reqH = cfg.height > 0 ? cfg.height : s.height;
                int[] spec = sessionHandler.resolveStandaloneStreamSpec(s.appPackage, reqW, reqH, cfg.dpi);
                nextW = spec[0];
                nextH = spec[1];
                nextDpi = spec[2];
                nextBitrate = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                        cfg.bitrateKbps, nextW, nextH, nextFps, s.codecPref, s.sinkType);
                nextMode = OpalCastProtocol.DISPLAY_MODE_DEX;
            } else if (s.isMirror()) {
                int[] mSpec = DisplayGeometryUtil.computeMirrorStreamSpec(
                        mirrorSource.width, mirrorSource.height, mirrorSource.dpi,
                        Math.max(s.dexWidth, s.dexHeight), 8);
                nextW = mSpec[0];
                nextH = mSpec[1];
                nextDpi = mSpec[2];
                nextBitrate = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                        cfg.bitrateKbps, nextW, nextH, nextFps, s.codecPref, s.sinkType);
                nextMode = OpalCastProtocol.DISPLAY_MODE_MIRROR;
                nextRot = mirrorSource.rotation;
            } else {
                nextW = s.dexWidth;
                nextH = s.dexHeight;
                nextDpi = s.dexDpi;
                nextBitrate = OpalCastCompositorBridge.resolveSessionBitrateKbps(
                        cfg.bitrateKbps, nextW, nextH, nextFps, s.codecPref, s.sinkType);
                nextMode = OpalCastProtocol.DISPLAY_MODE_DEX;
            }

            DisplayGeometryUtil.ReconfigureAction action = DisplayGeometryUtil.planReconfigureAction(
                    sink.getWidth(), sink.getHeight(), sink.getDpi(),
                    sink.getFps(), s.bitrateKbps, sink.getDisplayMode(), sink.getRotation(),
                    nextW, nextH, nextDpi, nextFps, nextBitrate, nextMode, nextRot);
            if (forceEncoder || !sink.isActive()) action = DisplayGeometryUtil.ReconfigureAction.FULL_RECONFIGURE;
            boolean mirrorChanged = mirrorSource != null && !mirrorSource.matches(s);
            if (mirrorChanged && (action == DisplayGeometryUtil.ReconfigureAction.NO_OP
                    || action == DisplayGeometryUtil.ReconfigureAction.BITRATE_ONLY)) {
                s.beginGeometryTransition();
                try {
                    releaseHeldInput.accept(s);
                    mirrorSource.apply(s);
                    if (action == DisplayGeometryUtil.ReconfigureAction.NO_OP) {
                        pushDeviceState.accept(s);
                        notifyRemoteStateChanged.run();
                        return;
                    }
                } finally {
                    s.endGeometryTransition();
                }
            }
            if (action == DisplayGeometryUtil.ReconfigureAction.NO_OP) return;
            if (action == DisplayGeometryUtil.ReconfigureAction.BITRATE_ONLY) {
                sink.updateBitrateKbps(nextBitrate);
                synchronized (s.lock) {
                    if (s.closed) return;
                    s.bitrateKbps = nextBitrate;
                }
                server.updateSessionTargetBitrateKbps(s.sessionId, nextBitrate);
                pushDeviceState.accept(s);
                notifyRemoteStateChanged.run();
                return;
            }
            if (action == DisplayGeometryUtil.ReconfigureAction.DPI_ONLY) {
                s.beginGeometryTransition();
                try {
                    releaseHeldInput.accept(s);
                    vd.resize(s.width, s.height, nextDpi);
                    synchronized (s.lock) {
                        if (s.closed) return;
                        s.dpi = nextDpi;
                        if (mirrorSource != null) mirrorSource.apply(s);
                        if (!s.standalone && !s.isMirror()) {
                            s.dexDpi = nextDpi;
                        }
                    }
                    sink.updateDpiOnly(nextDpi);
                    if (nextBitrate != s.bitrateKbps) {
                        sink.updateBitrateKbps(nextBitrate);
                        synchronized (s.lock) {
                            if (s.closed) return;
                            s.bitrateKbps = nextBitrate;
                        }
                        server.updateSessionTargetBitrateKbps(s.sessionId, nextBitrate);
                    }
                    pushDeviceState.accept(s);
                    notifyRemoteStateChanged.run();
                    return;
                } catch (RuntimeException e) {
                    System.err.println("OPALDESK_REMOTE_DPI_FASTPATH_WARN: " + e.getMessage());
                } finally {
                    s.endGeometryTransition();
                }
            }

            sink.setRepeatPreviousFrameAfterUs(
                    RemoteStreamSink.resolveRepeatPreviousFrameAfterUs(s.clientPlatform, nextFps));
            final int finalNextBitrate = nextBitrate;
            s.beginGeometryTransition();
            try {
            releaseHeldInput.accept(s);
            boolean ok = sink.reconfigureAndSwap(
                    nextW, nextH, nextDpi, nextFps, nextBitrate,
                    s.codecPref, nextMode, nextRot,
                    (newSurface, alignedW, alignedH, alignedDpi) -> {
                        applyEncodedGeometry(s, vd, sink, newSurface, alignedW, alignedH, alignedDpi, finalNextBitrate);
                        if (mirrorSource != null) mirrorSource.apply(s);
                    });
            if (!ok || s.closed) return;
            server.updateSessionTargetFps(s.sessionId, s.fps);
            server.updateSessionTargetBitrateKbps(s.sessionId, s.bitrateKbps);
            pushDeviceState.accept(s);
            notifyRemoteStateChanged.run();
            } finally {
                s.endGeometryTransition();
            }
        }
    }

    /** Commit geometry only after the platform accepts the resized display and Surface. */
    private void applyEncodedGeometry(OpalCastCompositorBridge.ActiveRemoteSession s,
            VirtualDisplay vd, RemoteStreamSink sink, android.view.Surface surface,
            int width, int height, int dpi, int bitrate) {
        synchronized (s.lock) {
            if (s.closed || s.vd != vd) throw new IllegalStateException("stale virtual display");
        }
        vd.resize(width, height, dpi);
        vd.setSurface(surface);
        synchronized (s.lock) {
            if (s.closed || s.vd != vd) throw new IllegalStateException("display closed during Surface swap");
            s.width = width;
            s.height = height;
            s.dpi = dpi;
            s.fps = sink.getFps();
            s.bitrateKbps = bitrate;
            if (!s.standalone && !s.isMirror()) {
                s.dexWidth = width;
                s.dexHeight = height;
                s.dexDpi = dpi;
            }
        }
    }
}
