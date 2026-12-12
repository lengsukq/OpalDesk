package io.github.lengsukq.opaldesk.daemon.stream;

import android.content.ClipData;
import android.content.ClipDescription;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.SystemClock;

import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bidirectional Android <-> Mac clipboard synchronization service supporting plain UTF-8 text
 * and PNG images (up to 8 MiB) via {@code IClipboard} polling and atomic disk image caching.
 * Never acquires ContentResolver media providers from uid=2000 {@code app_process}.
 */
public final class ClipboardSyncService {
    public static final String DEFAULT_CLIPBOARD_IMAGE_DIR = "/sdcard/Pictures/OpalDesk";
    static final String TEMP_PASTE_LABEL = "OpalDeskPasteTmp";
    private static final long PASTE_SETTLE_BEFORE_KEY_MS = 30L;
    private static final long PASTE_SETTLE_AFTER_KEY_MS = 65L;
    private static final int MAX_CACHED_CLIP_IMAGES = 20;

    public interface ClipboardHost {
        void sendClipboardPush(long seq, String text);
        void sendClipboardImagePush(long seq, byte[] pngData);
    }

    static final class ClipboardSnapshot {
        final Object rawClip;
        final String plainText;
        final String imageUri;
        final boolean isTempPasteClip;
        final long version;

        ClipboardSnapshot(Object rawClip, String plainText, String imageUri, boolean isTempPasteClip) {
            this(rawClip, plainText, imageUri, isTempPasteClip, 0L);
        }

        ClipboardSnapshot(Object rawClip, String plainText, String imageUri, boolean isTempPasteClip, long version) {
            this.rawClip = rawClip;
            this.plainText = plainText;
            this.imageUri = imageUri;
            this.isTempPasteClip = isTempPasteClip;
            this.version = version;
        }
    }

    interface ClipboardBackend {
        ClipboardSnapshot capturePrimaryClip();
        void setPlainText(String label, String text);
        void restorePrimaryClip(ClipboardSnapshot snapshot);
        default void clearPrimaryClip() { setPlainText("OpalDesk", ""); }
        void sleepMs(long millis);
    }

    private static final ClipboardBackend DEFAULT_BACKEND = new ClipboardBackend() {
        @Override
        public ClipboardSnapshot capturePrimaryClip() {
            ClipData clip = AndroidServices.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) return null;
            ClipDescription desc = clip.getDescription();
            boolean isTemp = desc != null && desc.getLabel() != null
                    && TEMP_PASTE_LABEL.contentEquals(desc.getLabel());
            ClipData.Item item = clip.getItemAt(0);
            String text = (item != null && item.getText() != null) ? item.getText().toString() : null;
            String uri = (item != null && item.getUri() != null) ? item.getUri().toString() : null;
            return new ClipboardSnapshot(clip, text, uri, isTemp, desc != null && android.os.Build.VERSION.SDK_INT >= 26 ? desc.getTimestamp() : 0L);
        }

        @Override
        public void setPlainText(String label, String text) {
            AndroidServices.setPrimaryClip(ClipData.newPlainText(label, text));
        }

        @Override
        public void restorePrimaryClip(ClipboardSnapshot snapshot) {
            if (snapshot != null && snapshot.rawClip instanceof ClipData) {
                AndroidServices.setPrimaryClip((ClipData) snapshot.rawClip);
            }
        }

        @Override
        public void sleepMs(long millis) {
            if (millis > 0L) {
                SystemClock.sleep(millis);
            }
        }
    };

    private final File clipboardImageDir;
    private final ClipboardBackend backend;
    private final Object clipboardLock = new Object();
    private final AtomicLong sequence = new AtomicLong(1L);
    private ClipboardSnapshot baseline;
    private boolean initialized;
    private boolean pasteInProgress;

    public ClipboardSyncService() {
        this(null, DEFAULT_BACKEND);
    }

    ClipboardSyncService(File clipboardImageDir, ClipboardBackend backend) {
        this.clipboardImageDir = clipboardImageDir != null ? clipboardImageDir : new File(DEFAULT_CLIPBOARD_IMAGE_DIR);
        this.backend = backend != null ? backend : DEFAULT_BACKEND;
    }

    /** Explicit refresh for one authenticated session. Never modifies the shared poll baseline. */
    void pushCurrentClipboard(ClipboardHost host, BooleanSupplier stillOwner, Object deliveryLock) {
        ClipboardSnapshot snapshot;
        synchronized (clipboardLock) {
            if (host == null || pasteInProgress) return;
            snapshot = backend.capturePrimaryClip();
        }
        if (snapshot != null && snapshot.isTempPasteClip) return;
        sendSnapshot(host, snapshot, stillOwner, deliveryLock);
    }

    private boolean sameSnapshot(ClipboardSnapshot a, ClipboardSnapshot b) {
        if (a == null || b == null) return a == b;
        return a.version == b.version && Objects.equals(a.plainText, b.plainText)
                && Objects.equals(a.imageUri, b.imageUri) && a.isTempPasteClip == b.isTempPasteClip;
    }

    /** Called on owner change before the first periodic poll; do not disclose old content implicitly. */
    void primeClipboard() {
        synchronized (clipboardLock) {
            if (pasteInProgress) return;
            ClipboardSnapshot current = backend.capturePrimaryClip();
            if (current != null && current.isTempPasteClip) return;
            baseline = current;
            initialized = true;
        }
    }

    private void markRemoteWrite(String expectedText, String expectedUri) {
        ClipboardSnapshot actual = backend.capturePrimaryClip();
        if (actual != null && !actual.isTempPasteClip && Objects.equals(expectedText, actual.plainText)
                && Objects.equals(expectedUri, actual.imageUri)) {
            baseline = actual;
            initialized = true;
        }
    }

    private boolean sendSnapshot(ClipboardHost host, ClipboardSnapshot snapshot, BooleanSupplier stillOwner, Object deliveryLock) {
        ClipData clip = snapshot != null && snapshot.rawClip instanceof ClipData ? (ClipData) snapshot.rawClip : null;
        Uri uri = snapshot != null && snapshot.imageUri != null ? Uri.parse(snapshot.imageUri) : null;
        byte[] png = uri != null && clip != null && isImageClip(clip, uri) ? readClipboardImageAsPng(uri) : null;
        String text = snapshot != null && snapshot.plainText != null ? snapshot.plainText : "";
        if (text.length() > 256 * 1024 || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 256 * 1024) text = "";
        synchronized (clipboardLock) {
            // A local copy or another session's write during image conversion invalidates this snapshot.
            if (!stillOwner.getAsBoolean() || pasteInProgress || !sameSnapshot(snapshot, backend.capturePrimaryClip())) return false;
            synchronized (deliveryLock) {
                if (!stillOwner.getAsBoolean()) return false;
                long seq = sequence.incrementAndGet();
                if (png != null && png.length <= OpalCastProtocol.MAX_CLIPBOARD_IMAGE_BYTES && OpalCastProtocol.isValidPngHeader(png)) {
                    host.sendClipboardImagePush(seq, png);
                } else {
                    host.sendClipboardPush(seq, text);
                }
                return true;
            }
        }
    }

    void writeText(String text) { writeText(text, () -> true, clipboardLock); }

    void writeText(String text, BooleanSupplier authorized, Object deliveryLock) {
        if (text == null) text = "";
        if (text.length() > 256 * 1024 || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 256 * 1024) return;
        synchronized (clipboardLock) {
            synchronized (deliveryLock) {
                if (!authorized.getAsBoolean()) return;
                backend.setPlainText("OpalDesk", text);
                markRemoteWrite(text, null);
            }
        }
    }

    /** Only the IME fallback uses a temporary clipboard transaction. */
    void pasteText(String text, Runnable pasteKey) { pasteText(text, pasteKey, () -> true, clipboardLock); }

    void pasteText(String text, Runnable pasteKey, BooleanSupplier authorized, Object deliveryLock) {
        if (text == null || text.isEmpty() || pasteKey == null) return;
        synchronized (clipboardLock) {
            ClipboardSnapshot prior;
            synchronized (deliveryLock) {
                if (!authorized.getAsBoolean()) return;
                prior = backend.capturePrimaryClip();
                backend.setPlainText(TEMP_PASTE_LABEL, text);
                pasteInProgress = true;
            }
        try {
            backend.sleepMs(PASTE_SETTLE_BEFORE_KEY_MS);
            pasteKey.run();
            backend.sleepMs(PASTE_SETTLE_AFTER_KEY_MS);
        } finally {
            synchronized (clipboardLock) {
                try {
                    ClipboardSnapshot current = backend.capturePrimaryClip();
                    // Never overwrite a real copy performed by the user during the fallback paste.
                    if (current != null && current.isTempPasteClip && Objects.equals(text, current.plainText)) {
                        if (prior != null && !prior.isTempPasteClip) backend.restorePrimaryClip(prior);
                        else backend.clearPrimaryClip();
                        ClipboardSnapshot restored = backend.capturePrimaryClip();
                        if (prior == null || sameContent(prior, restored)) {
                            baseline = restored;
                            initialized = true;
                        }
                    }
                } finally { pasteInProgress = false; }
            }
        }
        }
    }

    private static boolean sameContent(ClipboardSnapshot a, ClipboardSnapshot b) {
        return a != null && b != null && Objects.equals(a.plainText, b.plainText)
                && Objects.equals(a.imageUri, b.imageUri);
    }

    boolean writeImage(byte[] png, BooleanSupplier authorized, Object deliveryLock) {
        if (png == null) return false;
        if (png.length < OpalCastProtocol.PNG_MAGIC.length || png.length > OpalCastProtocol.MAX_CLIPBOARD_IMAGE_BYTES
                || !boundedPng(png) || !authorized.getAsBoolean()) return false;
        Uri imageUri = saveClipboardPngAndResolveUri(sequence.incrementAndGet(), png);
        if (imageUri == null) return false;
        synchronized (clipboardLock) {
            synchronized (deliveryLock) {
                if (!authorized.getAsBoolean()) {
                    new File(imageUri.getPath()).delete();
                    return false;
                }
                ClipData clip = new ClipData("OpalDesk Image", new String[]{"image/png"}, new ClipData.Item(imageUri));
                AndroidServices.setPrimaryClip(clip);
                markRemoteWrite(null, imageUri.toString());
            }
        }
        FileTransferReceiver.triggerMediaScanAsync(new File(imageUri.getPath()));
        return true;
    }

    static boolean boundedPng(byte[] png) {
        if (png == null || png.length < 33 || !OpalCastProtocol.isValidPngHeader(png)) return false;
        java.nio.ByteBuffer header = java.nio.ByteBuffer.wrap(png);
        int width = header.getInt(16), height = header.getInt(20);
        return header.getInt(8) == 13 && header.getInt(12) == 0x49484452
                && width > 0 && height > 0 && (long) width * height <= 16_000_000L;
    }

    private Uri saveClipboardPngAndResolveUri(long seq, byte[] png) {
        String fileName = "clip_" + Long.toUnsignedString(seq) + "_" + java.util.UUID.randomUUID() + ".png";
        // Always write atomically into /sdcard/Pictures/OpalDesk and trigger timeout-guarded
        // media scan via `am broadcast` instead of MediaStore / MediaScannerConnection.
        try {
            if (!clipboardImageDir.exists() && !clipboardImageDir.mkdirs()) {
                System.err.println("OPALDESK_CLIP_IMG_MKDIR_ERR dir=" + clipboardImageDir.getAbsolutePath());
                return null;
            }
            File canonicalBase = clipboardImageDir.getCanonicalFile();
            String safeName = FileTransferPathGuard.sanitizeFileName(fileName);
            if (safeName == null) return null;
            File target = new File(canonicalBase, safeName);
            FileTransferPathGuard.verifyInsideBaseDir(canonicalBase, target);

            AtomicFiles.writeAtomic(target, png, AtomicFiles.MODE_DEFAULT);
            pruneOldClipboardImages(canonicalBase);
            return Uri.fromFile(target);
        } catch (IOException | RuntimeException t) {
            System.err.println("OPALDESK_CLIP_IMG_DISK_ERR: " + t.getMessage());
            return null;
        }
    }

    private static void pruneOldClipboardImages(File dir) {
        try {
            File[] files = dir.listFiles((d, name) -> name != null && name.startsWith("clip_") && name.endsWith(".png"));
            if (files == null || files.length <= MAX_CACHED_CLIP_IMAGES) return;
            Arrays.sort(files, Comparator.comparingLong(File::lastModified));
            int toDelete = files.length - MAX_CACHED_CLIP_IMAGES;
            for (int i = 0; i < toDelete; i++) {
                if (!files[i].delete() && files[i].exists()) {
                    System.err.println("OPALDESK_CLIP_IMG_PRUNE_WARN failed to delete " + files[i].getName());
                }
            }
        } catch (SecurityException e) {
            System.err.println("OPALDESK_CLIP_IMG_PRUNE_ERR: " + e.getMessage());
        }
    }

    /** Invoked only by the bridge's one clipboard poll loop. */
    boolean pollAndroidClipboardOnce(ClipboardHost host, BooleanSupplier stillOwner, Object deliveryLock) {
        ClipboardSnapshot snapshot;
        synchronized (clipboardLock) {
            if (!stillOwner.getAsBoolean() || pasteInProgress || host == null) return false;
            snapshot = backend.capturePrimaryClip();
            if (snapshot != null && snapshot.isTempPasteClip) return false;
            if (!initialized) {
                baseline = snapshot; initialized = true; return false;
            }
            if (sameSnapshot(snapshot, baseline)) return false;
        }
        if (!sendSnapshot(host, snapshot, stillOwner, deliveryLock)) return false;
        synchronized (clipboardLock) {
            if (sameSnapshot(snapshot, backend.capturePrimaryClip())) baseline = snapshot;
        }
        return true;
    }

    private static boolean isImageClip(ClipData clip, Uri uri) {
        ClipDescription desc = clip.getDescription();
        if (desc != null) {
            for (int i = 0; i < desc.getMimeTypeCount(); i++) {
                String mt = desc.getMimeType(i);
                if (mt != null && mt.startsWith("image/")) {
                    return true;
                }
            }
        }
        String path = uri.getPath();
        if (path != null) {
            String lower = path.toLowerCase(Locale.US);
            return lower.endsWith(".png") || lower.endsWith(".jpg")
                    || lower.endsWith(".jpeg") || lower.endsWith(".webp");
        }
        return false;
    }

    private static byte[] readClipboardImageAsPng(Uri uri) {
        if (uri == null) return null;
        // Never acquire ContentResolver providers from app_process (uid=2000); read file:// URIs directly.
        if (!"file".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty()) return null;
        File f = new File(path);
        if (!f.isFile() || !f.canRead()) return null;

        byte[] raw;
        try (InputStream is = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > OpalCastProtocol.MAX_CLIPBOARD_IMAGE_BYTES) {
                    return null;
                }
                baos.write(buf, 0, n);
            }
            raw = baos.toByteArray();
        } catch (IOException e) {
            System.err.println("OPALDESK_CLIP_IMG_READ_ERR path=" + path + ": " + e.getMessage());
            return null;
        }

        if (raw.length < OpalCastProtocol.PNG_MAGIC.length) return null;
        if (OpalCastProtocol.isValidPngHeader(raw)) return boundedPng(raw) ? raw : null;

        // Convert non-PNG image (JPEG/WebP) to PNG within 8 MiB cap
        Bitmap bmp = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                    || (long) bounds.outWidth * bounds.outHeight > 16_000_000L) return null;
            bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(raw.length * 2, 262144));
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            byte[] png = out.toByteArray();
            if (png.length <= OpalCastProtocol.MAX_CLIPBOARD_IMAGE_BYTES) {
                return png;
            }
            int sw = Math.max(1, bmp.getWidth() / 2);
            int sh = Math.max(1, bmp.getHeight() / 2);
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, sw, sh, true);
            try {
                out.reset();
                scaled.compress(Bitmap.CompressFormat.PNG, 100, out);
                byte[] smallPng = out.toByteArray();
                return (smallPng.length <= OpalCastProtocol.MAX_CLIPBOARD_IMAGE_BYTES) ? smallPng : null;
            } finally {
                if (scaled != bmp && !scaled.isRecycled()) scaled.recycle();
            }
        } catch (Throwable t) {
            System.err.println("OPALDESK_CLIP_IMG_CONVERT_ERR path=" + path + ": " + t.getMessage());
            return null;
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }
}
