package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.TaskLaunchPolicy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure JVM task reconciliation and VirtualDisplay live-migration coordinator for {@link CompositorEngine}.
 */
final class CompositorTaskReconciler {
    static final long MINIMIZED_VD_IDLE_RELEASE_MS = 45_000L;

    interface ActionDispatcher {
        void markDirtyAndNotifyLocked();
        void performAction(int windowId, int action, boolean forceStopOnClose);
        boolean detachMovedToHostWindow(int windowId, java.util.function.Predicate<WindowSession> guard);
        boolean performGuardedAction(int windowId, int action, boolean forceStopOnClose,
                java.util.function.Predicate<WindowSession> guard);
    }

    private final Object lock;
    private final DaemonConfig config;
    private final VirtualDisplayPool vdPool;
    private final CompositorEngine.AppRuntimeBridge runtimeBridge;
    private final Map<Integer, WindowSession> sessionsById;
    private final Map<Integer, Object> attachedSurfaces;
    private final ActionDispatcher dispatcher;

    CompositorTaskReconciler(
            Object lock,
            DaemonConfig config,
            VirtualDisplayPool vdPool,
            CompositorEngine.AppRuntimeBridge runtimeBridge,
            Map<Integer, WindowSession> sessionsById,
            Map<Integer, Object> attachedSurfaces,
            ActionDispatcher dispatcher) {
        this.lock = lock;
        this.config = config;
        this.vdPool = vdPool;
        this.runtimeBridge = runtimeBridge;
        this.sessionsById = sessionsById;
        this.attachedSurfaces = attachedSurfaces;
        this.dispatcher = dispatcher;
    }

    int migrateLiveWindowsToCurrentDisplayDriver() {
        List<int[]> candidates = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws != null && ws.isLive() && ws.displayId > 0 && attachedSurfaces.containsKey(ws.windowId)) {
                    candidates.add(new int[]{ws.windowId, ws.contentWidth, ws.contentHeight, ws.contentDpi});
                }
            }
        }
        int migrated = 0;
        int cfgFps = config.getTargetFps();
        float effFps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : 60f, 60f);

        for (int[] item : candidates) {
            int winId = item[0];
            VirtualDisplayPool.RebindResult rebind;
            String pkg, cls;
            int userId, prevTaskId, newDisplayId;
            boolean independent;
            synchronized (lock) {
                WindowSession ws = sessionsById.get(winId);
                Object surf = attachedSurfaces.get(winId);
                if (ws == null || !ws.isLive() || surf == null) continue;
                rebind = vdPool.recreateLease(ws, surf, ws.contentWidth, ws.contentHeight, ws.contentDpi, effFps);
                if (rebind == null || rebind.newLease == null) continue;
                ws.taskConfirmedDisplayId = -1;
                ws.displayId = rebind.newLease.displayId;
                ws.vdUniqueId = rebind.newLease.uniqueId;
                ws.lastLaunchAtMs = System.currentTimeMillis();
                ws.emptyDisplayTicks = 0;
                ws.emptySinceMs = 0L;
                pkg = ws.pkg;
                cls = ws.activityClass;
                userId = ws.userId;
                prevTaskId = ws.taskId;
                independent = ws.independentTask;
                newDisplayId = rebind.newLease.displayId;
                dispatcher.markDirtyAndNotifyLocked();
            }
            try {
                int movedTid = independent ? runtimeBridge.launchIndependentFullscreenApp(pkg, cls, userId, newDisplayId, prevTaskId)
                        : runtimeBridge.launchOrMoveFullscreenApp(pkg, cls, userId, newDisplayId, prevTaskId);
                if (movedTid > 0) {
                    synchronized (lock) {
                        WindowSession ws = sessionsById.get(winId);
                        if (ws != null && ws.displayId == newDisplayId && !claimedBySiblingLocked(winId, movedTid)) {
                            ws.taskId = movedTid;
                            dispatcher.markDirtyAndNotifyLocked();
                        }
                    }
                }
            } finally {
                vdPool.finishReleaseOldLease(rebind.oldLease);
            }
            migrated++;
            System.out.println("OPALDESK_VD_MIGRATED wid=" + winId + " pkg=" + pkg + " user=" + userId
                    + " oldDisplay=" + rebind.oldLease.displayId + " newDisplay=" + newDisplayId);
        }
        return migrated;
    }

    private boolean claimedBySiblingLocked(int windowId, int taskId) {
        return taskId > 0 && sessionsById.values().stream().anyMatch(w -> w.windowId != windowId && w.taskId == taskId);
    }

    private static boolean inResizeGrace(WindowSession ws, long now) {
        return ws.lastResizeAtMs > 0L && now >= ws.lastResizeAtMs
                && now - ws.lastResizeAtMs <= CompositorEngine.RESIZE_RECONCILE_GRACE_MS;
    }

    /** Returns true only when a negative task observation must be retried after resize settles. */
    boolean reconcileWindowAfterBack(int windowId) {
        int displayId, taskId, userId;
        boolean independent;
        String pkg;
        String uniqueId;
        long resizeAt, launchAt, activeAt, surfaceGeneration;
        WindowSession original;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null || !ws.isLive() || ws.displayId <= 0 || ws.helperReattachDeadlineMs > System.currentTimeMillis()) return false;
            original = ws;
            displayId = ws.displayId;
            taskId = ws.taskId;
            pkg = ws.pkg;
            userId = ws.userId;
            independent = ws.independentTask;
            uniqueId = ws.vdUniqueId;
            resizeAt = ws.lastResizeAtMs;
            launchAt = ws.lastLaunchAtMs;
            activeAt = ws.lastActiveAtMs;
            surfaceGeneration = ws.surfaceGeneration;
        }
        java.util.function.Predicate<WindowSession> sameTarget = ws -> ws == original && ws.isLive()
                && !ws.isHelperRecoveryProtected(System.currentTimeMillis())
                && ws.surfaceGeneration == surfaceGeneration
                && ws.displayId == displayId && java.util.Objects.equals(ws.vdUniqueId, uniqueId)
                && ws.taskId == taskId && ws.lastLaunchAtMs == launchAt;
        int visibleTid = independent ? runtimeBridge.findOwnedVisibleTask(displayId, pkg, userId, taskId)
                : runtimeBridge.findTopVisibleTaskIdOnDisplay(displayId, pkg, userId);
        if (visibleTid > 0) {
            synchronized (lock) {
                WindowSession ws = sessionsById.get(windowId);
                if (sameTarget.test(ws) && !claimedBySiblingLocked(windowId, visibleTid)) {
                    ws.emptyDisplayTicks = 0;
                    ws.emptySinceMs = 0L;
                    if (ws.taskId != visibleTid || ws.taskConfirmedDisplayId != displayId) {
                        ws.taskId = visibleTid;
                        ws.taskConfirmedDisplayId = displayId;
                        dispatcher.markDirtyAndNotifyLocked();
                    }
                }
            }
            return false;
        }
        boolean stillRunningInBg = runtimeBridge.isTaskRunningWithActivities(taskId, displayId);
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (!sameTarget.test(ws)) return false;
            if (inResizeGrace(ws, System.currentTimeMillis()) || ws.lastResizeAtMs != resizeAt) {
                ws.emptyDisplayTicks = 0;
                ws.emptySinceMs = 0L;
                System.out.println("OPALDESK_BACK_DEFER_RESIZE wid=" + windowId + " pkg=" + pkg);
                return true;
            }
            if (ws.lastActiveAtMs != activeAt) return false;
        }
        if (!stillRunningInBg && taskId > 0
                && runtimeBridge.taskIdentityMatches(taskId, pkg, userId)
                && TaskLaunchPolicy.isTaskMovedToHostDisplay(runtimeBridge.inspectTaskDisplayId(taskId), displayId)) {
            dispatcher.detachMovedToHostWindow(windowId, ws -> sameTarget.test(ws)
                    && ws.lastResizeAtMs == resizeAt && ws.lastActiveAtMs == activeAt
                    && !inResizeGrace(ws, System.currentTimeMillis()));
            return false;
        }
        boolean applied = dispatcher.performGuardedAction(windowId,
                stillRunningInBg ? BridgeProtocol.WIN_ACTION_MINIMIZE : BridgeProtocol.WIN_ACTION_CLOSE,
                stillRunningInBg,
                ws -> sameTarget.test(ws) && ws.lastResizeAtMs == resizeAt && ws.lastActiveAtMs == activeAt
                        && !inResizeGrace(ws, System.currentTimeMillis()));
        if (applied) System.out.println((stillRunningInBg ? "OPALDESK_BACK_MOVED_TO_BG_MINIMIZE" :
                "OPALDESK_BACK_EXITED_CLOSE") + " wid=" + windowId + " pkg=" + pkg);
        return false;
    }

    void reconcileWithSystemTasks(long now) {
        List<Integer> checkWindowIds = new ArrayList<>();
        List<Integer> checkDisplayIds = new ArrayList<>();
        List<Integer> checkTaskIds = new ArrayList<>();
        List<String> checkPkgs = new ArrayList<>();
        List<Integer> checkUserIds = new ArrayList<>();
        List<Boolean> independentChecks = new ArrayList<>();
        Map<Integer, WindowSession> observedSessions = new LinkedHashMap<>();
        Map<Integer, String> observedUniqueIds = new LinkedHashMap<>();
        Map<Integer, Long> observedLaunchTimes = new LinkedHashMap<>();
        Map<Integer, Long> observedGenerations = new LinkedHashMap<>();
        Map<Integer, Long> observedActiveTimes = new LinkedHashMap<>();
        Map<Integer, Long> observedResizeTimes = new LinkedHashMap<>();
        Map<Integer, Integer> observedTasks = new LinkedHashMap<>();
        Map<Integer, Integer> observedDisplays = new LinkedHashMap<>();

        synchronized (lock) {
            if (sessionsById.isEmpty()) return;
            for (WindowSession ws : sessionsById.values()) {
                if (ws.isHelperRecoveryProtected(now)) continue;
                observedSessions.put(ws.windowId, ws);
                observedUniqueIds.put(ws.windowId, ws.vdUniqueId);
                observedLaunchTimes.put(ws.windowId, ws.lastLaunchAtMs);
                observedGenerations.put(ws.windowId, ws.surfaceGeneration);
                observedActiveTimes.put(ws.windowId, ws.lastActiveAtMs);
                observedResizeTimes.put(ws.windowId, ws.lastResizeAtMs);
                observedTasks.put(ws.windowId, ws.taskId);
                observedDisplays.put(ws.windowId, ws.displayId);
                if (ws.isLive() && ws.displayId > 0) {
                    checkWindowIds.add(ws.windowId);
                    checkDisplayIds.add(ws.displayId);
                    checkTaskIds.add(ws.taskId);
                    checkPkgs.add(ws.pkg);
                    checkUserIds.add(ws.userId);
                    independentChecks.add(ws.independentTask);
                }
            }
        }

        Set<Integer> aliveTids = runtimeBridge.collectAliveTaskIds();
        Map<Integer, Integer> discoveredVisibleTasks = new LinkedHashMap<>();
        Map<Integer, Boolean> stillRunningBg = new LinkedHashMap<>();
        Map<Integer, Boolean> movedToHostDisplay = new LinkedHashMap<>();
        Map<Integer, Integer> checkedTasks = new LinkedHashMap<>();
        // Session identity is captured before querying Android's task service.
        Map<Integer, Integer> checkedDisplays = new LinkedHashMap<>();
        for (int i = 0; i < checkWindowIds.size(); i++) {
            int wid = checkWindowIds.get(i);
            int dId = checkDisplayIds.get(i);
            checkedDisplays.put(wid, dId);
            int tid = checkTaskIds.get(i);
            checkedTasks.put(wid, tid);
            int topVisibleTid = independentChecks.get(i)
                    ? runtimeBridge.findOwnedVisibleTask(dId, checkPkgs.get(i), checkUserIds.get(i), checkTaskIds.get(i))
                    : runtimeBridge.findTopVisibleTaskIdOnDisplay(dId, checkPkgs.get(i), checkUserIds.get(i));
            if (topVisibleTid > 0) {
                discoveredVisibleTasks.put(wid, topVisibleTid);
            } else {
                boolean bgOnSameDisplay = runtimeBridge.isTaskRunningWithActivities(tid, dId);
                stillRunningBg.put(wid, bgOnSameDisplay);
                if (!bgOnSameDisplay && tid > 0) {
                    int currentTaskDisp = runtimeBridge.inspectTaskDisplayId(tid);
                    if (TaskLaunchPolicy.isTaskMovedToHostDisplay(currentTaskDisp, dId)
                            && runtimeBridge.taskIdentityMatches(tid, checkPkgs.get(i), checkUserIds.get(i))) {
                        movedToHostDisplay.put(wid, Boolean.TRUE);
                    }
                }
            }
        }

        java.util.function.Predicate<WindowSession> stillObserved = ws -> ws != null
                && ws == observedSessions.get(ws.windowId)
                && !ws.isHelperRecoveryProtected(System.currentTimeMillis())
                && java.util.Objects.equals(ws.surfaceGeneration, observedGenerations.get(ws.windowId))
                && java.util.Objects.equals(ws.taskId, observedTasks.get(ws.windowId))
                && java.util.Objects.equals(ws.displayId, observedDisplays.get(ws.windowId))
                && java.util.Objects.equals(ws.vdUniqueId, observedUniqueIds.get(ws.windowId))
                && java.util.Objects.equals(ws.lastLaunchAtMs, observedLaunchTimes.get(ws.windowId))
                && java.util.Objects.equals(ws.lastResizeAtMs, observedResizeTimes.get(ws.windowId))
                && java.util.Objects.equals(ws.lastActiveAtMs, observedActiveTimes.get(ws.windowId));
        List<Integer> toMinimize = new ArrayList<>();
        List<Integer> toClose = new ArrayList<>();
        List<Integer> toDetachMovedToHost = new ArrayList<>();
        synchronized (lock) {
            boolean dirty = false;
            for (WindowSession ws : sessionsById.values()) {
                if (!stillObserved.test(ws) || ws.isHelperRecoveryProtected(now)) continue;
                Integer liveTid = discoveredVisibleTasks.get(ws.windowId);
                if (liveTid != null && liveTid > 0 && checkedDisplays.get(ws.windowId) == ws.displayId
                        && !claimedBySiblingLocked(ws.windowId, liveTid)) {
                    ws.widgetActionOnly = false;
                    ws.widgetActionUntilMs = 0L;
                    ws.emptyDisplayTicks = 0;
                    ws.emptySinceMs = 0L;
                    if (ws.taskId != liveTid || ws.taskConfirmedDisplayId != ws.displayId) {
                        ws.taskId = liveTid;
                        ws.taskConfirmedDisplayId = ws.displayId;
                        dirty = true;
                    }
                } else if (ws.widgetActionUntilMs > now) {
                    continue;
                } else if (ws.widgetActionOnly && ws.displayId <= 0 && ws.taskId <= 0) {
                    // No client surface arrived before the reservation expired.
                    toClose.add(ws.windowId);
                } else if (inResizeGrace(ws, now)) {
                    // Off-surface VirtualDisplay resize momentarily toggles Display.STATE_OFF and
                    // triggers Activity reconfiguration; never treat that transient as backgrounded.
                    continue;
                } else if (Boolean.TRUE.equals(movedToHostDisplay.get(ws.windowId))
                        && java.util.Objects.equals(checkedDisplays.get(ws.windowId), ws.displayId)
                        && java.util.Objects.equals(checkedTasks.get(ws.windowId), ws.taskId)
                        && (now - ws.lastLaunchAtMs) > 2500L) {
                    // User switched this app onto Display 0 (tablet); detach OpalDesk window
                    // cleanly without calling removeTask so the Display 0 app stays alive.
                    System.out.println("OPALDESK_TASK_MOVED_TO_HOST_DETACH wid=" + ws.windowId
                            + " pkg=" + ws.pkg + " tid=" + ws.taskId);
                    toDetachMovedToHost.add(ws.windowId);
                } else if (ws.taskId > 0
                        && aliveTids != null
                        && !aliveTids.isEmpty()
                        && !aliveTids.contains(ws.taskId)
                        && !Boolean.TRUE.equals(stillRunningBg.get(ws.windowId))
                        && (now - ws.lastActiveAtMs) > 2200L) {
                    toClose.add(ws.windowId);
                } else if (ws.isLive() && ws.displayId > 0 && (now - ws.lastLaunchAtMs) > 2500L) {
                    boolean runningBg = Boolean.TRUE.equals(stillRunningBg.get(ws.windowId));
                    if (ws.emptySinceMs <= 0L) ws.emptySinceMs = now;
                    ws.emptyDisplayTicks++;
                    long emptyDurationMs = now - ws.emptySinceMs;
                    if (emptyDurationMs >= CompositorEngine.EMPTY_DISPLAY_SETTLE_MS) {
                        if (!runningBg && ws.taskId > 0 && (now - ws.lastActiveAtMs) > 1500L) {
                            toClose.add(ws.windowId);
                        } else if (ws.emptyDisplayTicks >= 2) {
                            if (runningBg) toMinimize.add(ws.windowId);
                            else toClose.add(ws.windowId);
                        }
                    }
                }
            }
            List<WindowSession> idleMinimizedToRelease = new ArrayList<>();
            for (WindowSession ws : sessionsById.values()) {
                if (ws.helperReattachDeadlineMs <= now && ws.isMinimized() && !ws.stageParked
                        && ws.displayId > 0
                        && ws.minimizedAtMs > 0L
                        && (now - ws.minimizedAtMs) >= MINIMIZED_VD_IDLE_RELEASE_MS) {
                    idleMinimizedToRelease.add(ws);
                }
            }
            if (!idleMinimizedToRelease.isEmpty()) {
                for (WindowSession ws : idleMinimizedToRelease) {
                    int oldDisplayId = ws.displayId;
                    if ((ws.hibernatedSnapshotBytes == null || ws.hibernatedSnapshotBytes.length == 0)
                            && ws.taskId > 0) {
                        byte[] snap = vdPool.captureSnapshotIfPossible(ws.taskId);
                        if (snap != null && snap.length > 0) {
                            ws.hibernatedSnapshotBytes = snap;
                            ws.snapshotVersion++;
                        }
                    }
                    vdPool.releaseLease(ws.windowId);
                    ws.displayId = -1;
                    ws.taskConfirmedDisplayId = -1;
                    ws.vdUniqueId = "";
                    dirty = true;
                    System.out.println("OPALDESK_VD_MINIMIZED_IDLE_RELEASE wid=" + ws.windowId
                            + " pkg=" + ws.pkg
                            + " displayId=" + oldDisplayId
                            + " idleMs=" + (now - ws.minimizedAtMs));
                    if (oldDisplayId > 0) {
                        runtimeBridge.onDisplayReleased(oldDisplayId);
                    }
                }
            }
            if (dirty) dispatcher.markDirtyAndNotifyLocked();
        }

        for (int wid : toMinimize) {
            dispatcher.performGuardedAction(wid, BridgeProtocol.WIN_ACTION_MINIMIZE, true,
                    ws -> stillObserved.test(ws) && !inResizeGrace(ws, now));
        }
        for (int wid : toDetachMovedToHost) {
            int expectedDisplay = checkedDisplays.get(wid);
            int expectedTask = checkedTasks.get(wid);
            WindowSession observed = observedSessions.get(wid);
            if (observed != null && runtimeBridge.taskIdentityMatches(expectedTask, observed.pkg, observed.userId)
                    && TaskLaunchPolicy.isTaskMovedToHostDisplay(runtimeBridge.inspectTaskDisplayId(expectedTask), expectedDisplay)) {
                dispatcher.detachMovedToHostWindow(wid, ws -> stillObserved.test(ws)
                        && ws.isLive() && !inResizeGrace(ws, now));
            }
        }
        for (int wid : toClose) {
            dispatcher.performGuardedAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, false,
                    ws -> stillObserved.test(ws) && !inResizeGrace(ws, now));
        }
    }
}
