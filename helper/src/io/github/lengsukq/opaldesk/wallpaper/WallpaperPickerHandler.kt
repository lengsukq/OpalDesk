package io.github.lengsukq.opaldesk.wallpaper

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.WallpaperStorage

object WallpaperPickerHandler {
    fun handle(activity: Activity, uri: Uri) {
        Thread({
            val ctx = activity.applicationContext
            val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
            val name = runCatching {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment
            val video = WallpaperImportPolicy.isVideo(mime, name)
            if (video) {
                val asset = VideoWallpaperStore.import(ctx, uri)
                activity.runOnUiThread {
                    if (asset == null) notify(activity, false)
                    else if (activity.isFinishing || activity.isDestroyed) VideoWallpaperStore.discard(ctx, asset.id)
                    else preview(activity, asset)
                }
            } else {
                val saved = WallpaperStorage.importWallpaperFromUri(ctx, uri)
                activity.runOnUiThread { notify(activity, saved != null) }
            }
        }, "OpalWallpaperImport").start()
    }
    private fun notify(activity: Activity, success: Boolean) {
        if (!activity.isDestroyed) Toast.makeText(activity,
            if (success) R.string.toast_wallpaper_updated else R.string.toast_wallpaper_read_failed, Toast.LENGTH_SHORT).show()
    }
    private fun preview(activity: Activity, asset: VideoWallpaperAsset) {
        val frame = FrameLayout(activity)
        val height = (220 * activity.resources.displayMetrics.density).toInt()
        frame.addView(ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageURI(Uri.fromFile(asset.poster))
        }, FrameLayout.LayoutParams(-1, height))
        frame.addView(VideoWallpaperView(activity, asset, preview = true), FrameLayout.LayoutParams(-1, height))
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.video_wallpaper_preview)
            .setMessage(R.string.video_wallpaper_preview_hint)
            .setView(frame)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.video_wallpaper_apply) { _, _ ->
                notify(activity, VideoWallpaperStore.activate(activity, asset.id))
            }.create()
        dialog.setOnDismissListener { VideoWallpaperStore.discard(activity, asset.id) }
        runCatching { dialog.show() }.onFailure { VideoWallpaperStore.discard(activity, asset.id) }
    }
}
