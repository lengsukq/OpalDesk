package io.github.lengsukq.opaldesk.daemon.compositor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * LRU VirtualDisplay Pool and Automatic Snapshot Hibernation Manager.
 *
 * <p>Solves Android 14+ {@code VirtualDisplayAdapter.mMaxDevicesPerPackage} quota limits without Root:
 * keeps up to {@code maxActiveDisplays} foreground windows backed by live {@code VirtualDisplay}s,
 * and seamlessly hibernates the oldest background window (capturing its {@code TaskSnapshot} frame
 * first) whenever a new or woken window needs a display slot. Also adapts dynamically if a strict
 * OEM ROM enforces a lower per-UID display ceiling at runtime.
 */
public final class VirtualDisplayPool {

    /** Platform abstraction over Android VirtualDisplay & TaskSnapshot APIs (mockable in JVM tests). */
    public interface DisplayDriver {
        final class CreatedDisplay {
            public final Object handle;
            public final int displayId;
            public final String uniqueId;

            public CreatedDisplay(Object handle, int displayId, String uniqueId) {
                this.handle = handle;
                this.displayId = displayId;
                this.uniqueId = uniqueId != null ? uniqueId : "";
            }
        }

        CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, float fps, Object surface, boolean allowSecure);

        void resizeVirtualDisplay(Object handle, int width, int height, int dpi);

        default boolean resizeAndVerify(Object handle, int width, int height, int dpi) {
            resizeVirtualDisplay(handle, width, height, dpi);
            return true;
        }

        void setVirtualDisplaySurface(Object handle, Object surface);

        default boolean detachVirtualDisplaySurface(Object handle) {
            setVirtualDisplaySurface(handle, null);
            return true;
        }

        default void setSurfaceFrameRate(Object surface, float fps) {}

        void releaseVirtualDisplay(Object handle, int displayId);

        byte[] captureTaskSnapshotBytes(int taskId);
    }

    /** A resize belongs to the specific lease and revision reserved by the caller. */
    public static final class ResizeRequest {
        private final Lease lease;
        private final long revision;
        private final int width, height, dpi;

        private ResizeRequest(Lease lease, long revision, int width, int height, int dpi) {
            this.lease = lease;
            this.revision = revision;
            this.width = width;
            this.height = height;
            this.dpi = dpi;
        }
    }

    public static final class Lease {
        public final int windowId;
        public final Object handle;
        public final int displayId;
        public final String uniqueId;
        public volatile float requestedFps;
        private int width, height, dpi;
        private volatile long resizeRevision;
        private volatile long appliedResizeRevision;
        boolean released = false;

        Lease(int windowId, Object handle, int displayId, String uniqueId, float requestedFps,
                int width, int height, int dpi) {
            this.windowId = windowId;
            this.handle = handle;
            this.displayId = displayId;
            this.uniqueId = uniqueId;
            this.requestedFps = requestedFps;
            this.width = width; this.height = height; this.dpi = dpi;
        }
    }

    public static final class RebindResult {
        public final Lease oldLease;
        public final Lease newLease;

        RebindResult(Lease oldLease, Lease newLease) {
            this.oldLease = oldLease;
            this.newLease = newLease;
        }
    }

    /** Callback notified right before a background window's VirtualDisplay is reclaimed by LRU eviction. */
    public interface EvictionListener {
        void onWindowHibernated(WindowSession victim, byte[] capturedSnapshot);
    }

    private final DisplayDriver driver;
    private final Map<Integer, Lease> activeLeases = new HashMap<>();
    private int configuredMaxDisplays;
    private int dynamicRuntimeCeiling;
    private boolean allowSecureFlag;
    private final ResourcePressurePolicy pressurePolicy = new ResourcePressurePolicy();

    private long lastSoftEvictionNanos;
    private long lastQuotaProbeNanos;
    private long reclaimedCount;
    private long quotaRecoveryCount;
    private boolean protectedActivity;
    private long activityHoldUntilNanos;

    public synchronized void holdProtectedActivity(int durationMs) {
        long deadline = System.nanoTime() + Math.max(0, Math.min(60_000, durationMs)) * 1_000_000L;
        activityHoldUntilNanos = Math.max(activityHoldUntilNanos, deadline);
    }

    public synchronized long getReclaimedCount() { return reclaimedCount; }
    public synchronized long getQuotaRecoveryCount() { return quotaRecoveryCount; }
    public synchronized boolean isProtectedActivity() {
        return protectedActivity || (activityHoldUntilNanos != 0 && System.nanoTime() - activityHoldUntilNanos < 0);
    }
    public synchronized void setProtectedActivity(boolean active) { protectedActivity = active; }

    /** One bounded reclaim per tick/cooldown; minimized leases only. Caller owns scene lock. */
    public synchronized boolean reclaimUnderPressure(Collection<WindowSession> sessions, EvictionListener listener) {
        return reclaimSoftLocked(-1, sessions, listener, false);
    }

    private boolean reclaimSoftLocked(int protectedId, Collection<WindowSession> sessions,
            EvictionListener listener, boolean admission) {
        if (isProtectedActivity() || getResourceMode() == 1 || getSoftBudget() >= getEffectiveMaxDisplays()) return false;
        int count = activeLeases.size();
        if (admission ? count < getSoftBudget() : count <= getSoftBudget()) return false;
        long now = System.nanoTime();
        if (lastSoftEvictionNanos != 0 && now - lastSoftEvictionNanos < 10_000_000_000L) return false;
        long nowMs = System.currentTimeMillis();
        java.util.List<WindowSession> candidates = new java.util.ArrayList<>();
        if (sessions != null) for (WindowSession ws : sessions) {
            if (ws != null && ws.isMinimized() && !ws.isStageProtected() && !ws.focused && ws.minimizedAtMs > 0
                    && nowMs - ws.minimizedAtMs >= 30_000L) candidates.add(ws);
        }
        if (!evictOldestBackgroundLocked(protectedId, candidates, listener)) return false;
        lastSoftEvictionNanos = now;
        reclaimedCount++;
        return true;
    }
    public synchronized boolean updateMemoryPressure(long availableKb, long totalKb) {
        int previous = pressurePolicy.getLevel();
        pressurePolicy.update(availableKb, totalKb);
        return previous != pressurePolicy.getLevel();
    }

    public synchronized void setResourceMode(int mode) { pressurePolicy.setMode(mode); }
    public synchronized int getResourceMode() { return pressurePolicy.getMode(); }
    public synchronized int getMemoryPressureLevel() { return pressurePolicy.getLevel(); }

    public synchronized int getSoftBudget() {
        return pressurePolicy.softBudget(getEffectiveMaxDisplays());
    }

    public VirtualDisplayPool(DisplayDriver driver, int initialMaxDisplays, boolean allowSecureFlag) {
        this.driver = driver;
        this.configuredMaxDisplays = Math.max(2, initialMaxDisplays);
        this.dynamicRuntimeCeiling = this.configuredMaxDisplays;
        this.allowSecureFlag = allowSecureFlag;
    }

    public synchronized int getActiveCount() {
        return activeLeases.size();
    }

    public synchronized int getEffectiveMaxDisplays() {
        return Math.min(configuredMaxDisplays, dynamicRuntimeCeiling);
    }

    public synchronized void setConfiguredMaxDisplays(int maxDisplays) {
        int next = Math.max(2, Math.min(16, maxDisplays));
        if (next == configuredMaxDisplays) return;
        this.configuredMaxDisplays = next;
        this.dynamicRuntimeCeiling = next;
    }

    public synchronized void setAllowSecureFlag(boolean allowSecure) {
        this.allowSecureFlag = allowSecure;
    }

    public synchronized Lease getLease(int windowId) {
        return activeLeases.get(windowId);
    }

    /**
     * Acquires or updates a live VirtualDisplay lease for {@code target}.
     * Evicts the oldest non-focused background window if the active pool is at capacity or if the
     * underlying OS rejects creation due to a stricter OEM VirtualDisplay limit.
     */
    public synchronized Lease acquireOrBind(
            WindowSession target,
            Object surface,
            int width,
            int height,
            int dpi,
            float fps,
            Collection<WindowSession> allSessions,
            EvictionListener evictionListener) {
        Lease existing = activeLeases.get(target.windowId);
        if (existing != null) {
            synchronized (existing) {
                if (!existing.released) {
                    boolean unconfirmed = existing.appliedResizeRevision != existing.resizeRevision;
                    existing.resizeRevision++;
                    if ((!unconfirmed && existing.width == width && existing.height == height && existing.dpi == dpi)
                            || driver.resizeAndVerify(existing.handle, width, height, dpi)) {
                        existing.appliedResizeRevision = existing.resizeRevision;
                        existing.width = width; existing.height = height; existing.dpi = dpi;
                    }
                    existing.requestedFps = fps;
                    driver.setVirtualDisplaySurface(existing.handle, surface);
                    return existing;
                }
            }
        }

        reclaimSoftLocked(target.windowId, allSessions, evictionListener, true);
        long nowNanos = System.nanoTime();
        boolean probe = !isProtectedActivity() && getMemoryPressureLevel() == 0
                && dynamicRuntimeCeiling < configuredMaxDisplays
                && activeLeases.size() == getEffectiveMaxDisplays()
                && (lastQuotaProbeNanos == 0 || nowNanos - lastQuotaProbeNanos >= 120_000_000_000L);
        if (probe) lastQuotaProbeNanos = nowNanos;
        while (!probe && activeLeases.size() >= getEffectiveMaxDisplays()) {
            if (!evictOldestBackgroundLocked(target.windowId, allSessions, evictionListener)) {
                // Never destroy an active stage member or exceed the configured budget.
                System.err.println("OPALDESK_VD_STAGE_CAPACITY wid=" + target.windowId + " active=" + activeLeases.size());
                return null;
            }
        }

        String vdName = "OpalWin-" + target.windowId;
        DisplayDriver.CreatedDisplay created = driver.createVirtualDisplay(
                vdName, width, height, dpi, fps, surface, allowSecureFlag);

        // Dynamic OEM quota adaptation: if creation failed while >= 2 displays are active,
        // tighten dynamicRuntimeCeiling, hibernate one more LRU window, and retry once.
        if (created != null && created.displayId > 0 && probe) {
            dynamicRuntimeCeiling = Math.min(configuredMaxDisplays, activeLeases.size() + 1);
            quotaRecoveryCount++;
        }
        if (created == null && activeLeases.size() >= 2) {
            dynamicRuntimeCeiling = activeLeases.size();
            lastQuotaProbeNanos = System.nanoTime();
            System.err.println("OPALDESK_VD_QUOTA_ADAPT wid=" + target.windowId
                    + " newCeiling=" + dynamicRuntimeCeiling
                    + " active=" + activeLeases.size());
            if (evictOldestBackgroundLocked(target.windowId, allSessions, evictionListener)) {
                created = driver.createVirtualDisplay(
                        vdName, width, height, dpi, fps, surface, allowSecureFlag);
            }
        }

        if (created == null || created.displayId <= 0) {
            System.err.println("OPALDESK_VD_LEASE_FAIL wid=" + target.windowId
                    + " active=" + activeLeases.size()
                    + " ceiling=" + getEffectiveMaxDisplays());
            return null;
        }

        Lease lease = new Lease(target.windowId, created.handle, created.displayId, created.uniqueId, fps, width, height, dpi);
        activeLeases.put(target.windowId, lease);
        return lease;
    }

    /**
     * Recreates an active window's {@code VirtualDisplay} on the current {@link DisplayDriver}
     * (e.g. migrating between default {@code DisplayManager} and an AOSP {@code VirtualDevice}
     * providing a {@code VirtualCamera}). Detaches {@code surface} from the old display first so
     * {@code BufferQueue} handoff never fails, keeps the old display alive until the caller finishes
     * moving the app task, and rolls back cleanly if new display creation fails.
     */
    public synchronized RebindResult recreateLease(
            WindowSession target,
            Object surface,
            int width,
            int height,
            int dpi,
            float fps) {
        if (target == null || surface == null) return null;
        Lease oldLease = activeLeases.get(target.windowId);
        if (oldLease == null) return null;

        synchronized (oldLease) {
            driver.setVirtualDisplaySurface(oldLease.handle, null);
            String vdName = "OpalWin-" + target.windowId;
            DisplayDriver.CreatedDisplay created = driver.createVirtualDisplay(
                    vdName, width, height, dpi, fps, surface, allowSecureFlag);
            if (created == null || created.displayId <= 0) {
                System.err.println("OPALDESK_VD_RECREATE_ROLLBACK wid=" + target.windowId
                        + " oldDisplayId=" + oldLease.displayId);
                driver.setVirtualDisplaySurface(oldLease.handle, surface);
                return null;
            }
            oldLease.resizeRevision++;
            Lease newLease = new Lease(target.windowId, created.handle, created.displayId, created.uniqueId, fps, width, height, dpi);
            activeLeases.put(target.windowId, newLease);
            return new RebindResult(oldLease, newLease);
        }
    }

    public void finishReleaseOldLease(Lease oldLease) {
        releaseLeaseHandle(oldLease);
    }

    /**
     * Resizes an active lease without holding the pool monitor across potentially slow
     * {@link DisplayDriver#resizeVirtualDisplay} surface-detach/poll cycles; per-lease
     * synchronization still serializes concurrent resizes and releases on the same display.
     */
    public void resizeIfActive(int windowId, int width, int height, int dpi) {
        applyResize(reserveResize(windowId, width, height, dpi));
    }

    public synchronized ResizeRequest reserveResize(int windowId, int width, int height, int dpi) {
        Lease lease = activeLeases.get(windowId);
        if (lease == null) return null;
        return new ResizeRequest(lease, ++lease.resizeRevision, width, height, dpi);
    }

    public synchronized boolean hasUnconfirmedResize(int windowId) {
        Lease lease = activeLeases.get(windowId);
        return lease != null && lease.appliedResizeRevision != lease.resizeRevision;
    }

    /** Drop superseded work before entering the expensive platform resize path. */
    public void applyResize(ResizeRequest request) {
        if (request == null) return;
        Lease lease = request.lease;
        synchronized (lease) {
            if (lease.released || lease.resizeRevision != request.revision
                    || lease.appliedResizeRevision == request.revision) return;
            long start = System.nanoTime();
            try {
                boolean confirmed = driver.resizeAndVerify(lease.handle, request.width, request.height, request.dpi);
                if (!confirmed && lease.resizeRevision == request.revision && !lease.released) {
                    confirmed = driver.resizeAndVerify(lease.handle, request.width, request.height, request.dpi);
                }
                if (lease.resizeRevision == request.revision && confirmed) {
                    lease.appliedResizeRevision = request.revision;
                    lease.width = request.width; lease.height = request.height; lease.dpi = request.dpi;
                }
                if (!confirmed) System.err.println("OPALDESK_VD_RESIZE_UNCONFIRMED wid=" + lease.windowId);
            } finally {
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                System.out.println("OPALDESK_VD_RESIZE wid=" + lease.windowId
                        + " revision=" + request.revision + " elapsedMs=" + elapsedMs);
            }
        }
    }

    public void updateSurfaceFrameRateIfActive(int windowId, Object surface, float fps) {
        Lease lease;
        synchronized (this) {
            lease = activeLeases.get(windowId);
        }
        if (lease == null || surface == null) return;
        synchronized (lease) {
            if (lease.released) return;
            lease.requestedFps = fps;
            driver.setSurfaceFrameRate(surface, fps);
            driver.setVirtualDisplaySurface(lease.handle, surface);
        }
    }

    public boolean detachSurfaceOnly(int windowId) {
        Lease lease;
        synchronized (this) {
            lease = activeLeases.get(windowId);
        }
        if (lease == null) return true;
        synchronized (lease) {
            if (lease.released) return true;
            return driver.detachVirtualDisplaySurface(lease.handle);
        }
    }

    public synchronized byte[] captureSnapshotIfPossible(int taskId) {
        if (taskId <= 0 || driver == null) return null;
        try {
            return driver.captureTaskSnapshotBytes(taskId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    public void releaseLease(int windowId) {
        Lease removed;
        synchronized (this) {
            removed = activeLeases.remove(windowId);
            if (removed != null) removed.resizeRevision++;
        }
        releaseLeaseHandle(removed);
    }

    public void releaseAll() {
        List<Lease> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(activeLeases.values());
            for (Lease lease : snapshot) lease.resizeRevision++;
            activeLeases.clear();
        }
        for (Lease lease : snapshot) {
            releaseLeaseHandle(lease);
        }
    }

    private void releaseLeaseHandle(Lease lease) {
        if (lease == null) return;
        synchronized (lease) {
            if (lease.released) return;
            lease.released = true;
            driver.releaseVirtualDisplay(lease.handle, lease.displayId);
        }
    }

    private boolean evictOldestBackgroundLocked(
            int protectedWindowId,
            Collection<WindowSession> candidates,
            EvictionListener listener) {
        if (candidates == null || activeLeases.isEmpty()) return false;
        WindowSession victim = null;
        long nowMs = System.currentTimeMillis();
        for (WindowSession ws : candidates) {
            if (ws == null || ws.windowId == protectedWindowId || ws.isStageProtected()
                    || ws.isHelperRecoveryProtected(nowMs)) continue;
            if (!activeLeases.containsKey(ws.windowId)) continue;
            if (victim == null || compareEvictionPriority(ws, victim) < 0) {
                victim = ws;
            }
        }
        if (victim == null) return false;

        byte[] snap = null;
        if (victim.taskId > 0) {
            try {
                snap = driver.captureTaskSnapshotBytes(victim.taskId);
            } catch (RuntimeException e) {
                System.err.println("OPALDESK_VD_HIBERNATE_SNAP_WARN wid=" + victim.windowId + ": " + e.getMessage());
            }
        }
        Lease lease = activeLeases.remove(victim.windowId);
        if (lease != null) lease.resizeRevision++;
        releaseLeaseHandle(lease);
        System.out.println("OPALDESK_VD_LRU_HIBERNATE victimWid=" + victim.windowId
                + " pkg=" + victim.pkg
                + " displayId=" + (lease != null ? lease.displayId : -1)
                + " snapBytes=" + (snap != null ? snap.length : 0));
        if (listener != null) {
            listener.onWindowHibernated(victim, snap);
        }
        return true;
    }

    /** Minimized windows are evicted first; otherwise oldest {@code lastActiveAtMs} wins. */
    private static int compareEvictionPriority(WindowSession a, WindowSession b) {
        if (a.isMinimized() != b.isMinimized()) {
            return a.isMinimized() ? -1 : 1;
        }
        if (a.focused != b.focused) {
            return a.focused ? 1 : -1;
        }
        return Long.compare(a.lastActiveAtMs, b.lastActiveAtMs);
    }
}
