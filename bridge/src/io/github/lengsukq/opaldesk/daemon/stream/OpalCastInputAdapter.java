package io.github.lengsukq.opaldesk.daemon.stream;

import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.input.ImmsDumpInspector;
import io.github.lengsukq.opaldesk.daemon.input.InputBindingEngine;
import io.github.lengsukq.opaldesk.daemon.input.InputBindingRule;
import io.github.lengsukq.opaldesk.daemon.input.MouseRoutingPolicy;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidDisplayDriver;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

/**
 * Adapts remote OpalCast pointer, touch, keyboard, host-trackpad, IME, and system-action
 * events onto Android per-display input injection and compositor operations.
 */
final class OpalCastInputAdapter {
    private static final long[] STANDALONE_IME_PROBE_DELAYS_MS = new long[]{140L, 340L, 600L};
    private static final long[] STANDALONE_BACK_EXIT_DELAYS_MS = new long[]{260L, 580L};

    private final AndroidServices services;
    private final CompositorEngine compositor;
    private final AndroidDisplayDriver displayDriver;
    private final PerDisplayInputRouter inputRouter;
    private final InputBindingEngine inputBindingEngine;
    private final RemoteStreamServer server;
    private final RemoteMediaDevicesCoordinator mediaDevices;
    private final Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions;
    private final IntSupplier desktopSessionIdSupplier;
    private final BooleanSupplier localHostTextFieldFocusedSupplier;
    private final BooleanSupplier bridgeImeActiveSupplier;
    private final ExecutorService worker;
    private final ScheduledExecutorService probeScheduler;
    private final Consumer<OpalCastCompositorBridge.ActiveRemoteSession> pushDeviceState;
    private final Runnable notifyRemoteStateChanged;
    private final BiConsumer<OpalCastCompositorBridge.ActiveRemoteSession, Integer> switchDesktopDisplayMode;
    private final Predicate<String> helperInputActionDispatcher;

    OpalCastInputAdapter(
            AndroidServices services,
            CompositorEngine compositor,
            AndroidDisplayDriver displayDriver,
            PerDisplayInputRouter inputRouter,
            InputBindingEngine inputBindingEngine,
            RemoteStreamServer server,
            RemoteMediaDevicesCoordinator mediaDevices,
            Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions,
            IntSupplier desktopSessionIdSupplier,
            BooleanSupplier localHostTextFieldFocusedSupplier,
            BooleanSupplier bridgeImeActiveSupplier,
            ExecutorService worker,
            Consumer<OpalCastCompositorBridge.ActiveRemoteSession> pushDeviceState,
            Runnable notifyRemoteStateChanged,
            BiConsumer<OpalCastCompositorBridge.ActiveRemoteSession, Integer> switchDesktopDisplayMode,
            Predicate<String> helperInputActionDispatcher) {
        this.services = services;
        this.compositor = compositor;
        this.displayDriver = displayDriver;
        this.inputRouter = inputRouter;
        this.inputBindingEngine = inputBindingEngine;
        this.server = server;
        this.mediaDevices = mediaDevices;
        this.sessions = sessions;
        this.desktopSessionIdSupplier = desktopSessionIdSupplier;
        this.localHostTextFieldFocusedSupplier = localHostTextFieldFocusedSupplier;
        this.bridgeImeActiveSupplier = bridgeImeActiveSupplier;
        this.worker = worker;
        this.probeScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "OpalCastImeProbe");
            t.setDaemon(true);
            return t;
        });
        this.pushDeviceState = pushDeviceState;
        this.notifyRemoteStateChanged = notifyRemoteStateChanged != null ? notifyRemoteStateChanged : () -> {};
        this.switchDesktopDisplayMode = switchDesktopDisplayMode;
        this.helperInputActionDispatcher = helperInputActionDispatcher != null ? helperInputActionDispatcher : action -> false;
    }

    private void cancelProtocolMouseLocked(OpalCastCompositorBridge.ActiveRemoteSession s) {
        if (s.mouseOwner == 0) return;
        if (s.directMouseHit != null) {
            inputRouter.cancelDirectRemotePrimary(s.directMouseHit, s.mouseDownTimeMs);
            clearMouseState(s);
            return;
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties prop = new MotionEvent.PointerProperties();
        prop.id = 0;
        boolean touchSwipe = s.mouseButtons == BridgeProtocol.TRACKPAD_TOUCH_SWIPE;
        prop.toolType = touchSwipe ? MotionEvent.TOOL_TYPE_FINGER : MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coord = new MotionEvent.PointerCoords();
        coord.x = s.lastMouseX;
        coord.y = s.lastMouseY;
        MotionEvent cancel = MotionEvent.obtain(s.mouseDownTimeMs > 0L ? s.mouseDownTimeMs : now,
                now, MotionEvent.ACTION_CANCEL, 1, new MotionEvent.PointerProperties[]{prop},
                new MotionEvent.PointerCoords[]{coord}, 0, 0, 1f, 1f, 0, 0,
                touchSwipe ? InputDevice.SOURCE_TOUCHSCREEN : InputDevice.SOURCE_MOUSE, 0);
        try {
            boolean ok = inputRouter.injectRawEventToDisplay(cancel, s.mouseTargetDisplayId,
                    s.mouseTargetUniqueId, s.mouseTargetWidth, s.mouseTargetHeight);
            inputRouter.logRemoteMouseEdge(s.mouseTargetDisplayId, MotionEvent.ACTION_CANCEL,
                    s.mouseDownTimeMs, ok, false);
        } finally {
            cancel.recycle();
            clearMouseState(s);
        }
    }

    private void injectHeldKey(OpalCastCompositorBridge.HeldKeyTarget held, int action, int metaState, int repeatCount) {
        if (held.windowId > 0 && compositor != null) {
            WindowSession original = compositor.getWindowSnapshot(held.windowId);
            if (!held.matchesWindow(original)) return;
        }
        inputRouter.injectHeldKeyToDisplay(held.displayId, held.uniqueId, held.width, held.height,
                action, held.keyCode, metaState, repeatCount);
    }

    void shutdown() {
        probeScheduler.shutdownNow();
    }

    boolean onBridgeImeShowRequested(int imeDisplayId, String pkg, int rawInputType) {
        int hostType = ImmsDumpInspector.sanitizeHostInputType(rawInputType);
        return routeBridgeImeEvent(imeDisplayId, pkg, true, hostType);
    }

    boolean onBridgeImeHideRequested(int imeDisplayId, String pkg) {
        return routeBridgeImeEvent(imeDisplayId, pkg, false, 0);
    }

    private boolean routeBridgeImeEvent(int imeDisplayId, String pkg, boolean show, int hostType) {
        String cleanPkg = (pkg != null) ? pkg.trim() : "";
        if (imeDisplayId > 0) {
            for (OpalCastCompositorBridge.ActiveRemoteSession s : sessions.values()) {
                if (s != null && !s.closed && s.standalone && s.displayId == imeDisplayId) {
                    server.sendImeRequest(s.sessionId, show, hostType);
                    return true;
                }
            }
        } else if (!cleanPkg.isEmpty()) {
            // Android IMMS can transiently report imeDisplayId=0 during onShowInputRequested;
            // fall back to matching active standalone or focused/live desktop window package.
            for (OpalCastCompositorBridge.ActiveRemoteSession s : sessions.values()) {
                if (s != null && !s.closed && s.standalone && cleanPkg.equals(s.appPackage)) {
                    server.sendImeRequest(s.sessionId, show, hostType);
                    return true;
                }
            }
        }
        int deskSid = desktopSessionIdSupplier.getAsInt();
        OpalCastCompositorBridge.ActiveRemoteSession desk = (deskSid > 0) ? sessions.get(deskSid) : null;
        if (desk != null && !desk.closed) {
            if (desk.isMirror()) {
                // Mirror mode shares Display 0: route to remote IME only when Display 0 is blacked out
                // (or hiding an already-routed remote IME request).
                boolean hostBlackedOut = services != null && services.isHostScreenOff();
                if (imeDisplayId <= 0 && (hostBlackedOut || !show)) {
                    server.sendImeRequest(deskSid, show, hostType);
                    return true;
                }
                return false;
            }
            WindowSession focused = compositor.getFocusedLiveWindow();
            boolean matchDisplay = imeDisplayId > 0
                    && ((focused != null && focused.displayId == imeDisplayId) || desk.displayId == imeDisplayId);
            boolean matchPkg = imeDisplayId <= 0 && !cleanPkg.isEmpty()
                    && ((focused != null && cleanPkg.equals(focused.pkg))
                            || isOpenLiveCompositorPackage(cleanPkg)
                            || "io.github.lengsukq.opaldesk".equals(cleanPkg));
            if (matchDisplay || matchPkg) {
                server.sendImeRequest(deskSid, show, hostType);
                return true;
            }
        }
        return false;
    }

    private boolean isOpenLiveCompositorPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || compositor == null) return false;
        for (CompositorEngine.WindowAppTarget target : compositor.getOpenWindowAppTargets()) {
            if (target != null && pkg.equals(target.pkg)) {
                return true;
            }
        }
        return false;
    }

    private void scheduleStandaloneImeProbe(OpalCastCompositorBridge.ActiveRemoteSession s, long tapDownMs) {
        if (s == null || !s.standalone || s.closed || s.displayId <= 0 || bridgeImeActiveSupplier.getAsBoolean()) return;
        final long gen = s.imeProbeGen.incrementAndGet();
        final int targetDisplayId = s.displayId;
        for (long delayMs : STANDALONE_IME_PROBE_DELAYS_MS) {
            try {
                probeScheduler.schedule(
                        () -> runStandaloneImeProbeOnce(s, gen, targetDisplayId, tapDownMs),
                        delayMs,
                        TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
                return;
            }
        }
    }

    private void runStandaloneImeProbeOnce(
            OpalCastCompositorBridge.ActiveRemoteSession s, long gen, int targetDisplayId, long tapDownMs) {
        if (s.closed || s.imeProbeGen.get() != gen || s.displayId != targetDisplayId
                || bridgeImeActiveSupplier.getAsBoolean()) {
            return;
        }
        ImmsDumpInspector.Snapshot snap = AndroidServices.inspectInputMethodService(targetDisplayId);
        if (snap == null || s.closed || s.imeProbeGen.get() != gen) return;
        long nowMs = SystemClock.uptimeMillis();
        if (ImmsDumpInspector.shouldTriggerRemoteCastIme(
                snap, targetDisplayId, s.lastImeShowSeq.get(), tapDownMs, nowMs)) {
            s.lastImeShowSeq.set(snap.latestShowSeq);
            s.imeProbeGen.compareAndSet(gen, gen + 1L);
            int rawType = snap.effectiveInputType(targetDisplayId);
            int hostType = ImmsDumpInspector.sanitizeHostInputType(rawType);
            System.out.println("OPALDESK_STANDALONE_IME_FORWARD sid=" + s.sessionId
                    + " display=" + targetDisplayId
                    + " seq=" + snap.latestShowSeq
                    + " hostType=0x" + Integer.toHexString(hostType));
            server.sendImeRequest(s.sessionId, true, hostType);
        }
    }

    boolean injectHostTrackpadEvent(
            int action, float x, float y, float hScroll, float vScroll, int buttonState) {
        return injectHostTrackpadEvent(action, x, y, hScroll, vScroll, buttonState, -1, 0L);
    }

    boolean injectHostTrackpadEvent(
            int action, float x, float y, float hScroll, float vScroll, int buttonState, int expectedDisplayId, long airToken) {
        int sid = desktopSessionIdSupplier.getAsInt();
        OpalCastCompositorBridge.ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        if (s == null) return false;
        synchronized (s.inputStateLock) {
            if (airToken != 0L || expectedDisplayId > 0) {
                var geometry = s.readInputGeometry();
                if (airToken <= 0L || expectedDisplayId <= 0 || s.closed || s.isMirror()
                        || s.displayId != expectedDisplayId || geometry == null
                        || !s.isInputGeometryCurrent(geometry)
                        || geometry.displayId != expectedDisplayId
                        || desktopSessionIdSupplier.getAsInt() != sid) return false;
            }
            return injectHostTrackpadLocked(s, action, x, y, hScroll, vScroll, buttonState, airToken);
        }
    }

    private boolean injectHostTrackpadLocked(OpalCastCompositorBridge.ActiveRemoteSession s,
            int action, float x, float y, float hScroll, float vScroll, int buttonState, long airToken) {
        var geometry = s.readInputGeometry();
        if (geometry == null || !Float.isFinite(x) || !Float.isFinite(y)) return false;
        int masked = action & MotionEvent.ACTION_MASK;
        final int owner = airToken != 0L ? 3 : 2;
        boolean requestedSwipe = buttonState == BridgeProtocol.TRACKPAD_TOUCH_SWIPE;
        if (requestedSwipe && (owner != 3 || (masked != MotionEvent.ACTION_DOWN && masked != MotionEvent.ACTION_MOVE
                && masked != MotionEvent.ACTION_UP && masked != MotionEvent.ACTION_CANCEL))) return false;
        if (s.mouseOwner != 0 && s.mouseOwner != owner) return false;
        if (owner == 3 && s.mouseOwner == 3 && s.airMouseOwnerToken != airToken) return false;
        if (owner == 3 && s.mouseOwner == 3 && requestedSwipe != (s.mouseButtons == BridgeProtocol.TRACKPAD_TOUCH_SWIPE)) return false;
        if ((masked == MotionEvent.ACTION_MOVE || masked == MotionEvent.ACTION_UP
                || masked == MotionEvent.ACTION_CANCEL) && s.mouseOwner != owner) return false;
        if (s.mouseOwner == owner && (masked == MotionEvent.ACTION_CANCEL
                || !PointerState.matchesMouseTarget(s, geometry))) {
            if (s.mouseTargetDisplayId == geometry.displayId
                    && java.util.Objects.equals(s.mouseTargetUniqueId, geometry.uniqueId)) cancelProtocolMouseLocked(s);
            else clearMouseState(s);
            return masked == MotionEvent.ACTION_CANCEL;
        }
        float cx = geometry.mapX(x);
        float cy = geometry.mapY(y);
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) {
            if (s.mouseOwner != 0) return false;
            if (requestedSwipe && !s.activeTouchPointers.isEmpty()) return false;
            s.mouseOwner = owner;
            s.airMouseOwnerToken = airToken;
            s.mouseButtons = buttonState != 0 ? buttonState : MotionEvent.BUTTON_PRIMARY;
            s.mouseDownTimeMs = now;
            s.mouseTargetDisplayId = geometry.displayId;
            s.mouseTargetUniqueId = geometry.uniqueId;
            s.mouseTargetWidth = geometry.targetWidth;
            s.mouseTargetHeight = geometry.targetHeight;
        }
        if (s.mouseOwner == owner) {
            s.lastMouseX = cx;
            s.lastMouseY = cy;
        }
        boolean isScroll = (masked == MotionEvent.ACTION_SCROLL);
        boolean isHover = (masked == MotionEvent.ACTION_HOVER_MOVE || masked == MotionEvent.ACTION_HOVER_EXIT);
        boolean touchSwipe = owner == 3 && s.mouseButtons == BridgeProtocol.TRACKPAD_TOUCH_SWIPE;

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[]{new MotionEvent.PointerProperties()};
        props[0].id = 0;
        props[0].toolType = touchSwipe ? MotionEvent.TOOL_TYPE_FINGER : MotionEvent.TOOL_TYPE_MOUSE;

        if (isScroll && !inputRouter.isUsingUhid()) {
            MotionEvent.PointerCoords hoverCoord = new MotionEvent.PointerCoords();
            hoverCoord.x = cx;
            hoverCoord.y = cy;
            hoverCoord.pressure = 0f;
            hoverCoord.size = 0f;
            MotionEvent hoverPrime = MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_HOVER_MOVE,
                    1, props, new MotionEvent.PointerCoords[]{hoverCoord},
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            try {
                inputRouter.injectRawEventToDisplay(hoverPrime, geometry.displayId, geometry.uniqueId, geometry.targetWidth, geometry.targetHeight);
            } finally {
                hoverPrime.recycle();
            }
        }

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[]{new MotionEvent.PointerCoords()};
        coords[0].x = cx;
        coords[0].y = cy;
        coords[0].pressure = (isHover || isScroll || masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) ? 0f : 1f;
        coords[0].size = 0f;
        if (isScroll) {
            coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
            coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
        }

        long downTime = (isHover || isScroll || s.mouseDownTimeMs <= 0L) ? now : s.mouseDownTimeMs;
        int effButtons = (touchSwipe || isHover || isScroll || masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) ? 0 : s.mouseButtons;
        MotionEvent ev = MotionEvent.obtain(
                downTime, now, action, 1, props, coords,
                0, effButtons, 1f, 1f, 0, 0, touchSwipe ? InputDevice.SOURCE_TOUCHSCREEN : InputDevice.SOURCE_MOUSE, 0);
        try {
            int nativeButton = touchSwipe ? 0 : MouseRoutingPolicy.nativeContactButton(s.mouseButtons);
            boolean nativeEdgeAccepted = false;
            if (nativeButton != 0 && !inputRouter.isUsingUhid()) {
                if (masked == MotionEvent.ACTION_DOWN) {
                    inputRouter.injectNativeMouseSupplement(ev, geometry.displayId, geometry.uniqueId, geometry.targetWidth,
                            geometry.targetHeight, MotionEvent.ACTION_HOVER_MOVE, 0, 0);
                } else if (masked == MotionEvent.ACTION_UP) {
                    nativeEdgeAccepted = inputRouter.injectNativeMouseSupplement(ev, geometry.displayId, geometry.uniqueId, geometry.targetWidth,
                            geometry.targetHeight, MotionEvent.ACTION_BUTTON_RELEASE, nativeButton, 0);
                }
            }
            boolean accepted = inputRouter.injectRawEventToDisplay(ev, geometry.displayId, geometry.uniqueId, geometry.targetWidth, geometry.targetHeight);
            if (accepted && nativeButton != 0 && !inputRouter.isUsingUhid()) {
                if (masked == MotionEvent.ACTION_DOWN) {
                    nativeEdgeAccepted = inputRouter.injectNativeMouseSupplement(ev, geometry.displayId, geometry.uniqueId, geometry.targetWidth,
                            geometry.targetHeight, MotionEvent.ACTION_BUTTON_PRESS, nativeButton, effButtons);
                } else if (masked == MotionEvent.ACTION_UP) {
                    inputRouter.injectNativeMouseSupplement(ev, geometry.displayId, geometry.uniqueId, geometry.targetWidth,
                            geometry.targetHeight, MotionEvent.ACTION_HOVER_MOVE, 0, 0);
                }
            }
            if (!touchSwipe && (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_UP)) {
                inputRouter.logRemoteMouseEdge(geometry.displayId, masked, downTime, accepted, nativeEdgeAccepted);
            }
            if (!accepted && masked == MotionEvent.ACTION_DOWN) clearMouseState(s);
            if (!accepted && masked == MotionEvent.ACTION_UP) cancelProtocolMouseLocked(s);
            return accepted;
        } finally {
            ev.recycle();
            if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) clearMouseState(s);
        }
    }

    private static void clearMouseState(OpalCastCompositorBridge.ActiveRemoteSession s) {
        s.mouseOwner = 0;
        s.directMouseHit = null;
        s.directMouseCancelled = false;
        s.airMouseOwnerToken = 0L;
        s.mouseButtons = 0;
        s.mouseDownTimeMs = 0L;
        s.mouseTargetDisplayId = -1;
    }

    void handleMouseEvent(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.MouseEventMsg msg) {
        if (s == null || s.closed || s.companion || msg == null) return;
        synchronized (s.inputStateLock) {
            handleMouseEventLocked(s, msg);
        }
    }

    private void handleMouseEventLocked(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.MouseEventMsg msg) {
        io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot geometry = s.readInputGeometry();
        if (geometry == null) return;
        if (s.mouseOwner == 2 || s.mouseOwner == 3 || !Float.isFinite(msg.x) || !Float.isFinite(msg.y)) return;
        if (s.mouseOwner == 1 && !PointerState.matchesMouseTarget(s, geometry)) {
            // A resize/session handoff invalidates the coordinate space. Cancel only
            // the original identity (never inject into a reused display ID).
            if (s.directMouseHit != null || (s.mouseTargetDisplayId == geometry.displayId
                    && java.util.Objects.equals(s.mouseTargetUniqueId, geometry.uniqueId))) {
                cancelProtocolMouseLocked(s);
            } else {
                clearMouseState(s);
            }
            if (msg.action != OpalCastProtocol.MOUSE_BUTTON_DOWN) return;
        }
        int targetDisplayId = geometry.displayId;

        if (inputBindingEngine != null
                && (msg.action == OpalCastProtocol.MOUSE_BUTTON_DOWN
                || msg.action == OpalCastProtocol.MOUSE_BUTTON_UP)) {
            boolean isDown = (msg.action == OpalCastProtocol.MOUSE_BUTTON_DOWN);
            int buttonMask = msg.actionButton;
            if (Integer.bitCount(buttonMask) != 1) return;
            InputBindingEngine.MatchResult match =
                    inputBindingEngine.onMouseButtonEvent(s.bindingHeldState, isDown, buttonMask, s.lastKeyMetaState);
            if (match.consumed) {
                if (s.directMouseHit != null) {
                    inputRouter.cancelDirectRemotePrimary(s.directMouseHit, s.mouseDownTimeMs);
                    clearMouseState(s);
                }
                if (match.actionId != null) {
                    executeInputBindingAction(match.actionId, s);
                }
                return;
            }
        }

        int targetW = geometry.targetWidth;
        int targetH = geometry.targetHeight;
        String targetUid = geometry.uniqueId;
        float x = geometry.mapX(msg.x);
        float y = geometry.mapY(msg.y);
        if (!s.isInputGeometryCurrent(geometry)) return;
        long now = SystemClock.uptimeMillis();

        final boolean buttonDown = msg.action == OpalCastProtocol.MOUSE_BUTTON_DOWN;
        final boolean buttonUp = msg.action == OpalCastProtocol.MOUSE_BUTTON_UP;
        final ButtonEdge edge = buttonDown || buttonUp
                ? ButtonEdge.of(s.mouseButtons, msg.buttons, msg.actionButton, buttonDown) : null;
        if ((buttonDown || buttonUp) && (edge == null || (buttonUp && s.mouseOwner != 1))) return;
        final int buttons = edge != null ? edge.next : s.mouseButtons;
        final int androidAction;
        if (edge != null) {
            androidAction = edge.motionAction;
            if (androidAction == MotionEvent.ACTION_DOWN && (s.standalone || s.isMirror())
                    && !localHostTextFieldFocusedSupplier.getAsBoolean() && services != null) {
                services.focusDisplayIfNeeded(targetDisplayId);
            }
        } else if (msg.action == OpalCastProtocol.MOUSE_SCROLL) {
            androidAction = MotionEvent.ACTION_SCROLL;
        } else if (msg.action == OpalCastProtocol.MOUSE_HOVER_EXIT) {
            androidAction = MotionEvent.ACTION_HOVER_EXIT;
        } else {
            androidAction = buttons != 0 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE;
        }

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[]{new MotionEvent.PointerProperties()};
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[]{new MotionEvent.PointerCoords()};
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = (buttons != 0) ? 1.0f : 0.0f;
        coords[0].size = 0.0f;
        if (androidAction == MotionEvent.ACTION_SCROLL) {
            coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, msg.hScroll);
            coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, msg.vScroll);
        }

        long downTime = androidAction == MotionEvent.ACTION_DOWN || s.mouseDownTimeMs <= 0L ? now : s.mouseDownTimeMs;
        boolean nativeEdgeAccepted = false;
        // UHID has a touchscreen and Back-key fallback, not a native multi-button mouse.
        // Preserve its initial primary contact through chords, without synthesizing another tap or Back.
        int routedButtons = PointerState.routedMouseButtons(androidAction, buttons, inputRouter.isUsingUhid());
        MotionEvent ev = MotionEvent.obtain(downTime, now, androidAction, 1, props, coords,
                s.lastKeyMetaState, routedButtons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        boolean accepted;
        try {
            if (s.directMouseHit != null) {
                if (!s.directMouseCancelled && !Boolean.TRUE.equals(inputRouter.dispatchDirectRemoteMouse(
                        s.directMouseHit, ev, s.mouseButtons, true))) {
                    inputRouter.cancelDirectRemotePrimary(s.directMouseHit, s.mouseDownTimeMs);
                    s.directMouseCancelled = true;
                }
                s.mouseButtons = buttons;
                if (buttons == 0) clearMouseState(s);
                return;
            }
            if (!s.standalone && !s.isMirror() && s.mouseOwner == 0 && s.activeTouchPointers.isEmpty()
                    && androidAction == MotionEvent.ACTION_DOWN && Integer.bitCount(buttons) == 1
                    && (buttons & (MotionEvent.BUTTON_PRIMARY | MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_TERTIARY)) != 0
                    && !localHostTextFieldFocusedSupplier.getAsBoolean()) {
                var hit = inputRouter.resolveDirectRemotePrimary(targetDisplayId, targetW, targetH, x, y);
                if (hit != null) {
                    Boolean result = inputRouter.dispatchDirectRemoteMouse(hit, ev, 0, true);
                    if (result != null) {
                        s.directMouseHit = hit;
                        s.mouseOwner = 1; s.mouseDownTimeMs = downTime; s.mouseButtons = buttons;
                        s.mouseTargetDisplayId = targetDisplayId; s.mouseTargetUniqueId = targetUid;
                        s.mouseTargetWidth = targetW; s.mouseTargetHeight = targetH;
                        s.directMouseCancelled = !result;
                        if (s.directMouseCancelled) inputRouter.cancelDirectRemotePrimary(hit, downTime);
                        return;
                    }
                }
            }
            if (edge != null && !inputRouter.isUsingUhid()) {
                if (edge.motionAction == MotionEvent.ACTION_DOWN) {
                    inputRouter.injectNativeMouseSupplement(ev, targetDisplayId, targetUid, targetW, targetH,
                            MotionEvent.ACTION_HOVER_MOVE, 0, 0);
                } else {
                    // Chord edges precede their MOVE; the final RELEASE precedes UP.
                    nativeEdgeAccepted = inputRouter.injectNativeMouseSupplement(ev, targetDisplayId, targetUid,
                            targetW, targetH, buttonDown ? MotionEvent.ACTION_BUTTON_PRESS
                                    : MotionEvent.ACTION_BUTTON_RELEASE, edge.changed, buttons);
                }
            }
            accepted = inputRouter.injectRawEventToDisplay(ev, targetDisplayId, targetUid, targetW, targetH);
            if (accepted && edge != null && !inputRouter.isUsingUhid()) {
                if (edge.motionAction == MotionEvent.ACTION_DOWN) {
                    nativeEdgeAccepted = inputRouter.injectNativeMouseSupplement(ev, targetDisplayId, targetUid,
                            targetW, targetH, MotionEvent.ACTION_BUTTON_PRESS, edge.changed, buttons);
                } else if (edge.motionAction == MotionEvent.ACTION_UP) {
                    inputRouter.injectNativeMouseSupplement(ev, targetDisplayId, targetUid, targetW, targetH,
                            MotionEvent.ACTION_HOVER_MOVE, 0, 0);
                }
            }
            if (edge != null) inputRouter.logRemoteMouseEdge(targetDisplayId, androidAction, downTime,
                    accepted, nativeEdgeAccepted);
        } finally {
            ev.recycle();
        }
        if (androidAction == MotionEvent.ACTION_UP) {
            if (!accepted) cancelProtocolMouseLocked(s);
            else clearMouseState(s);
            if (accepted && s.standalone) scheduleStandaloneImeProbe(s, downTime);
        } else if (accepted || nativeEdgeAccepted) {
            if (androidAction == MotionEvent.ACTION_DOWN) {
                s.mouseOwner = 1;
                s.mouseDownTimeMs = now;
                s.mouseTargetDisplayId = targetDisplayId;
                s.mouseTargetUniqueId = targetUid;
                s.mouseTargetWidth = targetW;
                s.mouseTargetHeight = targetH;
            }
            if (s.mouseOwner == 1) {
                s.mouseButtons = buttons;
                s.lastMouseX = x;
                s.lastMouseY = y;
            }
        }
    }

    void handleTouchEvent(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.TouchEventMsg msg) {
        if (s == null || s.closed || s.companion || msg == null) return;
        synchronized (s.inputStateLock) {
            handleTouchEventLocked(s, msg);
        }
    }

    private void handleTouchEventLocked(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.TouchEventMsg msg) {
        if (s.directMouseHit != null && msg.action == OpalCastProtocol.TOUCH_DOWN) {
            inputRouter.cancelDirectRemotePrimary(s.directMouseHit, s.mouseDownTimeMs);
            s.directMouseCancelled = true;
        }
        // A token-owned phone swipe is a real touchscreen gesture, not a second mouse.
        if (s.mouseOwner == 3 && s.mouseButtons == BridgeProtocol.TRACKPAD_TOUCH_SWIPE) return;
        io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot geometry = s.readInputGeometry();
        if (geometry == null) return;
        // Never pass a continuation from a rejected pointer transition to the backend.
        // A fresh DOWN can start immediately after we have canceled the old contact set.
        if (s.touchCancelPending || msg.action == OpalCastProtocol.TOUCH_CANCEL) {
            if (!PointerState.resumeAfterCancellation(s, msg.action, geometry, () -> sendOwnedTouchCancel(s))) return;
        }
        if (!PointerState.matchesTouchContacts(s, msg)) return;
        int targetDisplayId = geometry.displayId;
        int targetW = geometry.targetWidth;
        int targetH = geometry.targetHeight;
        String targetUid = geometry.uniqueId;
        int count = msg.pointers.length;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        boolean isTouchEnd = (msg.action == OpalCastProtocol.TOUCH_UP || msg.action == OpalCastProtocol.TOUCH_CANCEL);
        for (int i = 0; i < count; i++) {
            if (!Float.isFinite(msg.pointers[i].x) || !Float.isFinite(msg.pointers[i].y)) return;
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = msg.pointers[i].pointerId;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = geometry.mapX(msg.pointers[i].x);
            coords[i].y = geometry.mapY(msg.pointers[i].y);
            coords[i].pressure = isTouchEnd ? 0f : (msg.pointers[i].pressure > 0f ? msg.pointers[i].pressure : 1f);
            coords[i].size = isTouchEnd ? 0f : 0.04f;
        }
        long now = SystemClock.uptimeMillis();
        int action = msg.action;
        if (action == OpalCastProtocol.TOUCH_POINTER_DOWN) {
            action = MotionEvent.ACTION_POINTER_DOWN | (msg.actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        } else if (action == OpalCastProtocol.TOUCH_POINTER_UP) {
            action = MotionEvent.ACTION_POINTER_UP | (msg.actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }
        if (!s.isInputGeometryCurrent(geometry)) return;
        final long touchDownTs = msg.action == OpalCastProtocol.TOUCH_DOWN || s.touchDownTimeMs <= 0L ? now : s.touchDownTimeMs;
        if (msg.action == OpalCastProtocol.TOUCH_DOWN
                && (s.standalone || s.isMirror())
                && !localHostTextFieldFocusedSupplier.getAsBoolean()
                && services != null) {
            services.focusDisplay(targetDisplayId);
        }
        MotionEvent ev = MotionEvent.obtain(
                touchDownTs,
                now, action, count, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        boolean accepted;
        try {
            Boolean direct = s.directTouch.route(inputRouter, ev, targetDisplayId, targetW, targetH,
                    !s.standalone && !s.isMirror() && s.mouseOwner == 0 && !localHostTextFieldFocusedSupplier.getAsBoolean());
            accepted = direct != null ? direct : inputRouter.injectRawEventToDisplay(ev, targetDisplayId, targetUid, targetW, targetH);
        } finally {
            ev.recycle();
        }
        if (PointerState.updateTouchOwnership(s, msg.action, geometry, now, accepted)) {
            for (int i = 0; i < count; i++) {
                PointerState.recordPoint(s, msg, i, coords[i].x, coords[i].y);
            }
        }
        if (s.touchCancelPending) PointerState.cancelOwnedTouch(s, () -> sendOwnedTouchCancel(s), false);
        if (accepted && s.standalone && msg.action == OpalCastProtocol.TOUCH_UP) {
            scheduleStandaloneImeProbe(s, touchDownTs);
        }
    }

    // Only button edges allocate this plan. Movement stays on the existing session hot path.
    static final class ButtonEdge {
        final int changed, next, motionAction;
        private ButtonEdge(int changed, int next, int motionAction) {
            this.changed = changed;
            this.next = next;
            this.motionAction = motionAction;
        }
        boolean isChord() { return motionAction == MotionEvent.ACTION_MOVE; }
        static ButtonEdge of(int held, int reported, int actionButton, boolean down) {
            int changed = actionButton;
            // Reports describe one edge. Never adopt unrelated or intercepted buttons from the wire mask.
            if (Integer.bitCount(changed) != 1) return null;
            int next = down ? held | changed : held & ~changed;
            if (next == held) return null;
            return new ButtonEdge(changed, next, held == 0 ? MotionEvent.ACTION_DOWN :
                    next == 0 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE);
        }
    }

    // Isolate bookkeeping from platform event construction so these transitions run on a plain JVM.
    static final class PointerState {
        static boolean matchesMouseTarget(OpalCastCompositorBridge.ActiveRemoteSession s,
                io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot geometry) {
            return geometry != null && s.mouseTargetDisplayId == geometry.displayId
                    && java.util.Objects.equals(s.mouseTargetUniqueId, geometry.uniqueId)
                    && s.mouseTargetWidth == geometry.targetWidth && s.mouseTargetHeight == geometry.targetHeight;
        }
        static int routedMouseButtons(int action, int buttons, boolean uhid) {
            return uhid && action == MotionEvent.ACTION_MOVE && (buttons & MotionEvent.BUTTON_PRIMARY) != 0
                    ? MotionEvent.BUTTON_PRIMARY : buttons;
        }

        // All topology checks run under the existing session lock. Compare IDs rather
        // than array order: clients can send the same fingers in a different order.
        static boolean matchesTouchContacts(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.TouchEventMsg msg) {
            int n = msg.pointers.length, active = s.activeTouchPointers.size();
            if (n < 1 || n > 10 || s.touchCancelPending) return false;
            int added = -1;
            switch (msg.action) {
                case OpalCastProtocol.TOUCH_DOWN: return n == 1 && active == 0;
                case OpalCastProtocol.TOUCH_UP: if (n != 1 || active != 1) return false; break;
                case OpalCastProtocol.TOUCH_MOVE: if (active != n) return false; break;
                case OpalCastProtocol.TOUCH_POINTER_DOWN:
                    if (active == 0 || n != active + 1 || msg.actionIndex < 0 || msg.actionIndex >= n) return false;
                    added = msg.actionIndex; break;
                case OpalCastProtocol.TOUCH_POINTER_UP:
                    if (n < 2 || n != active || msg.actionIndex < 0 || msg.actionIndex >= n) return false;
                    break;
                default: return false;
            }
            long seen = 0;
            for (int i = 0; i < n; i++) {
                int id = msg.pointers[i].pointerId;
                if ((i != added) != s.activeTouchPointers.containsKey(id)) return false;
                long bit = 1L << id;
                if ((seen & bit) != 0) {
                    // Non-dense wire IDs may hash to the same bit; compare them exactly.
                    for (int j = 0; j < i; j++) if (msg.pointers[j].pointerId == id) return false;
                }
                seen |= bit;
            }
            return true;
        }

        static boolean recoveryBoundary(int action) {
            return action == OpalCastProtocol.TOUCH_DOWN || action == OpalCastProtocol.TOUCH_UP
                    || action == OpalCastProtocol.TOUCH_CANCEL;
        }

        static boolean resumeAfterCancellation(OpalCastCompositorBridge.ActiveRemoteSession s, int action,
                io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot geometry, BooleanSupplier send) {
            if (!recoveryBoundary(action) || geometry.displayId != s.touchTargetDisplayId
                    || !java.util.Objects.equals(geometry.uniqueId, s.touchTargetUniqueId)) return false;
            return cancelOwnedTouch(s, send, false) && action == OpalCastProtocol.TOUCH_DOWN;
        }

        static void recordPoint(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.TouchEventMsg msg,
                int i, float x, float y) {
            if (msg.action != OpalCastProtocol.TOUCH_POINTER_UP || i != msg.actionIndex) {
                s.activeTouchPointers.put(msg.pointers[i].pointerId, new float[]{x, y});
            }
        }

        static boolean cancelOwnedTouch(OpalCastCompositorBridge.ActiveRemoteSession s, BooleanSupplier send, boolean teardown) {
            boolean accepted = s.activeTouchPointers.isEmpty();
            try {
                if (!accepted) accepted = send.getAsBoolean();
                return accepted;
            } catch (RuntimeException unavailable) {
                return false;
            } finally {
                if (accepted || teardown) {
                    s.activeTouchPointers.clear();
                    s.touchDownTimeMs = 0L;
                    s.touchTargetDisplayId = -1;
                    s.touchCancelPending = false;
                } else {
                    s.touchCancelPending = true;
                }
            }
        }

        // Called under the existing per-session lock, only after the selected backend returns.
        // Preserve the complete last accepted snapshot on rejection, including coordinates
        // for any contact the peer already removed from its next packet.
        static boolean updateTouchOwnership(OpalCastCompositorBridge.ActiveRemoteSession s, int action,
                io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot geometry, long now, boolean accepted) {
            if (!accepted) {
                if (action != OpalCastProtocol.TOUCH_MOVE && !s.activeTouchPointers.isEmpty()) s.touchCancelPending = true;
                return false;
            }
            s.activeTouchPointers.clear();
            if (action == OpalCastProtocol.TOUCH_UP || action == OpalCastProtocol.TOUCH_CANCEL) {
                s.touchTargetDisplayId = -1;
                s.touchDownTimeMs = 0L;
                return false;
            }
            if (action == OpalCastProtocol.TOUCH_DOWN) s.touchDownTimeMs = now;
            s.touchTargetDisplayId = geometry.displayId;
            s.touchTargetUniqueId = geometry.uniqueId;
            s.touchTargetWidth = geometry.targetWidth;
            s.touchTargetHeight = geometry.targetHeight;
            return true;
        }
    }

    void handleKeyEvent(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.KeyEventMsg msg) {
        if (s == null || s.closed || s.companion || msg == null) return;
        synchronized (s.inputStateLock) {
            handleKeyEventLocked(s, msg);
        }
    }

    private void handleKeyEventLocked(OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.KeyEventMsg msg) {
        io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot geometry = s.readInputGeometry();
        if (geometry == null) return;
        int targetDisplayId = geometry.displayId;
        s.lastKeyMetaState = msg.metaState;
        int action = (msg.action == OpalCastProtocol.KEY_DOWN) ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;

        OpalCastCompositorBridge.HeldKeyTarget held = s.getHeldKeyTarget(msg.androidKeyCode);
        if (held == null && inputBindingEngine != null) {
            InputBindingEngine.MatchResult match =
                    inputBindingEngine.onKeyEvent(s.bindingHeldState, action, msg.androidKeyCode, msg.metaState, msg.repeatCount);
            if (match.consumed) {
                if (match.actionId != null) {
                    executeInputBindingAction(match.actionId, s);
                }
                return;
            }
        }

        // A held key must repeat/release on its original target even if focus
        // moved to another app or the desktop after DOWN.
        if (held != null) {
            if (action == KeyEvent.ACTION_UP) s.forgetHeldKeyTarget(msg.androidKeyCode);
            injectHeldKey(held, action, msg.metaState, msg.repeatCount);
            return;
        }
        if (action == KeyEvent.ACTION_UP || msg.repeatCount > 0) return;

        if (!s.standalone && !s.isMirror() && !localHostTextFieldFocusedSupplier.getAsBoolean()
                && !isWorkstationShortcut(msg.androidKeyCode, msg.metaState)) {
            WindowSession focused = compositor.getFocusedLiveWindow();
            if (focused != null) {
                OpalCastCompositorBridge.HeldKeyTarget target = new OpalCastCompositorBridge.HeldKeyTarget(
                        msg.androidKeyCode, focused.windowId, focused.displayId, focused.vdUniqueId,
                        focused.contentWidth, focused.contentHeight, focused.taskId);
                boolean accepted = inputRouter.injectWindowKey(
                        focused, action, msg.androidKeyCode, msg.metaState,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, msg.repeatCount);
                if (accepted) s.rememberHeldKeyTarget(target);
                return;
            }
        }
        if (!s.isInputGeometryCurrent(geometry)) return;
        int targetW = geometry.targetWidth;
        int targetH = geometry.targetHeight;
        String targetUid = geometry.uniqueId;
        inputRouter.invalidateRemoteInputForDisplay(targetDisplayId);
        boolean accepted = inputRouter.injectRawKeyToDisplay(
                targetDisplayId, targetUid, targetW, targetH,
                action, msg.androidKeyCode, msg.metaState, msg.repeatCount, false);
        if (accepted) {
            s.rememberHeldKeyTarget(new OpalCastCompositorBridge.HeldKeyTarget(
                    msg.androidKeyCode, -1, targetDisplayId, targetUid, targetW, targetH, -1));
        }
    }

    /**
     * Synthesizes release events for every held key, mouse button, and active touch pointer owned
     * by {@code s} so disconnects and DeX↔Mirror transitions never leave stuck input state on any
     * target display (including {@code OpalWin-*} windows).
     */
    void releaseSessionHeldInput(OpalCastCompositorBridge.ActiveRemoteSession s, boolean clearGlobalBindings) {
        if (s == null || s.companion) return;
        synchronized (s.inputStateLock) {
            releaseSessionHeldInputLocked(s, clearGlobalBindings);
        }
    }

    private void releaseSessionHeldInputLocked(OpalCastCompositorBridge.ActiveRemoteSession s, boolean clearGlobalBindings) {
        List<OpalCastCompositorBridge.HeldKeyTarget> keysToRelease;
        int heldButtons;
        float mouseX, mouseY;
        long mouseDownTs;
        int mouseDispId, mouseW, mouseH;
        String mouseUid;

        synchronized (s.inputStateLock) {
            keysToRelease = new ArrayList<>(s.heldKeys.values());
            s.heldKeys.clear();
            s.lastKeyMetaState = 0;

            heldButtons = s.mouseButtons;
            mouseX = s.lastMouseX;
            mouseY = s.lastMouseY;
            mouseDownTs = s.mouseDownTimeMs;
            mouseDispId = s.mouseTargetDisplayId;
            mouseUid = s.mouseTargetUniqueId;
            mouseW = s.mouseTargetWidth;
            mouseH = s.mouseTargetHeight;
            if (s.directMouseHit != null) {
                inputRouter.cancelDirectRemotePrimary(s.directMouseHit, s.mouseDownTimeMs);
                heldButtons = 0;
            }
            clearMouseState(s);

        }

        for (OpalCastCompositorBridge.HeldKeyTarget held : keysToRelease) {
            try {
                injectHeldKey(held, KeyEvent.ACTION_UP, 0, 0);
            } catch (RuntimeException ignored) {
            }
        }

        long now = SystemClock.uptimeMillis();
        if (heldButtons != 0 && mouseDispId >= 0) {
            boolean touchSwipe = heldButtons == BridgeProtocol.TRACKPAD_TOUCH_SWIPE;
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[]{new MotionEvent.PointerProperties()};
            props[0].id = 0;
            props[0].toolType = touchSwipe ? MotionEvent.TOOL_TYPE_FINGER : MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[]{new MotionEvent.PointerCoords()};
            coords[0].x = mouseX;
            coords[0].y = mouseY;
            coords[0].pressure = 0f;
            coords[0].size = 0f;
            MotionEvent upEv = MotionEvent.obtain(
                    mouseDownTs > 0L ? mouseDownTs : now, now, MotionEvent.ACTION_CANCEL,
                    1, props, coords, 0, 0, 1f, 1f, 0, 0, touchSwipe ? InputDevice.SOURCE_TOUCHSCREEN : InputDevice.SOURCE_MOUSE, 0);
            try {
                inputRouter.injectRawEventToDisplay(upEv, mouseDispId, mouseUid, mouseW, mouseH);
            } catch (RuntimeException ignored) {
            } finally {
                upEv.recycle();
            }
        }

        PointerState.cancelOwnedTouch(s, () -> sendOwnedTouchCancel(s), true);
        s.directTouch.finish(inputRouter);

        if (clearGlobalBindings) {
            inputRouter.releaseAllHeldKeys();
        }
        s.bindingHeldState.clear();
        if (inputBindingEngine != null && clearGlobalBindings) {
            inputBindingEngine.clearActiveHeldState();
        }
    }

    // The enclosing per-session lock pins the contact snapshot until dispatch returns.
    private boolean sendOwnedTouchCancel(OpalCastCompositorBridge.ActiveRemoteSession s) {
        if (s.directTouch.isDirect()) {
            s.directTouch.finish(inputRouter);
            return true;
        }
        int count = s.activeTouchPointers.size();
        if (count < 1 || count > 10 || s.touchTargetDisplayId < 0) return false;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        int i = 0;
        for (Map.Entry<Integer, float[]> entry : s.activeTouchPointers.entrySet()) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = entry.getKey();
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = entry.getValue()[0];
            coords[i].y = entry.getValue()[1];
            i++;
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(s.touchDownTimeMs > 0L ? s.touchDownTimeMs : now, now,
                MotionEvent.ACTION_CANCEL, count, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            return inputRouter.injectRawEventToDisplay(cancel, s.touchTargetDisplayId, s.touchTargetUniqueId,
                    s.touchTargetWidth, s.touchTargetHeight);
        } finally {
            cancel.recycle();
        }
    }

    boolean executeInputBindingAction(
            String actionId, OpalCastCompositorBridge.ActiveRemoteSession sourceSession) {
        if (actionId == null || actionId.trim().isEmpty()) return false;
        String act = actionId.trim().toLowerCase(Locale.ROOT);
        OpalCastCompositorBridge.ActiveRemoteSession s = sourceSession;
        if (s == null) {
            int deskSid = desktopSessionIdSupplier.getAsInt();
            s = (deskSid > 0) ? sessions.get(deskSid) : null;
        }
        switch (act) {
            case InputBindingRule.ACTION_BACK:
                if (s != null && !s.closed && (s.isMirror() || s.standalone)) {
                    injectKeyClick(s.inputTargetDisplayId(), s.inputTargetUniqueId(),
                            s.inputTargetWidth(), s.inputTargetHeight(), KeyEvent.KEYCODE_BACK);
                    return true;
                }
                WindowSession focusedBack = compositor.getFocusedLiveWindow();
                if (focusedBack != null && inputRouter.sendBackToWindow(focusedBack)) {
                    compositor.notifyBackSent(focusedBack.windowId);
                    return true;
                }
                if (s != null && !s.closed && s.inputTargetDisplayId() >= 0) {
                    injectKeyClick(s.inputTargetDisplayId(), s.inputTargetUniqueId(),
                            s.inputTargetWidth(), s.inputTargetHeight(), KeyEvent.KEYCODE_BACK);
                    return true;
                }
                return false;
            case InputBindingRule.ACTION_TOGGLE_MAXIMIZE: {
                WindowSession focused = compositor.getFocusedLiveWindow();
                return focused != null && compositor.performWindowAction(
                        focused.windowId, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
            }
            case InputBindingRule.ACTION_TOGGLE_FULLSCREEN: {
                WindowSession focused = compositor.getFocusedLiveWindow();
                return focused != null && compositor.performWindowAction(
                        focused.windowId, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
            }
            case InputBindingRule.ACTION_SNAP_LEFT:
                return compositor.snapFocusedWindow(true);
            case InputBindingRule.ACTION_SNAP_RIGHT:
                return compositor.snapFocusedWindow(false);
            case InputBindingRule.ACTION_TILE_2_SPLIT:
                return compositor.applyQuickSplitTwo();
            case InputBindingRule.ACTION_CLOSE_WINDOW: {
                WindowSession focused = compositor.getFocusedLiveWindow();
                if (focused == null) return false;
                inputRouter.releaseAllHeldKeys();
                return compositor.performWindowAction(
                        focused.windowId, BridgeProtocol.WIN_ACTION_CLOSE, null);
            }
            case InputBindingRule.ACTION_MINIMIZE_WINDOW: {
                WindowSession focused = compositor.getFocusedLiveWindow();
                if (focused == null) return false;
                inputRouter.releaseAllHeldKeys();
                return compositor.performWindowAction(
                        focused.windowId, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
            }
            case InputBindingRule.ACTION_SWITCH_WINDOW:
                inputRouter.releaseAllHeldKeys();
                return compositor.switchNextWindow();
            case InputBindingRule.ACTION_SPOTLIGHT:
                if (helperInputActionDispatcher.test(InputBindingRule.ACTION_SPOTLIGHT)) {
                    return true;
                }
                if (s != null && !s.closed && s.inputTargetDisplayId() >= 0) {
                    injectKeyClick(s.inputTargetDisplayId(), s.inputTargetUniqueId(),
                            s.inputTargetWidth(), s.inputTargetHeight(), KeyEvent.KEYCODE_SEARCH);
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    static boolean isWorkstationShortcut(int keyCode, int metaState) {
        boolean alt = (metaState & (KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON | KeyEvent.META_ALT_RIGHT_ON)) != 0;
        boolean ctrl = (metaState & (KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON | KeyEvent.META_CTRL_RIGHT_ON)) != 0;
        if (alt && (keyCode == KeyEvent.KEYCODE_TAB || keyCode == KeyEvent.KEYCODE_2
                || keyCode == KeyEvent.KEYCODE_3 || keyCode == KeyEvent.KEYCODE_4
                || keyCode == KeyEvent.KEYCODE_G)) {
            return true;
        }
        return ctrl && keyCode == KeyEvent.KEYCODE_W;
    }

    void handleSystemAction(int sessionId, OpalCastCompositorBridge.ActiveRemoteSession s, OpalCastProtocol.SystemActionMsg msg) {
        if (s == null || msg == null) return;
        if (s.companion) {
            if (msg.action == OpalCastProtocol.SYS_DISCONNECT) {
                server.disconnectSession(sessionId, "client_system_disconnect");
            }
            return;
        }
        switch (msg.action) {
            case OpalCastProtocol.SYS_BACK:
                if (s.isMirror()) {
                    injectKeyClick(Display.DEFAULT_DISPLAY, s.mirrorTargetUniqueId,
                            s.inputTargetWidth(), s.inputTargetHeight(), KeyEvent.KEYCODE_BACK);
                } else if (!s.standalone) {
                    WindowSession focused = compositor.getFocusedLiveWindow();
                    if (focused != null && inputRouter.sendBackToWindow(focused)) {
                        compositor.notifyBackSent(focused.windowId);
                    }
                } else {
                    injectKeyClick(s.displayId, s.vdUniqueId, s.width, s.height, KeyEvent.KEYCODE_BACK);
                    final int checkDisplayId = s.displayId;
                    final String checkPkg = s.appPackage;
                    final int checkUserId = s.appUserId;
                    for (long delayMs : STANDALONE_BACK_EXIT_DELAYS_MS) {
                        try {
                            probeScheduler.schedule(() -> {
                                if (s.closed || s.displayId != checkDisplayId) return;
                                int visibleTid = displayDriver.findTopVisibleTaskIdOnDisplay(
                                        checkDisplayId, checkPkg, checkUserId);
                                if (visibleTid <= 0) {
                                    System.out.println("OPALDESK_STANDALONE_BACK_EXITED sid=" + sessionId
                                            + " pkg=" + checkPkg + " user=" + checkUserId);
                                    server.disconnectSession(sessionId, "app_exited");
                                }
                            }, delayMs, TimeUnit.MILLISECONDS);
                        } catch (RuntimeException ignored) {
                            break;
                        }
                    }
                }
                break;
            case OpalCastProtocol.SYS_HOME:
                if (msg.arg == OpalCastProtocol.SYS_HOME_EXIT_FULLSCREEN_ONLY) {
                    if (!s.closed && !s.isMirror() && !s.standalone
                            && desktopSessionIdSupplier.getAsInt() == sessionId) {
                        compositor.exitFullscreenIfActive();
                    }
                    break;
                }
                if (s.isMirror()) {
                    injectKeyClick(Display.DEFAULT_DISPLAY, s.mirrorTargetUniqueId,
                            s.inputTargetWidth(), s.inputTargetHeight(), KeyEvent.KEYCODE_HOME);
                } else if (!s.standalone) {
                    if (!compositor.exitFullscreenIfActive()) {
                        compositor.minimizeAllWindows();
                    }
                }
                break;
            case OpalCastProtocol.SYS_RECENTS:
                if (s.isMirror()) {
                    injectKeyClick(Display.DEFAULT_DISPLAY, s.mirrorTargetUniqueId,
                            s.inputTargetWidth(), s.inputTargetHeight(), KeyEvent.KEYCODE_APP_SWITCH);
                }
                break;
            case OpalCastProtocol.SYS_TOGGLE_DISPLAY_MODE:
                if (!s.standalone) {
                    s.mediaQueue.submit(worker, () -> switchDesktopDisplayMode.accept(s,
                            DisplayGeometryUtil.resolveTargetDisplayMode(s.displayMode, msg.arg)));
                }
                break;
            case OpalCastProtocol.SYS_TOGGLE_BLACKOUT:
                if (!s.standalone) {
                    boolean powerOn = (msg.arg == 0);
                    services.setPrimaryPhysicalDisplayPower(powerOn);
                    pushDeviceState.accept(s);
                    notifyRemoteStateChanged.run();
                }
                break;
            case OpalCastProtocol.SYS_SET_AUDIO_ENABLED:
                s.audioRequested = (msg.arg != 0);
                System.out.println("OPALDESK_REMOTE_AUDIO_REQUEST sid=" + sessionId + " enabled=" + s.audioRequested);
                worker.execute(() -> {
                    mediaDevices.reconcileAudioOwner();
                    pushDeviceState.accept(s);
                });
                break;
            case OpalCastProtocol.SYS_DISCONNECT:
                server.disconnectSession(sessionId, "client_system_disconnect");
                break;
            default:
                break;
        }
    }

    private void injectKeyClick(int displayId, String uniqueId, int width, int height, int keyCode) {
        inputRouter.injectRawKeyToDisplay(displayId, uniqueId, width, height, KeyEvent.ACTION_DOWN, keyCode, 0);
        inputRouter.injectRawKeyToDisplay(displayId, uniqueId, width, height, KeyEvent.ACTION_UP, keyCode, 0);
    }
}
