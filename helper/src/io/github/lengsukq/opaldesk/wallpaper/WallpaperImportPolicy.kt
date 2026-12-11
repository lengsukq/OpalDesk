package io.github.lengsukq.opaldesk.wallpaper

import java.util.Locale

/** Some document providers report MP4 as a generic binary or omit its MIME type. */
internal object WallpaperImportPolicy {
    private val videoExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp")
    fun isVideo(mimeType: String?, displayName: String?): Boolean {
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime.startsWith("video/")) return true
        if (mime.startsWith("image/")) return false
        val extension = displayName.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in videoExtensions
    }
}
