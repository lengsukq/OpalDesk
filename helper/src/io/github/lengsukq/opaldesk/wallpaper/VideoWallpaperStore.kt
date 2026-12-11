package io.github.lengsukq.opaldesk.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VideoWallpaperAsset(val id: String, val video: File, val poster: File)

/** App-private immutable assets; active wallpaper and saved themes own references. */
object VideoWallpaperStore {
    const val MAX_BYTES = 100L * 1024 * 1024
    const val MAX_DURATION_MS = 60_000L
    private val state = MutableStateFlow<VideoWallpaperAsset?>(null)
    private val pending = mutableSetOf<String>()
    private var hydrated = false
    private fun root(ctx: Context) = File(ctx.applicationContext.filesDir, "opal_video_wallpapers")
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("opal_video_wallpaper_v1", Context.MODE_PRIVATE)
    private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    private fun asset(ctx: Context, id: String): VideoWallpaperAsset? {
        if (!validId(id)) return null
        val dir = File(root(ctx), id)
        val video = File(dir, "video.mp4")
        val poster = File(dir, "poster.jpg")
        return if (video.isFile && video.length() > 0 && poster.isFile && poster.length() > 0)
            VideoWallpaperAsset(id, video, poster) else null
    }

    @Synchronized
    fun observe(ctx: Context): kotlinx.coroutines.flow.StateFlow<VideoWallpaperAsset?> {
        if (!hydrated) {
            val active = prefs(ctx).getString("active", null)
            state.value = active?.let { asset(ctx, it) }
            if (active != null) OpalLogStore.i("VideoWallpaper", "hydrate active=true available=${state.value != null}")
            hydrated = true
            cleanup(ctx)
        }
        return state.asStateFlow()
    }

    /** Call on a worker thread. Keep current wallpaper untouched until preview is accepted. */
    fun import(ctx: Context, uri: Uri): VideoWallpaperAsset? {
        val id = UUID.randomUUID().toString()
        synchronized(this) { observe(ctx); pending.add(id) }
        val dir = File(root(ctx), id)
        var stage = "create_dir"
        val logId = id.take(8)
        return runCatching {
            check(dir.mkdirs())
            val video = File(dir, "video.mp4")
            val poster = File(dir, "poster.jpg")
            stage = "copy_video"
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                video.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buf)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_BYTES)
                        out.write(buf, 0, count)
                    }
                    require(total > 0)
                }
            } ?: error("Unreadable video")
            stage = "metadata"
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(video.absolutePath)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                OpalLogStore.i("VideoWallpaper", "import asset=$logId bytes=${video.length()} durationMs=$duration size=${w}x$h")
                require(duration in 1..MAX_DURATION_MS && w in 1..4096 && h in 1..4096)
                stage = "poster"
                val scale = minOf(1f, 1920f / maxOf(w, h))
                val posterW = (w * scale).toInt().coerceAtLeast(1)
                val posterH = (h * scale).toInt().coerceAtLeast(1)
                // Not every encoder has a decodable sync sample at time zero.
                // Try two bounded alternatives without ever decoding an unscaled frame.
                val frame = sequenceOf(0L, duration * 500L, -1L)
                    .mapNotNull { timeUs ->
                        runCatching {
                            retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                posterW, posterH)
                        }.getOrNull()
                    }.firstOrNull() ?: error("No video frame")
                try { poster.outputStream().use { check(frame.compress(Bitmap.CompressFormat.JPEG, 88, it)) } }
                finally { frame.recycle() }
            } finally { retriever.release() }
            stage = "validate_asset"
            (asset(ctx, id) ?: error("Incomplete asset")).also {
                OpalLogStore.i("VideoWallpaper", "import_ok asset=$logId")
            }
        }.getOrElse {
            OpalLogStore.w("VideoWallpaper", "import_failed asset=$logId stage=$stage exception=${it.javaClass.simpleName}")
            discard(ctx, id)
            null
        }
    }

    @Synchronized
    fun activate(ctx: Context, id: String): Boolean {
        observe(ctx)
        val next = asset(ctx, id) ?: run {
            OpalLogStore.w("VideoWallpaper", "activate_failed reason=missing_asset")
            return false
        }
        if (!prefs(ctx).edit().putString("active", id).commit()) {
            OpalLogStore.w("VideoWallpaper", "activate_failed reason=persist")
            return false
        }
        AppPrefs.setCustomWallpaperPath(ctx, next.poster.absolutePath)
        state.value = next
        pending.remove(id)
        cleanup(ctx)
        OpalLogStore.i("VideoWallpaper", "activated asset=${id.take(8)}")
        return true
    }

    @Synchronized
    fun clear(ctx: Context): Boolean {
        observe(ctx)
        if (!prefs(ctx).edit().remove("active").commit()) return false
        state.value = null
        cleanup(ctx)
        return true
    }

    @Synchronized
    fun retain(ctx: Context, themeId: String, id: String): Boolean =
        validId(themeId) && asset(ctx, id) != null && prefs(ctx).edit().putString("theme_$themeId", id).commit()

    @Synchronized
    fun release(ctx: Context, themeId: String) {
        if (validId(themeId) && prefs(ctx).edit().remove("theme_$themeId").commit()) cleanup(ctx)
    }

    @Synchronized
    fun discard(ctx: Context, id: String) {
        pending.remove(id)
        cleanup(ctx)
    }

    private fun cleanup(ctx: Context) {
        val keep = prefs(ctx).all.filterKeys { it == "active" || it.startsWith("theme_") }
            .values.filterIsInstance<String>().toSet() + pending
        root(ctx).listFiles()?.forEach { if (validId(it.name) && it.name !in keep) it.deleteRecursively() }
    }
}
