package io.github.lengsukq.opaldesk.wallpaper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperImportPolicyTest {
    @Test fun detectsVideoWithGenericOrMissingMimeType() {
        assertTrue(WallpaperImportPolicy.isVideo("application/octet-stream", "wallpaper.MP4"))
        assertTrue(WallpaperImportPolicy.isVideo(null, "wallpaper.mp4"))
        assertTrue(WallpaperImportPolicy.isVideo("video/mp4", null))
    }

    @Test fun doesNotReinterpretKnownImageOrUnknownFile() {
        assertFalse(WallpaperImportPolicy.isVideo("image/jpeg", "test.mp4"))
        assertFalse(WallpaperImportPolicy.isVideo(null, "test.jpg"))
        assertFalse(WallpaperImportPolicy.isVideo("application/octet-stream", "test.bin"))
    }
}
