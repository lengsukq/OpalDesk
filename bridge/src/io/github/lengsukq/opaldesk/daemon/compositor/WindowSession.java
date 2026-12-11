package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.UserProfileAppPolicy;
import io.github.lengsukq.opaldesk.daemon.stream.SimpleJson;

/**
 * State container for a single desktop window in the Universal Per-Window Compositor.
 * Pure Java 11 so all compositor state transitions and JSON snapshots are 100% unit-testable.
 */
public final class WindowSession {
    public final int windowId;
    public final String pkg;
    public final int userId;
    public final String profileType;
    public String activityClass;
    public boolean pendingActivitySwitch = false;
    /** Pending widget click supplies its own Activity, rather than the launcher intent. */
    public long widgetActionUntilMs = 0L;
    public boolean widgetActionOnly = false;
    public boolean independentTask = false;
    public int geometryInstanceSlot = 0;
    public String geometryMemoryKey() {
        String key = UserProfileAppPolicy.formatAppKey(pkg, userId);
        return geometryInstanceSlot == 0 ? key : key + "#w" + geometryInstanceSlot;
    }
    /** Bounded grace after unexpected Helper process death, not an explicit desktop exit. */
    public long helperReattachDeadlineMs;
    /** Invalidates task observations across surface ownership transitions, even within one clock tick. */
    public long surfaceGeneration;
    public boolean isHelperRecoveryProtected(long nowMs) {
        return displayId > 0 && helperReattachDeadlineMs > nowMs;
    }

    public String title;
    public String state;          // LIVE | HIBERNATED | MINIMIZED
    public String presentation;   // FLOATING | MAXIMIZED | SNAP_*
    public IntRect frame;         // Outer window frame on compositor canvas (includes header chrome)
    public IntRect restoreFrame;  // Saved floating frame prior to maximize/snap
    public IntRect preFullscreenFrame; // Exact frame immediately before entering fullscreen
    public String preFullscreenPresentation; // Exact presentation immediately before entering fullscreen
    public IntRect preStageFrame;
    public IntRect preStageRestoreFrame;
    public String preStagePresentation;
    /** Transient app-requested orientation never replaces the user's saved geometry. */
    public IntRect preAutoOrientationFrame;
    public boolean manualOrientationOverride;
    /** User-chosen floating geometry, including explicitly restored task layouts. */
    public boolean userAdjustedGeometry;
    public String orientationActivityKey = "";
    public int orientationRequest = Integer.MIN_VALUE;

    public boolean renderResolutionPinned;
    public int contentWidth;      // VirtualDisplay internal pixel width
    public int contentHeight;     // VirtualDisplay internal pixel height
    public int contentDpi;        // VirtualDisplay internal densityDpi

    public int displayId = -1;
    public String vdUniqueId = "";
    public int taskId = -1;
    public int taskConfirmedDisplayId = -1;
    public int zOrder = 0;
    public boolean focused = false;
    /** Hidden by Stage Manager only; its live display and task remain attached. */
    public boolean stageParked = false;
    public long lastActiveAtMs = 0L;
    public long lastLaunchAtMs = 0L;
    public long lastResizeAtMs = 0L;
    public long minimizedAtMs = 0L;
    public int emptyDisplayTicks = 0;
    public long emptySinceMs = 0L;
    public long snapshotVersion = 0L;
    public byte[] hibernatedSnapshotBytes;

    public WindowSession(
            int windowId,
            String pkg,
            String activityClass,
            String title,
            IntRect initialFrame,
            int contentWidth,
            int contentHeight,
            int contentDpi,
            long nowMs) {
        this(windowId, pkg, UserProfileAppPolicy.PRIMARY_USER_ID, UserProfileAppPolicy.PROFILE_PRIMARY,
                activityClass, title, initialFrame, contentWidth, contentHeight, contentDpi, nowMs);
    }

    public WindowSession(
            int windowId,
            String pkg,
            int userId,
            String profileType,
            String activityClass,
            String title,
            IntRect initialFrame,
            int contentWidth,
            int contentHeight,
            int contentDpi,
            long nowMs) {
        this.windowId = windowId;
        this.pkg = pkg != null ? pkg : "";
        this.userId = Math.max(0, userId);
        this.profileType = UserProfileAppPolicy.normalizeProfileType(profileType, this.userId);
        this.activityClass = activityClass != null ? activityClass : "";
        this.title = (title != null && !title.isEmpty()) ? title : this.pkg;
        // Start in LIVE so client mounts TextureView and calls attachWindowSurface() immediately;
        // isLive() remains false until displayId > 0 is assigned.
        this.state = BridgeProtocol.STATE_LIVE;
        this.presentation = BridgeProtocol.PRES_FLOATING;
        this.frame = initialFrame;
        this.restoreFrame = initialFrame;
        this.contentWidth = contentWidth;
        this.contentHeight = contentHeight;
        this.contentDpi = contentDpi;
        this.lastActiveAtMs = nowMs;
        this.lastLaunchAtMs = nowMs;
    }

    /**
     * Records a live VirtualDisplay resize transition and clears any transient
     * empty-display ticks accumulated while the display momentarily transitioned through STATE_OFF.
     */
    public void markResized(long nowMs) {
        this.lastResizeAtMs = nowMs;
        this.emptyDisplayTicks = 0;
        this.emptySinceMs = 0L;
    }

    public boolean matchesApp(String targetPkg, int targetUserId) {
        return targetPkg != null && targetPkg.equals(this.pkg) && this.userId == Math.max(0, targetUserId);
    }

    public String appKey() {
        return UserProfileAppPolicy.formatAppKey(pkg, userId);
    }

    public boolean isLive() {
        return BridgeProtocol.STATE_LIVE.equals(state) && displayId > 0;
    }

    public boolean isMinimized() {
        return stageParked || BridgeProtocol.STATE_MINIMIZED.equals(state);
    }

    public boolean isStageProtected() {
        return stageParked || (!isMinimized() && preStageFrame != null);
    }

    public boolean isHibernated() {
        return BridgeProtocol.STATE_HIBERNATED.equals(state);
    }

    public String toJson() {
        SimpleJson.ObjectBuilder b = new SimpleJson.ObjectBuilder()
                .put("windowId", windowId)
                .put("pkg", pkg)
                .put("userId", userId)
                .put("cls", activityClass)
                .put("title", title)
                .put("state", state)
                .put("stageParked", stageParked)
                .put("presentation", presentation)
                .put("left", frame.left)
                .put("top", frame.top)
                .put("right", frame.right)
                .put("bottom", frame.bottom)
                .put("geometryInstanceSlot", geometryInstanceSlot)
                .put("independentTask", independentTask)
                .put("renderResolutionPinned", renderResolutionPinned)
                .put("contentW", contentWidth)
                .put("contentH", contentHeight)
                .put("contentDpi", contentDpi)
                .put("displayId", displayId)
                .put("displayUniqueId", vdUniqueId)
                .put("taskId", taskId)
                .put("taskVerified", displayId > 0 && taskId > 0 && taskConfirmedDisplayId == displayId)
                .put("widgetActionPending", widgetActionUntilMs > System.currentTimeMillis())
                .put("zOrder", zOrder)
                .put("focused", focused)
                .put("snapshotVer", snapshotVersion)
                .put("hasSnapshot", hibernatedSnapshotBytes != null && hibernatedSnapshotBytes.length > 0);
        if (!profileType.isEmpty()) {
            b.put("profileType", profileType);
        }
        if (!manualOrientationOverride && orientationRequest != Integer.MIN_VALUE && preStageFrame == null
                && !(userAdjustedGeometry && BridgeProtocol.PRES_FLOATING.equals(presentation))) {
            b.put("appOrientationDirection", AppOrientationPolicy.direction(orientationRequest));
        }
        if (preAutoOrientationFrame != null) {
            b.put("orientationBaseLeft", preAutoOrientationFrame.left)
                .put("orientationBaseTop", preAutoOrientationFrame.top)
                .put("orientationBaseRight", preAutoOrientationFrame.right)
                .put("orientationBaseBottom", preAutoOrientationFrame.bottom);
        }
        return b.build();
    }
}
