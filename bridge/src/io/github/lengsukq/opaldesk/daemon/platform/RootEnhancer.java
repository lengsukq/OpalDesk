package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;
import io.github.lengsukq.opaldesk.daemon.util.ShellCommand;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Encapsulates the strictly optional (~5%) Root enhancements while keeping 95%+ of OpalDesk
 * completely functional under unprivileged ADB / Shizuku ({@code uid=2000}).
 *
 * <p>When activated via Root with {@code --root-enhance}, persists a crash-safe write-ahead backup
 * of original AOSP global settings BEFORE setting them and BEFORE {@code OpalDeskDaemon} drops
 * privileges to {@code uid=2000}, and restores them cleanly on daemon shutdown or next startup.
 */
public final class RootEnhancer {
    public static final String DEFAULT_BACKUP_PATH = "/data/local/tmp/opaldesk_root_enhance_backup.conf";
    static final String KEY_FORCE_RESIZABLE = "force_resizable_activities";
    static final String KEY_ENABLE_NON_RESIZABLE = "enable_non_resizable_multi_window";
    static final String UNSET_SENTINEL = "__UNSET__";
    private static final String CAM_DIR_PATH = "/data/local/tmp/opaldesk_cam";

    private RootEnhancer() {}

    public static final class EnhancementReport {
        public final boolean rootEnhanced;
        public final boolean secureCaptureHint;

        public EnhancementReport(boolean rootEnhanced, boolean secureCaptureHint) {
            this.rootEnhanced = rootEnhanced;
            this.secureCaptureHint = secureCaptureHint;
        }
    }

    /**
     * Applies optional pre-drop enhancements if requested via CLI flag {@code --root-enhance}.
     * Safe to invoke under both {@code uid=0} and {@code uid=2000}.
     */
    public static EnhancementReport maybeApplyPreDropEnhancements(String[] args) {
        return maybeApplyPreDropEnhancements(args, new File(DEFAULT_BACKUP_PATH), ShellCommand::runOutput);
    }

    static EnhancementReport maybeApplyPreDropEnhancements(
            String[] args,
            File backupFile,
            Function<String[], String> commandRunner) {
        boolean requested = false;
        if (args != null) {
            for (String arg : args) {
                if ("--root-enhance".equals(arg)) {
                    requested = true;
                    break;
                }
            }
        }
        if (!requested) {
            return new EnhancementReport(false, true);
        }
        Function<String[], String> runner = (commandRunner != null) ? commandRunner : ShellCommand::runOutput;
        try {
            persistOriginalSettingsIfAbsent(backupFile, runner);
            // Standard AOSP global settings allowing stubborn fixed-orientation apps to resize cleanly on secondary displays
            runner.apply(new String[]{"settings", "put", "global", KEY_FORCE_RESIZABLE, "1"});
            runner.apply(new String[]{"settings", "put", "global", KEY_ENABLE_NON_RESIZABLE, "1"});
            // Prepare MJPEG camera feed directory owned by shell (uid=2000), never world-writable
            runner.apply(new String[]{"mkdir", "-p", CAM_DIR_PATH});
            runner.apply(new String[]{"chown", "2000:2000", CAM_DIR_PATH});
            runner.apply(new String[]{"chmod", "0755", CAM_DIR_PATH});
            System.out.println("OPALDESK_OPTIONAL_ROOT_ENHANCEMENTS_APPLIED");
            return new EnhancementReport(true, true);
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_ROOT_ENHANCE_WARN: " + e.getMessage());
            return new EnhancementReport(false, true);
        }
    }

    /**
     * Restores original global multi-window settings recorded in {@code backupFile} and deletes the
     * backup journal. Safe to invoke under {@code uid=2000} ({@code com.android.shell}).
     */
    public static boolean restoreSavedSettings(File backupFile) {
        return restoreSavedSettings(backupFile, ShellCommand::runOutput);
    }

    static boolean restoreSavedSettings(File backupFile, Function<String[], String> commandRunner) {
        if (backupFile == null || !backupFile.isFile()) {
            return false;
        }
        Function<String[], String> runner = (commandRunner != null) ? commandRunner : ShellCommand::runOutput;
        try {
            List<String> lines = Files.readAllLines(backupFile.toPath(), StandardCharsets.UTF_8);
            Map<String, String> saved = new LinkedHashMap<>();
            for (String rawLine : lines) {
                if (rawLine == null) continue;
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if (KEY_FORCE_RESIZABLE.equals(key) || KEY_ENABLE_NON_RESIZABLE.equals(key)) {
                    saved.put(key, val);
                }
            }
            for (Map.Entry<String, String> entry : saved.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                if (val.isEmpty() || UNSET_SENTINEL.equals(val)) {
                    runner.apply(new String[]{"settings", "delete", "global", key});
                } else {
                    runner.apply(new String[]{"settings", "put", "global", key, val});
                }
            }
            backupFile.delete();
            if (!saved.isEmpty()) {
                System.out.println("OPALDESK_ROOT_ENHANCE_RESTORED keys=" + saved.size());
                return true;
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("OPALDESK_ROOT_ENHANCE_RESTORE_WARN: " + e.getMessage());
        }
        return false;
    }

    private static void persistOriginalSettingsIfAbsent(File backupFile, Function<String[], String> runner) {
        if (backupFile == null || backupFile.isFile()) {
            return;
        }
        String origForce = normalizeSettingValue(runner.apply(
                new String[]{"settings", "get", "global", KEY_FORCE_RESIZABLE}));
        String origNonResize = normalizeSettingValue(runner.apply(
                new String[]{"settings", "get", "global", KEY_ENABLE_NON_RESIZABLE}));
        String content = KEY_FORCE_RESIZABLE + "=" + origForce + "\n"
                + KEY_ENABLE_NON_RESIZABLE + "=" + origNonResize + "\n";
        try {
            AtomicFiles.writeAtomicUtf8(backupFile, content, AtomicFiles.MODE_WORLD_READABLE);
            // Make readable & deletable after privilege drop to uid=2000
            runner.apply(new String[]{"chown", "2000:2000", backupFile.getAbsolutePath()});
            runner.apply(new String[]{"chmod", "0644", backupFile.getAbsolutePath()});
        } catch (IOException | RuntimeException e) {
            System.err.println("OPALDESK_ROOT_ENHANCE_BACKUP_WARN: " + e.getMessage());
        }
    }

    private static String normalizeSettingValue(String raw) {
        if (raw == null) return UNSET_SENTINEL;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            return UNSET_SENTINEL;
        }
        return trimmed;
    }
}
