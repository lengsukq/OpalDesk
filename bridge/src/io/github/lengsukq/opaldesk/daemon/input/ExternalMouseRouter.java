package io.github.lengsukq.opaldesk.daemon.input;

import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Handler;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Daemon-level physical mouse & keyboard display router ({@code uid=2000},
 * {@code ASSOCIATE_INPUT_DEVICE_TO_DISPLAY}). Delegates low-level InputDevice discovery and
 * AOSP UniqueId/Port association binding to {@link ExternalMouseEventSynthesizer}.
 */
public final class ExternalMouseRouter {
    /** Callback notified whenever a physical Bluetooth/USB alphabetic keyboard connects or disconnects. */
    public interface PhysicalKeyboardListener {
        void onPhysicalKeyboardPresenceChanged(boolean connected);
    }

    interface DelayScheduler {
        void postDelayed(Runnable task, long delayMs);
        void removeCallbacks(Runnable task);
    }

    private static final class HandlerDelayScheduler implements DelayScheduler {
        private final Handler handler;

        HandlerDelayScheduler(Handler handler) {
            this.handler = handler;
        }

        @Override
        public void postDelayed(Runnable task, long delayMs) {
            handler.postDelayed(task, delayMs);
        }

        @Override
        public void removeCallbacks(Runnable task) {
            handler.removeCallbacks(task);
        }
    }

    static final long PHYSICAL_KBD_DISCONNECT_DEBOUNCE_MS = 3_000L;

    private final AndroidServices services;
    private final DaemonConfig config;
    private final Handler mainHandler;
    private final ExternalMouseEventSynthesizer synthesizer;
    private final DelayScheduler delayScheduler;
    private final Object lock = new Object();
    private final Map<String, ExternalMouseEventSynthesizer.BoundMouse> boundByKey = new HashMap<>();

    private volatile int activeExternalDisplayId = -1;
    private volatile String activeDisplayUniqueId = null;
    private volatile int activeDisplayPort = -1;
    private volatile int observedExternalDisplayId = -1;
    private volatile String observedExternalDisplayUniqueId = null;
    private volatile boolean comboKeyboardBoundToOuter = false;
    private volatile boolean remoteDesktopActive = false;
    private int imePolicyOverriddenDisplayId = -1;
    private int imePolicyOriginalValue = -1;
    private volatile boolean physicalKeyboardConnected = false;
    private volatile boolean externalTouchscreenConnected = false;
    private Runnable pendingKbdDisconnectRunnable = null;
    private volatile PhysicalKeyboardListener physicalKeyboardListener;
    private volatile Runnable externalImeContextListener;
    private volatile Runnable externalDisplayAddedListener;
    private volatile Runnable comboKeyboardStateListener;
    private volatile boolean localDesktopPinned = false;
    private volatile boolean listenersRegistered = false;

    private PlatformListeners platformListeners;

    public ExternalMouseRouter(AndroidServices services, DaemonConfig config, Handler mainHandler) {
        this(services, config, mainHandler, new ExternalMouseEventSynthesizer(services));
    }

    ExternalMouseRouter(
            AndroidServices services,
            DaemonConfig config,
            Handler mainHandler,
            ExternalMouseEventSynthesizer synthesizer) {
        this(
                services,
                config,
                mainHandler,
                synthesizer,
                (mainHandler != null) ? new HandlerDelayScheduler(mainHandler) : null);
    }

    ExternalMouseRouter(
            AndroidServices services,
            DaemonConfig config,
            Handler mainHandler,
            ExternalMouseEventSynthesizer synthesizer,
            DelayScheduler delayScheduler) {
        this.services = services;
        this.config = config;
        this.mainHandler = mainHandler;
        this.synthesizer = synthesizer;
        this.delayScheduler = delayScheduler;
    }

    public void setPhysicalKeyboardListener(PhysicalKeyboardListener listener) { this.physicalKeyboardListener = listener; }
    public void setExternalImeContextListener(Runnable listener) { this.externalImeContextListener = listener; }
    public void setExternalDisplayAddedListener(Runnable listener) { this.externalDisplayAddedListener = listener; }
    public void setComboKeyboardStateListener(Runnable listener) { this.comboKeyboardStateListener = listener; }

    public boolean hasPhysicalKeyboard() { return physicalKeyboardConnected; }
    public boolean hasExternalTouchscreen() { return externalTouchscreenConnected; }

    public boolean hasPhysicalExternalDisplay() {
        int extId = observedExternalDisplayId;
        String extUid = observedExternalDisplayUniqueId;
        return extId > 0 && (extUid == null || !extUid.startsWith("virtual:"));
    }

    public boolean hasComboKeyboardBoundToOuterDisplay() { return comboKeyboardBoundToOuter; }

    public void start() {
        if (listenersRegistered || services == null) return;
        listenersRegistered = true;
        synchronized (lock) {
            if (activeExternalDisplayId <= 0 && !localDesktopPinned) {
                synthesizer.sweepClearConnectedDeviceAssociations();
            }
            recoverExternalDisplayImePolicyFromPreviousCrashLocked();
        }
        refreshPhysicalKeyboardState(false);
        platformListeners = new PlatformListeners(this, services, mainHandler);
        platformListeners.register();
    }

    /**
     * Restores any physical external display {@code DisplayImePolicy} override persisted by a
     * previously crashed daemon and deletes the stale backup file.
     */
    public boolean recoverExternalDisplayImePolicyFromPreviousCrash() {
        synchronized (lock) {
            return recoverExternalDisplayImePolicyFromPreviousCrashLocked();
        }
    }

    private void onExternalDisplayRemoved(int displayId) {
        if (displayId > 0 && (displayId == activeExternalDisplayId || displayId == observedExternalDisplayId)) {
            System.out.println("OPALDESK_MOUSE_EXT_DISPLAY_REMOVED id=" + displayId + " -> returning mouse to Display 0");
            boolean prevPhysicalExt = hasPhysicalExternalDisplay();
            synchronized (lock) {
                if (displayId == activeExternalDisplayId) {
                    activeExternalDisplayId = -1;
                    activeDisplayUniqueId = null;
                    activeDisplayPort = -1;
                }
                if (displayId == observedExternalDisplayId) {
                    observedExternalDisplayId = -1;
                    observedExternalDisplayUniqueId = null;
                }
                if (displayId == imePolicyOverriddenDisplayId) {
                    imePolicyOverriddenDisplayId = -1;
                    imePolicyOriginalValue = -1;
                    deleteExtImePolicyBackupQuietlyLocked();
                }
            }
            resyncBindings();
            if (prevPhysicalExt != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
            if (services != null && !localDesktopPinned && !remoteDesktopActive
                    && !hasPhysicalExternalDisplay()) services.restoreDefaultDisplayTopFocus();
        }
    }

    private void onExternalDisplayAdded(int displayId) {
        if (displayId <= 0) return;
        String uid = synthesizer.getDisplayUniqueId(displayId);
        if (uid != null && uid.startsWith("virtual:")) return;
        Runnable listener = this.externalDisplayAddedListener;
        if (listener != null) listener.run();
    }

    private static final long INPUT_TOPOLOGY_DEBOUNCE_MS = 150L;
    private final Runnable debouncedTopologyResync = () -> {
        if (!listenersRegistered) return;
        refreshPhysicalKeyboardState(true);
        resyncBindings();
    };

    private void onInputTopologyChanged() {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(debouncedTopologyResync);
            mainHandler.postDelayed(debouncedTopologyResync, INPUT_TOPOLOGY_DEBOUNCE_MS);
        } else {
            refreshPhysicalKeyboardState(true);
            resyncBindings();
        }
    }

    public void shutdown() {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(debouncedTopologyResync);
        }
        Runnable pendingDisconnect;
        synchronized (lock) {
            pendingDisconnect = clearPendingKbdDisconnectLocked();
        }
        if (pendingDisconnect != null && delayScheduler != null) {
            delayScheduler.removeCallbacks(pendingDisconnect);
        }
        localDesktopPinned = false;
        remoteDesktopActive = false;
        unbindAllInternal(true, true);
        if (services != null && !remoteDesktopActive) {
            services.restoreDefaultDisplayTopFocus();
        }
        if (!listenersRegistered || services == null) return;
        listenersRegistered = false;
        if (platformListeners != null) {
            platformListeners.unregister();
            platformListeners = null;
        }
    }

    private static final class PlatformListeners {
        private final ExternalMouseRouter owner;
        private final AndroidServices services;
        private final Handler mainHandler;
        private InputManager.InputDeviceListener inputListener;
        private DisplayManager.DisplayListener displayListener;

        PlatformListeners(ExternalMouseRouter owner, AndroidServices services, Handler mainHandler) {
            this.owner = owner;
            this.services = services;
            this.mainHandler = mainHandler;
        }

        void register() {
            if (services.inputManager != null) {
                inputListener = new InputManager.InputDeviceListener() {
                    @Override public void onInputDeviceAdded(int deviceId) { owner.onInputTopologyChanged(); }
                    @Override public void onInputDeviceRemoved(int deviceId) { owner.onInputTopologyChanged(); }
                    @Override public void onInputDeviceChanged(int deviceId) { owner.onInputTopologyChanged(); }
                };
                try {
                    services.inputManager.registerInputDeviceListener(inputListener, mainHandler);
                } catch (RuntimeException e) {
                    System.err.println("OPALDESK_MOUSE_LISTENER_WARN: " + e.getMessage());
                }
            }
            if (services.displayManager != null) {
                displayListener = new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int displayId) { owner.onExternalDisplayAdded(displayId); }
                    @Override public void onDisplayChanged(int displayId) {}
                    @Override public void onDisplayRemoved(int displayId) { owner.onExternalDisplayRemoved(displayId); }
                };
                try {
                    services.displayManager.registerDisplayListener(displayListener, mainHandler);
                } catch (RuntimeException e) {
                    System.err.println("OPALDESK_MOUSE_DISP_LISTENER_WARN: " + e.getMessage());
                }
            }
        }

        void unregister() {
            if (services.inputManager != null && inputListener != null) {
                try { services.inputManager.unregisterInputDeviceListener(inputListener); } catch (RuntimeException ignored) {}
            }
            if (services.displayManager != null && displayListener != null) {
                try { services.displayManager.unregisterDisplayListener(displayListener); } catch (RuntimeException ignored) {}
            }
        }
    }

    public int setMouseTarget(int targetMode, int externalDisplayId) {
        if (targetMode == BridgeProtocol.MOUSE_TARGET_PIN_LOCAL_DISPLAY0) {
            localDesktopPinned = true;
            refreshPhysicalKeyboardState(true);
            return resyncBindings(false);
        }
        if (targetMode == BridgeProtocol.MOUSE_TARGET_UNPIN_LOCAL_DISPLAY0) {
            localDesktopPinned = false;
            int bound = resyncBindings(false);
            if (services != null && !hasPhysicalExternalDisplay()
                    && MouseRoutingPolicy.shouldRestoreDefaultDisplayFocusOnLocalExit(
                    false, getBoundDisplayId(), remoteDesktopActive)) {
                services.restoreDefaultDisplayTopFocus();
            }
            return bound;
        }
        if (targetMode == BridgeProtocol.MOUSE_TARGET_RELEASE_EXTERNAL) {
            releaseToLocal();
            return 0;
        }

        config.setMouseTargetMode(targetMode);
        String uniqueId = (externalDisplayId > 0) ? synthesizer.getDisplayUniqueId(externalDisplayId) : null;
        int physPort = (externalDisplayId > 0) ? synthesizer.getDisplayPhysicalPort(externalDisplayId) : -1;
        boolean prevPhysicalExt = hasPhysicalExternalDisplay();

        synchronized (lock) {
            if (externalDisplayId > 0) {
                observedExternalDisplayId = externalDisplayId;
                observedExternalDisplayUniqueId = uniqueId;
            } else {
                observedExternalDisplayId = -1;
                observedExternalDisplayUniqueId = null;
            }
        }
        refreshPhysicalKeyboardState(true);

        if (targetMode != BridgeProtocol.MOUSE_TARGET_EXTERNAL || externalDisplayId <= 0) {
            synchronized (lock) {
                activeExternalDisplayId = -1;
                activeDisplayUniqueId = null;
                activeDisplayPort = -1;
                syncExternalDisplayImePolicyLocked();
            }
            int bound = resyncBindings(true);
            if (prevPhysicalExt != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
            if (services != null && !localDesktopPinned) services.restoreDefaultDisplayTopFocus();
            return bound;
        }
        if ((uniqueId == null || uniqueId.isEmpty()) && physPort < 0) {
            System.err.println("OPALDESK_MOUSE_ROUTE_SKIP no uniqueId/port for displayId=" + externalDisplayId);
            synchronized (lock) {
                activeExternalDisplayId = -1;
                activeDisplayUniqueId = null;
                activeDisplayPort = -1;
                syncExternalDisplayImePolicyLocked();
            }
            int bound = resyncBindings(true);
            if (prevPhysicalExt != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
            return bound;
        }
        synchronized (lock) {
            activeExternalDisplayId = externalDisplayId;
            activeDisplayUniqueId = uniqueId;
            activeDisplayPort = physPort;
            syncExternalDisplayImePolicyLocked();
        }
        int bound = resyncBindings(true);
        if (prevPhysicalExt != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
        return bound;
    }

    public void releaseToLocal() {
        boolean prevPhysicalExt = hasPhysicalExternalDisplay();
        localDesktopPinned = false;
        synchronized (lock) {
            activeExternalDisplayId = -1;
            activeDisplayUniqueId = null;
            activeDisplayPort = -1;
            observedExternalDisplayId = -1;
            observedExternalDisplayUniqueId = null;
            restoreExternalDisplayImePolicyLocked();
        }
        resyncBindings();
        synthesizer.sweepClearConnectedDeviceAssociations();
        if (prevPhysicalExt != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
        if (services != null && !remoteDesktopActive) services.restoreDefaultDisplayTopFocus();
    }

    public void setRemoteDesktopActive(boolean active) {
        boolean changed;
        synchronized (lock) {
            changed = (remoteDesktopActive != active);
            remoteDesktopActive = active;
        }
        if (changed) resyncBindings();
    }

    public boolean isLocalDesktopPinned() { return localDesktopPinned; }

    public int getBoundMouseCount() {
        synchronized (lock) {
            int extCount = 0;
            for (ExternalMouseEventSynthesizer.BoundMouse bm : boundByKey.values()) {
                if (bm.isMouse && bm.targetDisplayId > 0) extCount++;
            }
            return extCount;
        }
    }

    public int getBoundDisplayId() {
        synchronized (lock) {
            for (ExternalMouseEventSynthesizer.BoundMouse bm : boundByKey.values()) {
                if (bm.isMouse && bm.targetDisplayId > 0) return bm.targetDisplayId;
            }
            return -1;
        }
    }

    public boolean isHostMouseDisplayAnchored() {
        synchronized (lock) {
            if (localDesktopPinned || activeExternalDisplayId > 0) return true;
            for (ExternalMouseEventSynthesizer.BoundMouse bm : boundByKey.values()) {
                if (bm.isMouse && bm.targetDisplayId >= 0) return true;
            }
            return false;
        }
    }

    public int getConnectedMouseCount() { return synthesizer.getConnectedMouseCount(); }

    public boolean applyHardwarePointerSpeed(float sensitivity) {
        if (services == null) return false;
        return services.setHardwarePointerSpeed(mapSensitivityToAndroidPointerSpeed(sensitivity));
    }

    public static boolean shouldRouteDevice(String name, int sources, boolean isVirtual, boolean isExternal) {
        return MouseRoutingPolicy.shouldRouteDevice(name, sources, isVirtual, isExternal);
    }

    public static boolean shouldRouteDevice(
            String name, int sources, int keyboardType, boolean isVirtual, boolean isExternal) {
        return MouseRoutingPolicy.shouldRouteDevice(name, sources, keyboardType, isVirtual, isExternal);
    }

    public static int mapSensitivityToAndroidPointerSpeed(float sensitivity) {
        return MouseRoutingPolicy.mapSensitivityToAndroidPointerSpeed(sensitivity);
    }

    private int resyncBindings() {
        return resyncBindings(false);
    }

    private int resyncBindings(boolean forceRebind) {
        if (!synthesizer.isReady()) return 0;
        int boundMouseCount;
        boolean prevComboOuter, nextComboOuter;
        synchronized (lock) {
            prevComboOuter = comboKeyboardBoundToOuter;
            int outerDisplayId = -1;
            String outerUniqueId = null;
            int outerPort = -1;

            boolean routeExternal = MouseRoutingPolicy.shouldRoutePhysicalPeripheralsToDisplay(
                    config.getMouseTargetMode(), activeExternalDisplayId, activeDisplayUniqueId, activeDisplayPort);
            boolean pinDisplay0 = !routeExternal && MouseRoutingPolicy.shouldPinPhysicalMiceToDisplay0(
                    localDesktopPinned, remoteDesktopActive, observedExternalDisplayId > 0, config.getMouseTargetMode());
            if (routeExternal) {
                outerDisplayId = activeExternalDisplayId;
                outerUniqueId = activeDisplayUniqueId;
                outerPort = activeDisplayPort;
            } else if (pinDisplay0) {
                String d0Uid = synthesizer.getDisplayUniqueId(android.view.Display.DEFAULT_DISPLAY);
                int d0Port = synthesizer.getDisplayPhysicalPort(android.view.Display.DEFAULT_DISPLAY);
                if ((d0Uid != null && !d0Uid.isEmpty()) || d0Port >= 0) {
                    outerDisplayId = android.view.Display.DEFAULT_DISPLAY;
                    outerUniqueId = d0Uid;
                    outerPort = d0Port;
                }
            }

            if (outerDisplayId < 0) {
                unbindLocked();
                nextComboOuter = comboKeyboardBoundToOuter;
                boundMouseCount = 0;
            } else {
                ExternalMouseEventSynthesizer.CandidateScanResult scan;
                try {
                    scan = synthesizer.scanCandidateDevices();
                } catch (RuntimeException e) {
                    return getBoundMouseCount();
                }
                Set<String> stillPresentKeys = new HashSet<>();
                boolean sawComboKbdOnOuter = false;
                for (Map.Entry<String, ExternalMouseEventSynthesizer.CandidateDevice> entry : scan.candidatesByKey.entrySet()) {
                    String key = entry.getKey();
                    ExternalMouseEventSynthesizer.CandidateDevice cand = entry.getValue();
                    if (!MouseRoutingPolicy.shouldAssociateDeviceToOuterDisplay(cand.isMouse, cand.isWindowKbd)) {
                        continue;
                    }

                    stillPresentKeys.add(key);
                    ExternalMouseEventSynthesizer.BoundMouse existing = boundByKey.get(key);
                    boolean sameTarget = existing != null
                            && existing.isMouse == cand.isMouse
                            && existing.targetDisplayId == outerDisplayId
                            && ((outerUniqueId == null && existing.displayUniqueId == null)
                                    || (outerUniqueId != null && outerUniqueId.equals(existing.displayUniqueId)));
                    if (sameTarget && !forceRebind) {
                        if (cand.isMouse && cand.keyboardType == MouseRoutingPolicy.KEYBOARD_TYPE_ALPHABETIC) {
                            sawComboKbdOnOuter = true;
                        }
                        continue;
                    }
                    if (existing != null) {
                        synthesizer.unbindSingle(existing);
                        boundByKey.remove(key);
                    }
                    int kind = synthesizer.bindSingle(cand.descriptor, cand.location, outerUniqueId, outerPort);
                    if (kind > 0) {
                        if (cand.isMouse && cand.keyboardType == MouseRoutingPolicy.KEYBOARD_TYPE_ALPHABETIC) {
                            sawComboKbdOnOuter = true;
                        }
                        boundByKey.put(key, new ExternalMouseEventSynthesizer.BoundMouse(
                                cand.descriptor, cand.location, kind, outerDisplayId,
                                outerUniqueId, cand.isMouse));
                        System.out.println("OPALDESK_MOUSE_ROUTED name=" + cand.name
                                + " displayId=" + outerDisplayId + " uniqueId=" + outerUniqueId
                                + " kind=" + kind + " src=0x" + Integer.toHexString(cand.sources)
                                + " kbdType=" + cand.keyboardType + " dedMouse=" + scan.hasDedicatedMouse);
                    }
                }

                ArrayList<String> staleKeys = new ArrayList<>();
                for (String k : boundByKey.keySet()) {
                    if (!stillPresentKeys.contains(k)) staleKeys.add(k);
                }
                for (String stale : staleKeys) {
                    ExternalMouseEventSynthesizer.BoundMouse bm = boundByKey.remove(stale);
                    if (bm != null) synthesizer.unbindSingle(bm);
                }

                comboKeyboardBoundToOuter = sawComboKbdOnOuter;
                nextComboOuter = sawComboKbdOnOuter;
                boundMouseCount = getBoundMouseCount();
            }
        }
        if (prevComboOuter != nextComboOuter) {
            Runnable listener = this.comboKeyboardStateListener;
            if (listener != null) {
                try { listener.run(); } catch (RuntimeException ignored) {}
            }
        }
        return boundMouseCount;
    }

    void refreshPhysicalKeyboardState(boolean notifyListener) {
        int mask = synthesizer.detectHardwareInputFlags();
        boolean kbdDetected = (mask & 1) != 0;
        boolean touchDetected = (mask & 2) != 0;
        boolean kbdChanged = false;
        boolean touchChanged;
        Runnable taskToSchedule = null;
        Runnable taskToCancel = null;
        synchronized (lock) {
            touchChanged = (touchDetected != externalTouchscreenConnected);
            externalTouchscreenConnected = touchDetected;
            if (kbdDetected) {
                taskToCancel = clearPendingKbdDisconnectLocked();
                if (!physicalKeyboardConnected) {
                    physicalKeyboardConnected = true;
                    kbdChanged = true;
                }
            } else if (physicalKeyboardConnected) {
                if (delayScheduler != null && notifyListener) {
                    if (pendingKbdDisconnectRunnable == null) {
                        final Runnable disconnectTask = new Runnable() {
                            @Override
                            public void run() {
                                commitDebouncedKbdDisconnect(this);
                            }
                        };
                        pendingKbdDisconnectRunnable = disconnectTask;
                        taskToSchedule = disconnectTask;
                    }
                } else {
                    taskToCancel = clearPendingKbdDisconnectLocked();
                    physicalKeyboardConnected = false;
                    kbdChanged = true;
                }
            }
            syncExternalDisplayImePolicyLocked();
        }
        if (taskToCancel != null && delayScheduler != null) {
            delayScheduler.removeCallbacks(taskToCancel);
        }
        if (taskToSchedule != null) {
            delayScheduler.postDelayed(taskToSchedule, PHYSICAL_KBD_DISCONNECT_DEBOUNCE_MS);
        }
        if (kbdChanged) {
            emitPhysicalKeyboardStateChanged(kbdDetected, notifyListener);
        }
        if (touchChanged) {
            System.out.println("OPALDESK_EXTERNAL_TOUCH_STATE connected=" + touchDetected);
            if (notifyListener) notifyExternalImeContextChanged();
        }
    }

    private Runnable clearPendingKbdDisconnectLocked() {
        Runnable pending = pendingKbdDisconnectRunnable;
        pendingKbdDisconnectRunnable = null;
        return pending;
    }

    private void commitDebouncedKbdDisconnect(Runnable task) {
        int mask = synthesizer.detectHardwareInputFlags();
        boolean kbdDetected = (mask & 1) != 0;
        boolean touchDetected = (mask & 2) != 0;
        boolean kbdChanged = false;
        boolean touchChanged;
        synchronized (lock) {
            if (pendingKbdDisconnectRunnable != task) {
                return;
            }
            pendingKbdDisconnectRunnable = null;
            touchChanged = (touchDetected != externalTouchscreenConnected);
            externalTouchscreenConnected = touchDetected;
            if (kbdDetected) {
                syncExternalDisplayImePolicyLocked();
            } else if (physicalKeyboardConnected) {
                physicalKeyboardConnected = false;
                kbdChanged = true;
                syncExternalDisplayImePolicyLocked();
            }
        }
        if (kbdChanged) {
            emitPhysicalKeyboardStateChanged(false, true);
        }
        if (touchChanged) {
            System.out.println("OPALDESK_EXTERNAL_TOUCH_STATE connected=" + touchDetected);
            notifyExternalImeContextChanged();
        }
    }

    private void emitPhysicalKeyboardStateChanged(boolean connected, boolean notifyListener) {
        System.out.println("OPALDESK_PHYSICAL_KBD_STATE connected=" + connected);
        if (notifyListener) {
            PhysicalKeyboardListener listener = physicalKeyboardListener;
            if (listener != null) {
                try { listener.onPhysicalKeyboardPresenceChanged(connected); } catch (RuntimeException ignored) {}
            }
        }
    }

    private void notifyExternalImeContextChanged() {
        Runnable listener = externalImeContextListener;
        if (listener != null) {
            try { listener.run(); } catch (RuntimeException ignored) {}
        }
    }

    public void resyncExternalDisplayImePolicy() {
        synchronized (lock) {
            syncExternalDisplayImePolicyLocked();
        }
        resyncBindings();
    }

    private void syncExternalDisplayImePolicyLocked() {
        int extId = observedExternalDisplayId;
        String extUid = observedExternalDisplayUniqueId;
        boolean isPhysicalExternal = extId > 0 && (extUid == null || !extUid.startsWith("virtual:"));
        int dexImeMode = (config != null) ? config.getDexImeDisplayMode() : BridgeProtocol.DEX_IME_DISPLAY_AUTO;
        boolean wantLocal = MouseRoutingPolicy.shouldForcePhysicalExternalDisplayLocalIme(
                isPhysicalExternal, physicalKeyboardConnected, externalTouchscreenConnected, dexImeMode);
        int desiredTarget = wantLocal ? extId : -1;
        if (desiredTarget == imePolicyOverriddenDisplayId) return;
        restoreExternalDisplayImePolicyLocked();
        if (desiredTarget > 0) {
            int prior = synthesizer.getDisplayImePolicy(desiredTarget);
            if (prior == BridgeProtocol.DISPLAY_IME_POLICY_LOCAL) return;
            int restoreValue = (prior >= 0) ? prior : BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
            writeExtImePolicyBackupLocked(desiredTarget, restoreValue);
            if (synthesizer.setDisplayImePolicy(desiredTarget, BridgeProtocol.DISPLAY_IME_POLICY_LOCAL)) {
                imePolicyOverriddenDisplayId = desiredTarget;
                imePolicyOriginalValue = restoreValue;
                System.out.println("OPALDESK_EXT_DISPLAY_IME_POLICY displayId=" + desiredTarget
                        + " policy=LOCAL mode=" + dexImeMode
                        + " extTouch=" + externalTouchscreenConnected
                        + " prior=" + imePolicyOriginalValue);
            } else {
                deleteExtImePolicyBackupQuietlyLocked();
            }
        }
    }

    private void restoreExternalDisplayImePolicyLocked() {
        int dispId = imePolicyOverriddenDisplayId;
        int orig = imePolicyOriginalValue;
        imePolicyOverriddenDisplayId = -1;
        imePolicyOriginalValue = -1;
        if (dispId > 0 && orig >= 0) {
            boolean ok = synthesizer.setDisplayImePolicy(dispId, orig);
            System.out.println("OPALDESK_EXT_DISPLAY_IME_POLICY_RESTORED displayId=" + dispId
                    + " policy=" + orig + " ok=" + ok);
        }
        deleteExtImePolicyBackupQuietlyLocked();
    }

    private boolean recoverExternalDisplayImePolicyFromPreviousCrashLocked() {
        File file = getExtImePolicyBackupFile();
        if (file == null || !file.isFile()) return false;
        int savedDisplayId = -1;
        int savedPolicy = -1;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String ln;
            while ((ln = br.readLine()) != null) {
                int eq = ln.indexOf('=');
                if (eq <= 0) continue;
                String k = ln.substring(0, eq).trim();
                String v = ln.substring(eq + 1).trim();
                try {
                    if ("displayId".equals(k)) savedDisplayId = Integer.parseInt(v);
                    else if ("originalPolicy".equals(k)) savedPolicy = Integer.parseInt(v);
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException e) {
            System.err.println("OPALDESK_EXT_IME_POLICY_BACKUP_LOAD_WARN: " + e.getMessage());
        }
        deleteExtImePolicyBackupQuietlyLocked();
        if (savedDisplayId <= 0 || savedPolicy < 0) return false;
        boolean ok = synthesizer.setDisplayImePolicy(savedDisplayId, savedPolicy);
        System.out.println("OPALDESK_EXT_DISPLAY_IME_POLICY_RECOVERED displayId=" + savedDisplayId
                + " policy=" + savedPolicy + " ok=" + ok);
        return true;
    }

    private File getExtImePolicyBackupFile() {
        return (config != null) ? config.getExtImePolicyBackupFile() : null;
    }

    private void writeExtImePolicyBackupLocked(int displayId, int originalPolicy) {
        File file = getExtImePolicyBackupFile();
        if (file == null || displayId <= 0 || originalPolicy < 0) return;
        String content = "displayId=" + displayId + "\noriginalPolicy=" + originalPolicy + "\n";
        try {
            AtomicFiles.writeAtomicUtf8(file, content, AtomicFiles.MODE_OWNER_RW);
        } catch (IOException e) {
            System.err.println("OPALDESK_EXT_IME_POLICY_BACKUP_SAVE_WARN: " + e.getMessage());
        }
    }

    private void deleteExtImePolicyBackupQuietlyLocked() {
        File file = getExtImePolicyBackupFile();
        if (file != null && file.exists() && !file.delete()) {
            System.err.println("OPALDESK_EXT_IME_POLICY_BACKUP_DELETE_WARN path=" + file.getAbsolutePath());
        }
    }

    private void unbindAllInternal(boolean clearDisplay, boolean sweepSystemDevices) {
        synchronized (lock) {
            unbindLocked();
            if (sweepSystemDevices) synthesizer.sweepClearConnectedDeviceAssociations();
            if (clearDisplay) {
                activeExternalDisplayId = -1;
                activeDisplayUniqueId = null;
                activeDisplayPort = -1;
                observedExternalDisplayId = -1;
                observedExternalDisplayUniqueId = null;
                restoreExternalDisplayImePolicyLocked();
            }
        }
    }

    private void unbindLocked() {
        comboKeyboardBoundToOuter = false;
        if (boundByKey.isEmpty()) return;
        for (ExternalMouseEventSynthesizer.BoundMouse bm : boundByKey.values()) {
            synthesizer.unbindSingle(bm);
        }
        boundByKey.clear();
        System.out.println("OPALDESK_MOUSE_RETURNED_LOCAL");
    }
}
