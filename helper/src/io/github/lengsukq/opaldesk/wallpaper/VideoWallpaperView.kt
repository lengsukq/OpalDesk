package io.github.lengsukq.opaldesk.wallpaper

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.PowerManager
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore

object WallpaperPlaybackPolicy {
    fun allows(fullscreen: Boolean, casting: Boolean, memoryPressure: Int, powerSave: Boolean, hot: Boolean): Boolean =
        !fullscreen && !casting && memoryPressure < 2 && !powerSave && !hot
}

/** At most one decoder across all desktop displays and wallpaper previews. */
private object DecoderLease {
    private var owner: VideoWallpaperView? = null
    @Synchronized fun acquire(token: VideoWallpaperView): Boolean {
        if (owner != null && owner !== token) {
            if (!token.preview || owner?.preview == true) return false
            owner?.yieldDecoder()
        }
        owner = token
        return true
    }
    @Synchronized fun release(token: VideoWallpaperView) { if (owner === token) owner = null }
}

class VideoWallpaperView(context: Context, private val asset: VideoWallpaperAsset, internal val preview: Boolean = false) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var failed = false
    private var lastState: String? = null
    private val logContext get() = "asset=${asset.id.take(8)} preview=$preview display=${display?.displayId ?: -1}"
    private fun stateLog(state: String) {
        if (lastState == state) return
        lastState = state
        OpalLogStore.i("VideoWallpaper", "$logContext $state")
    }
    private val power = context.getSystemService(PowerManager::class.java)
    private val retry = Runnable { refresh() }

    init {
        isOpaque = false
        alpha = 0f
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }
    private fun refresh() {
        removeCallbacks(retry)
        if (!isAttachedToWindow || windowVisibility != VISIBLE || !isAvailable || failed) {
            if (!failed) stateLog("waiting attached=$isAttachedToWindow visibility=$windowVisibility surface=$isAvailable")
            stop(); return
        }
        val casting = BridgeClient.remoteStatusFlow.value.connected
        val memory = BridgeClient.sceneFlow.value.memoryPressure
        val powerSave = power?.isPowerSaveMode == true
        val thermal = power?.currentThermalStatus ?: 0
        val allowed = WallpaperPlaybackPolicy.allows(false, casting, memory, powerSave,
            thermal >= PowerManager.THERMAL_STATUS_SEVERE)
        if (!allowed) {
            stateLog("policy_paused cast=$casting memory=$memory powerSave=$powerSave thermal=$thermal")
            stop()
        }
        else if (player == null && DecoderLease.acquire(this)) {
            var stage = "surface"
            try {
                stateLog("prepare bytes=${asset.video.length()} view=${width}x$height")
                val texture = surfaceTexture ?: error("No texture")
                val output = Surface(texture)
                surface = output
                stage = "create_player"
                val mp = MediaPlayer()
                player = mp
                stage = "data_source"
                mp.setDataSource(asset.video.absolutePath)
                stage = "set_surface"
                mp.setSurface(output)
                stage = "configure"
                mp.isLooping = true
                mp.setVolume(0f, 0f)
                mp.setOnVideoSizeChangedListener { p, w, h -> if (player === p) crop(w, h) }
                // TextureView may skip drawing at alpha=0, so don't rely only
                // on onSurfaceTextureUpdated to reveal a successfully started decoder.
                mp.setOnInfoListener { p, what, _ ->
                    if (player === p && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        alpha = 1f
                        stateLog("first_frame")
                        true
                    } else false
                }
                mp.setOnPreparedListener { p ->
                    if (player === p) runCatching {
                        stateLog("prepared video=${p.videoWidth}x${p.videoHeight}")
                        crop(p.videoWidth, p.videoHeight)
                        p.start()
                        stateLog("started")
                    }.onFailure { fail("start exception=${it.javaClass.simpleName}") }
                }
                mp.setOnErrorListener { p, what, extra -> if (player === p) fail("player_error what=$what extra=$extra"); true }
                stage = "prepare_async"
                mp.prepareAsync()
            } catch (e: Exception) { fail("$stage exception=${e.javaClass.simpleName}") }
        } else if (player == null) stateLog("decoder_lease_busy")
        if (!failed) postDelayed(retry, 2000)
    }
    private fun crop(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || width <= 0 || height <= 0) return
        val scale = maxOf(width.toFloat() / w, height.toFloat() / h)
        setTransform(Matrix().apply { setScale(w * scale / width, h * scale / height, width / 2f, height / 2f) })
    }
    private fun fail(reason: String) {
        OpalLogStore.w("VideoWallpaper", "$logContext failed $reason")
        failed = true
        stop()
    }
    internal fun yieldDecoder() {
        stateLog("decoder_yield")
        stop()
        if (isAttachedToWindow && windowVisibility == VISIBLE) postDelayed(retry, 2000)
    }
    private fun stop() {
        removeCallbacks(retry)
        alpha = 0f
        val old = player
        player = null
        runCatching { old?.release() }.onFailure {
            OpalLogStore.w("VideoWallpaper", "$logContext release_failed exception=${it.javaClass.simpleName}")
        }
        surface?.release()
        surface = null
        DecoderLease.release(this)
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(retry) }
    override fun onDetachedFromWindow() { stateLog("detached"); stop(); super.onDetachedFromWindow() }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) post(retry) else { stateLog("hidden visibility=$visibility"); stop() }
    }
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) { refresh() }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        player?.let { runCatching { crop(it.videoWidth, it.videoHeight) } }
    }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { stateLog("surface_destroyed"); stop(); return true }
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (player != null && alpha == 0f) { alpha = 1f; stateLog("first_frame") }
    }
}

@Composable
fun VideoWallpaperLayer(asset: VideoWallpaperAsset, modifier: Modifier = Modifier) {
    key(asset.id) { AndroidView(factory = { VideoWallpaperView(it, asset) }, modifier = modifier) }
}
