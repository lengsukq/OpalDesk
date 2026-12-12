package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ClipboardSyncServiceTest {

    @Test public void imageDimensionsAreBoundedBeforeDecode() {
        byte[] png = new byte[33];
        System.arraycopy(OpalCastProtocol.PNG_MAGIC, 0, png, 0, 8);
        java.nio.ByteBuffer h = java.nio.ByteBuffer.wrap(png);
        h.putInt(8, 13); h.putInt(12, 0x49484452);
        h.putInt(16, 1920); h.putInt(20, 1080);
        assertTrue(ClipboardSyncService.boundedPng(png));
        h.putInt(16, Integer.MAX_VALUE);
        org.junit.Assert.assertFalse(ClipboardSyncService.boundedPng(png));
    }

    @Test
    public void sharedBaselineSuppressesRemoteEchoAndChecksOwnerBeforeDelivery() {
        final ClipboardSyncService.ClipboardSnapshot[] snapshot = {
                new ClipboardSyncService.ClipboardSnapshot(null, "initial", null, false, 1L)};
        final long[] version = {1};
        ClipboardSyncService.ClipboardBackend backend = new ClipboardSyncService.ClipboardBackend() {
            public ClipboardSyncService.ClipboardSnapshot capturePrimaryClip() { return snapshot[0]; }
            public void setPlainText(String label, String text) {
                snapshot[0] = new ClipboardSyncService.ClipboardSnapshot(null, text, null,
                        ClipboardSyncService.TEMP_PASTE_LABEL.equals(label), ++version[0]);
            }
            public void restorePrimaryClip(ClipboardSyncService.ClipboardSnapshot value) { snapshot[0] = value; }
            public void sleepMs(long millis) {}
        };
        List<String> received = new ArrayList<>();
        ClipboardSyncService.ClipboardHost host = new ClipboardSyncService.ClipboardHost() {
            public void sendClipboardPush(long seq, String text) { received.add(text); }
            public void sendClipboardImagePush(long seq, byte[] pngData) { throw new AssertionError(); }
        };
        ClipboardSyncService service = new ClipboardSyncService(null, backend);
        Object delivery = new Object();
        service.primeClipboard();
        service.writeText("remote");
        org.junit.Assert.assertFalse(service.pollAndroidClipboardOnce(host, () -> true, delivery));
        backend.setPlainText("UserCopy", "remote");
        org.junit.Assert.assertFalse(service.pollAndroidClipboardOnce(host, () -> false, delivery));
        assertTrue(service.pollAndroidClipboardOnce(host, () -> true, delivery));
        assertEquals(java.util.Collections.singletonList("remote"), received);
    }

    @Test
    public void explicitSnapshotDoesNotLeakTemporaryPasteOrOversizedText() {
        List<String> received = new ArrayList<>();
        final ClipboardSyncService.ClipboardSnapshot[] snapshot = {null};
        ClipboardSyncService.ClipboardHost host = new ClipboardSyncService.ClipboardHost() {
            @Override public void sendClipboardPush(long seq, String text) { received.add(text); }
            @Override public void sendClipboardImagePush(long seq, byte[] pngData) { throw new AssertionError(); }
        };
        ClipboardSyncService service = new ClipboardSyncService(null, new ClipboardSyncService.ClipboardBackend() {
            @Override public ClipboardSyncService.ClipboardSnapshot capturePrimaryClip() { return snapshot[0]; }
            @Override public void setPlainText(String label, String text) { throw new AssertionError(); }
            @Override public void restorePrimaryClip(ClipboardSyncService.ClipboardSnapshot value) { throw new AssertionError(); }
            @Override public void sleepMs(long millis) { throw new AssertionError(); }
        });
        snapshot[0] = new ClipboardSyncService.ClipboardSnapshot(null, "existing text", null, false);
        service.pushCurrentClipboard(host, () -> true, host);
        snapshot[0] = new ClipboardSyncService.ClipboardSnapshot(null, "temporary", null, true);
        service.pushCurrentClipboard(host, () -> true, host);
        snapshot[0] = new ClipboardSyncService.ClipboardSnapshot(null, "中".repeat(100000), null, false);
        service.pushCurrentClipboard(host, () -> true, host);
        snapshot[0] = null;
        service.pushCurrentClipboard(host, () -> true, host);
        assertEquals(java.util.Arrays.asList("existing text", "", ""), received);
    }

    @Test
    public void pasteFallbackPreservesAndRestoresPriorClipboardSnapshot() {
        List<String> events = new ArrayList<>();
        final String[] currentClipText = new String[]{"user-secret-note"};
        final String[] currentClipLabel = new String[]{"UserCopy"};

        ClipboardSyncService.ClipboardBackend backend = new ClipboardSyncService.ClipboardBackend() {
            @Override
            public ClipboardSyncService.ClipboardSnapshot capturePrimaryClip() {
                boolean isTemp = ClipboardSyncService.TEMP_PASTE_LABEL.equals(currentClipLabel[0]);
                return new ClipboardSyncService.ClipboardSnapshot(
                        currentClipText[0], currentClipText[0], null, isTemp);
            }

            @Override
            public void setPlainText(String label, String text) {
                events.add("SET:" + label + "=" + text);
                currentClipLabel[0] = label;
                currentClipText[0] = text;
            }

            @Override
            public void restorePrimaryClip(ClipboardSyncService.ClipboardSnapshot snapshot) {
                events.add("RESTORE:" + snapshot.plainText);
                currentClipLabel[0] = "Restored";
                currentClipText[0] = snapshot.plainText;
            }

            @Override
            public void sleepMs(long millis) {
                events.add("SLEEP:" + millis);
            }
        };

        ClipboardSyncService svc = new ClipboardSyncService(null, backend);
        svc.pasteText("你好世界", () -> events.add("PASTE_KEY:" + currentClipText[0]));

        assertEquals("user-secret-note", currentClipText[0]);
        assertTrue(events.contains("SET:" + ClipboardSyncService.TEMP_PASTE_LABEL + "=你好世界"));
        assertTrue(events.contains("PASTE_KEY:你好世界"));
        assertTrue(events.contains("RESTORE:user-secret-note"));
        assertTrue("Paste key must run BEFORE clipboard restore",
                events.indexOf("PASTE_KEY:你好世界") < events.indexOf("RESTORE:user-secret-note"));
    }

    @Test
    public void wifiPostAuthSoTimeoutIsBoundedForCastAndCatalogSessions() throws Exception {
        OpalCastProtocol.HelloMsg desktopHello = OpalCastProtocol.decodeHello(
                "{\"protocolVersion\":1,\"clientName\":\"Tab\",\"clientId\":\"cid\",\"sessionRole\":\"desktop\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        OpalCastProtocol.HelloMsg catalogHello = OpalCastProtocol.decodeHello(
                "{\"protocolVersion\":1,\"clientName\":\"Tab\",\"clientId\":\"cid\",\"sessionRole\":\"app_catalog\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertEquals(RemoteAuthHandshakeHandler.WIFI_SESSION_READ_TIMEOUT_MS,
                RemoteAuthHandshakeHandler.resolvePostAuthWifiSoTimeoutMs(desktopHello));
        assertEquals(RemoteAuthHandshakeHandler.WIFI_CATALOG_READ_TIMEOUT_MS,
                RemoteAuthHandshakeHandler.resolvePostAuthWifiSoTimeoutMs(catalogHello));
    }
}
