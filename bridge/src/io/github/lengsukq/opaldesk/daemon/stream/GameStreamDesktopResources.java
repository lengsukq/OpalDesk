package io.github.lengsukq.opaldesk.daemon.stream;

import android.hardware.display.VirtualDisplay;
import android.view.Surface;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.VirtualDisplayFactory;
import io.github.lengsukq.opaldesk.daemon.sink.DisplaySink;
import io.github.lengsukq.opaldesk.daemon.sink.RemoteStreamSink;
import io.github.lengsukq.opaldesk.daemon.stream.gamestream.GameStreamSessionGate;
import io.github.lengsukq.opaldesk.daemon.stream.gamestream.GameStreamStreamConfig;
import java.util.function.BooleanSupplier;

/**
 * Exclusive access to the existing production DeX host, hardware encoder, and
 * virtual-display cleanup. Only an authenticated, explicitly enabled host may reserve.
 * Does not create an OpalCast session or replace the original encoder pipeline.
 */
public final class GameStreamDesktopResources implements AutoCloseable {
    private final RemoteStreamServer server;
    private final AndroidServices services;
    private final DaemonConfig config;
    private final OpalCastStandaloneSessionHandler handler;
    private final PerDisplayInputRouter input;
    private final BooleanSupplier bridgeImeActive;
    private final io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine compositor;
    private final io.github.lengsukq.opaldesk.daemon.input.InputBindingEngine bindings;
    private final java.util.Map<Integer, OpalCastCompositorBridge.HeldKeyTarget> directKeys = new java.util.HashMap<>();
    private final GameStreamSessionGate gate = new GameStreamSessionGate();
    private final long ownerLease, displayLease, desktopToken;
    private RemoteStreamSink sink;
    private VirtualDisplay display;
    private int displayId = -1, width, height;
    private String uniqueId = "";
    private boolean closed;
    private io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap directMouseHit;
    private long directMouseDownTime;
    private boolean directMouseCancelled;
    private final io.github.lengsukq.opaldesk.daemon.input.RemoteTouchSequence directTouch =
            new io.github.lengsukq.opaldesk.daemon.input.RemoteTouchSequence();
    private int currentBitrate;
    private int negotiatedBitrate;
    public static final class Geometry {
        public final int displayId, width, height, dpi, fps;
        Geometry(int displayId,int width,int height,int dpi,int fps) {
            this.displayId=displayId;this.width=width;this.height=height;this.dpi=dpi;this.fps=fps;
        }
    }

    private boolean matchesDisplayGeometry() {
        android.view.Display current=services.displayManager.getDisplay(displayId);
        if(current==null||!current.isValid())return false;
        android.graphics.Point real=new android.graphics.Point();
        current.getRealSize(real);
        android.view.Display.Mode mode=current.getMode();
        boolean exact=real.x==width&&real.y==height;
        if(!exact)System.err.println("OPALDESK_GAMESTREAM_GEOMETRY_MISMATCH requested="+width+"x"+height
                +" logical="+real.x+"x"+real.y+" mode="+(mode==null?"unknown":mode.getPhysicalWidth()+"x"+mode.getPhysicalHeight()));
        return exact;
    }
    private volatile Geometry geometry;
    public Geometry geometry(){return geometry;}
    private java.util.function.Supplier<OpalCastCompositorBridge.DirectImeTextCommitter> textCommitter;

    GameStreamDesktopResources(RemoteStreamServer server, AndroidServices services,
            DaemonConfig config, OpalCastStandaloneSessionHandler handler,
            PerDisplayInputRouter input, BooleanSupplier bridgeImeActive, long lease, long desktopToken,
            io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine compositor,
            io.github.lengsukq.opaldesk.daemon.input.InputBindingEngine bindings) {
        if (lease <= 0) throw new IllegalArgumentException("Exclusive resource lease required");
        this.server = server;
        this.services = services;
        this.config = config;
        this.handler = handler;
        this.input = input;
        this.bridgeImeActive = bridgeImeActive;
        this.compositor = compositor;
        this.bindings = bindings;
        this.ownerLease = lease;
        this.desktopToken = desktopToken;
        gate.setEnabled(true);
        displayLease = gate.begin();
    }
    public synchronized int currentBitrate() { return currentBitrate; }
    public synchronized void recoverBitrate() {
        if (closed || sink == null || currentBitrate >= negotiatedBitrate) return;
        currentBitrate = Math.min(negotiatedBitrate, currentBitrate + Math.max(250, currentBitrate / 10));
        sink.updateBitrateKbps(currentBitrate);
        System.out.println("OPALDESK_GAMESTREAM_VIDEO_RECOVER bitrate=" + currentBitrate);
    }

    public synchronized void reduceBitrate() {
        if (closed || sink == null) return;
        int next = Math.max(500, currentBitrate * 3 / 4);
        if (next < currentBitrate) {
            currentBitrate = next;
            sink.updateBitrateKbps(next);
            System.out.println("OPALDESK_GAMESTREAM_VIDEO_RECOVERY bitrate=" + next);
        }
    }

    public synchronized boolean prepare(GameStreamStreamConfig requested, RemoteStreamSink.FrameListener listener) {
        if (closed || sink != null || requested == null || listener == null) return false;
        try {
            width = requested.width;
            height = requested.height;
            System.out.println("OPALDESK_GAMESTREAM_GEOMETRY_REQUEST " + width + "x" + height + "@" + requested.fps);
            currentBitrate = requested.bitrateKbps;
            negotiatedBitrate = currentBitrate;
            int dpi = DisplayGeometryUtil.computeGameStreamDesktopDpi(width, height);
            sink = new RemoteStreamSink(DisplaySink.SINK_REMOTE_WIFI, listener);
            sink.setMaxBitrateKbps(OpalCastCompositorBridge.resolveMaxBitrateKbpsForSink(DisplaySink.SINK_REMOTE_WIFI));
            sink.setRepeatPreviousFrameAfterUs(RemoteStreamSink.resolveRepeatPreviousFrameAfterUs("moonlight", requested.fps));
            int codecPref = requested.codec == 0 ? RemoteStreamSink.CODEC_PREF_H264 : RemoteStreamSink.CODEC_PREF_AUTO_HEVC;
            Surface surface = sink.startOrReconfigure(width, height, dpi, requested.fps,
                    requested.bitrateKbps, codecPref, OpalCastProtocol.DISPLAY_MODE_DEX, 0);
            // GameStream clients expect negotiated geometry and codec; reject incompatible fallback.
            if (surface == null || sink.getWidth() != width || sink.getHeight() != height
                    || Math.abs(sink.getFps() - requested.fps) > 0.5f
                    || sink.getCodecId() != (requested.codec == 0
                            ? OpalCastProtocol.VIDEO_CODEC_H264 : OpalCastProtocol.VIDEO_CODEC_HEVC)) {
                return false;
            }
            int[] chosen = new int[1];
            display = VirtualDisplayFactory.createWithFlagFallback(services.displayManager,
                    "OpalDesk-Moonlight", width, height, sink.getDpi(),
                    OpalCastStandaloneSessionHandler.desktopVdCandidates(), requested.fps, surface, chosen);
            if (display == null || display.getDisplay() == null) {
                return false;
            }
            displayId = display.getDisplay().getDisplayId();
            if (displayId <= 0) {
                return false;
            }
            uniqueId = services.getDisplayUniqueId(displayId);
            if (uniqueId == null || uniqueId.isEmpty()) {
                return false;
            }
            boolean trusted = VirtualDisplayFactory.resolveTrusted(display,
                    (chosen[0] & BridgeProtocol.VD_FLAG_TRUSTED) != 0);
            int ime = ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                    config.getDexImeDisplayMode(), config.isMuteHostImeOnCast(), trusted,
                    bridgeImeActive.getAsBoolean(), ImeDisplayPolicyResolver.hasLockedSystemIme(config));
            services.configureVirtualDisplayWindowing(displayId, ime);
            if (!gate.attachDisplay(displayLease, displayId)
                    || !config.beginGameStreamCanvas(ownerLease, width, height, sink.getDpi())) {
                return false;
            }
            // The logical and encoded dimensions must agree, not merely the
            // requested VirtualDisplay constructor arguments.
            if (!matchesDisplayGeometry()) {
                display.resize(width,height,sink.getDpi());
                android.os.SystemClock.sleep(80);
                if (!matchesDisplayGeometry()) return false;
            }
            geometry = new Geometry(displayId,width,height,sink.getDpi(),requested.fps);
            if (!handler.launchMoonlightDesktopHost(displayId, desktopToken) || !sink.isActive()) return false;
            System.out.println("OPALDESK_GAMESTREAM_GEOMETRY_READY displayId=" + displayId
                    + " " + width + "x" + height + " dpi=" + sink.getDpi() + " fps=" + requested.fps);
            return true;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    public synchronized boolean isReady() {
        return !closed && sink != null && sink.isActive() && ownsDisplay();
    }

    public synchronized int displayId() { return ownsDisplay() ? displayId : -1; }
    public synchronized int width() { return width; }
    public synchronized int height() { return height; }

    private boolean ownsDisplay() {
        return !closed && gate.acceptsInput(displayLease, displayId)
                && uniqueId.equals(services.getDisplayUniqueId(displayId));
    }

    public synchronized void requestIdr() {
        if (!closed && sink != null) sink.requestKeyFrame();
    }

    public synchronized boolean injectKey(int action, int keyCode, int metaState, boolean held) {
        return injectKey(action,keyCode,metaState,held,0);
    }
    public synchronized boolean injectKey(int action, int keyCode, int metaState, boolean held,int repeat) {
        if (!ownsDisplay()) return false;
        var target = directKeys.get(keyCode);
        if (target != null) {
            if (action == android.view.KeyEvent.ACTION_UP) directKeys.remove(keyCode);
            return releaseOrRepeatDirectKey(target, action, metaState, repeat);
        }
        if (!held && repeat == 0 && action == android.view.KeyEvent.ACTION_DOWN && !bridgeImeActive.getAsBoolean()
                && compositor != null && RemoteKeyPolicy.isDirectTextKey(keyCode, metaState)
                && (bindings == null || (!bindings.isCaptureMode() && !bindings.hasEnabledKeyBinding()))) {
            var hit = input.resolveDirectRemoteKey(displayId, width, height);
            if (hit != null) {
                Boolean accepted = input.dispatchDirectRemoteKeyDown(hit, keyCode, metaState);
                if (accepted != null) {
                    if (accepted) directKeys.put(keyCode, new OpalCastCompositorBridge.HeldKeyTarget(keyCode,
                            hit.windowId, hit.displayId, hit.uniqueId, hit.width, hit.height, hit.taskId));
                    return accepted;
                }
            }
        }
        if (!held && action == android.view.KeyEvent.ACTION_DOWN) input.invalidateRemoteInputForDisplay(displayId);
        return held ? input.injectHeldKeyToDisplay(displayId, uniqueId, width, height, action, keyCode, metaState, repeat)
                : input.injectRawKeyToDisplay(displayId, uniqueId, width, height, action, keyCode, metaState);
    }

    private boolean releaseOrRepeatDirectKey(OpalCastCompositorBridge.HeldKeyTarget target, int action, int meta, int repeat) {
        if (compositor == null || !target.matchesWindow(compositor.getWindowSnapshot(target.windowId))) return false;
        return input.injectHeldKeyToDisplay(target.displayId, target.uniqueId, target.width, target.height,
                action, target.keyCode, meta, repeat);
    }
    void setTextCommitter(java.util.function.Supplier<OpalCastCompositorBridge.DirectImeTextCommitter> source) {
        textCommitter=source;
    }
    public synchronized boolean commitText(String text) {
        if(!ownsDisplay()||textCommitter==null)return false;
        var committer=textCommitter.get();
        return committer!=null&&committer.tryCommitText(text,displayId,"",false);
    }

    public synchronized boolean injectMotion(android.view.MotionEvent event) {
        return injectInput(event);
    }
    public synchronized boolean injectInput(android.view.InputEvent event) {
        if (!ownsDisplay()) return false;
        if (event instanceof android.view.MotionEvent) {
            android.view.MotionEvent motion = (android.view.MotionEvent) event;
            int action = motion.getActionMasked();
            if (motion.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
                if (action == android.view.MotionEvent.ACTION_DOWN && directTouch.isDirect()) directTouch.cancel(input);
                if (directMouseHit != null) {
                    if (motion.getDownTime() != directMouseDownTime) {
                        // A late edge from an earlier contact must never end this gesture.
                        return true;
                    }
                    if (!directMouseCancelled) {
                        if (!Boolean.TRUE.equals(input.dispatchDirectRemoteMouse(directMouseHit, motion, 0, false))) {
                            input.cancelDirectRemotePrimary(directMouseHit, directMouseDownTime);
                            directMouseCancelled = true;
                        }
                    }
                    // Moonlight already emits native edges; do not generate them again.
                    if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) cancelDirectMouse();
                    return true;
                }
                if (!directTouch.isDirect() && action == android.view.MotionEvent.ACTION_DOWN && motion.getPointerCount() == 1
                        && Integer.bitCount(motion.getButtonState()) == 1
                        && (motion.getButtonState() & (android.view.MotionEvent.BUTTON_PRIMARY
                                | android.view.MotionEvent.BUTTON_SECONDARY | android.view.MotionEvent.BUTTON_TERTIARY)) != 0) {
                    var hit = input.resolveDirectRemotePrimary(displayId, width, height, motion.getX(), motion.getY());
                    if (hit != null) {
                        Boolean accepted = input.dispatchDirectRemoteMouse(hit, motion, 0, false);
                        if (accepted != null) {
                            directMouseHit = hit;
                            directMouseDownTime = motion.getDownTime();
                            directMouseCancelled = !accepted;
                            return true; // Consume the sequence even when the injection failed; never repeat DOWN.
                        }
                    }
                }
            } else if (directMouseHit != null && action == android.view.MotionEvent.ACTION_DOWN) {
                input.cancelDirectRemotePrimary(directMouseHit, directMouseDownTime);
                directMouseCancelled = true;
            }
            if (motion.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)) {
                Boolean direct = directTouch.route(input, motion, displayId, width, height, directMouseHit == null);
                if (direct != null) return direct;
            }
        }
        return input.injectRawEventToDisplay(event, displayId, uniqueId, width, height);
    }

    private void cancelDirectMouse() {
        if (directMouseHit != null) input.cancelDirectRemotePrimary(directMouseHit, directMouseDownTime);
        directMouseHit = null;
        directMouseDownTime = 0;
        directMouseCancelled = false;
    }

    @Override public synchronized void close() {
        if (closed) return;
        cancelDirectMouse();
        directTouch.finish(input);
        for (var target : directKeys.values()) {
            try { releaseOrRepeatDirectKey(target, android.view.KeyEvent.ACTION_UP, 0, 0); }
            catch (RuntimeException ignored) {}
        }
        directKeys.clear();
        input.invalidateRemoteInputForDisplay(displayId);
        // Revoke input before removing tasks and the display; release shared lease last.
        gate.beginDrain(displayLease);
        closed = true;
        geometry = null;
        try {
            boolean owned = displayId > 0 && uniqueId != null && !uniqueId.isEmpty()
                    && uniqueId.equals(services.getDisplayUniqueId(displayId));
            if (owned) {
                try { input.releaseHeldKeysOnDisplay(displayId); } catch (RuntimeException ignored) {}
            }
            if (display != null) {
                handler.releaseVirtualDisplayResources(display, owned ? displayId : -1, false, "", owned);
            }
        } finally {
            try {
                if (sink != null) sink.stop();
            } finally {
                // Match the normal desktop disconnect path while the exclusive lease is held.
                if (displayId > 0 && services.isHostScreenOff()) {
                    try { services.setPrimaryPhysicalDisplayPower(true); }
                    catch (RuntimeException ignored) {}
                }
                display = null;
                sink = null;
                displayId = -1;
                uniqueId = "";
                gate.finishDrain(displayLease);
                config.endGameStreamCanvas(ownerLease);
                server.releaseGameStreamLease(ownerLease);
                io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE.releaseMoonlight(desktopToken);
            }
        }
    }
}
