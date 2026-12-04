package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ClipboardSyncServiceTest {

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

        ClipboardSyncService svc = new ClipboardSyncService(
                new ClipboardSyncService.ClipboardHost() {
                    @Override public void sendClipboardPush(long seq, String text) {}
                    @Override public void sendClipboardImagePush(long seq, byte[] pngData) {}
                    @Override public void triggerPasteKey() {
                        events.add("PASTE_KEY:" + currentClipText[0]);
                    }
                },
                null,
                false,
                backend);

        svc.handleText(new OpalCastProtocol.TextEventMsg(
                OpalCastProtocol.TEXT_MODE_COMMIT_PASTE, 1L, "你好世界"));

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
