package io.github.lengsukq.opaldesk.daemon.input;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.stream.UhidInputDevice;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-Window VirtualDisplay Input Router.
 *
 * <p>Routes multi-touch, stylus, mouse hover/button/scroll, and key events directly into a
 * target window's isolated {@code displayId} via {@code IInputManager.injectInputEvent}, with
 * automatic fallback to Linux kernel {@code /dev/uhid} ({@link UhidInputDevice}) per display
 * when OEM ROMs restrict {@code INJECT_EVENTS}.
 */
public final class PerDisplayInputRouter {
    private static final long UHID_SETTLE_MS = 120L;
    private static final long UHID_RETRY_COOLDOWN_MS = 10_000L;
    private static final float TAP_SLOP_PX = 36f;

    /** Callback notified after a clean short tap (ACTION_UP without drag) inside a live window. */
    public interface TapUpListener {
        void onWindowTapUp(int windowId, int displayId, long tapDownUptimeMs, boolean isTouch);
    }

    /** Optional mouse metadata edges must never trigger a backend switch or retry a click. */
    private boolean dispatchNativeMouseSupplement(MotionEvent base, WindowSession ws, int action, int button, int buttons) {
        return injectNativeMouseSupplement(base, ws.displayId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight, action, button, buttons);
    }

    /** Shared native edge/hover builder for both remote desktop and app-window injection. */
    public boolean injectNativeMouseSupplement(MotionEvent base, int displayId, String uniqueId, int width, int height,
            int action, int button, int buttons) {
        if (base == null || displayId < 0 || dispatcher.isUsingUhid() || base.getPointerCount() != 1) return false;
        if (action != MotionEvent.ACTION_HOVER_MOVE && action != MotionEvent.ACTION_BUTTON_PRESS
                && action != MotionEvent.ACTION_BUTTON_RELEASE) return false;
        if (action != MotionEvent.ACTION_HOVER_MOVE && Integer.bitCount(button) != 1) return false;
        MotionEvent.PointerProperties prop = new MotionEvent.PointerProperties();
        base.getPointerProperties(0, prop);
        prop.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coord = new MotionEvent.PointerCoords();
        base.getPointerCoords(0, coord);
        coord.pressure = buttons == 0 ? 0f : 1f;
        coord.size = 0f;
        MotionEvent extra = MotionEvent.obtain(
                action == MotionEvent.ACTION_HOVER_MOVE ? base.getEventTime() : base.getDownTime(),
                base.getEventTime(), action, 1, new MotionEvent.PointerProperties[]{prop},
                new MotionEvent.PointerCoords[]{coord}, base.getMetaState(), buttons, 1f, 1f,
                base.getDeviceId(), 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            if (button != 0) {
                AndroidServices.setActionButton(extra, button);
                if (extra.getActionButton() != button) return false;
            }
            return dispatchToDisplay(extra, displayId, uniqueId, width, height, false);
        } finally {
            extra.recycle();
        }
    }
    private final Object motionLock = new Object();
    private final Map<Integer, MotionTarget> activeMotions = new HashMap<>();
    private long lastMotionDropLogMs = 0L;
    private final java.util.concurrent.atomic.AtomicLong lastMouseRouteLogMs = new java.util.concurrent.atomic.AtomicLong(-5000L);
    private final java.util.concurrent.atomic.AtomicLong lastKeyRouteLogMs = new java.util.concurrent.atomic.AtomicLong(-5000L);
    private final java.util.concurrent.atomic.AtomicLong lastRemoteMouseLogMs = new java.util.concurrent.atomic.AtomicLong(-5000L);
    private volatile long sampledRemoteMouseDownTime = -1L;
    private volatile int sampledRemoteMouseDisplay = -1;
    private long sampledWindowMouseDownTime = -1L;
    private int sampledWindowMouseDisplay = -1;

    /** Sample a complete remote sequence; no pointer coordinates or input text are logged. */
    public void logRemoteMouseEdge(int displayId, int action, long downTime, boolean accepted, boolean nativeEdgeAccepted) {
        if (action == MotionEvent.ACTION_DOWN) {
            long now = SystemClock.uptimeMillis();
            long previous = lastRemoteMouseLogMs.get();
            if (now - previous >= 5000L && lastRemoteMouseLogMs.compareAndSet(previous, now)) {
                sampledRemoteMouseDownTime = downTime;
                sampledRemoteMouseDisplay = displayId;
            }
        }
        boolean sampled = sampledRemoteMouseDownTime == downTime && sampledRemoteMouseDisplay == displayId;
        if (sampled) {
            System.out.println("OPALDESK_REMOTE_MOUSE_EDGE displayId=" + displayId + " action=" + action
                    + " downTime=" + downTime + " accepted=" + accepted + " nativeEdge=" + nativeEdgeAccepted
                    + " backend=" + dispatcher.getLastInjectStatus());
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) sampledRemoteMouseDownTime = -1L;
        }
    }

    // Record only sampled initial edges: never log key codes, typed text or coordinates.
    private boolean logInitialInputRoute(WindowSession ws, String kind, String route, boolean accepted,
            java.util.concurrent.atomic.AtomicLong lastLog) {
        long now = SystemClock.uptimeMillis();
        long previous = lastLog.get();
        if (now - previous < 5000L || !lastLog.compareAndSet(previous, now)) return false;
        System.out.println("OPALDESK_INPUT_ROUTE kind=" + kind + " wid=" + ws.windowId
                + " displayId=" + ws.displayId + " focused=" + ws.focused
                + " taskConfirmed=" + (ws.taskConfirmedDisplayId == ws.displayId)
                + " localIme=" + localImeActive + " route=" + route
                + " backend=" + dispatcher.getLastInjectStatus() + " accepted=" + accepted);
        return true;
    }

    private static final class MotionTarget {
        final KeyTarget target;
        final MotionEvent event;
        final int width, height;
        final int nativeButton;
        final boolean raw, uhid;
        MotionTarget(WindowSession ws, MotionEvent event) {
            this(ws, event, 0);
        }
        MotionTarget(WindowSession ws, MotionEvent event, int nativeButton) {
            this(ws, event, nativeButton, false, false);
        }
        MotionTarget(WindowSession ws, MotionEvent event, int nativeButton, boolean raw, boolean uhid) {
            this.target = new KeyTarget(ws);
            this.event = MotionEvent.obtain(event);
            this.width = ws.contentWidth;
            this.height = ws.contentHeight;
            this.nativeButton = nativeButton;
            this.raw = raw;
            this.uhid = uhid;
        }
    }

    public void releaseLocalInputSequences() {
        releaseGuardedKeys(-1);
        cancelLocalMotions(-1);
    }

    /** Resize invalidates only contacts in this display's old coordinate space. */
    public void cancelMotionsForDisplay(int displayId) {
        if (displayId > 0) cancelLocalMotions(displayId);
    }

    private void logMotionDrop(WindowSession ws, int action, String reason) {
        long now = SystemClock.uptimeMillis();
        if (lastMotionDropLogMs == 0 || now - lastMotionDropLogMs >= 1000L) {
            lastMotionDropLogMs = now;
            System.err.println("OPALDESK_MOTION_DROP wid=" + ws.windowId + " displayId="
                    + ws.displayId + " action=" + action + " reason=" + reason);
        }
    }

    private void cancelLocalMotions(int displayId) {
        synchronized (motionLock) {
            java.util.Iterator<Map.Entry<Integer, MotionTarget>> iterator = activeMotions.entrySet().iterator();
            while (iterator.hasNext()) {
                MotionTarget motion = iterator.next().getValue();
                if (displayId > 0 && motion.target.display != displayId) continue;
                iterator.remove();
                try {
                    WindowSession ws = motion.target.window;
                    if (motion.target.matches(ws)) {
                        motion.event.setAction(MotionEvent.ACTION_CANCEL);
                        if (motion.raw) dispatcher.dispatchPinned(motion.event, motion.target.display,
                                motion.target.unique, motion.width, motion.height, motion.uhid);
                        else dispatchToDisplay(motion.event, ws.displayId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight);
                    }
                } finally { motion.event.recycle(); }
            }
            if (activeMotions.isEmpty()) {
                lastDownWinId = -1;
                activeSideNavMouseSuppression = false;
            }
        }
    }

    /**
     * Callback invoked synchronously BEFORE {@code ACTION_DOWN} or {@code KeyEvent} is injected
     * into a DeX {@code VirtualDisplay}, allowing {@code DexImeManager} to reclaim
     * {@code OpalDeskImeService} immediately if Display 0 had temporarily borrowed the phone IME.
     */
    public interface DexInteractionListener {
        void onDexDisplayInteraction(int displayId, boolean isTouch);
    }

    /** Callback notified whenever effective input injection status changes (SYSTEM / UHID / BLOCKED). */
    public interface InjectStatusListener {
        void onInjectStatusChanged(int newStatus);
    }

    private final AndroidServices services;
    private final DaemonConfig config;
    private final InputFallbackDispatcher dispatcher;
    private final Object uhidLock = new Object();
    private final Map<Integer, UhidInputDevice> uhidByDisplay = new HashMap<>();
    private final Map<Integer, Long> uhidBlockedUntilMs = new HashMap<>();
    private final Map<Integer, UhidInputDevice> uhidKeyboardByDisplay = new HashMap<>();
    private final Map<Integer, Long> uhidKbdBlockedUntilMs = new HashMap<>();

    private volatile boolean localImeActive = false;
    private volatile boolean physicalKeyboardConnected = false;
    private volatile java.util.function.BooleanSupplier hostMouseAnchoredProvider;
    private volatile int lastKeyTargetDisplayId = -1;
    private final Object guardedKeyLock = new Object();
    private final AcceptedKeySequences<KeyTarget> guardedKeys = new AcceptedKeySequences<>();

    private static final class KeyTarget {
        final WindowSession window;
        final int display, task;
        final String unique;
        final KeyEvent nativeDown;
        KeyTarget(WindowSession ws) {
            this(ws, null);
        }
        KeyTarget(WindowSession ws, KeyEvent nativeDown) {
            window = ws; display = ws.displayId; task = ws.taskId;
            unique = ws.vdUniqueId;
            this.nativeDown = nativeDown == null ? null : new KeyEvent(nativeDown);
        }
        boolean matches(WindowSession ws) {
            return ws == window && ws.isLive() && ws.displayId == display &&
                    ws.taskId == task && java.util.Objects.equals(ws.vdUniqueId, unique);
        }
    }

    public boolean injectGuardedWindowKey(WindowSession ws, int action, int keyCode, int metaState,
            int deviceId, int scanCode, int repeatCount, int displayId, int taskId, String uniqueId) {
        return injectGuardedWindowKeyInternal(ws, action, keyCode, metaState, deviceId, scanCode, repeatCount,
                displayId, taskId, uniqueId, null);
    }

    public boolean injectGuardedNativeWindowKey(WindowSession ws, KeyEvent event, int displayId, int taskId, String uniqueId) {
        if (event == null || event.getDownTime() > event.getEventTime()
                || (event.getAction() != KeyEvent.ACTION_DOWN && event.getAction() != KeyEvent.ACTION_UP)) return false;
        return injectGuardedWindowKeyInternal(ws, event.getAction(), event.getKeyCode(), event.getMetaState(),
                event.getDeviceId(), event.getScanCode(), event.getRepeatCount(), displayId, taskId,
                uniqueId == null ? "" : uniqueId, event);
    }

    private boolean injectGuardedWindowKeyInternal(WindowSession ws, int action, int keyCode, int metaState,
            int deviceId, int scanCode, int repeatCount, int displayId, int taskId, String uniqueId, KeyEvent nativeEvent) {
        synchronized (guardedKeyLock) {
            AcceptedKeySequences.Key key = new AcceptedKeySequences.Key(deviceId, keyCode, scanCode);
            KeyTarget previous = guardedKeys.get(key);
            if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
                if (previous != null) {
                    guardedKeys.finish(key);
                    releaseGuardedKey(key, previous);
                }
                if (ws == null || !ws.isLive() || ws.displayId != displayId || ws.taskId != taskId ||
                        (!uniqueId.isEmpty() && !uniqueId.equals(ws.vdUniqueId))) return false;
                KeyTarget target = new KeyTarget(ws, nativeEvent);
                boolean accepted = injectWindowKeyInternal(ws, action, keyCode, metaState, deviceId, scanCode, repeatCount, nativeEvent);
                if (accepted && target.matches(ws)) guardedKeys.accept(key, target);
                return accepted;
            }
            if (previous == null) return false;
            if (!previous.matches(ws) || previous.display != displayId || previous.task != taskId ||
                    (previous.nativeDown != null) != (nativeEvent != null) ||
                    (!uniqueId.isEmpty() && !uniqueId.equals(previous.unique))) {
                guardedKeys.finish(key);
                releaseGuardedKey(key, previous);
                return false;
            }
            if (action == KeyEvent.ACTION_UP) guardedKeys.finish(key);
            else if (action != KeyEvent.ACTION_DOWN) return false;
            return injectWindowKeyInternal(ws, action, keyCode, metaState, deviceId, scanCode, repeatCount, nativeEvent);
        }
    }

    private void releaseGuardedKey(AcceptedKeySequences.Key key, KeyTarget target) {
        // Never inject into a recycled display. Resource teardown closes the old UHID device.
        if (!target.matches(target.window)) return;
        if (target.nativeDown != null) {
            KeyEvent up = KeyEvent.changeAction(KeyEvent.changeTimeRepeat(target.nativeDown,
                    SystemClock.uptimeMillis(), 0), KeyEvent.ACTION_UP);
            dispatcher.dispatchPinned(up, target.display, target.unique,
                    target.window.contentWidth, target.window.contentHeight, false);
            return;
        }
        injectWindowKey(target.window, KeyEvent.ACTION_UP, key.code, 0, key.device, key.scan, 0);
    }

    private void releaseGuardedKeys(int displayId) {
        synchronized (guardedKeyLock) {
            for (Map.Entry<AcceptedKeySequences.Key, KeyTarget> entry :
                    guardedKeys.drain(target -> displayId <= 0 || target.display == displayId)) {
                releaseGuardedKey(entry.getKey(), entry.getValue());
            }
        }
    }
    private volatile TapUpListener tapUpListener;
    private volatile DexInteractionListener dexInteractionListener;

    private int lastDownWinId = -1;
    private float lastDownX = 0f;
    private float lastDownY = 0f;
    private long lastDownUptimeMs = 0L;
    private boolean lastDownIsTouch = false;
    private boolean tapMovedTooFar = false;
    private volatile boolean activeSideNavMouseSuppression = false;
    private int lastHoverPrimeDisplayId = -1;
    private float lastHoverPrimeX = Float.NaN;
    private float lastHoverPrimeY = Float.NaN;
    private long lastHoverPrimeUptimeMs = 0L;

    public PerDisplayInputRouter(AndroidServices services, DaemonConfig config) {
        this.services = services;
        this.config = config;
        this.dispatcher = new InputFallbackDispatcher(config, new InputFallbackDispatcher.BackendAdapter() {
            @Override
            public boolean isSystemInjectorAvailable() {
                return services != null && services.hasSystemInputInjector();
            }

            @Override
            public boolean injectViaSystem(Object ev, int displayId) throws Exception {
                if (services == null || !(ev instanceof InputEvent)) return false;
                InputEvent ie = (InputEvent) ev;
                // Never let a display-targeted injection silently land on the
                // source/default display if this ROM hides setDisplayId.
                if (services.setDisplayIdMethod == null) return false;
                services.setDisplayIdMethod.invoke(ie, displayId);
                return services.invokeSystemInjectInputEvent(ie, 0);
            }

            @Override
            public boolean injectViaUhid(Object ev, int displayId, String vdUniqueId, int dispW, int dispH) {
                if (!(ev instanceof InputEvent)) return false;
                return PerDisplayInputRouter.this.injectViaUhid((InputEvent) ev, displayId, vdUniqueId, dispW, dispH);
            }
        });
    }

    public void setTapUpListener(TapUpListener listener) {
        this.tapUpListener = listener;
    }

    public void setDexInteractionListener(DexInteractionListener listener) {
        this.dexInteractionListener = listener;
    }

    private void notifyDexInteraction(int displayId, boolean isTouch) {
        DexInteractionListener listener = this.dexInteractionListener;
        if (listener != null && displayId > 0) {
            try {
                listener.onDexDisplayInteraction(displayId, isTouch);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void setInjectStatusListener(InjectStatusListener listener) {
        this.dispatcher.setStatusListener(listener != null ? listener::onInjectStatusChanged : null);
    }

    public void setLocalImeActive(boolean active) {
        this.localImeActive = active;
        if (active) {
            releaseAllHeldKeys();
        }
    }

    public boolean isLocalImeActive() {
        return localImeActive;
    }

    public void setPhysicalKeyboardConnected(boolean connected) {
        this.physicalKeyboardConnected = connected;
    }

    public void setHostMouseAnchoredProvider(java.util.function.BooleanSupplier provider) {
        this.hostMouseAnchoredProvider = provider;
    }

    public boolean isPhysicalKeyboardConnected() {
        return physicalKeyboardConnected;
    }

    public int getLastInjectStatus() {
        return dispatcher.getLastInjectStatus();
    }

    public int onInputBackendConfigChanged(int mode) {
        synchronized (uhidLock) {
            uhidBlockedUntilMs.clear();
            uhidKbdBlockedUntilMs.clear();
        }
        return dispatcher.onInputBackendConfigChanged(mode, this::releaseAllDisplays);
    }

    /** Automation uses the ordinary per-display route, with a stricter target/idle gate. */
    public boolean injectAutomationTap(WindowSession ws, int displayId, int taskId, String uniqueId,
            int width, int height, float x, float y) {
        if (!automationTapTargetMatches(ws, displayId, taskId, uniqueId, width, height) ||
                !Float.isFinite(x) || !Float.isFinite(y) || x < 0 || y < 0 || x >= width || y >= height) return false;
        synchronized (motionLock) {
            if (!activeMotions.isEmpty()) return false;
        }
        long down = SystemClock.uptimeMillis();
        int[] ids = new int[]{0};
        int[] tools = new int[]{MotionEvent.TOOL_TYPE_FINGER};
        float[] xs = new float[]{x}, ys = new float[]{y};
        AutomationTapTarget target = new AutomationTapTarget(displayId, taskId, uniqueId, width, height);
        boolean accepted = injectWindowMotion(ws, MotionEvent.ACTION_DOWN, down, down,
                InputDevice.SOURCE_TOUCHSCREEN, 0, 0, 0, 0, ids, tools, xs, ys, new float[]{1f}, 0, null, null, target, null, null, null);
        if (!accepted) return false;
        boolean completed = injectWindowMotion(ws, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(),
                InputDevice.SOURCE_TOUCHSCREEN, 0, 0, 0, 0, ids, tools, xs, ys, new float[]{0f}, 0, null, null, target, null, null, null);
        if (!completed) {
            synchronized (motionLock) {
                MotionTarget current = activeMotions.get(displayId);
                if (current != null && current.target.matches(ws) && current.event.getDownTime() == down) {
                    cancelLocalMotions(displayId);
                }
            }
        }
        return completed;
    }

    private static boolean automationTapTargetMatches(WindowSession ws, int displayId, int taskId,
            String uniqueId, int width, int height) {
        return ws != null && ws.isLive() && ws.focused && taskId > 0 && uniqueId != null && !uniqueId.isEmpty()
                && ws.displayId == displayId && ws.taskId == taskId && ws.taskConfirmedDisplayId == displayId
                && uniqueId.equals(ws.vdUniqueId) && ws.contentWidth == width && ws.contentHeight == height;
    }

    private static final class AutomationTapTarget {
        final int display, task, width, height;
        final String unique;
        AutomationTapTarget(int display, int task, String unique, int width, int height) {
            this.display = display; this.task = task; this.unique = unique; this.width = width; this.height = height;
        }
        boolean matches(WindowSession ws) {
            return automationTapTargetMatches(ws, display, task, unique, width, height);
        }
    }

    public boolean injectWindowMotion(
            WindowSession ws,
            int action,
            long downTime,
            long eventTime,
            int source,
            int buttonState,
            int actionButton,
            float hScroll,
            float vScroll,
            int[] pointerIds,
            int[] toolTypes,
            float[] xs,
            float[] ys,
            float[] pressures) {
        return injectWindowMotion(
                ws, action, downTime, eventTime, source, buttonState, actionButton,
                hScroll, vScroll, pointerIds, toolTypes, xs, ys, pressures, 0, null, null);
    }

    public boolean injectWindowMotion(
            WindowSession ws,
            int action,
            long downTime,
            long eventTime,
            int source,
            int buttonState,
            int actionButton,
            float hScroll,
            float vScroll,
            int[] pointerIds,
            int[] toolTypes,
            float[] xs,
            float[] ys,
            float[] pressures,
            int motionFlags,
            float[] touchMajors,
            float[] touchMinors) {
        return injectWindowMotion(ws, action, downTime, eventTime, source, buttonState, actionButton,
                hScroll, vScroll, pointerIds, toolTypes, xs, ys, pressures, motionFlags, touchMajors, touchMinors, null, null, null, null);
    }

    public boolean injectWindowMotion(WindowSession ws, int action, long downTime, long eventTime,
            int source, int buttonState, int actionButton, float hScroll, float vScroll,
            int[] pointerIds, int[] toolTypes, float[] xs, float[] ys, float[] pressures,
            int motionFlags, float[] touchMajors, float[] touchMinors, float[] penAxes,
            long[] penTimes, float[] penHistory) {
        return injectWindowMotion(ws, action, downTime, eventTime, source, buttonState, actionButton,
                hScroll, vScroll, pointerIds, toolTypes, xs, ys, pressures, motionFlags, touchMajors, touchMinors, null, penAxes, penTimes, penHistory);
    }

    private boolean injectWindowMotion(WindowSession ws, int action, long downTime, long eventTime,
            int source, int buttonState, int actionButton, float hScroll, float vScroll,
            int[] pointerIds, int[] toolTypes, float[] xs, float[] ys, float[] pressures,
            int motionFlags, float[] touchMajors, float[] touchMinors, AutomationTapTarget automation, float[] penAxes,
            long[] penTimes, float[] penHistory) {
        if (ws == null || !ws.isLive() || ws.displayId <= 0 || pointerIds == null || pointerIds.length == 0) {
            return false;
        }
        int masked = action & MotionEvent.ACTION_MASK;
        if (automation != null) {
            if (!automation.matches(ws)) return false;
            synchronized (motionLock) {
                if (masked == MotionEvent.ACTION_DOWN && !activeMotions.isEmpty()) return false;
            }
        } else if (masked == MotionEvent.ACTION_DOWN) cancelLocalMotions(ws.displayId);
        if (masked == MotionEvent.ACTION_BUTTON_PRESS || masked == MotionEvent.ACTION_BUTTON_RELEASE) {
            if (masked == MotionEvent.ACTION_BUTTON_PRESS && actionButton == MotionEvent.BUTTON_BACK) {
                return sendBackToWindow(ws);
            }
            return true;
        }
        boolean isPassiveHover = MouseRoutingPolicy.isPassiveHoverAction(masked);
        if (isPassiveHover && dispatcher.isUsingUhid()) {
            return true;
        }

        boolean firstPen = toolTypes.length > 0 && (toolTypes[0] == MotionEvent.TOOL_TYPE_STYLUS
                || toolTypes[0] == MotionEvent.TOOL_TYPE_ERASER);
        boolean isMouse = !firstPen && ((source & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                || (toolTypes.length > 0 && toolTypes[0] == MotionEvent.TOOL_TYPE_MOUSE));
        if (MouseRoutingPolicy.shouldSuppressSideNavigationMouseTouch(
                masked, isMouse, buttonState, activeSideNavMouseSuppression)) {
            if (masked == MotionEvent.ACTION_DOWN) {
                activeSideNavMouseSuppression = true;
                lastDownWinId = -1;
            } else if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                activeSideNavMouseSuppression = false;
            }
            return true;
        }
        if (masked == MotionEvent.ACTION_DOWN
                || masked == MotionEvent.ACTION_UP
                || masked == MotionEvent.ACTION_CANCEL) {
            activeSideNavMouseSuppression = false;
        }

        int count = pointerIds.length;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
            p.id = pointerIds[i];
            p.toolType = toolTypes[i];
            props[i] = p;

            MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
            c.x = xs[i];
            c.y = ys[i];
            c.pressure = pressures[i];
            c.size = MouseRoutingPolicy.resolveInjectedPointerSize(masked, p.toolType);
            float rawMajor = (touchMajors != null && i < touchMajors.length) ? touchMajors[i] : 0.0f;
            float rawMinor = (touchMinors != null && i < touchMinors.length) ? touchMinors[i] : 0.0f;
            float safeMajor = MotionEventSanitizer.sanitizeTouchAxis(masked, p.toolType, rawMajor);
            float safeMinor = MotionEventSanitizer.sanitizeTouchAxis(masked, p.toolType, rawMinor);
            if (safeMinor > safeMajor) {
                float swap = safeMajor;
                safeMajor = safeMinor;
                safeMinor = swap;
            }
            c.touchMajor = safeMajor;
            c.touchMinor = safeMinor;
            c.toolMajor = safeMajor;
            c.toolMinor = safeMinor;
            if (penAxes != null && penAxes.length == count * 3
                    && (p.toolType == MotionEvent.TOOL_TYPE_STYLUS || p.toolType == MotionEvent.TOOL_TYPE_ERASER)) {
                c.orientation = PenAxes.sanitize(penAxes[i * 3], -(float)Math.PI, (float)Math.PI);
                c.setAxisValue(MotionEvent.AXIS_TILT, PenAxes.sanitize(penAxes[i * 3 + 1], 0f, (float)Math.PI / 2));
                c.setAxisValue(MotionEvent.AXIS_DISTANCE, PenAxes.sanitize(penAxes[i * 3 + 2], 0f, Float.MAX_VALUE));
            }
            if (i == 0 && masked == MotionEvent.ACTION_SCROLL) {
                c.setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
                c.setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
            }
            coords[i] = c;
        }

        boolean triggerTapUpCheck = false;
        long tapDownTs = 0L;
        boolean tapWasTouch = false;
        if (masked == MotionEvent.ACTION_DOWN) {
            ws.lastActiveAtMs = System.currentTimeMillis();
            lastDownWinId = ws.windowId;
            lastDownX = xs[0];
            lastDownY = ys[0];
            lastDownUptimeMs = SystemClock.uptimeMillis();
            lastDownIsTouch = !isMouse;
            tapMovedTooFar = false;
            notifyDexInteraction(ws.displayId, !isMouse);
            if (!localImeActive) {
                // Establish top display focus BEFORE ACTION_DOWN reaches the app window so
                // WindowManagerService.hasInputMethodClientFocus() is 100% true when EditText
                // invokes IMM.showSoftInput() on ACTION_UP, and unassociated physical keyboards
                // deliver keystrokes directly into the focused OpalWin-* display.
                if (isMouse) services.focusDisplayIfNeeded(ws.displayId);
                else services.focusDisplay(ws.displayId);
            }
        } else if (masked == MotionEvent.ACTION_MOVE && ws.windowId == lastDownWinId && !tapMovedTooFar) {
            float dx = xs[0] - lastDownX;
            float dy = ys[0] - lastDownY;
            if ((dx * dx + dy * dy) > (TAP_SLOP_PX * TAP_SLOP_PX)) {
                tapMovedTooFar = true;
            }
        } else if (masked == MotionEvent.ACTION_UP) {
            ws.lastActiveAtMs = System.currentTimeMillis();
            boolean isTap = (ws.windowId == lastDownWinId && !tapMovedTooFar);
            if (isTap) {
                triggerTapUpCheck = !localImeActive;
                tapDownTs = lastDownUptimeMs;
                tapWasTouch = lastDownIsTouch;
            }
            lastDownWinId = -1;
        } else if (masked == MotionEvent.ACTION_CANCEL) {
            lastDownWinId = -1;
        }
        boolean isScroll = (masked == MotionEvent.ACTION_SCROLL);
        boolean contactUsesTouch = false;
        if (isMouse && masked != MotionEvent.ACTION_DOWN && !isScroll && !isPassiveHover) {
            synchronized (motionLock) {
                MotionTarget previous = activeMotions.get(ws.displayId);
                contactUsesTouch = previous != null && previous.target.matches(ws)
                        && previous.event.getDownTime() == downTime
                        && previous.event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN);
            }
        }
        boolean mapMouseClickToTouch = !isScroll && MouseRoutingPolicy.useTouchCompatibility(
                masked, isMouse, buttonState, contactUsesTouch,
                config != null && config.getInputBackendMode() != io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol.INPUT_BACKEND_SYSTEM
                        && config.isMouseTouchCompatibility(), dispatcher.isUsingUhid());
        if (mapMouseClickToTouch) {
            props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[0].pressure = (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) ? 0.0f : 1.0f;
            coords[0].size = MouseRoutingPolicy.resolveInjectedPointerSize(masked, MotionEvent.TOOL_TYPE_FINGER);
            float fingerAxis = MotionEventSanitizer.sanitizeTouchAxis(masked, MotionEvent.TOOL_TYPE_FINGER, 0.0f);
            coords[0].touchMajor = fingerAxis;
            coords[0].touchMinor = fingerAxis;
            coords[0].toolMajor = fingerAxis;
            coords[0].toolMinor = fingerAxis;
        }
        if (isMouse && !mapMouseClickToTouch && count == 1) {
            props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            coords[0].pressure = (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_MOVE) ? 1.0f : 0.0f;
            coords[0].size = 0.0f;
            coords[0].touchMajor = coords[0].touchMinor = 0.0f;
            coords[0].toolMajor = coords[0].toolMinor = 0.0f;
        }
        int effSource = isScroll
                ? InputDevice.SOURCE_MOUSE
                : (mapMouseClickToTouch
                        ? InputDevice.SOURCE_TOUCHSCREEN
                        : (isMouse ? InputDevice.SOURCE_MOUSE : ((source != 0) ? source : InputDevice.SOURCE_TOUCHSCREEN)));
        int normButtonState = (isScroll || mapMouseClickToTouch || (isMouse && masked == MotionEvent.ACTION_UP))
                ? 0
                : MouseRoutingPolicy.normalizeMouseButtonState(masked, isMouse, buttonState);
        long effEventTime = (eventTime > 0L) ? eventTime : SystemClock.uptimeMillis();
        long effDownTime = isScroll
                ? effEventTime
                : (downTime > 0L ? downTime : effEventTime);

        if (isScroll) {
            props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            coords[0].pressure = 0.0f;
            coords[0].size = 0.0f;
            coords[0].touchMajor = 0.0f;
            coords[0].touchMinor = 0.0f;
            coords[0].toolMajor = 0.0f;
            coords[0].toolMinor = 0.0f;
        }
        boolean needScrollHoverPrime = isScroll && (
                lastHoverPrimeDisplayId != ws.displayId
                        || Float.isNaN(lastHoverPrimeX)
                        || Math.abs(coords[0].x - lastHoverPrimeX) > 1.5f
                        || Math.abs(coords[0].y - lastHoverPrimeY) > 1.5f
                        || (effEventTime - lastHoverPrimeUptimeMs) > 250L);
        if (!dispatcher.isUsingUhid()
                && (needScrollHoverPrime || (isMouse && !mapMouseClickToTouch && masked == MotionEvent.ACTION_DOWN))) {
            lastHoverPrimeDisplayId = ws.displayId;
            lastHoverPrimeX = coords[0].x;
            lastHoverPrimeY = coords[0].y;
            lastHoverPrimeUptimeMs = effEventTime;
            MotionEvent.PointerProperties hoverProp = new MotionEvent.PointerProperties();
            hoverProp.id = props[0].id;
            hoverProp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords hoverCoord = new MotionEvent.PointerCoords();
            hoverCoord.x = coords[0].x;
            hoverCoord.y = coords[0].y;
            hoverCoord.pressure = 0.0f;
            hoverCoord.size = 0.0f;
            MotionEvent hoverPrime = MotionEvent.obtain(
                    effEventTime, effEventTime, MotionEvent.ACTION_HOVER_MOVE,
                    1, new MotionEvent.PointerProperties[]{hoverProp},
                    new MotionEvent.PointerCoords[]{hoverCoord},
                    0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            try {
                dispatchToDisplay(hoverPrime, ws.displayId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight, false);
            } finally {
                hoverPrime.recycle();
            }
        }

        int safeFlags = MotionEventSanitizer.sanitizeForwardedMotionFlags(motionFlags);
        boolean hasPen = false;
        for (int tool : toolTypes) hasPen |= tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER;
        boolean history = hasPen && !isMouse && masked == MotionEvent.ACTION_MOVE
                && PenAxes.validHistory(penTimes, penHistory, count, effDownTime, effEventTime);
        MotionEvent.PointerCoords[] initialCoords = history
                ? PenAxes.historyFrame(coords, props, penHistory, 0, ws.contentWidth, ws.contentHeight) : coords;
        MotionEvent ev = MotionEvent.obtain(
                effDownTime,
                history ? penTimes[0] : effEventTime,
                action,
                count,
                props,
                initialCoords,
                0,
                normButtonState,
                1.0f,
                1.0f,
                0,
                0,
                effSource,
                safeFlags);
        if (history) {
            for (int frame = 1; frame < penTimes.length; frame++) {
                ev.addBatch(penTimes[frame], PenAxes.historyFrame(coords, props, penHistory, frame,
                        ws.contentWidth, ws.contentHeight), 0);
            }
            ev.addBatch(effEventTime, coords, 0);
        }
        if (actionButton != 0) {
            AndroidServices.setActionButton(ev, actionButton);
        }
        try {
            boolean ok;
            synchronized (motionLock) {
                if (automation != null && (!automation.matches(ws)
                        || (masked == MotionEvent.ACTION_DOWN && !activeMotions.isEmpty()))) return false;
                MotionTarget previous = activeMotions.get(ws.displayId);
                boolean continuation = masked == MotionEvent.ACTION_MOVE || masked == MotionEvent.ACTION_POINTER_DOWN ||
                        masked == MotionEvent.ACTION_POINTER_UP || masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL;
                // Do not forward an orphaned drag after route/focus teardown.
                if (continuation && (previous == null || previous.raw)) {
                    logMotionDrop(ws, masked, "no-active-down");
                    return false;
                }
                if (continuation && previous.event.getDownTime() != ev.getDownTime()) {
                    // A delayed UP from an earlier gesture must not finish a new contact.
                    logMotionDrop(ws, masked, "stale-gesture");
                    return false;
                }
                if (previous != null && !previous.target.matches(ws)) {
                    cancelLocalMotions(ws.displayId);
                    if (continuation) return false;
                }
                if (continuation && (previous.width != ws.contentWidth || previous.height != ws.contentHeight)) {
                    cancelLocalMotions(ws.displayId);
                    logMotionDrop(ws, masked, "display-geometry-changed");
                    return false;
                }
                // Native mouse ordering, as on an actual Android pointer:
                // hover -> DOWN -> button press -> MOVE* -> button release -> UP -> hover.
                // Physical generic edge callbacks are consumed upstream, so synthesize once here.
                int nativeButton = masked == MotionEvent.ACTION_DOWN && isMouse && !mapMouseClickToTouch
                        ? MouseRoutingPolicy.nativeContactButton(normButtonState)
                        : previous != null ? previous.nativeButton : 0;
                boolean nativeSequence = nativeButton != 0 && !dispatcher.isUsingUhid();
                boolean nativeEdgeAccepted = false;
                if (nativeSequence && masked == MotionEvent.ACTION_UP) {
                    nativeEdgeAccepted = dispatchNativeMouseSupplement(ev, ws, MotionEvent.ACTION_BUTTON_RELEASE, nativeButton, 0);
                }
                ok = dispatchToDisplay(ev, ws.displayId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight, !isPassiveHover);
                if (ok && nativeSequence && !dispatcher.isUsingUhid()) {
                    if (masked == MotionEvent.ACTION_DOWN) {
                        nativeEdgeAccepted = dispatchNativeMouseSupplement(ev, ws, MotionEvent.ACTION_BUTTON_PRESS, nativeButton, normButtonState);
                    } else if (masked == MotionEvent.ACTION_UP) {
                        dispatchNativeMouseSupplement(ev, ws, MotionEvent.ACTION_HOVER_MOVE, 0, 0);
                    }
                }
                if (isMouse && masked == MotionEvent.ACTION_DOWN) {
                    if (logInitialInputRoute(ws, "mouse", mapMouseClickToTouch ? "touch-emulation" : "mouse",
                            ok, lastMouseRouteLogMs)) {
                        sampledWindowMouseDownTime = ev.getDownTime();
                        sampledWindowMouseDisplay = ws.displayId;
                    }
                }
                if (isMouse && sampledWindowMouseDownTime == ev.getDownTime() && sampledWindowMouseDisplay == ws.displayId
                        && (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL)) {
                    System.out.println("OPALDESK_WINDOW_MOUSE_EDGE wid=" + ws.windowId + " displayId=" + ws.displayId
                            + " action=" + masked + " downTime=" + ev.getDownTime() + " accepted=" + ok
                            + " nativeEdge=" + nativeEdgeAccepted + " backend=" + dispatcher.getLastInjectStatus());
                    if (masked != MotionEvent.ACTION_DOWN) sampledWindowMouseDownTime = -1L;
                }
                if (!ok && !isPassiveHover) logMotionDrop(ws, masked, "injection-failed");
                if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                    MotionTarget removed = activeMotions.remove(ws.displayId);
                    if (removed != null) removed.event.recycle();
                } else if (ok && (masked == MotionEvent.ACTION_DOWN || continuation)) {
                    MotionTarget removed = activeMotions.put(ws.displayId, new MotionTarget(ws, ev,
                            dispatcher.isUsingUhid() ? 0 : nativeButton));
                    if (removed != null) removed.event.recycle();
                }
            }
            if (ok && triggerTapUpCheck) {
                TapUpListener listener = tapUpListener;
                if (listener != null) {
                    listener.onWindowTapUp(ws.windowId, ws.displayId, tapDownTs, tapWasTouch);
                }
            }
            return ok;
        } finally {
            ev.recycle();
        }
    }

    public boolean injectWindowKey(WindowSession ws, int action, int keyCode, int metaState) {
        return injectWindowKey(ws, action, keyCode, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0);
    }

    public boolean injectWindowKey(
            WindowSession ws,
            int action,
            int keyCode,
            int metaState,
            int deviceId,
            int scanCode,
            int repeatCount) {
        return injectWindowKeyInternal(ws, action, keyCode, metaState, deviceId, scanCode, repeatCount, null);
    }

    private boolean injectWindowKeyInternal(WindowSession ws, int action, int keyCode, int metaState,
            int deviceId, int scanCode, int repeatCount, KeyEvent nativeEvent) {
        if (ws == null || !ws.isLive() || ws.displayId <= 0) return false;
        if (action != KeyEvent.ACTION_UP
                && MouseRoutingPolicy.shouldDropWindowKeyInjectionDuringLocalIme(localImeActive, deviceId)) {
            if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
                logInitialInputRoute(ws, "key", "local-ime-suppressed", false, lastKeyRouteLogMs);
            }
            return false;
        }
        ws.lastActiveAtMs = System.currentTimeMillis();
        boolean initialDown = action == KeyEvent.ACTION_DOWN && repeatCount == 0;
        if (initialDown) {
            notifyDexInteraction(ws.displayId, false);
            int prevDisplay = lastKeyTargetDisplayId;
            if (prevDisplay > 0 && prevDisplay != ws.displayId) {
                releaseHeldKeysOnDisplay(prevDisplay);
            }
            lastKeyTargetDisplayId = ws.displayId;
            if (MouseRoutingPolicy.shouldFocusWindowDisplayOnKeyInjection(localImeActive)) {
                services.focusDisplay(ws.displayId);
            }
        }
        long now = SystemClock.uptimeMillis();
        if (nativeEvent != null) {
            boolean accepted = dispatcher.dispatchPinned(nativeEvent, ws.displayId, ws.vdUniqueId,
                    ws.contentWidth, ws.contentHeight, false);
            if (initialDown) logInitialInputRoute(ws, "key", "native-parcel", accepted, lastKeyRouteLogMs);
            return accepted;
        }
        int effDeviceId = (deviceId > 0) ? deviceId : KeyCharacterMap.VIRTUAL_KEYBOARD;
        int effRepeat = Math.max(0, repeatCount);
        KeyEvent ev = new KeyEvent(
                now, now, action, keyCode, effRepeat, metaState,
                effDeviceId, Math.max(0, scanCode), KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);

        boolean hasUid = ws.vdUniqueId != null && !ws.vdUniqueId.isEmpty();
        boolean isPhysicalKey = deviceId > 0;
        int backendMode = (config != null) ? config.getInputBackendMode() : 0;
        if (MouseRoutingPolicy.shouldPreferUhidForPhysicalKey(backendMode, isPhysicalKey, hasUid)) {
            if (injectKeyViaUhid(ev, ws.displayId, ws.vdUniqueId)) {
                if (initialDown) logInitialInputRoute(ws, "key", "physical-uhid", true, lastKeyRouteLogMs);
                return true;
            }
        }
        boolean accepted = dispatchToDisplay(ev, ws.displayId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight);
        if (initialDown) logInitialInputRoute(ws, "key", "configured-backend", accepted, lastKeyRouteLogMs);
        return accepted;
    }

    /** Pre-warms a display-bound kernel UHID keyboard on a background thread so keystroke #1 has zero settle pause. */
    public void prewarmKeyboardForDisplay(int displayId, String vdUniqueId) {
        if (displayId <= 0 || vdUniqueId == null || vdUniqueId.isEmpty()) return;
        int backendMode = (config != null) ? config.getInputBackendMode() : 0;
        if (!MouseRoutingPolicy.shouldPreferUhidForPhysicalKey(backendMode, true, true)) return;
        ensureUhidKeyboardDevice(displayId, vdUniqueId);
    }

    /** Releases held modifier/key state across all open UHID keyboards (prevents stuck Alt/Ctrl on focus switch). */
    public void releaseAllHeldKeys() {
        releaseGuardedKeys(-1);
        ArrayList<UhidInputDevice> devs = new ArrayList<>();
        synchronized (uhidLock) {
            devs.addAll(uhidByDisplay.values());
            devs.addAll(uhidKeyboardByDisplay.values());
        }
        for (UhidInputDevice d : devs) {
            if (d != null) {
                d.releaseAllKeys();
            }
        }
    }

    public void releaseHeldKeysOnDisplay(int displayId) {
        if (displayId <= 0) return;
        releaseGuardedKeys(displayId);
        UhidInputDevice fullDev;
        UhidInputDevice kbdDev;
        synchronized (uhidLock) {
            fullDev = uhidByDisplay.get(displayId);
            kbdDev = uhidKeyboardByDisplay.get(displayId);
        }
        if (fullDev != null) fullDev.releaseAllKeys();
        if (kbdDev != null) kbdDev.releaseAllKeys();
    }

    public boolean sendBackToWindow(WindowSession ws) {
        if (ws == null || !ws.isLive() || ws.displayId <= 0) return false;
        boolean down = injectWindowKey(ws, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0);
        boolean up = injectWindowKey(ws, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0);
        return down || up;
    }

    public boolean supportsNativeWindowMotion() {
        return services != null && services.setDisplayIdMethod != null && services.hasSystemInputInjector();
    }

    /** Validate the borrowed native event without reconstructing or normalizing it. */
    public boolean isValidNativeWindowMotion(MotionEvent event) {
        if (event == null || event.getPointerCount() < 1 || event.getPointerCount() > 32
                || event.getHistorySize() > 256 || event.getDownTime() > event.getEventTime()
                || (event.getSource() & InputDevice.SOURCE_CLASS_MASK) != InputDevice.SOURCE_CLASS_POINTER) return false;
        int action = event.getActionMasked();
        if (!NativeMotionPolicy.isSupportedAction(action)) return false;
        if ((action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP)
                && event.getActionIndex() >= event.getPointerCount()) return false;
        if (NativeMotionPolicy.isButtonEdge(action) && Integer.bitCount(event.getActionButton()) != 1) return false;
        if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) && event.getPointerCount() != 1) return false;
        if ((action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP)
                && event.getPointerCount() < 2) return false;
        int ids = 0;
        for (int i = 0; i < event.getPointerCount(); i++) {
            int id = event.getPointerId(i);
            if (id < 0 || id >= 32 || (ids & (1 << id)) != 0) return false;
            ids |= 1 << id;
            if (!Float.isFinite(event.getX(i)) || !Float.isFinite(event.getY(i))
                    || !Float.isFinite(event.getPressure(i))) return false;
            for (int h = 0; h < event.getHistorySize(); h++) {
                if (!Float.isFinite(event.getHistoricalX(i, h)) || !Float.isFinite(event.getHistoricalY(i, h))
                        || !Float.isFinite(event.getHistoricalPressure(i, h))) return false;
            }
        }
        return true;
    }

    /** True pass-through of the Android framework event across the compositor boundary.
     * Preserve the actual edges, history, axes, source and flags. Never synthesize a second click. */
    public boolean injectNativeWindowMotion(WindowSession ws, MotionEvent event, int viewW, int viewH, int cropTop) {
        if (ws == null || !ws.isLive() || viewW <= 1 || viewH <= 1 || !isValidNativeWindowMotion(event)) return false;
        final int action = event.getActionMasked();
        final boolean mouse = event.isFromSource(InputDevice.SOURCE_MOUSE);
        final boolean down = action == MotionEvent.ACTION_DOWN;
        final boolean terminal = NativeMotionPolicy.isTerminal(action);
        final boolean edge = NativeMotionPolicy.isButtonEdge(action);
        final boolean passive = NativeMotionPolicy.isIndependentGeneric(action);
        final int display = ws.displayId, width = ws.contentWidth, height = ws.contentHeight;
        final String unique = ws.vdUniqueId;
        if (width <= 1 || height <= 1) return false;
        int crop = io.github.lengsukq.opaldesk.input.RectInputMatrix.validTopCrop(cropTop, height);
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        matrix.setScale((float) width / viewW, (float) (height - crop) / viewH);
        matrix.postTranslate(0f, crop);
        event.transform(matrix);
        // Do not clamp continuing contacts: the native app must see a drag outside its bounds.
        boolean accepted;
        boolean tap = false;
        long tapDown = 0L;
        boolean touch = !mouse;
        synchronized (motionLock) {
            MotionTarget previous = activeMotions.get(display);
            if (down) {
                cancelLocalMotions(display);
                previous = null;
                ws.lastActiveAtMs = System.currentTimeMillis();
                notifyDexInteraction(display, touch);
                if (!localImeActive) services.focusDisplayIfNeeded(display);
                lastDownWinId = ws.windowId;
                lastDownX = event.getX();
                lastDownY = event.getY();
                lastDownUptimeMs = SystemClock.uptimeMillis();
                lastDownIsTouch = touch;
                tapMovedTooFar = false;
            } else if (!passive && !edge) {
                if (previous == null || !previous.raw || !previous.target.matches(ws)
                        || previous.event.getDownTime() != event.getDownTime()
                        || previous.event.getDeviceId() != event.getDeviceId()
                        || previous.width != width || previous.height != height) {
                    logMotionDrop(ws, action, "raw-target-or-contact-changed");
                    return false;
                }
            }
            // Native parcels are never translated into UHID reports. The compatibility
            // transport is selected by the sender before the gesture begins.
            accepted = dispatcher.dispatchPinned(event, display, unique, width, height, false);
            if (!passive && !edge) {
                if (action == MotionEvent.ACTION_POINTER_DOWN || event.getPointerCount() > 1) tapMovedTooFar = true;
                if (action == MotionEvent.ACTION_MOVE && lastDownWinId == ws.windowId) {
                    float dx = event.getX() - lastDownX, dy = event.getY() - lastDownY;
                    if (dx * dx + dy * dy > TAP_SLOP_PX * TAP_SLOP_PX) tapMovedTooFar = true;
                }
                if (terminal) {
                    if (!accepted && previous != null) cancelLocalMotions(display);
                    MotionTarget removed = activeMotions.remove(display);
                    if (removed != null) removed.event.recycle();
                    tap = accepted && action == MotionEvent.ACTION_UP && lastDownWinId == ws.windowId
                            && !tapMovedTooFar && !localImeActive;
                    tapDown = lastDownUptimeMs;
                    lastDownWinId = -1;
                } else if (accepted) {
                    MotionEvent snapshot = event;
                    // POINTER_UP includes the lifted pointer on the wire. A later CANCEL
                    // must contain only the contacts that are still down.
                    if (action == MotionEvent.ACTION_POINTER_UP) {
                        int remaining = event.getPointerCount() - 1;
                        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[remaining];
                        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[remaining];
                        for (int i = 0, j = 0; i < event.getPointerCount(); i++) {
                            if (i == event.getActionIndex()) continue;
                            props[j] = new MotionEvent.PointerProperties(); event.getPointerProperties(i, props[j]);
                            coords[j] = new MotionEvent.PointerCoords(); event.getPointerCoords(i, coords[j]); j++;
                        }
                        snapshot = MotionEvent.obtain(event.getDownTime(), event.getEventTime(), MotionEvent.ACTION_MOVE,
                                remaining, props, coords, event.getMetaState(), event.getButtonState(),
                                event.getXPrecision(), event.getYPrecision(), event.getDeviceId(), event.getEdgeFlags(),
                                event.getSource(), event.getFlags());
                    }
                    MotionTarget removed;
                    try { removed = activeMotions.put(display, new MotionTarget(ws, snapshot, 0, true, false)); }
                    finally { if (snapshot != event) snapshot.recycle(); }
                    if (removed != null) removed.event.recycle();
                } else if (!down && previous != null) {
                    cancelLocalMotions(display);
                }
            }
            if (down && logInitialInputRoute(ws, mouse ? "mouse" : "touch", "native-parcel", accepted, lastMouseRouteLogMs)) {
                sampledWindowMouseDownTime = event.getDownTime();
                sampledWindowMouseDisplay = display;
            }
            if ((down || terminal || edge) && sampledWindowMouseDownTime == event.getDownTime()
                    && sampledWindowMouseDisplay == display) {
                System.out.println("OPALDESK_NATIVE_MOTION_EDGE wid=" + ws.windowId + " displayId=" + display
                        + " action=" + action + " downTime=" + event.getDownTime() + " accepted=" + accepted);
                if (terminal) sampledWindowMouseDownTime = -1L;
            }
        }
        if (tap && tapUpListener != null) tapUpListener.onWindowTapUp(ws.windowId, display, tapDown, touch);
        return accepted;
    }

    public boolean isUsingUhid() {
        return dispatcher.isUsingUhid();
    }

    private static final class PublishedRemoteInput {
        final io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine compositor;
        final RemoteInputHitMap hit;
        PublishedRemoteInput(io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine compositor, RemoteInputHitMap hit) {
            this.compositor = compositor; this.hit = hit;
        }
    }
    private final java.util.concurrent.atomic.AtomicReference<PublishedRemoteInput> remoteInputHitMap =
            new java.util.concurrent.atomic.AtomicReference<>();

    public void publishRemoteInputHitMap(io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine compositor,
            RemoteInputHitMap hit) {
        if (hit.validGeometry()) remoteInputHitMap.set(new PublishedRemoteInput(compositor, hit));
        else clearRemoteInputHitMap(hit.generation);
    }

    public void clearRemoteInputHitMap(long generation) {
        remoteInputHitMap.updateAndGet(p -> p != null && p.hit.generation == generation ? null : p);
    }

    /** A desktop action can open an overlay; discard its last published geometry immediately. */
    public void invalidateRemoteInputForDisplay(int displayId) {
        remoteInputHitMap.updateAndGet(p -> p != null && p.hit.desktopDisplay == displayId ? null : p);
    }

    public RemoteInputHitMap resolveDirectRemotePrimary(int displayId, int width, int height, float x, float y) {
        if (config.isMouseTouchCompatibility()) return null;
        return resolveDirectRemoteTouch(displayId, width, height, x, y);
    }

    public RemoteInputHitMap resolveDirectRemoteTouch(int displayId, int width, int height, float x, float y) {
        PublishedRemoteInput p = remoteInputHitMap.get();
        if (p == null || localImeActive || dispatcher.isUsingUhid() || !supportsNativeWindowMotion()
                || !p.hit.hitsContent(System.nanoTime(), displayId, width, height, x, y)) return null;
        return p.hit;
    }

    /** Keyboard ownership follows the renderer-approved focused window, not pointer coordinates. */
    public RemoteInputHitMap resolveDirectRemoteKey(int display, int width, int height) {
        PublishedRemoteInput p = remoteInputHitMap.get();
        if (p == null || localImeActive || dispatcher.isUsingUhid() || !supportsNativeWindowMotion()
                || p.hit.desktopDisplay != display || p.hit.desktopWidth != width || p.hit.desktopHeight != height
                || System.nanoTime() - p.hit.expiresAtNanos >= 0) return null;
        return p.hit;
    }

    public Boolean dispatchDirectRemoteKeyDown(RemoteInputHitMap hit, int keyCode, int metaState) {
        PublishedRemoteInput p = remoteInputHitMap.get();
        if (p == null || !hit.sameTarget(p.hit) || localImeActive || dispatcher.isUsingUhid()
                || System.nanoTime() - p.hit.expiresAtNanos >= 0) return null;
        var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        if (!ownership.beginDirectRemoteInput(hit.desktopDisplay, hit.generation)) return null;
        try {
            WindowSession ws = p.compositor.getDirectRemoteWindow(hit);
            if (ws == null || remoteInputHitMap.get() != p) return null;
            return injectWindowKey(ws, KeyEvent.ACTION_DOWN, keyCode, metaState);
        } finally { ownership.endSurface(); }
    }

    /** The protocol already created a touchscreen MotionEvent. Map it once and preserve every pointer. */
    public Boolean dispatchDirectRemoteTouch(RemoteInputHitMap hit, MotionEvent event) {
        if (!isValidNativeWindowMotion(event) || !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return null;
        int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP
                && action != MotionEvent.ACTION_CANCEL && action != MotionEvent.ACTION_POINTER_DOWN
                && action != MotionEvent.ACTION_POINTER_UP) return null;
        for (int i = 0; i < event.getPointerCount(); i++) if (event.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) return null;
        PublishedRemoteInput p = remoteInputHitMap.get();
        if (p == null || !hit.sameTarget(p.hit) || System.nanoTime() - p.hit.expiresAtNanos >= 0
                || localImeActive || dispatcher.isUsingUhid()) return null;
        var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        if (!ownership.beginDirectRemoteInput(hit.desktopDisplay, hit.generation)) return null;
        try {
            WindowSession ws = p.compositor.getDirectRemoteWindow(hit);
            if (ws == null) return null;
            synchronized (motionLock) {
                MotionTarget previous = activeMotions.get(hit.displayId);
                if (action == MotionEvent.ACTION_DOWN ? !activeMotions.isEmpty() :
                        previous == null || !previous.raw || !previous.target.matches(ws)
                                || previous.event.getDownTime() != event.getDownTime()
                                || !previous.event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return null;
                PublishedRemoteInput current = remoteInputHitMap.get();
                if (current == null || !hit.sameTarget(current.hit) || System.nanoTime() - current.hit.expiresAtNanos >= 0) return null;
                if (action == MotionEvent.ACTION_DOWN && !current.hit.hitsContent(System.nanoTime(),
                        hit.desktopDisplay, hit.desktopWidth, hit.desktopHeight, event.getX(), event.getY())) return null;
                MotionEvent copy = MotionEvent.obtain(event);
                try {
                    copy.offsetLocation(-hit.surface.left, -hit.surface.top);
                    return injectNativeWindowMotion(ws, copy, hit.surface.width(), hit.surface.height(), 0);
                } finally { copy.recycle(); }
            }
        } finally { ownership.endSurface(); }
    }

    public void cancelDirectRemoteTouch(RemoteInputHitMap hit, long downTime) {
        if (hit == null) return;
        synchronized (motionLock) {
            MotionTarget previous = activeMotions.get(hit.displayId);
            if (previous != null && previous.raw && previous.event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
                    && previous.target.task == hit.taskId && previous.target.window.windowId == hit.windowId
                    && java.util.Objects.equals(previous.target.unique, hit.uniqueId)
                    && previous.event.getDownTime() == downTime) cancelLocalMotions(hit.displayId);
        }
    }

    /** Use the same window mouse pipeline for direct protocol input. No desktop injection on this route. */
    public Boolean dispatchDirectRemoteMouse(RemoteInputHitMap hit, MotionEvent event, int previousButtons, boolean synthesizeEdges) {
        if (!isValidNativeWindowMotion(event) || !event.isFromSource(InputDevice.SOURCE_MOUSE)
                || event.getPointerCount() != 1) return null;
        int action = event.getActionMasked();
        PublishedRemoteInput p = remoteInputHitMap.get();
        if (p == null || !hit.sameTarget(p.hit) || System.nanoTime() - p.hit.expiresAtNanos >= 0
                || localImeActive || dispatcher.isUsingUhid()) return null;
        var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        if (!ownership.beginDirectRemoteInput(hit.desktopDisplay, hit.generation)) return null;
        try {
            WindowSession ws = p.compositor.getDirectRemoteWindow(hit);
            if (ws == null) return null;
            synchronized (motionLock) {
                MotionTarget previous = activeMotions.get(hit.displayId);
                if (action == MotionEvent.ACTION_DOWN ? !activeMotions.isEmpty() :
                        previous == null || !previous.raw || !previous.target.matches(ws)
                                || !previous.event.isFromSource(InputDevice.SOURCE_MOUSE)
                                || previous.event.getDownTime() != event.getDownTime()) return null;
                PublishedRemoteInput current = remoteInputHitMap.get();
                if (current == null || !hit.sameTarget(current.hit) || System.nanoTime() - current.hit.expiresAtNanos >= 0) return null;
                if (action == MotionEvent.ACTION_DOWN && !hit.hitsContent(System.nanoTime(), hit.desktopDisplay,
                        hit.desktopWidth, hit.desktopHeight, event.getX(), event.getY())) return null;
                MotionEvent copy = MotionEvent.obtain(event);
                try {
                    copy.offsetLocation(-hit.surface.left, -hit.surface.top);
                    android.graphics.Matrix m = new android.graphics.Matrix();
                    m.setScale((float) hit.width / hit.surface.width(), (float) hit.height / hit.surface.height());
                    copy.transform(m);
                    int next = event.getButtonState();
                    if (action == MotionEvent.ACTION_DOWN) {
                        injectNativeMouseSupplement(copy, hit.displayId, hit.uniqueId, hit.width, hit.height,
                                MotionEvent.ACTION_HOVER_MOVE, 0, 0);
                    } else if (synthesizeEdges && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)) {
                        NativeMotionPolicy.emitMouseEdges(previousButtons, next, (bit, remaining, pressed) ->
                                injectNativeMouseSupplement(copy, hit.displayId, hit.uniqueId, hit.width, hit.height,
                                        pressed ? MotionEvent.ACTION_BUTTON_PRESS : MotionEvent.ACTION_BUTTON_RELEASE, bit, remaining));
                    }
                    boolean accepted = injectNativeWindowMotion(ws, copy, hit.width, hit.height, 0);
                    if (accepted && synthesizeEdges && action == MotionEvent.ACTION_DOWN) {
                        NativeMotionPolicy.emitMouseEdges(0, next, (bit, remaining, pressed) ->
                                injectNativeMouseSupplement(copy, hit.displayId, hit.uniqueId, hit.width, hit.height,
                                        MotionEvent.ACTION_BUTTON_PRESS, bit, remaining));
                    }
                    return accepted;
                } finally { copy.recycle(); }
            }
        } finally { ownership.endSurface(); }
    }

    public void cancelDirectRemotePrimary(RemoteInputHitMap hit, long downTime) {
        if (hit == null) return;
        synchronized (motionLock) {
            MotionTarget previous = activeMotions.get(hit.displayId);
            if (previous != null && previous.event.isFromSource(InputDevice.SOURCE_MOUSE) && previous.target.task == hit.taskId
                    && previous.target.window.windowId == hit.windowId && java.util.Objects.equals(previous.target.unique, hit.uniqueId)
                    && previous.event.getDownTime() == downTime) cancelLocalMotions(hit.displayId);
        }
    }

    /** null means route through the desktop; false means injection was attempted, never retry elsewhere. */
    private Boolean tryDirectRemoteScroll(MotionEvent event, int displayId, int width, int height) {
        PublishedRemoteInput published = remoteInputHitMap.get();
        if (published == null || dispatcher.isUsingUhid() || !supportsNativeWindowMotion()
                || !event.isFromSource(InputDevice.SOURCE_MOUSE) || event.getPointerCount() != 1
                || event.getMetaState() != 0) return null;
        RemoteInputHitMap hit = published.hit;
        if (!hit.hitsScroll(System.nanoTime(), displayId, width, height, event.getActionMasked(),
                event.getButtonState(), event.getX(), event.getY())) return null;
        float h = event.getAxisValue(MotionEvent.AXIS_HSCROLL), v = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if (!Float.isFinite(h) || !Float.isFinite(v) || (h == 0 && v == 0)) return null;
        var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        if (!ownership.beginDirectRemoteInput(displayId, hit.generation)) return null;
        try {
            WindowSession ws = published.compositor.getDirectRemoteWindow(hit);
            if (ws == null || localImeActive) return null;
            synchronized (motionLock) {
                if (!activeMotions.isEmpty() || remoteInputHitMap.get() != published) return null;
                // Use the existing target-display wheel injection (including hover priming), not
                // another desktop MotionEvent. Both OpalCast and Moonlight share this entry.
                boolean accepted = injectWindowMotion(ws, MotionEvent.ACTION_SCROLL, event.getEventTime(),
                        event.getEventTime(), InputDevice.SOURCE_MOUSE, 0, 0, h, v,
                        new int[]{0}, new int[]{MotionEvent.TOOL_TYPE_MOUSE},
                        new float[]{hit.mapX(event.getX())}, new float[]{hit.mapY(event.getY())}, new float[]{0f});
                logInitialInputRoute(ws, "scroll", "remote-direct", accepted, lastMouseRouteLogMs);
                return accepted;
            }
        } finally { ownership.endSurface(); }
    }

    /** Supplemental native button edge: failure must not switch a working mouse stream to UHID.
     * The caller separately sends MOVE with the button state on the ordinary dispatch path. */
    public boolean tryNativeMouseButtonEdge(MotionEvent event, int displayId, String uniqueId, int width, int height) {
        if (event == null || displayId < 0 || !event.isFromSource(InputDevice.SOURCE_MOUSE) || dispatcher.isUsingUhid()) return false;
        int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_BUTTON_PRESS && action != MotionEvent.ACTION_BUTTON_RELEASE) return false;
        return dispatchToDisplay(event, displayId, uniqueId, width, height, false);
    }

    /** Direct display-targeted motion injection for remote OpalCast sessions (supports Display 0 for Mirror mode). */
    public boolean injectRawEventToDisplay(InputEvent ev, int displayId, String vdUniqueId, int dispW, int dispH) {
        if (ev == null || displayId < 0) return false;
        boolean isPassiveHover = false;
        if (ev instanceof MotionEvent) {
            MotionEvent me = (MotionEvent) ev;
            int masked = me.getActionMasked();
            if (masked == MotionEvent.ACTION_SCROLL) {
                Boolean direct = tryDirectRemoteScroll(me, displayId, dispW, dispH);
                if (direct != null) return direct;
            }
            if (masked == MotionEvent.ACTION_DOWN) invalidateRemoteInputForDisplay(displayId);
            isPassiveHover = MouseRoutingPolicy.isPassiveHoverAction(masked);
            if (isPassiveHover && dispatcher.isUsingUhid()) {
                return true;
            }
            if (displayId > 0 && masked == MotionEvent.ACTION_DOWN) {
                boolean isMouse = (me.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE;
                notifyDexInteraction(displayId, !isMouse);
            }
        }
        return dispatchToDisplay(ev, displayId, vdUniqueId, dispW, dispH, !isPassiveHover);
    }

    /** Direct display-targeted key injection for remote OpalCast sessions (supports Display 0 for Mirror mode). */
    public boolean injectRawKeyToDisplay(
            int displayId, String vdUniqueId, int dispW, int dispH, int action, int keyCode, int metaState) {
        return injectRawKeyToDisplay(displayId, vdUniqueId, dispW, dispH, action, keyCode, metaState, 0, false);
    }

    /** Direct display-targeted key injection with optional /dev/uhid physical keyboard routing. */
    public boolean injectRawKeyToDisplay(
            int displayId,
            String vdUniqueId,
            int dispW,
            int dispH,
            int action,
            int keyCode,
            int metaState,
            boolean preferPhysicalUhid) {
        return injectRawKeyToDisplay(
                displayId, vdUniqueId, dispW, dispH, action, keyCode, metaState, 0, preferPhysicalUhid);
    }

    /** Direct display-targeted key injection preserving repeat count and guarding Display 0 local IME focus. */
    public boolean injectRawKeyToDisplay(
            int displayId,
            String vdUniqueId,
            int dispW,
            int dispH,
            int action,
            int keyCode,
            int metaState,
            int repeatCount,
            boolean preferPhysicalUhid) {
        return injectRawKeyToDisplay(displayId, vdUniqueId, dispW, dispH, action, keyCode, metaState, repeatCount, preferPhysicalUhid, true);
    }

    /** Held-key releases/repeats target the original display without changing focus or keyboard ownership. */
    public boolean injectHeldKeyToDisplay(int displayId, String vdUniqueId, int dispW, int dispH,
            int action, int keyCode, int metaState, int repeatCount) {
        if (displayId < 0) return false;
        String current = services.getDisplayUniqueId(displayId);
        if (vdUniqueId != null && !vdUniqueId.isEmpty() && current != null && !current.isEmpty()
                && !vdUniqueId.equals(current)) return false;
        return injectRawKeyToDisplay(displayId, vdUniqueId, dispW, dispH, action, keyCode, metaState, repeatCount, false, false);
    }

    private boolean injectRawKeyToDisplay(int displayId, String vdUniqueId, int dispW, int dispH,
            int action, int keyCode, int metaState, int repeatCount, boolean preferPhysicalUhid, boolean focus) {
        if (displayId < 0) return false;
        if (focus && displayId > 0 && action == KeyEvent.ACTION_DOWN) {
            notifyDexInteraction(displayId, false);
        }
        if (focus && (displayId == 0 || MouseRoutingPolicy.shouldFocusWindowDisplayOnKeyInjection(localImeActive))) {
            services.focusDisplay(displayId);
        }
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(
                now, now, action, keyCode, Math.max(0, repeatCount), metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        boolean hasUid = displayId > 0 && vdUniqueId != null && !vdUniqueId.isEmpty();
        int backendMode = (config != null) ? config.getInputBackendMode() : 0;
        if (preferPhysicalUhid && MouseRoutingPolicy.shouldPreferUhidForPhysicalKey(backendMode, true, hasUid)) {
            if (injectKeyViaUhid(ev, displayId, vdUniqueId)) {
                return true;
            }
        }
        return dispatchToDisplay(ev, displayId, vdUniqueId, dispW, dispH);
    }

    public void releaseDisplayResources(int displayId) {
        releaseGuardedKeys(displayId);
        cancelLocalMotions(displayId);
        UhidInputDevice dev;
        UhidInputDevice kbdDev;
        synchronized (uhidLock) {
            dev = uhidByDisplay.remove(displayId);
            uhidBlockedUntilMs.remove(displayId);
            kbdDev = uhidKeyboardByDisplay.remove(displayId);
            uhidKbdBlockedUntilMs.remove(displayId);
        }
        if (dev != null) {
            dev.close();
        }
        if (kbdDev != null) {
            kbdDev.close();
        }
    }

    /** Closes all standalone keyboard-only UHID devices when no physical keyboard remains connected. */
    public void releasePhysicalKeyboardUhidDevices() {
        releaseGuardedKeys(-1);
        ArrayList<UhidInputDevice> kbds;
        synchronized (uhidLock) {
            uhidKbdBlockedUntilMs.clear();
            if (uhidKeyboardByDisplay.isEmpty()) return;
            kbds = new ArrayList<>(uhidKeyboardByDisplay.values());
            uhidKeyboardByDisplay.clear();
        }
        for (UhidInputDevice d : kbds) {
            d.close();
        }
    }

    public void releaseAllDisplays() {
        releaseGuardedKeys(-1);
        cancelLocalMotions(-1);
        ArrayList<UhidInputDevice> all = new ArrayList<>();
        synchronized (uhidLock) {
            uhidBlockedUntilMs.clear();
            uhidKbdBlockedUntilMs.clear();
            all.addAll(uhidByDisplay.values());
            all.addAll(uhidKeyboardByDisplay.values());
            uhidByDisplay.clear();
            uhidKeyboardByDisplay.clear();
        }
        for (UhidInputDevice d : all) {
            d.close();
        }
    }

    private boolean dispatchToDisplay(InputEvent ev, int displayId, String vdUniqueId, int dispW, int dispH) {
        return dispatcher.dispatch(ev, displayId, vdUniqueId, dispW, dispH, true);
    }

    private boolean dispatchToDisplay(
            InputEvent ev,
            int displayId,
            String vdUniqueId,
            int dispW,
            int dispH,
            boolean allowAutoUhidFallback) {
        return dispatcher.dispatch(ev, displayId, vdUniqueId, dispW, dispH, allowAutoUhidFallback);
    }

    private boolean injectViaUhid(InputEvent ev, int displayId, String vdUniqueId, int dispW, int dispH) {
        UhidInputDevice dev = ensureUhidDevice(displayId, vdUniqueId);
        return dev != null && dev.injectInputEvent(ev, Math.max(2, dispW), Math.max(2, dispH));
    }

    private boolean injectKeyViaUhid(KeyEvent ev, int displayId, String vdUniqueId) {
        UhidInputDevice dev = ensureUhidKeyboardDevice(displayId, vdUniqueId);
        return dev != null && dev.injectInputEvent(ev, 2, 2);
    }

    private UhidInputDevice ensureUhidKeyboardDevice(int displayId, String vdUniqueId) {
        boolean newlyOpened = false;
        UhidInputDevice dev;
        synchronized (uhidLock) {
            UhidInputDevice full = uhidByDisplay.get(displayId);
            if (full != null && full.isOpen() && sameUniqueId(full.getVdUniqueId(), vdUniqueId)) {
                return full;
            }
            dev = uhidKeyboardByDisplay.get(displayId);
            if (dev != null && dev.isOpen()) {
                if (sameUniqueId(dev.getVdUniqueId(), vdUniqueId)) {
                    return dev;
                }
                dev.close();
                uhidKeyboardByDisplay.remove(displayId);
            }
            Long blockedUntil = uhidKbdBlockedUntilMs.get(displayId);
            long nowMs = SystemClock.uptimeMillis();
            if (blockedUntil != null && nowMs < blockedUntil) {
                return null;
            }
            try {
                dev = UhidInputDevice.openKeyboardOnly(displayId, vdUniqueId, services.inputManager, services.iInputManager);
                uhidKeyboardByDisplay.put(displayId, dev);
                uhidKbdBlockedUntilMs.remove(displayId);
                newlyOpened = true;
            } catch (Exception e) {
                uhidKbdBlockedUntilMs.put(displayId, nowMs + UHID_RETRY_COOLDOWN_MS);
                System.err.println("OPALDESK_UHID_KBD_OPEN_WARN displayId=" + displayId + ": " + e.getMessage());
                return null;
            }
        }
        if (newlyOpened && Looper.myLooper() != Looper.getMainLooper()) {
            SystemClock.sleep(UHID_SETTLE_MS);
        }
        return dev;
    }

    private UhidInputDevice ensureUhidDevice(int displayId, String vdUniqueId) {
        boolean newlyOpened = false;
        UhidInputDevice dev;
        synchronized (uhidLock) {
            dev = uhidByDisplay.get(displayId);
            if (dev != null && dev.isOpen()) {
                if (sameUniqueId(dev.getVdUniqueId(), vdUniqueId)) {
                    return dev;
                }
                dev.close();
                uhidByDisplay.remove(displayId);
            }
            // Close any standalone keyboard-only UHID on this display before opening full UHID
            // so kbdPhys is never registered twice for the same displayId.
            UhidInputDevice prevKbd = uhidKeyboardByDisplay.remove(displayId);
            if (prevKbd != null) {
                prevKbd.close();
            }
            Long blockedUntil = uhidBlockedUntilMs.get(displayId);
            long nowMs = SystemClock.uptimeMillis();
            if (blockedUntil != null && nowMs < blockedUntil) {
                return null;
            }
            try {
                dev = UhidInputDevice.open(displayId, vdUniqueId, services.inputManager, services.iInputManager);
                uhidByDisplay.put(displayId, dev);
                uhidBlockedUntilMs.remove(displayId);
                newlyOpened = true;
            } catch (Exception e) {
                uhidBlockedUntilMs.put(displayId, nowMs + UHID_RETRY_COOLDOWN_MS);
                System.err.println("OPALDESK_UHID_OPEN_WARN displayId=" + displayId + ": " + e.getMessage());
                return null;
            }
        }
        if (newlyOpened && Looper.myLooper() != Looper.getMainLooper()) {
            SystemClock.sleep(UHID_SETTLE_MS);
        }
        return dev;
    }

    private static boolean sameUniqueId(String a, String b) {
        return (a == null && b == null) || (a != null && a.equals(b));
    }
}
