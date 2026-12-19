package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.contract.InputContract;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Handler;

import io.github.lengsukq.opaldesk.daemon.config.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.contract.DisplayContract;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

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

    /** Settings diagnostics only; a successful native call is not proof of a verified target. */
    String describeBinding(String descriptor, Integer actual) {
        if (descriptor == null) return "system";
        synchronized (lock) {
            ExternalMouseEventSynthesizer.BoundMouse bound = boundByKey.get(descriptor);
            if (bound == null) return "system";
            String method = bound.bindKind == 1 ? "descriptor" : "port";
            String verified = actual == null ? "unverified" :
                    (actual == bound.targetDisplayId ? "verified" : "mismatch");
            return method + " / target " + bound.targetDisplayId + " / " + verified;
        }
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
    final ExternalMouseEventSynthesizer synthesizer;
    final DelayScheduler delayScheduler;
    final Object lock = new Object();
    final Map<String, ExternalMouseEventSynthesizer.BoundMouse> boundByKey = new HashMap<>();

    volatile int activeExternalDisplayId = -1;
    volatile String activeDisplayUniqueId = null;
    volatile int activeDisplayPort = -1;
    volatile int observedExternalDisplayId = -1;
    private volatile String observedExternalDisplayUniqueId = null;
    volatile boolean comboKeyboardBoundToOuter = false;
    volatile boolean remoteDesktopActive = false;
    private int imePolicyOverriddenDisplayId = -1;
    private int imePolicyOriginalValue = -1;
    volatile boolean physicalKeyboardConnected = false;
    volatile boolean externalTouchscreenConnected = false;
    Runnable pendingKbdDisconnectRunnable = null;
    private volatile PhysicalKeyboardListener physicalKeyboardListener;
    private volatile Runnable externalImeContextListener;
    private volatile Runnable externalDisplayAddedListener;
    volatile Runnable comboKeyboardStateListener;
    volatile boolean localDesktopPinned = false;
    boolean absoluteCompatibility;
    boolean absolutePenExternal = true;
    boolean absoluteTouchExternal;
    volatile java.util.function.BooleanSupplier nativeRoutingActive = () -> true;
    volatile Runnable peripheralRoutingListener;
    volatile java.util.function.BooleanSupplier globalRoutingActive = () -> false;
    private volatile java.util.function.BooleanSupplier skipLegacySweep = () -> false;
    volatile java.util.function.Predicate<String> protectedDescriptor = descriptor -> false;
    private volatile boolean listenersRegistered = false;
    private volatile int temporaryMouseTargetMode = -1;
    private Runnable pendingMouseTargetRestore;
    private long mouseTargetGeneration;

    private PlatformListeners platformListeners;
    final MouseCrossingLease crossing = new MouseCrossingLease(this);
    private final GlobalMouseCrossingMonitor globalCrossing;

    boolean crossingAllowed(int external) {
        return external > 0 && external == observedExternalDisplayId && hasPhysicalExternalDisplay()
                && !localDesktopPinned && !remoteDesktopActive && temporaryMouseTargetMode < 0
                && !globalRoutingActive.getAsBoolean();
    }

    public synchronized int crossMouse(int external, int id, String key, int source, boolean castActive) {
        synchronized (lock) {
            return crossing.request(external, id, key, source, castActive);
        }
    }

    public synchronized boolean configureGlobalMouseCrossing(
            boolean enabled,
            int external,
            int id,
            String key,
            int side,
            int hostW,
            int hostH,
            int extW,
            int extH,
            int offsetPx,
            boolean castActive) {
        if (!enabled) {
            globalCrossing.stop();
            return false;
        }
        return globalCrossing.startOrUpdate(
                external, id, key, side, hostW, hostH, extW, extH, offsetPx, castActive);
    }

    public void clearMouseCrossing() {
        globalCrossing.stop();
        synchronized (lock) { crossing.restore(); }
    }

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
        this.globalCrossing = new GlobalMouseCrossingMonitor(this, services);
        this.config = config;
        this.mainHandler = mainHandler;
        this.synthesizer = synthesizer;
        this.delayScheduler = delayScheduler;
    }

    public void setPhysicalKeyboardListener(PhysicalKeyboardListener listener) { this.physicalKeyboardListener = listener; }
    public void setExternalImeContextListener(Runnable listener) { this.externalImeContextListener = listener; }
    public void setExternalDisplayAddedListener(Runnable listener) { this.externalDisplayAddedListener = listener; }
    public void setNativeRoutingActiveSupplier(java.util.function.BooleanSupplier supplier) {
        nativeRoutingActive = supplier;
    }
    public void setPeripheralRoutingListener(Runnable listener) { peripheralRoutingListener = listener; }
    public void setGlobalRoutingOwnership(java.util.function.BooleanSupplier active,
            java.util.function.BooleanSupplier skipLegacySweep,
            java.util.function.Predicate<String> protectedDescriptor) {
        globalRoutingActive = active;
        this.skipLegacySweep = skipLegacySweep;
        this.protectedDescriptor = protectedDescriptor;
    }

    public void refreshPeripheralOwnership() { resyncBindings(false); }
    public boolean isNativeRoutingSuspended() {
        return localDesktopPinned || remoteDesktopActive
                || temporaryMouseTargetMode == InputContract.MOUSE_TARGET_LOCAL;
    }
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
                sweepLegacyAssociations();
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

    private synchronized void onExternalDisplayRemoved(int displayId) {
        if (displayId > 0 && (displayId == activeExternalDisplayId || displayId == observedExternalDisplayId)) {
            cancelTemporaryMouseTarget();
            globalCrossing.stop();
            synchronized (lock) { crossing.forget(); }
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

    private synchronized void onExternalDisplayAdded(int displayId) {
        if (displayId <= 0) return;
        String uid = synthesizer.getDisplayUniqueId(displayId);
        if (MouseRoutingPolicy.isVirtualCastDisplayUniqueId(uid)) return;
        int port = synthesizer.getDisplayPhysicalPort(displayId);
        if ((uid == null || uid.isEmpty()) && port < 0) return;
        boolean wasPhysical = hasPhysicalExternalDisplay();
        synchronized (lock) {
            // Do not replace an explicitly active external target with a different monitor.
            if (activeExternalDisplayId <= 0 || activeExternalDisplayId == displayId) {
                observedExternalDisplayId = displayId;
                observedExternalDisplayUniqueId = uid;
            }
            if (MouseRoutingPolicy.shouldAdoptAddedDisplay(getEffectiveMouseTargetMode(),
                    activeExternalDisplayId, displayId, uid, port, localDesktopPinned, remoteDesktopActive)) {
                activeExternalDisplayId = displayId;
                activeDisplayUniqueId = uid;
                activeDisplayPort = port;
            }
        }
        // Use existing policy: LOCAL, remote and native routing retain their ownership.
        resyncBindings();
        if (wasPhysical != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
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

    public synchronized void shutdown() {
        cancelTemporaryMouseTarget();
        globalCrossing.stop();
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
        return setMouseTarget(targetMode, externalDisplayId, true);
    }

    public int getEffectiveMouseTargetMode() {
        int temporary = temporaryMouseTargetMode;
        return temporary >= 0 ? temporary : config.getMouseTargetMode();
    }

    public synchronized int setMouseTarget(int targetMode, int externalDisplayId, boolean persist) {
        if (!persist || externalDisplayId != observedExternalDisplayId || targetMode != getEffectiveMouseTargetMode()) {
            globalCrossing.stop();
            synchronized (lock) { crossing.forget(); }
        }
        if (targetMode == InputContract.MOUSE_TARGET_PIN_LOCAL_DISPLAY0) {
            localDesktopPinned = true;
            refreshPhysicalKeyboardState(true);
            return resyncBindings(false);
        }
        if (targetMode == InputContract.MOUSE_TARGET_UNPIN_LOCAL_DISPLAY0) {
            localDesktopPinned = false;
            int bound = resyncBindings(false);
            if (services != null && !hasPhysicalExternalDisplay()
                    && MouseRoutingPolicy.shouldRestoreDefaultDisplayFocusOnLocalExit(
                    false, getBoundDisplayId(), remoteDesktopActive)) {
                services.restoreDefaultDisplayTopFocus();
            }
            return bound;
        }
        if (targetMode == InputContract.MOUSE_TARGET_RELEASE_EXTERNAL) {
            releaseToLocal();
            return 0;
        }

        cancelTemporaryMouseTarget();
        if (persist) {
            config.setMouseTargetMode(targetMode);
        } else {
            temporaryMouseTargetMode = targetMode;
            if (delayScheduler != null) {
                long generation = mouseTargetGeneration;
                pendingMouseTargetRestore = () -> {
                    synchronized (ExternalMouseRouter.this) {
                        if (temporaryMouseTargetMode < 0 || generation != mouseTargetGeneration) return;
                        setMouseTarget(config.getMouseTargetMode(), externalDisplayId, true);
                    }
                };
                delayScheduler.postDelayed(pendingMouseTargetRestore, 120_000L);
            }
        }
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

        if (targetMode != InputContract.MOUSE_TARGET_EXTERNAL || externalDisplayId <= 0) {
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

    private void cancelTemporaryMouseTarget() {
        mouseTargetGeneration++;
        temporaryMouseTargetMode = -1;
        if (pendingMouseTargetRestore != null && delayScheduler != null) {
            delayScheduler.removeCallbacks(pendingMouseTargetRestore);
        }
        pendingMouseTargetRestore = null;
    }

    public synchronized void releaseToLocal() {
        cancelTemporaryMouseTarget();
        globalCrossing.stop();
        boolean prevPhysicalExt = hasPhysicalExternalDisplay();
        localDesktopPinned = false;
        synchronized (lock) {
            crossing.forget();
            activeExternalDisplayId = -1;
            activeDisplayUniqueId = null;
            activeDisplayPort = -1;
            observedExternalDisplayId = -1;
            observedExternalDisplayUniqueId = null;
            restoreExternalDisplayImePolicyLocked();
        }
        resyncBindings();
        sweepLegacyAssociations();
        if (prevPhysicalExt != hasPhysicalExternalDisplay()) notifyExternalImeContextChanged();
        if (services != null && !remoteDesktopActive) services.restoreDefaultDisplayTopFocus();
    }

    public void setRemoteDesktopActive(boolean active) {
        boolean changed;
        synchronized (lock) {
            changed = (remoteDesktopActive != active);
            remoteDesktopActive = active;
            if (active) {
                globalCrossing.stop();
                crossing.forget();
            }
        }
        if (changed) resyncBindings();
    }

    public boolean isLocalDesktopPinned() { return localDesktopPinned; }

    public int getObservedExternalDisplayId() { return observedExternalDisplayId; }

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

    /** Retain the existing mouse router as the sole owner of mouse-capable composites. */
    public void setAbsolutePeripheralRouting(boolean compatibility, boolean penExternal, boolean touchExternal) {
        synchronized (lock) {
            if (absoluteCompatibility == compatibility && absolutePenExternal == penExternal
                    && absoluteTouchExternal == touchExternal) return;
            absoluteCompatibility = compatibility;
            absolutePenExternal = penExternal;
            absoluteTouchExternal = touchExternal;
        }
        resyncBindings();
    }

    private int resyncBindings(boolean forceRebind) {
        return PeripheralBindingRefresh.resyncBindings(this, forceRebind);
    }

    void refreshPhysicalKeyboardState(boolean notifyListener) {
        PeripheralBindingRefresh.refreshPhysicalKeyboardState(this, notifyListener);
    }

    Runnable clearPendingKbdDisconnectLocked() {
        return PeripheralBindingRefresh.clearPendingKbdDisconnectLocked(this);
    }

    void commitDebouncedKbdDisconnect(Runnable task) {
        PeripheralBindingRefresh.commitDebouncedKbdDisconnect(this, task);
    }

    void emitPhysicalKeyboardStateChanged(boolean connected, boolean notifyListener) {
        System.out.println("OPALDESK_PHYSICAL_KBD_STATE connected=" + connected);
        if (notifyListener) {
            PhysicalKeyboardListener listener = physicalKeyboardListener;
            if (listener != null) {
                try { listener.onPhysicalKeyboardPresenceChanged(connected); } catch (RuntimeException ignored) {}
            }
        }
    }

    void notifyExternalImeContextChanged() {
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

    void syncExternalDisplayImePolicyLocked() {
        int extId = observedExternalDisplayId;
        String extUid = observedExternalDisplayUniqueId;
        boolean isPhysicalExternal = extId > 0 && (extUid == null || !extUid.startsWith("virtual:"));
        int dexImeMode = (config != null) ? config.getDexImeDisplayMode() : InputContract.DEX_IME_DISPLAY_AUTO;
        boolean wantLocal = MouseRoutingPolicy.shouldForcePhysicalExternalDisplayLocalIme(
                isPhysicalExternal, physicalKeyboardConnected, externalTouchscreenConnected, dexImeMode);
        int desiredTarget = wantLocal ? extId : -1;
        if (desiredTarget == imePolicyOverriddenDisplayId) return;
        restoreExternalDisplayImePolicyLocked();
        if (desiredTarget > 0) {
            int prior = synthesizer.getDisplayImePolicy(desiredTarget);
            if (prior == DisplayContract.DISPLAY_IME_POLICY_LOCAL) return;
            int restoreValue = (prior >= 0) ? prior : DisplayContract.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
            writeExtImePolicyBackupLocked(desiredTarget, restoreValue);
            if (synthesizer.setDisplayImePolicy(desiredTarget, DisplayContract.DISPLAY_IME_POLICY_LOCAL)) {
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
            if (sweepSystemDevices) sweepLegacyAssociations();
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

    private void sweepLegacyAssociations() {
        if (!skipLegacySweep.getAsBoolean()) synthesizer.sweepClearConnectedDeviceAssociations(protectedDescriptor);
    }

    void unbindLocked() {
        crossing.forget();
        comboKeyboardBoundToOuter = false;
        if (boundByKey.isEmpty()) return;
        for (ExternalMouseEventSynthesizer.BoundMouse bm : boundByKey.values()) {
            synthesizer.unbindSingle(bm);
        }
        boundByKey.clear();
        System.out.println("OPALDESK_MOUSE_RETURNED_LOCAL");
    }
}
