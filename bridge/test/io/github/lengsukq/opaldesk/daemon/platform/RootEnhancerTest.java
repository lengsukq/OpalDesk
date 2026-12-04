package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.video.AospVirtualCameraHost;
import io.github.lengsukq.opaldesk.daemon.video.RootCameraBridge;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RootEnhancerTest {
    @Rule
    public final TemporaryFolder tmpDir = new TemporaryFolder();

    @Test
    public void journalsOriginalGlobalSettingsHardensCamDirAndRestoresOnShutdown() throws Exception {
        File backup = new File(tmpDir.newFolder(), "root_enhance_backup.conf");
        List<String> executed = new ArrayList<>();
        RootEnhancer.EnhancementReport report = RootEnhancer.maybeApplyPreDropEnhancements(
                new String[]{"--root-enhance"},
                backup,
                cmd -> {
                    String joined = String.join(" ", cmd);
                    executed.add(joined);
                    if (joined.equals("settings get global force_resizable_activities")) {
                        return "0\n";
                    }
                    if (joined.equals("settings get global enable_non_resizable_multi_window")) {
                        return "null\n";
                    }
                    return "";
                });

        assertTrue(report.rootEnhanced);
        assertTrue("Backup journal must exist after pre-drop enhancements", backup.isFile());
        assertTrue(executed.contains("chmod 0755 /data/local/tmp/opaldesk_cam"));
        assertTrue(executed.contains("chown 2000:2000 /data/local/tmp/opaldesk_cam"));
        assertFalse("Must never chmod 0777 camera feed dir",
                executed.contains("chmod 0777 /data/local/tmp/opaldesk_cam"));

        // Second crash-restart with --root-enhance must NOT overwrite saved originals with "1"
        List<String> restartCmds = new ArrayList<>();
        RootEnhancer.maybeApplyPreDropEnhancements(
                new String[]{"--root-enhance"},
                backup,
                cmd -> {
                    String joined = String.join(" ", cmd);
                    restartCmds.add(joined);
                    if (joined.startsWith("settings get")) return "1\n";
                    return "";
                });
        assertFalse("Must preserve original backup rather than re-reading modified values",
                restartCmds.contains("settings get global force_resizable_activities"));

        // Clean shutdown / recovery restores exact original values (put "0", delete "__UNSET__")
        List<String> restoreCmds = new ArrayList<>();
        assertTrue(RootEnhancer.restoreSavedSettings(backup, cmd -> {
            restoreCmds.add(String.join(" ", cmd));
            return "";
        }));
        assertTrue(restoreCmds.contains("settings put global force_resizable_activities 0"));
        assertTrue(restoreCmds.contains("settings delete global enable_non_resizable_multi_window"));
        assertFalse("Backup journal must be removed after restoration", backup.exists());
    }

    @Test
    public void cleansUpStaleCameraFeedFilesAndCompanionAssociation() throws Exception {
        File camDir = tmpDir.newFolder("opaldesk_cam");
        Files.write(new File(camDir, "latest.jpg").toPath(), new byte[]{(byte) 0xFF, (byte) 0xD8});
        Files.write(new File(camDir, "latest.jpg.tmp").toPath(), new byte[]{1, 2});
        Files.write(new File(camDir, "meta.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(camDir, "keep_other.txt").toPath(), "ok".getBytes(StandardCharsets.UTF_8));

        int removed = RootCameraBridge.cleanupStaleFeedFiles(camDir);
        assertEquals(3, removed);
        assertFalse(new File(camDir, "latest.jpg").exists());
        assertFalse(new File(camDir, "latest.jpg.tmp").exists());
        assertFalse(new File(camDir, "meta.json").exists());
        assertTrue(new File(camDir, "keep_other.txt").exists());
    }
}
