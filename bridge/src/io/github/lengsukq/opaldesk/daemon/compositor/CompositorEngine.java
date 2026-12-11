package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig.PackagePolicy;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.WindowSnapGeometry;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.UserProfileAppPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * Core Wayland-style Universal Window Compositor Engine.
 *
 * <p>Delegates layout/Z-order mutations to {@link CompositorLayoutManager}, task reconciliation
 * and live display migration to {@link CompositorTaskReconciler}, and scene JSON serialization to
 * {@link CompositorSceneSerializer}, remaining 100% pure JVM unit-testable.
 */
public final class CompositorEngine {
    /** Both launch paths rejected a fresh task; unlike -1, this is not an unverified task lookup. */
    public static final int LAUNCH_REJECTED = -2;
    static final long WIDGET_ACTION_WAIT_MS = 6000L;

    /** Immutable {@code (pkg, userId)} pair identifying a managed window's app instance. */
    public static final class WindowAppTarget {
        public final String pkg;
        public final int userId;

        public WindowAppTarget(String pkg, int userId) {
            this.pkg = (pkg != null) ? pkg : "";
            this.userId = Math.max(0, userId);
        }

        public String appKey() {
            return UserProfileAppPolicy.formatAppKey(pkg, userId);
        }
    }

    /** Refit only direction-managed maximized/fullscreen windows when the host canvas rotates. */
    public void refitAppOrientationWindows() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation) || !layoutManager.canFollowOrientationLocked(ws)) continue;
                int direction = config.isFollowAppOrientation() && !ws.manualOrientationOverride
                        && ws.orientationRequest != Integer.MIN_VALUE
                        ? AppOrientationPolicy.direction(ws.orientationRequest) : AppOrientationPolicy.FREE;
                layoutManager.applyAppOrientationLocked(ws, direction == AppOrientationPolicy.KEEP ? AppOrientationPolicy.FREE : direction,
                        System.currentTimeMillis(), pending);
            }
            if (pending.isEmpty()) return;
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
    }

    /** Platform bridge for launching/moving/removing fullscreen Android tasks on a displayId. */
    public interface AppRuntimeBridge {
        String resolveAppLabel(String pkg);
        default String resolveAppLabel(String pkg, int userId) { return resolveAppLabel(pkg); }
        default String resolveProfileType(int userId) { return UserProfileAppPolicy.classifyProfileType(userId, "", 0, ""); }
        int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId);
        default int launchOrMoveFullscreenApp(String pkg, String cls, int userId, int displayId, int existingTaskId) {
            return launchOrMoveFullscreenApp(pkg, cls, displayId, existingTaskId);
        }
        default int launchIndependentFullscreenApp(String pkg, String cls, int userId, int displayId, int ownedTaskId) {
            return LAUNCH_REJECTED;
        }
        default boolean supportsIndependentLaunch(String pkg, String cls, int userId) { return false; }
        default int findOwnedVisibleTask(int displayId, String pkg, int userId, int ownedTaskId) { return -1; }
        default boolean taskIdentityMatches(int taskId, String pkg, int userId) { return false; }
        default int relaunchFreshFullscreenApp(String pkg, String cls, int displayId) {
            return launchOrMoveFullscreenApp(pkg, cls, displayId, -1);
        }
        default int relaunchFreshFullscreenApp(String pkg, String cls, int userId, int displayId) {
            return relaunchFreshFullscreenApp(pkg, cls, displayId);
        }
        int findTopTaskIdOnDisplay(int displayId, String expectedPkg);
        default int findTopTaskIdOnDisplay(int displayId, String expectedPkg, int userId) {
            return findTopTaskIdOnDisplay(displayId, expectedPkg);
        }
        default List<Integer> findAllTaskIdsOnDisplay(int displayId) { return Collections.emptyList(); }
        default int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg) {
            return findTopTaskIdOnDisplay(displayId, expectedPkg);
        }
        default int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg, int userId) {
            return findTopVisibleTaskIdOnDisplay(displayId, expectedPkg);
        }
        default boolean isTaskRunningWithActivities(int taskId, int displayId) {
            Set<Integer> alive = collectAliveTaskIds();
            return alive != null && alive.contains(taskId);
        }
        default int inspectTaskDisplayId(int taskId) { return -1; }
        Set<Integer> collectAliveTaskIds();
        void removeTask(int taskId);
        void forceStopPackage(String pkg);
        default void forceStopPackage(String pkg, int userId) { forceStopPackage(pkg); }
        default void focusDisplay(int displayId) {}
        default int launchExplicitActivityOnDisplay(String pkg, String cls, int displayId) {
            return launchOrMoveFullscreenApp(pkg, cls, displayId, -1);
        }
        default int launchExplicitActivityOnDisplay(String pkg, String cls, int userId, int displayId) {
            return launchExplicitActivityOnDisplay(pkg, cls, displayId);
        }
        default void onAllClientSurfacesDetached() {}
        void onDisplayReleased(int displayId);
        void releaseSurfaceHandle(Object surface);
        default int getHostDisplayDpi() { return 0; }
    }

    public static final long EMPTY_DISPLAY_SETTLE_MS = 900L;
    public static final long RESIZE_RECONCILE_GRACE_MS = 2_500L;

    private final Object lock = new Object();
    private final DaemonConfig config;
    private final VirtualDisplayPool vdPool;
    private final AppRuntimeBridge runtimeBridge;
    private final Runnable onSceneDirty;
    private final CompositorLayoutManager layoutManager;
    private final CompositorTaskReconciler taskReconciler;

    private final Map<Integer, WindowSession> sessionsById = new LinkedHashMap<>();
    private final Map<Integer, Object> attachedSurfaces = new LinkedHashMap<>();
    private final AtomicInteger nextWindowId = new AtomicInteger(1);
    private final AtomicLong stateSeq = new AtomicLong(1L);
    private volatile IntConsumer backReconcileScheduler;
    private volatile java.util.function.BooleanSupplier comboKeyboardOuterSupplier;

    public CompositorEngine(
            DaemonConfig config,
            VirtualDisplayPool vdPool,
            AppRuntimeBridge runtimeBridge,
            Runnable onSceneDirty) {
        this.config = config;
        this.vdPool = vdPool;
        this.runtimeBridge = runtimeBridge;
        this.onSceneDirty = onSceneDirty;
        this.layoutManager = new CompositorLayoutManager(config, runtimeBridge);
        this.taskReconciler = new CompositorTaskReconciler(
                lock, config, vdPool, runtimeBridge, sessionsById, attachedSurfaces,
                new CompositorTaskReconciler.ActionDispatcher() {
                    @Override public void markDirtyAndNotifyLocked() { CompositorEngine.this.markDirtyAndNotifyLocked(); }
                    @Override public void performAction(int windowId, int action, boolean forceStopOnClose) {
                        performWindowActionInternal(windowId, action, null, forceStopOnClose);
                    }
                    @Override public boolean detachMovedToHostWindow(int windowId, java.util.function.Predicate<WindowSession> guard) {
                        return detachWindowMovedToHostInternal(windowId, guard);
                    }
                    @Override public boolean performGuardedAction(int windowId, int action, boolean forceStopOnClose,
                            java.util.function.Predicate<WindowSession> guard) {
                        return performWindowActionInternal(windowId, action, null, forceStopOnClose, null, guard);
                    }
                });
    }

    public void setBackReconcileScheduler(IntConsumer scheduler) { this.backReconcileScheduler = scheduler; }
    public void setComboKeyboardOuterSupplier(java.util.function.BooleanSupplier supplier) { this.comboKeyboardOuterSupplier = supplier; }

    public void notifyBackSent(int windowId) {
        IntConsumer sched = this.backReconcileScheduler;
        if (sched != null && windowId > 0) sched.accept(windowId);
    }

    public long getStateSeq() { return stateSeq.get(); }
    public int getActiveDisplayCount() { return vdPool.getActiveCount(); }
    public int getEffectiveMaxDisplays() { return vdPool.getEffectiveMaxDisplays(); }
    public void setConfiguredMaxDisplays(int maxDisplays) { vdPool.setConfiguredMaxDisplays(maxDisplays); }
    private boolean lastReportedProtection;
    public void updateMemoryPressure(long availableKb, long totalKb, boolean protectActivity) {
        synchronized (lock) {
            vdPool.setProtectedActivity(protectActivity);
            boolean currentProtection = vdPool.isProtectedActivity();
            boolean changed = currentProtection != lastReportedProtection;
            lastReportedProtection = currentProtection;
            changed |= vdPool.updateMemoryPressure(availableKb, totalKb);
            if (availableKb >= 0 && totalKb > 0)
                changed |= vdPool.reclaimUnderPressure(sessionsById.values(), this::handleWindowEvictedLocked);
            if (changed) markDirtyAndNotifyLocked();
        }
    }
    public void holdResourceReclaim(int durationMs) {
        synchronized (lock) {
            vdPool.holdProtectedActivity(durationMs);
            boolean protectedNow = vdPool.isProtectedActivity();
            if (lastReportedProtection != protectedNow) {
                lastReportedProtection = protectedNow;
                markDirtyAndNotifyLocked();
            }
        }
    }
    public void setResourceMode(int mode) {
        synchronized (lock) {
            vdPool.setResourceMode(mode);
            markDirtyAndNotifyLocked();
        }
    }

    public void reapplyWindowDpiScale() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.reapplyWindowDpiScaleLocked(sessionsById.values(), pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
    }

    public void reapplyAppDpi(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.reapplyAppDpiLocked(sessionsById.values(), pkg, pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
    }

    public void reapplyTargetFps(float autoFallbackFps) {
        synchronized (lock) {
            int cfgFps = config.getTargetFps();
            float effFps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : autoFallbackFps, 60f);
            for (WindowSession ws : sessionsById.values()) {
                Object surf = attachedSurfaces.get(ws.windowId);
                if (surf != null && ws.isLive()) {
                    vdPool.updateSurfaceFrameRateIfActive(ws.windowId, surf, effFps);
                }
            }
            System.out.println("OPALDESK_WINDOW_FPS_REAPPLIED cfgFps=" + cfgFps + " effFps=" + effFps);
        }
    }

    public int getWindowCount() { synchronized (lock) { return sessionsById.size(); } }
    public Set<String> getOpenWindowPackages() { synchronized (lock) { return CompositorSceneSerializer.getOpenWindowPackages(sessionsById.values()); } }
    public List<WindowAppTarget> getOpenWindowAppTargets() { synchronized (lock) { return CompositorSceneSerializer.getOpenWindowAppTargets(sessionsById.values()); } }
    public WindowSession getWindowSnapshot(int windowId) { synchronized (lock) { return sessionsById.get(windowId); } }
    public WindowSession getFocusedLiveWindow() { synchronized (lock) { return CompositorSceneSerializer.getFocusedLiveWindow(sessionsById.values()); } }

    /** Direct input is permitted only for the current, attached, confirmed and geometrically unchanged task. */
    public WindowSession getDirectRemoteWindow(io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap hit) {
        synchronized (lock) {
            WindowSession ws = sessionsById.get(hit.windowId);
            if (ws == null || !ws.isLive() || ws.isMinimized() || !ws.focused
                    || !hit.validGeometry() || !java.util.Objects.equals(ws.presentation, hit.presentation)
                    || !java.util.Objects.equals(ws.frame, hit.frame)
                    || !hit.matchesLayer(ws.windowId, ws.zOrder)
                    || ws.displayId != hit.displayId || ws.taskId != hit.taskId || ws.taskId <= 0
                    || ws.taskConfirmedDisplayId != ws.displayId || !java.util.Objects.equals(ws.vdUniqueId, hit.uniqueId)
                    || ws.contentWidth != hit.width || ws.contentHeight != hit.height
                    || !attachedSurfaces.containsKey(ws.windowId)) return null;
            int others = 0;
            for (WindowSession other : sessionsById.values()) {
                if (other == ws || other.isMinimized()) continue;
                if (!java.util.Objects.equals(other.frame, hit.blockers.get(other.windowId))
                        || !hit.matchesLayer(other.windowId, other.zOrder)) return null;
                others++;
            }
            if (others != hit.blockers.size()) return null;
            return ws;
        }
    }

    public int openOrFocusWindow(
            String pkg, String activityClass,
            int reqLeft, int reqTop, int reqRight, int reqBottom) {
        return openOrFocusWindow(pkg, activityClass, UserProfileAppPolicy.PRIMARY_USER_ID,
                reqLeft, reqTop, reqRight, reqBottom);
    }

    public int openOrFocusWindow(
            String pkg, String activityClass, int userId,
            int reqLeft, int reqTop, int reqRight, int reqBottom) {
        return openOrFocusWindow(pkg, activityClass, userId, reqLeft, reqTop, reqRight, reqBottom, false);
    }

    public int openOrFocusWindow(
            String pkg, String activityClass, int userId,
            int reqLeft, int reqTop, int reqRight, int reqBottom, boolean independent) {
        return openOrFocusWindow(pkg, activityClass, userId, reqLeft, reqTop, reqRight, reqBottom, independent, false, -1);
    }

    /** Allocate/focus a normal managed window, but let the original widget action start its task. */
    public int prepareWidgetActionWindow(String pkg, int userId) {
        return openOrFocusWindow(pkg, "", userId, 0, 0, 0, 0, false, true, -1);
    }

    /** Restore an exact saved instance, rather than focusing an arbitrary same-package window. */
    public int restoreWindowInstance(String pkg, String cls, int userId, int left, int top, int right, int bottom,
            int slot, boolean independent) {
        if (slot < 0 || slot > 9999) return -1;
        return openOrFocusWindow(pkg, cls, userId, left, top, right, bottom, independent || slot > 0, false, slot);
    }

    private int openOrFocusWindow(
            String pkg, String activityClass, int userId,
            int reqLeft, int reqTop, int reqRight, int reqBottom, boolean independent, boolean widgetAction, int requestedSlot) {
        if (PackagePolicy.isBlockedWindowPkg(pkg)) return -1;
        int safeUserId = Math.max(0, userId);
        String safeCls = PackagePolicy.isValidClassName(activityClass) ? activityClass : "";
        long now = System.currentTimeMillis();

        int existingWinId = -1;
        int liveSwitchDisplayId = -1;
        synchronized (lock) {
            WindowSession existing = requestedSlot >= 0 ? findGeometrySlotLocked(pkg, safeUserId, requestedSlot)
                    : independent ? null : findByPackageAndUserLocked(pkg, safeUserId);
            if (existing != null) {
                if (widgetAction) {
                    existing.widgetActionUntilMs = now + WIDGET_ACTION_WAIT_MS;
                    existing.lastLaunchAtMs = now;
                    existing.emptyDisplayTicks = 0;
                    existing.emptySinceMs = 0L;
                }
                boolean wasHidden = existing.isMinimized() || existing.isHibernated();
                boolean clsChanged = !safeCls.isEmpty() && !safeCls.equals(existing.activityClass);
                if (clsChanged) {
                    existing.activityClass = safeCls;
                    existing.pendingActivitySwitch = true;
                }
                if (wasHidden) {
                    existing.stageParked = false;
                    existing.state = BridgeProtocol.STATE_LIVE;
                    existing.minimizedAtMs = 0L;
                } else if (clsChanged && existing.isLive() && existing.displayId > 0) {
                    liveSwitchDisplayId = existing.displayId;
                    existing.pendingActivitySwitch = false;
                    existing.lastLaunchAtMs = now;
                }
                layoutManager.focusWindowLocked(sessionsById.values(), existing, now);
                stateSeq.incrementAndGet();
                existingWinId = existing.windowId;
            }
        }
        if (existingWinId > 0) {
            notifySceneDirty();
            if (liveSwitchDisplayId > 0) {
                int tid = runtimeBridge.launchExplicitActivityOnDisplay(pkg, safeCls, safeUserId, liveSwitchDisplayId);
                synchronized (lock) {
                    WindowSession cur = sessionsById.get(existingWinId);
                    if (cur != null && tid > 0) cur.taskId = tid;
                }
            }
            return existingWinId;
        }

        if ((independent || requestedSlot >= 0 && hasExistingApp(pkg, safeUserId))
                && !runtimeBridge.supportsIndependentLaunch(pkg, safeCls, safeUserId)) return LAUNCH_REJECTED;
        synchronized (lock) {
            // A concurrent restore may have allocated this exact slot after the first lookup.
            WindowSession concurrent = requestedSlot >= 0 ? findGeometrySlotLocked(pkg, safeUserId, requestedSlot)
                    : independent ? null : findByPackageAndUserLocked(pkg, safeUserId);
            if (concurrent != null) return concurrent.windowId;
            int canvasW = config.getCanvasWidth();
            int canvasH = config.getCanvasHeight();
            int canvasDpi = config.getCanvasDpi();

            // Stable lowest free ordinal; closing another instance never changes this window's key.
            Set<Integer> usedGeometrySlots = new java.util.HashSet<>();
            for (WindowSession sibling : sessionsById.values()) {
                if (sibling.matchesApp(pkg, safeUserId)) usedGeometrySlots.add(sibling.geometryInstanceSlot);
            }
            int geometrySlot = requestedSlot >= 0 ? requestedSlot : 0;
            while (usedGeometrySlots.contains(geometrySlot)) geometrySlot++;
            if (geometrySlot > 9999) return -1;
            String geometryKey = UserProfileAppPolicy.formatAppKey(pkg, safeUserId)
                    + (geometrySlot == 0 ? "" : "#w" + geometrySlot);
            IntRect initialFrame;
            boolean userAdjustedGeometry = false;
            String initialPres = BridgeProtocol.PRES_FLOATING;
            int dockInsetDp = config.getDockReservedBottomDp();
            int topBarInsetDp = config.getTopBarReservedDp();
            if (reqRight - reqLeft >= DisplayGeometryUtil.MIN_WINDOW_EDGE_PX
                    && reqBottom - reqTop >= DisplayGeometryUtil.MIN_WINDOW_EDGE_PX) {
                userAdjustedGeometry = true;
                initialFrame = WindowSnapGeometry.clampWindowFrame(
                        new IntRect(reqLeft, reqTop, reqRight, reqBottom), canvasW, canvasH, canvasDpi, topBarInsetDp);
            } else {
                DaemonConfig.SavedWindowBounds remembered = config.getSavedWindowBounds(geometryKey);
                if (remembered != null) {
                    userAdjustedGeometry = remembered.userAdjusted;
                    initialPres = remembered.presentation;
                    if (!BridgeProtocol.PRES_FLOATING.equals(initialPres)
                            && !BridgeProtocol.PRES_FULLSCREEN.equals(initialPres)) {
                        initialFrame = WindowSnapGeometry.computeSnapFrame(
                                initialPres, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                                config.getDockReservedLeftDp(), config.getDockReservedRightDp());
                    } else {
                        initialPres = BridgeProtocol.PRES_FLOATING;
                        initialFrame = remembered.toCanvasRect(canvasW, canvasH, canvasDpi, topBarInsetDp);
                    }
                } else {
                    initialFrame = WindowSnapGeometry.computeInitialWindowFrame(
                            sessionsById.size(), canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                            config.getDockReservedLeftDp(), config.getDockReservedRightDp(), config.getDefaultWindowPreset());
                }
            }

            int[] spec = layoutManager.computeWindowSpecLocked(initialFrame, false, pkg);
            int winId = nextWindowId.getAndIncrement();
            String label = runtimeBridge.resolveAppLabel(pkg, safeUserId);
            String profileType = (safeUserId > 0)
                    ? runtimeBridge.resolveProfileType(safeUserId)
                    : UserProfileAppPolicy.PROFILE_PRIMARY;

            WindowSession created = new WindowSession(
                    winId, pkg, safeUserId, profileType, safeCls, label, initialFrame,
                    spec[0], spec[1], spec[2], now);
            created.presentation = initialPres;
            created.userAdjustedGeometry = userAdjustedGeometry;
            created.independentTask = independent || !usedGeometrySlots.isEmpty();
            created.geometryInstanceSlot = geometrySlot;
            created.renderResolutionPinned = config.hasAppRenderResolution(pkg);
            if (widgetAction) {
                created.widgetActionUntilMs = now + WIDGET_ACTION_WAIT_MS;
                created.widgetActionOnly = true;
            }
            if (created.independentTask) {
                for (WindowSession sibling : sessionsById.values()) {
                    if (sibling.matchesApp(pkg, safeUserId)) sibling.independentTask = true;
                }
            }
            if (!BridgeProtocol.PRES_FLOATING.equals(initialPres)) {
                DaemonConfig.SavedWindowBounds remembered = config.getSavedWindowBounds(geometryKey);
                if (remembered != null) created.restoreFrame = remembered.toCanvasRect(canvasW, canvasH, canvasDpi, topBarInsetDp);
            }
            sessionsById.put(winId, created);
            layoutManager.focusWindowLocked(sessionsById.values(), created, now);
            config.recordAppLaunch(pkg);
            markDirtyAndNotifyLocked();
            return winId;
        }
    }

    public int attachWindowSurface(
            int windowId, Object surface, int reqContentW, int reqContentH, int reqDpi, float fps) {
        if (surface == null) return -1;
        String pkgToLaunch, clsToLaunch;
        int userIdToLaunch, prevTaskId, assignedDisplayId;
        boolean reusedExistingLease, forceExplicitLaunch, independentTask, waitForWidgetAction, reattachingHelper, restoreFocus;
        long attachmentGeneration;

        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) {
                runtimeBridge.releaseSurfaceHandle(surface);
                return -1;
            }
            int cw = DisplayGeometryUtil.alignEven(
                    reqContentW > 0 ? reqContentW : ws.contentWidth, 240, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            int ch = DisplayGeometryUtil.alignEven(
                    reqContentH > 0 ? reqContentH : ws.contentHeight, 200, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            int customDpi = config.resolveEffectiveCustomDpi(ws.pkg);
            boolean useCommittedGeometry = reqContentW <= 0 && reqContentH <= 0 && reqDpi <= 0;
            int dpi = (reqDpi > 0) ? DisplayGeometryUtil.clampDpi(reqDpi)
                    : (useCommittedGeometry && ws.contentDpi > 0 ? DisplayGeometryUtil.clampDpi(ws.contentDpi)
                    : (customDpi > 0 ? customDpi : io.github.lengsukq.opaldesk.input.DisplayTuningBounds.resolveResponsiveDpi(
                            layoutManager.responsiveWorkspaceDpiLocked(), config.resolveEffectiveWindowScalePct(ws.pkg))));
            ws.renderResolutionPinned = config.hasAppRenderResolution(ws.pkg);
            if (ws.renderResolutionPinned) {
                int[] pinned = layoutManager.computeWindowSpecLocked(ws.frame, BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation), ws.pkg);
                cw = pinned[0]; ch = pinned[1]; dpi = pinned[2];
            }
            int cfgFps = config.getTargetFps();
            float effFps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : fps, 60f);

            reusedExistingLease = vdPool.getLease(windowId) != null;
            VirtualDisplayPool.Lease lease = vdPool.acquireOrBind(
                    ws, surface, cw, ch, dpi, effFps, sessionsById.values(), this::handleWindowEvictedLocked);
            if (lease == null) {
                System.err.println("OPALDESK_ATTACH_VD_FAIL wid=" + windowId + " pkg=" + ws.pkg
                        + " user=" + ws.userId + " size=" + cw + "x" + ch + "@" + dpi + "dpi");
                runtimeBridge.releaseSurfaceHandle(surface);
                return -1;
            }
            Object prevSurf = attachedSurfaces.put(windowId, surface);
            if (prevSurf != null && prevSurf != surface) runtimeBridge.releaseSurfaceHandle(prevSurf);

            ws.contentWidth = cw;
            ws.contentHeight = ch;
            ws.contentDpi = dpi;
            if (ws.displayId != lease.displayId) {
                ws.taskConfirmedDisplayId = -1;
                ws.orientationActivityKey = "";
                ws.orientationRequest = Integer.MIN_VALUE;
            }
            ws.displayId = lease.displayId;
            ws.vdUniqueId = lease.uniqueId;
            ws.state = BridgeProtocol.STATE_LIVE;
            long nowMs = System.currentTimeMillis();
            ws.lastActiveAtMs = nowMs;
            ws.lastLaunchAtMs = nowMs;
            ws.minimizedAtMs = 0L;
            ws.emptyDisplayTicks = 0;
            ws.emptySinceMs = 0L;

            pkgToLaunch = ws.pkg;
            clsToLaunch = ws.activityClass;
            userIdToLaunch = ws.userId;
            prevTaskId = ws.taskId;
            assignedDisplayId = lease.displayId;
            independentTask = ws.independentTask;
            forceExplicitLaunch = ws.pendingActivitySwitch;
            ws.pendingActivitySwitch = false;
            reattachingHelper = ws.isHelperRecoveryProtected(nowMs);
            restoreFocus = ws.focused;
            attachmentGeneration = ++ws.surfaceGeneration;
            ws.helperReattachDeadlineMs = 0L;
            waitForWidgetAction = ws.widgetActionOnly || ws.widgetActionUntilMs > nowMs;
            markDirtyAndNotifyLocked();
        }

        // Never pre-launch an app homepage or force-stop a package for a widget click:
        // either operation could invalidate the original PendingIntent.
        if (waitForWidgetAction) return assignedDisplayId;

        int existingTopTid = (reusedExistingLease && !forceExplicitLaunch)
                ? runtimeBridge.findTopVisibleTaskIdOnDisplay(assignedDisplayId, pkgToLaunch, userIdToLaunch) : -1;
        int launchedTid;
        if (reattachingHelper && reusedExistingLease && !forceExplicitLaunch && prevTaskId > 0
                && runtimeBridge.taskIdentityMatches(prevTaskId, pkgToLaunch, userIdToLaunch)
                && runtimeBridge.inspectTaskDisplayId(prevTaskId) == assignedDisplayId) {
            if (restoreFocus) runtimeBridge.focusDisplay(assignedDisplayId);
            launchedTid = prevTaskId;
            System.out.println("OPALDESK_HELPER_REATTACH wid=" + windowId + " task=" + prevTaskId);
        } else if (independentTask) {
            launchedTid = runtimeBridge.launchIndependentFullscreenApp(pkgToLaunch, clsToLaunch, userIdToLaunch, assignedDisplayId, prevTaskId);
            synchronized (lock) {
                if (launchedTid > 0) {
                    for (WindowSession sibling : sessionsById.values()) {
                        if (sibling.windowId != windowId && sibling.taskId == launchedTid) {
                            launchedTid = LAUNCH_REJECTED;
                            break;
                        }
                    }
                }
            }
        } else if (forceExplicitLaunch && !clsToLaunch.isEmpty()) {
            launchedTid = runtimeBridge.launchExplicitActivityOnDisplay(pkgToLaunch, clsToLaunch, userIdToLaunch, assignedDisplayId);
        } else if (existingTopTid > 0) {
            runtimeBridge.focusDisplay(assignedDisplayId);
            launchedTid = existingTopTid;
        } else {
            launchedTid = runtimeBridge.launchOrMoveFullscreenApp(pkgToLaunch, clsToLaunch, userIdToLaunch, assignedDisplayId, prevTaskId);
        }
        if (launchedTid > 0) {
            synchronized (lock) {
                WindowSession ws = sessionsById.get(windowId);
                if (ws != null && ws.displayId == assignedDisplayId && ws.surfaceGeneration == attachmentGeneration
                        && attachedSurfaces.get(windowId) == surface) {
                    boolean changed = ws.taskId != launchedTid;
                    ws.taskId = launchedTid;
                    if (existingTopTid == launchedTid && ws.taskConfirmedDisplayId != assignedDisplayId) {
                        ws.taskConfirmedDisplayId = assignedDisplayId;
                        changed = true;
                    }
                    if (changed) markDirtyAndNotifyLocked();
                }
            }
        } else if (launchedTid == LAUNCH_REJECTED && prevTaskId <= 0 && !reusedExistingLease) {
            // Never close a replaced surface or a window that acquired a task in the meantime.
            if (performWindowActionInternal(windowId, BridgeProtocol.WIN_ACTION_CLOSE, null, false, surface)) {
                System.err.println("OPALDESK_ATTACH_LAUNCH_REJECTED wid=" + windowId + " pkg=" + pkgToLaunch
                        + " displayId=" + assignedDisplayId);
                return -1;
            }
        } else {
            System.out.println("OPALDESK_ATTACH_TASK_PENDING wid=" + windowId + " displayId=" + assignedDisplayId);
        }
        return assignedDisplayId;
    }

    public int migrateLiveWindowsToCurrentDisplayDriver() {
        return taskReconciler.migrateLiveWindowsToCurrentDisplayDriver();
    }

    public boolean detachWindowSurface(int windowId, boolean releaseDisplay) {
        int releasedDisplayId = -1;
        boolean becameZeroAttachedSurfaces;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return true;
            if (!releaseDisplay && !vdPool.detachSurfaceOnly(windowId)) return false;
            boolean hadSurfaces = !attachedSurfaces.isEmpty();
            Object surf = attachedSurfaces.remove(windowId);
            ++ws.surfaceGeneration;
            if (releaseDisplay && ws.displayId > 0) {
                ws.helperReattachDeadlineMs = 0L;
                releasedDisplayId = ws.displayId;
                vdPool.releaseLease(windowId);
                ws.displayId = -1;
                ws.taskConfirmedDisplayId = -1;
                ws.vdUniqueId = "";
                if (!ws.isMinimized()) ws.state = BridgeProtocol.STATE_HIBERNATED;
            }
            if (surf != null) runtimeBridge.releaseSurfaceHandle(surf);
            becameZeroAttachedSurfaces = hadSurfaces && attachedSurfaces.isEmpty();
            markDirtyAndNotifyLocked();
        }
        if (releasedDisplayId > 0) runtimeBridge.onDisplayReleased(releasedDisplayId);
        if (becameZeroAttachedSurfaces) runtimeBridge.onAllClientSurfacesDetached();
        return true;
    }

    /** Apply only to a confirmed live task belonging to an OpalDesk window. */
    public boolean onAppOrientationRequested(int taskId, int displayId, String activityKey, int request, boolean runtimeRequest) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(1);
        synchronized (lock) {
            if (!config.isFollowAppOrientation() || taskId <= 0 || displayId <= 0) return false;
            WindowSession target = null;
            for (WindowSession ws : sessionsById.values()) {
                if (!ws.isLive() || ws.taskId != taskId || ws.displayId != displayId
                        || ws.taskConfirmedDisplayId != displayId) continue;
                if (target != null) return false;
                target = ws;
            }
            if (target == null || target.manualOrientationOverride || activityKey == null
                    || !activityKey.startsWith(target.pkg + "/")) return false;
            if (!layoutManager.canFollowOrientationLocked(target)) {
                System.out.println("OPALDESK_ORIENTATION_DEFER wid=" + target.windowId + " presentation=" + target.presentation);
                return false;
            }
            // Manifest fallback only applies when the top Activity changes. Repeated
            // task-stack callbacks must never override a dynamic orientation request.
            if (!runtimeRequest && activityKey.equals(target.orientationActivityKey)) return false;
            int direction = AppOrientationPolicy.direction(request);
            if (activityKey.equals(target.orientationActivityKey) && target.orientationRequest == request) return false;
            target.orientationActivityKey = activityKey;
            target.orientationRequest = request;
            // Retain the latest app request for deliberate fullscreen/maximize actions,
            // but never reshape an explicitly chosen floating window.
            if (target.userAdjustedGeometry && BridgeProtocol.PRES_FLOATING.equals(target.presentation)) return false;
            boolean resized = layoutManager.applyAppOrientationLocked(target, direction, System.currentTimeMillis(), pending);
            System.out.println("OPALDESK_ORIENTATION_REQUEST wid=" + target.windowId + " task=" + taskId
                    + " display=" + displayId + " request=" + request + " source=" + (runtimeRequest ? "runtime" : "manifest")
                    + " presentation=" + target.presentation + " resized=" + resized
                    + " buffer=" + target.contentWidth + "x" + target.contentHeight);
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
        return true;
    }

    public void restoreAutomaticOrientationWindows() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (!ws.manualOrientationOverride && (ws.orientationRequest != Integer.MIN_VALUE || ws.preAutoOrientationFrame != null)) {
                    layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, System.currentTimeMillis(), pending);
                }
                ws.orientationActivityKey = "";
                ws.orientationRequest = Integer.MIN_VALUE;
            }
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
    }

    /** Only unexpected process death gets a recovery grace; normal ownership release does not. */
    public void detachAfterHelperDeath() { detachAllClientSurfaces(true); }

    public void detachAllClientSurfaces() { detachAllClientSurfaces(false); }

    private void detachAllClientSurfaces(boolean recoveringHelper) {
        List<Object> surfacesToRelease = new ArrayList<>();
        boolean hadAny;
        boolean failed = false;
        synchronized (lock) {
            hadAny = !attachedSurfaces.isEmpty() || !sessionsById.isEmpty();
            long deadline = recoveringHelper ? System.currentTimeMillis() + 60_000L : 0L;
            for (WindowSession ws : sessionsById.values()) {
                ws.helperReattachDeadlineMs = ws.displayId > 0 ? deadline : 0L;
                ++ws.surfaceGeneration;
            }
            for (int windowId : new ArrayList<>(attachedSurfaces.keySet())) {
                if (!vdPool.detachSurfaceOnly(windowId)) {
                    failed = true;
                    continue;
                }
                Object surface = attachedSurfaces.remove(windowId);
                if (surface != null) surfacesToRelease.add(surface);
            }
        }
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        if (failed) throw new IllegalStateException("Client Surface detach unconfirmed");
        if (hadAny) runtimeBridge.onAllClientSurfacesDetached();
    }

    public boolean updateWindowFrame(int windowId, int left, int top, int right, int bottom, String presentation) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(1);
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return false;
            boolean stage = BridgeProtocol.PRES_STAGE_AREA.equals(presentation)
                    || BridgeProtocol.PRES_STAGE_RESTORE.equals(presentation);
            if (stage) {
                layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, System.currentTimeMillis(), pending);
            } else {
                ws.userAdjustedGeometry = true;
                // Snap transitions preserve the original floating geometry, not a transient app fit.
            }
            layoutManager.applyFrameUpdateLocked(
                    sessionsById.values(), ws, left, top, right, bottom, presentation, pending);
            if (!stage) ws.preAutoOrientationFrame = null;
            // An explicit layout restore/snap wins over an earlier automatic orientation request.
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
        return true;
    }

    public boolean resizeWindowDisplay(int windowId, int contentW, int contentH, int reqDpi) {
        int cw, ch, dpi;
        boolean needResize;
        VirtualDisplayPool.ResizeRequest request = null;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return false;
            cw = DisplayGeometryUtil.alignEven(contentW, 240, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            ch = DisplayGeometryUtil.alignEven(contentH, 200, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            int customDpi = config.resolveEffectiveCustomDpi(ws.pkg);
            dpi = (reqDpi > 0) ? DisplayGeometryUtil.clampDpi(reqDpi)
                    : (customDpi > 0 ? customDpi : io.github.lengsukq.opaldesk.input.DisplayTuningBounds.resolveResponsiveDpi(
                            layoutManager.responsiveWorkspaceDpiLocked(), config.resolveEffectiveWindowScalePct(ws.pkg)));
            if (config.hasAppRenderResolution(ws.pkg)) {
                int[] pinned = layoutManager.computeWindowSpecLocked(ws.frame, BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation), ws.pkg);
                cw = pinned[0]; ch = pinned[1]; dpi = pinned[2];
            }
            needResize = (cw != ws.contentWidth || ch != ws.contentHeight || dpi != ws.contentDpi);
            if (needResize || vdPool.hasUnconfirmedResize(windowId)) {
                ws.contentWidth = cw;
                ws.contentHeight = ch;
                ws.contentDpi = dpi;
                ws.markResized(System.currentTimeMillis());
                request = vdPool.reserveResize(windowId, cw, ch, dpi);
            }
        }
        if (request != null) {
            vdPool.applyResize(request);
        }
        return true;
    }

    public boolean performWindowAction(int windowId, int action, byte[] optionalPreMinimizeSnapshot) {
        return performWindowActionInternal(windowId, action, optionalPreMinimizeSnapshot, true);
    }

    /**
     * Detaches an OpalDesk window session and releases its VirtualDisplay without removing or
     * force-stopping the underlying Android task, used when the task has migrated back to host
     * Display 0 (e.g. user switched to the app on the tablet).
     */
    private boolean detachWindowMovedToHostInternal(int windowId, java.util.function.Predicate<WindowSession> guard) {
        int displayToRelease = -1;
        boolean allSurfacesNowDetached;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null || !guard.test(ws)) return false;
            long now = System.currentTimeMillis();
            layoutManager.rememberWindowBoundsLocked(ws);
            sessionsById.remove(windowId);
            Object closeSurf = attachedSurfaces.remove(windowId);
            if (closeSurf != null) runtimeBridge.releaseSurfaceHandle(closeSurf);
            if (ws.displayId > 0) {
                vdPool.detachSurfaceOnly(windowId);
                displayToRelease = ws.displayId;
            }
            layoutManager.promoteTopVisibleFocusLocked(sessionsById.values(), now);
            allSurfacesNowDetached = attachedSurfaces.isEmpty();
            markDirtyAndNotifyLocked();
        }
        if (displayToRelease > 0) {
            vdPool.releaseLease(windowId);
            runtimeBridge.onDisplayReleased(displayToRelease);
        }
        if (allSurfacesNowDetached) runtimeBridge.onAllClientSurfacesDetached();
        return true;
    }

    private boolean performWindowActionInternal(
            int windowId, int action, byte[] optionalPreMinimizeSnapshot, boolean forceStopOnClose) {
        return performWindowActionInternal(windowId, action, optionalPreMinimizeSnapshot, forceStopOnClose, null);
    }

    private boolean performWindowActionInternal(
            int windowId, int action, byte[] optionalPreMinimizeSnapshot, boolean forceStopOnClose, Object rejectedSurface) {
        return performWindowActionInternal(windowId, action, optionalPreMinimizeSnapshot, forceStopOnClose, rejectedSurface, null);
    }

    private boolean performWindowActionInternal(
            int windowId, int action, byte[] optionalPreMinimizeSnapshot, boolean forceStopOnClose,
            Object rejectedSurface, java.util.function.Predicate<WindowSession> guard) {
        int taskToRemove = -1, displayToRelease = -1, closeUserId = 0;
        String pkgToClose = null, pkgToReload = null, reloadCls = "";
        int reloadUserId = 0, reloadOldTaskId = -1, reloadDisplayId = -1;
        boolean shouldForceStopPkg = false, allSurfacesNowDetached = false, independentReload = false;
        boolean notifyDirtyAfterResize = false;
        List<CompositorLayoutManager.PendingDisplayResize> pendingResizes = new ArrayList<>(1);

        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return false;
            if (guard != null && !guard.test(ws)) return false;
            if (rejectedSurface != null && (attachedSurfaces.get(windowId) != rejectedSurface
                    || ws.taskId > 0 || !ws.isLive())) return false;
            long now = System.currentTimeMillis();
            switch (action) {
                case BridgeProtocol.WIN_ACTION_FOCUS:
                case BridgeProtocol.WIN_ACTION_WAKE:
                    if (ws.isMinimized() || ws.isHibernated()) {
                        ws.stageParked = false;
                        ws.state = BridgeProtocol.STATE_LIVE;
                        ws.minimizedAtMs = 0L;
                    }
                    layoutManager.focusWindowLocked(sessionsById.values(), ws, now);
                    markDirtyAndNotifyLocked();
                    return true;
                case BridgeProtocol.WIN_ACTION_STAGE_PARK:
                    // Presentation-only: retain the same Surface, VD and running task.
                    if (ws.stageParked) return true;
                    if (ws.isMinimized()) return true;
                    layoutManager.restoreFullscreenBeforeMinimizeLocked(ws);
                    ws.stageParked = true;
                    ws.minimizedAtMs = 0L;
                    ws.focused = false;
                    layoutManager.promoteTopVisibleFocusLocked(sessionsById.values(), now);
                    System.out.println("OPALDESK_STAGE_PARK wid=" + windowId + " display=" + ws.displayId + " task=" + ws.taskId);
                    markDirtyAndNotifyLocked();
                    return true;
                case BridgeProtocol.WIN_ACTION_MINIMIZE:
                    ws.stageParked = false;
                    if (optionalPreMinimizeSnapshot != null && optionalPreMinimizeSnapshot.length > 0) {
                        ws.hibernatedSnapshotBytes = optionalPreMinimizeSnapshot;
                        ws.snapshotVersion++;
                    }
                    if (ws.displayId > 0) vdPool.detachSurfaceOnly(windowId);
                    Object minSurf = attachedSurfaces.remove(windowId);
                    if (minSurf != null) runtimeBridge.releaseSurfaceHandle(minSurf);
                    layoutManager.restoreFullscreenBeforeMinimizeLocked(ws);
                    ws.state = BridgeProtocol.STATE_MINIMIZED;
                    ws.minimizedAtMs = now;
                    ws.focused = false;
                    layoutManager.promoteTopVisibleFocusLocked(sessionsById.values(), now);
                    allSurfacesNowDetached = attachedSurfaces.isEmpty();
                    markDirtyAndNotifyLocked();
                    break;
                case BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE:
                    layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, now, pendingResizes);
                    layoutManager.applyToggleMaximizeLocked(sessionsById.values(), ws, now, pendingResizes);
                    if (config.isFollowAppOrientation() && !ws.manualOrientationOverride && ws.orientationRequest != Integer.MIN_VALUE)
                        layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.direction(ws.orientationRequest), now, pendingResizes);
                    stateSeq.incrementAndGet();
                    notifyDirtyAfterResize = true;
                    break;
                case BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN:
                    layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, now, pendingResizes);
                    layoutManager.applyToggleFullscreenLocked(sessionsById.values(), ws, now, pendingResizes);
                    if (config.isFollowAppOrientation() && !ws.manualOrientationOverride && ws.orientationRequest != Integer.MIN_VALUE)
                        layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.direction(ws.orientationRequest), now, pendingResizes);
                    stateSeq.incrementAndGet();
                    notifyDirtyAfterResize = true;
                    break;
                case BridgeProtocol.WIN_ACTION_CLOSE:
                    layoutManager.rememberWindowBoundsLocked(ws);
                    sessionsById.remove(windowId);
                    Object closeSurf = attachedSurfaces.remove(windowId);
                    if (closeSurf != null) runtimeBridge.releaseSurfaceHandle(closeSurf);
                    if (ws.displayId > 0) {
                        vdPool.detachSurfaceOnly(windowId);
                        displayToRelease = ws.displayId;
                        pkgToClose = ws.pkg;
                        closeUserId = ws.userId;
                    }
                    if (forceStopOnClose && !ws.widgetActionOnly && !ws.independentTask && ws.pkg != null && !ws.pkg.isEmpty()
                            && !PackagePolicy.shouldSkipForceStopOnClose(ws.pkg)) {
                        boolean hasOther = false;
                        for (WindowSession other : sessionsById.values()) {
                            if (ws.pkg.equals(other.pkg) && ws.userId == other.userId) { hasOther = true; break; }
                        }
                        if (!hasOther) { pkgToClose = ws.pkg; closeUserId = ws.userId; shouldForceStopPkg = true; }
                    }
                    taskToRemove = ws.taskId;
                    layoutManager.promoteTopVisibleFocusLocked(sessionsById.values(), now);
                    allSurfacesNowDetached = attachedSurfaces.isEmpty();
                    markDirtyAndNotifyLocked();
                    break;
                case BridgeProtocol.WIN_ACTION_TOGGLE_ORIENTATION:
                    ws.manualOrientationOverride = true;
                    ws.userAdjustedGeometry = true;
                    ws.preAutoOrientationFrame = null;
                    layoutManager.applyToggleOrientationLocked(sessionsById.values(), ws, now, pendingResizes);
                    stateSeq.incrementAndGet();
                    notifyDirtyAfterResize = true;
                    break;
                case BridgeProtocol.WIN_ACTION_RELOAD_APP:
                    independentReload = ws.independentTask || hasOtherWindowForSameAppLocked(ws);
                    if (independentReload && (ws.displayId <= 0 ||
                            !runtimeBridge.supportsIndependentLaunch(ws.pkg, ws.activityClass, ws.userId))) return false;
                    if (ws.taskId > 0) {
                        for (WindowSession sibling : sessionsById.values()) {
                            if (sibling.windowId != windowId && sibling.taskId == ws.taskId) return false;
                        }
                        if (independentReload && !runtimeBridge.taskIdentityMatches(ws.taskId, ws.pkg, ws.userId)) return false;
                    }
                    pkgToReload = ws.pkg; reloadUserId = ws.userId; reloadCls = ws.activityClass;
                    reloadDisplayId = ws.displayId; reloadOldTaskId = ws.taskId;
                    ws.taskId = -1; ws.taskConfirmedDisplayId = -1; ws.lastLaunchAtMs = now; ws.lastActiveAtMs = now;
                    ws.orientationActivityKey = "";
                    ws.orientationRequest = Integer.MIN_VALUE;
                    ws.emptyDisplayTicks = 0; ws.emptySinceMs = 0L;
                    layoutManager.focusWindowLocked(sessionsById.values(), ws, now);
                    markDirtyAndNotifyLocked();
                    break;
                default:
                    return false;
            }
        }

        if (!pendingResizes.isEmpty()) {
            flushPendingResizes(pendingResizes);
        }
        if (notifyDirtyAfterResize) {
            notifySceneDirty();
            return true;
        }

        Set<Integer> tasksToRemoveOnClose = new LinkedHashSet<>();
        if (taskToRemove > 0) tasksToRemoveOnClose.add(taskToRemove);
        if (displayToRelease > 0) {
            List<Integer> displayTasks = runtimeBridge.findAllTaskIdsOnDisplay(displayToRelease);
            if (displayTasks != null) {
                for (Integer tid : displayTasks) { if (tid != null && tid > 0) tasksToRemoveOnClose.add(tid); }
            }
            if (tasksToRemoveOnClose.isEmpty() && pkgToClose != null) {
                int fallbackTid = runtimeBridge.findTopTaskIdOnDisplay(displayToRelease, pkgToClose, closeUserId);
                if (fallbackTid > 0) tasksToRemoveOnClose.add(fallbackTid);
            }
        }
        synchronized (lock) {
            for (WindowSession sibling : sessionsById.values()) tasksToRemoveOnClose.remove(sibling.taskId);
        }
        for (int tid : tasksToRemoveOnClose) runtimeBridge.removeTask(tid);
        if (displayToRelease > 0) {
            vdPool.releaseLease(windowId);
            runtimeBridge.onDisplayReleased(displayToRelease);
        }
        if (shouldForceStopPkg && pkgToClose != null && !pkgToClose.isEmpty()) {
            runtimeBridge.forceStopPackage(pkgToClose, closeUserId);
        }
        if (allSurfacesNowDetached) runtimeBridge.onAllClientSurfacesDetached();
        if (pkgToReload != null && !pkgToReload.isEmpty()) {
            if (reloadOldTaskId > 0) runtimeBridge.removeTask(reloadOldTaskId);
            if (!independentReload) runtimeBridge.forceStopPackage(pkgToReload, reloadUserId);
            if (reloadDisplayId > 0) {
                int newTid = independentReload
                        ? runtimeBridge.launchIndependentFullscreenApp(pkgToReload, reloadCls, reloadUserId, reloadDisplayId, -1)
                        : runtimeBridge.relaunchFreshFullscreenApp(pkgToReload, reloadCls, reloadUserId, reloadDisplayId);
                long relaunchedAt = System.currentTimeMillis();
                synchronized (lock) {
                    WindowSession ws = sessionsById.get(windowId);
                    if (ws != null) {
                        ws.lastLaunchAtMs = relaunchedAt; ws.lastActiveAtMs = relaunchedAt;
                        ws.emptyDisplayTicks = 0; ws.emptySinceMs = 0L;
                        if (newTid > 0) {
                            for (WindowSession sibling : sessionsById.values()) {
                                if (sibling.windowId != windowId && sibling.taskId == newTid) { newTid = LAUNCH_REJECTED; break; }
                            }
                        }
                        if (newTid > 0 && ws.displayId == reloadDisplayId) ws.taskId = newTid;
                        else newTid = LAUNCH_REJECTED;
                        markDirtyAndNotifyLocked();
                    } else newTid = LAUNCH_REJECTED;
                }
                if (independentReload && newTid <= 0) return false;
            }
        }
        return true;
    }

    public byte[] getHibernatedSnapshotBytes(int windowId) {
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            return (ws != null) ? ws.hibernatedSnapshotBytes : null;
        }
    }

    public void updateCachedSnapshot(int windowId, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws != null) { ws.hibernatedSnapshotBytes = bytes; ws.snapshotVersion++; }
        }
    }

    public boolean reconcileWindowAfterBack(int windowId) { return taskReconciler.reconcileWindowAfterBack(windowId); }
    public void reconcileWithSystemTasks() { taskReconciler.reconcileWithSystemTasks(System.currentTimeMillis()); }
    public void reconcileWithSystemTasks(long now) { taskReconciler.reconcileWithSystemTasks(now); }

    public String getFullscreenWindowTitle() {
        synchronized (lock) { return CompositorSceneSerializer.getFullscreenWindowTitle(sessionsById.values()); }
    }

    public boolean exitFullscreenIfActive() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean restored;
        synchronized (lock) {
            restored = layoutManager.exitFullscreenIfActiveLocked(sessionsById.values(), pending);
            if (restored) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (restored) notifySceneDirty();
        return restored;
    }

    public boolean snapFocusedWindow(boolean leftHalf) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(1);
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.snapFocusedWindowLocked(
                    sessionsById.values(), leftHalf, System.currentTimeMillis(), pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
        return changed;
    }

    public boolean applyQuickSplitTwo() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(2);
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.applyQuickSplitTwoLocked(
                    sessionsById.values(), System.currentTimeMillis(), pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
        return changed;
    }

    public boolean switchNextWindow() {
        synchronized (lock) {
            boolean changed = layoutManager.switchNextWindowLocked(
                    sessionsById.values(), System.currentTimeMillis());
            if (changed) markDirtyAndNotifyLocked();
            return changed;
        }
    }

    public void minimizeAllWindows() {
        List<Object> surfacesToRelease = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (lock) {
            boolean changed = false;
            for (WindowSession ws : sessionsById.values()) {
                if (ws.isMinimized() && !ws.stageParked) continue;
                ws.stageParked = false;
                if (ws.displayId > 0) vdPool.detachSurfaceOnly(ws.windowId);
                Object surf = attachedSurfaces.remove(ws.windowId);
                if (surf != null) surfacesToRelease.add(surf);
                layoutManager.restoreFullscreenBeforeMinimizeLocked(ws);
                ws.state = BridgeProtocol.STATE_MINIMIZED;
                ws.minimizedAtMs = now;
                ws.focused = false;
                changed = true;
            }
            if (changed) markDirtyAndNotifyLocked();
        }
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        runtimeBridge.onAllClientSurfacesDetached();
    }

    public void closeAllWindows(boolean removeUnderlyingTasks) {
        List<Integer> tasksToRemove = new ArrayList<>();
        List<Integer> displaysToClean = new ArrayList<>();
        List<Object> surfacesToRelease = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                layoutManager.rememberWindowBoundsLocked(ws);
                if (ws.displayId > 0) {
                    vdPool.detachSurfaceOnly(ws.windowId);
                    displaysToClean.add(ws.displayId);
                }
                if (removeUnderlyingTasks && ws.taskId > 0) tasksToRemove.add(ws.taskId);
            }
            surfacesToRelease.addAll(attachedSurfaces.values());
            attachedSurfaces.clear();
            sessionsById.clear();
            markDirtyAndNotifyLocked();
        }
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        if (removeUnderlyingTasks) {
            Set<Integer> allTasksToRemove = new LinkedHashSet<>(tasksToRemove);
            for (int d : displaysToClean) {
                List<Integer> displayTasks = runtimeBridge.findAllTaskIdsOnDisplay(d);
                if (displayTasks != null) {
                    for (Integer tid : displayTasks) { if (tid != null && tid > 0) allTasksToRemove.add(tid); }
                }
            }
            for (int t : allTasksToRemove) runtimeBridge.removeTask(t);
        }
        vdPool.releaseAll();
        for (int d : displaysToClean) runtimeBridge.onDisplayReleased(d);
        runtimeBridge.onAllClientSurfacesDetached();
    }

    public String toSceneJson() {
        synchronized (lock) {
            java.util.function.BooleanSupplier comboSup = this.comboKeyboardOuterSupplier;
            boolean comboKbdOuter = comboSup != null && comboSup.getAsBoolean();
            return CompositorSceneSerializer.toSceneJson(
                    sessionsById.values(), stateSeq.get(), config, vdPool, comboKbdOuter);
        }
    }

    private void handleWindowEvictedLocked(WindowSession victim, byte[] snapshotBytes) {
        int oldDisplayId = victim.displayId;
        victim.displayId = -1;
        victim.helperReattachDeadlineMs = 0L;
        ++victim.surfaceGeneration;
        victim.taskConfirmedDisplayId = -1;
        victim.vdUniqueId = "";
        if (!victim.isMinimized()) victim.state = BridgeProtocol.STATE_HIBERNATED;
        victim.focused = false;
        if (snapshotBytes != null && snapshotBytes.length > 0) {
            victim.hibernatedSnapshotBytes = snapshotBytes;
            victim.snapshotVersion++;
        }
        Object surf = attachedSurfaces.remove(victim.windowId);
        if (surf != null) runtimeBridge.releaseSurfaceHandle(surf);
        if (oldDisplayId > 0) runtimeBridge.onDisplayReleased(oldDisplayId);
    }

    private WindowSession findByPackageAndUserLocked(String pkg, int userId) {
        int safeUserId = Math.max(0, userId);
        for (WindowSession ws : sessionsById.values()) {
            if (ws.matchesApp(pkg, safeUserId)) return ws;
        }
        return null;
    }

    private boolean hasExistingApp(String pkg, int userId) {
        synchronized (lock) { return findByPackageAndUserLocked(pkg, userId) != null; }
    }

    private WindowSession findGeometrySlotLocked(String pkg, int userId, int slot) {
        for (WindowSession ws : sessionsById.values()) {
            if (ws.matchesApp(pkg, userId) && ws.geometryInstanceSlot == slot) return ws;
        }
        return null;
    }

    private boolean hasOtherWindowForSameAppLocked(WindowSession target) {
        if (target == null || target.pkg == null || target.pkg.isEmpty()) return false;
        for (WindowSession other : sessionsById.values()) {
            if (other != target && target.pkg.equals(other.pkg) && target.userId == other.userId) {
                return true;
            }
        }
        return false;
    }

    private void flushPendingResizes(List<CompositorLayoutManager.PendingDisplayResize> pending) {
        if (pending == null || pending.isEmpty()) return;
        for (CompositorLayoutManager.PendingDisplayResize req : pending) {
            VirtualDisplayPool.ResizeRequest request;
            synchronized (lock) {
                WindowSession ws = sessionsById.get(req.windowId);
                if (ws == null || ws.contentWidth != req.width
                        || ws.contentHeight != req.height || ws.contentDpi != req.dpi) continue;
                request = vdPool.reserveResize(req.windowId, req.width, req.height, req.dpi);
            }
            vdPool.applyResize(request);
        }
    }

    private void notifySceneDirty() {
        if (onSceneDirty != null) onSceneDirty.run();
    }

    private void markDirtyAndNotifyLocked() {
        stateSeq.incrementAndGet();
        if (onSceneDirty != null) onSceneDirty.run();
    }
}
