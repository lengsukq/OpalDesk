package io.github.lengsukq.opaldesk.compositor

import android.graphics.Bitmap
import android.util.LruCache
import android.view.TextureView
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight registry of mounted live [TextureView]s so Mission Control / Exposé can capture
 * real-time window previews on the UI thread without daemon snapshot IPC.
 */
object LiveWindowPreviewRegistry {
    private const val MAX_PREVIEW_CACHE_KB = 12 * 1024 // 12 MiB cap for Android 17 MemoryLimiter safety
    const val RESIZE_BRIDGE_MAX_LONG_EDGE = 768
    private val liveViews = ConcurrentHashMap<Int, WeakReference<TextureView>>()
    private val liveContainers = ConcurrentHashMap<Int, WeakReference<WindowSurfaceContainerView>>()
    private val renderedTextures = ConcurrentHashMap<Int, WeakReference<TextureView>>()
    private val cachedPreviews = object : LruCache<Int, Bitmap>(MAX_PREVIEW_CACHE_KB) {
        override fun sizeOf(key: Int, value: Bitmap): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    /** Read on the renderer thread. A logical fullscreen frame alone is not a hit-test grant. */
    internal fun isExactInputSurface(windowId: Int, displayId: Int, bounds: io.github.lengsukq.opaldesk.protocol.WindowRect): Boolean {
        val view = liveViews[windowId]?.get() ?: return false
        val width = bounds.width; val height = bounds.height
        if (!hasRenderedSurface(windowId) || !view.isAttachedToWindow || !view.isShown ||
            view.display?.displayId != displayId || view.width != width || view.height != height ||
            !view.matrix.isIdentity || !view.getTransform(android.graphics.Matrix()).isIdentity) return false
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val visible = android.graphics.Rect()
        return location[0] == bounds.left && location[1] == bounds.top && view.getGlobalVisibleRect(visible) &&
            visible.width() == width && visible.height() == height
    }

    fun register(windowId: Int, view: TextureView) {
        liveViews[windowId] = WeakReference(view)
    }

    fun unregister(windowId: Int, view: TextureView) {
        val current = liveViews[windowId]?.get()
        if (current == null || current === view) {
            liveViews.remove(windowId)
        }
        if (renderedTextures[windowId]?.get() === view) {
            renderedTextures.remove(windowId)
            io.github.lengsukq.opaldesk.automation.McpTraceHooks.surface(windowId, "detached")
        }
    }

    /** Updated only after a real buffer arrives, not merely when a Surface is attached. */
    fun markRendered(windowId: Int, view: TextureView) {
        if (liveViews[windowId]?.get() === view) {
            val first = io.github.lengsukq.opaldesk.automation.McpTraceHooks.enabled() &&
                renderedTextures[windowId]?.get() !== view
            renderedTextures[windowId] = WeakReference(view)
            if (first) io.github.lengsukq.opaldesk.automation.McpTraceHooks.surface(windowId, "first_frame")
        }
    }

    fun hasRenderedSurface(windowId: Int): Boolean {
        val view = liveViews[windowId]?.get() ?: return false
        return view.isAvailable && renderedTextures[windowId]?.get() === view &&
            liveContainers[windowId]?.get()?.resizeBridgeBitmap == null
    }

    internal fun registerContainer(windowId: Int, container: WindowSurfaceContainerView) {
        liveContainers[windowId] = WeakReference(container)
    }

    internal fun unregisterContainer(windowId: Int, container: WindowSurfaceContainerView) {
        val current = liveContainers[windowId]?.get()
        if (current == null || current === container) {
            liveContainers.remove(windowId)
        }
    }

    /**
     * Synchronously captures the currently settled TextureView frame and covers it with the
     * in-hierarchy sibling `bridgeOverlayView` (`ImageView` strictly above `TextureView` inside
     * the same `FrameLayout`) BEFORE `BridgeClient` dispatches `VirtualDisplay.resize()`.
     * If a bridge is already active (rapid back-to-back resizes), preserves the pristine bitmap
     * instead of snapshotting an intermediate SurfaceFlinger transition frame.
     */
    fun armResizeBridgeSync(windowId: Int, maxLongEdge: Int = RESIZE_BRIDGE_MAX_LONG_EDGE): Boolean {
        val container = liveContainers[windowId]?.get() ?: return false
        val bmp = container.resizeBridgeBitmap?.takeUnless { it.isRecycled }
            ?: captureFresh(windowId, maxLongEdge)
            ?: getCachedPreview(windowId)
        if (bmp != null && !bmp.isRecycled) {
            container.showResizeBridgeSync(bmp)
            OpalLogStore.i(
                "ResizeBridge",
                "showSync wid=$windowId view=${container.width}x${container.height} bmp=${bmp.width}x${bmp.height}",
            )
            return true
        }
        return false
    }

    /** Must be called on the Android main thread (uses [TextureView.getBitmap]). */
    fun captureLivePreview(windowId: Int, maxLongEdge: Int = 540): Bitmap? {
        // Do not read intermediate SurfaceFlinger buffers during a native resize.
        val fresh = frozenFrame(windowId) ?: captureFresh(windowId, maxLongEdge)
        if (fresh != null) {
            cachedPreviews.put(windowId, fresh)
            return fresh
        }
        return getCachedPreview(windowId)
    }

    /** User screenshots are not stored in the thumbnail LRU. */
    internal fun captureFreshAutomationFrame(windowId: Int, maxLongEdge: Int): Bitmap? =
        if (hasRenderedSurface(windowId)) captureFresh(windowId, maxLongEdge) else null

    fun captureScreenshot(windowId: Int, maxLongEdge: Int): Bitmap? =
        captureFresh(windowId, maxLongEdge) ?: frozenFrame(windowId) ?: getCachedPreview(windowId)

    /** Motion snapshots never replace the normal preview cache or the resize overlay frame. */
    fun captureAnimationPreview(windowId: Int, maxLongEdge: Int = 540): Bitmap? =
        frozenFrame(windowId) ?: captureFresh(windowId, maxLongEdge) ?: getCachedPreview(windowId)

    private fun frozenFrame(windowId: Int): Bitmap? =
        liveContainers[windowId]?.get()?.resizeBridgeBitmap?.takeUnless { it.isRecycled }

    private fun captureFresh(windowId: Int, maxLongEdge: Int): Bitmap? {
        val view = liveViews[windowId]?.get() ?: return null
        if (!view.isAvailable || view.width <= 0 || view.height <= 0) return null
        return captureBitmap(view, maxLongEdge)
    }

    fun getCachedPreview(windowId: Int): Bitmap? {
        val bmp = cachedPreviews.get(windowId)
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    fun evict(windowId: Int) {
        liveViews.remove(windowId)
        renderedTextures.remove(windowId)
        liveContainers.remove(windowId)
        cachedPreviews.remove(windowId)
    }

    fun prunePreviews(existingIds: Set<Int>) {
        cachedPreviews.snapshot().keys.filterNot { it in existingIds }.forEach { cachedPreviews.remove(it) }
    }

    fun trimMemory(clearAll: Boolean) {
        if (clearAll) {
            cachedPreviews.evictAll()
        } else {
            cachedPreviews.trimToSize(MAX_PREVIEW_CACHE_KB / 2)
        }
    }

    private fun captureBitmap(view: TextureView, maxLongEdge: Int): Bitmap? {
        val vw = view.width.coerceAtLeast(1)
        val vh = view.height.coerceAtLeast(1)
        val scale = (maxLongEdge.toFloat() / maxOf(vw, vh).toFloat()).coerceAtMost(1f)
        val bw = (vw * scale).toInt().coerceAtLeast(64)
        val bh = (vh * scale).toInt().coerceAtLeast(64)
        return try {
            view.getBitmap(bw, bh)?.takeUnless { it.isRecycled }
        } catch (_: Throwable) {
            null
        }
    }
}
