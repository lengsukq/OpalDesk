package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;

/** Immutable, short-lived renderer authorization for direct remote input.
 * Coordinates are actual desktop display pixels, not logical window frames. */
public final class RemoteInputHitMap {
    public final long generation, expiresAtNanos;
    public final int desktopDisplay, desktopWidth, desktopHeight;
    public final int windowId, displayId, taskId, width, height;
    public final String uniqueId;
    public final String presentation;
    public final IntRect frame, surface, safe;
    public final java.util.Map<Integer, IntRect> blockers;
    public final java.util.Map<Integer, Integer> layerOrders;
    public final java.util.Set<Integer> occludingIds;

    public RemoteInputHitMap(long generation, long expiresAtNanos, int desktopDisplay,
            int desktopWidth, int desktopHeight, int windowId, int displayId, int taskId,
            String uniqueId, int width, int height, String presentation, IntRect frame, IntRect surface, IntRect safe) {
        this(generation, expiresAtNanos, desktopDisplay, desktopWidth, desktopHeight, windowId, displayId, taskId,
                uniqueId, width, height, presentation, frame, surface, safe, java.util.Collections.emptyMap());
    }

    public boolean matchesLayer(int id, int rawZ) {
        return layerOrders.isEmpty() || java.util.Objects.equals(layerOrders.get(id), rawZ);
    }

    public RemoteInputHitMap(long generation, long expiresAtNanos, int desktopDisplay,
            int desktopWidth, int desktopHeight, int windowId, int displayId, int taskId,
            String uniqueId, int width, int height, String presentation, IntRect frame, IntRect surface, IntRect safe,
            java.util.Map<Integer, IntRect> blockers) {
        this(generation, expiresAtNanos, desktopDisplay, desktopWidth, desktopHeight, windowId, displayId, taskId,
                uniqueId, width, height, presentation, frame, surface, safe, blockers,
                java.util.Collections.emptyMap(), blockers.keySet());
    }

    public RemoteInputHitMap(long generation, long expiresAtNanos, int desktopDisplay,
            int desktopWidth, int desktopHeight, int windowId, int displayId, int taskId,
            String uniqueId, int width, int height, String presentation, IntRect frame, IntRect surface, IntRect safe,
            java.util.Map<Integer, IntRect> blockers, java.util.Map<Integer, Integer> layerOrders,
            java.util.Set<Integer> occludingIds) {
        this.generation = generation; this.expiresAtNanos = expiresAtNanos;
        this.desktopDisplay = desktopDisplay; this.desktopWidth = desktopWidth; this.desktopHeight = desktopHeight;
        this.windowId = windowId; this.displayId = displayId; this.taskId = taskId;
        this.uniqueId = uniqueId; this.width = width; this.height = height;
        this.presentation = presentation; this.frame = frame; this.surface = surface; this.safe = safe;
        this.blockers = java.util.Collections.unmodifiableMap(new java.util.HashMap<>(blockers));
        this.layerOrders = java.util.Collections.unmodifiableMap(new java.util.HashMap<>(layerOrders));
        this.occludingIds = java.util.Collections.unmodifiableSet(new java.util.HashSet<>(occludingIds));
    }

    /** Heartbeats renew validity but never change the destination of an in-flight contact. */
    public boolean sameTarget(RemoteInputHitMap other) {
        return other != null && generation == other.generation && desktopDisplay == other.desktopDisplay
                && desktopWidth == other.desktopWidth && desktopHeight == other.desktopHeight
                && windowId == other.windowId && displayId == other.displayId && taskId == other.taskId
                && width == other.width && height == other.height && java.util.Objects.equals(uniqueId, other.uniqueId)
                && java.util.Objects.equals(presentation, other.presentation) && frame.equals(other.frame)
                && surface.equals(other.surface) && safe.equals(other.safe) && blockers.equals(other.blockers)
                && layerOrders.equals(other.layerOrders) && occludingIds.equals(other.occludingIds);
    }

    public boolean validGeometry() {
        if (blockers.size() > 64 || blockers.containsKey(windowId)) return false;
        if (!blockers.keySet().containsAll(occludingIds)) return false;
        if (!layerOrders.isEmpty() && (layerOrders.size() != blockers.size() + 1
                || !layerOrders.containsKey(windowId) || !layerOrders.keySet().containsAll(blockers.keySet()))) return false;
        if (layerOrders.isEmpty() && !occludingIds.equals(blockers.keySet())) return false;
        for (IntRect r : blockers.values()) if (!withinDesktop(r)) return false;
        return desktopWidth > 1 && desktopHeight > 1 && width > 1 && height > 1 && presentation != null
                && withinDesktop(frame) && withinDesktop(surface) && withinDesktop(safe)
                && surface.left >= frame.left && surface.top >= frame.top
                && surface.right <= frame.right && surface.bottom <= frame.bottom;
    }

    private boolean withinDesktop(IntRect r) {
        return r != null && !r.isEmpty() && r.left >= 0 && r.top >= 0 && r.right <= desktopWidth && r.bottom <= desktopHeight;
    }

    /** Only unpressed wheels in the settled app content, excluding chrome and reveal edges. */
    public boolean hitsScroll(long now, int sourceDisplay, int sourceWidth, int sourceHeight,
            int action, int buttons, float x, float y) {
        return action == 8 && buttons == 0 && hitsContent(now, sourceDisplay, sourceWidth, sourceHeight, x, y);
    }

    public boolean hitsContent(long now, int sourceDisplay, int sourceWidth, int sourceHeight, float x, float y) {
        if (!validGeometry() || now - expiresAtNanos >= 0 || sourceDisplay != desktopDisplay || desktopDisplay <= 0
                || sourceWidth != desktopWidth || sourceHeight != desktopHeight
                || !Float.isFinite(x) || !Float.isFinite(y)) return false;
        // Keep desktop edge gestures and reveal areas on the desktop path.
        float margin = Math.max(32f, Math.min(desktopWidth, desktopHeight) * 0.06f);
        float inset = Math.max(24f, Math.min(surface.width(), surface.height()) * 0.04f);
        // Renderer supplies actual stacking, including pinned windows. Uncertain ties
        // stay blocked. All frames and raw layer orders are still validated by daemon.
        for (int id : occludingIds) {
            IntRect r = blockers.get(id);
            if (x >= r.left - 26f && x < r.right + 26f && y >= r.top - 26f && y < r.bottom + 26f) return false;
        }
        return x >= Math.max(Math.max(margin, safe.left), surface.left + inset)
                && y >= Math.max(Math.max(margin, safe.top), surface.top + inset)
                && x < Math.min(Math.min(desktopWidth - margin, safe.right), surface.right - inset)
                && y < Math.min(Math.min(desktopHeight - margin, safe.bottom), surface.bottom - inset);
    }

    public float mapX(float x) { return (x - surface.left) * width / surface.width(); }
    public float mapY(float y) { return (y - surface.top) * height / surface.height(); }
}
