package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure JVM-testable write-ahead journal tracking external physical display overrides
 * (forced logical size, forced scaling mode, EDID preferred mode, and locked user rotation)
 * so abnormal daemon termination ({@code kill -9} / crash) is automatically recovered on next start.
 */
final class ExternalDisplayOverrideJournal {
    /** Recovery callbacks invoked for each leftover override on clean shutdown or crash recovery. */
    interface OverrideResetter {
        void resetScaling(int displayId);
        void resetSize(int displayId);
        void resetPreferredMode(int displayId);
        void resetRotation(int displayId);
    }

    static final class Snapshot {
        final List<Integer> scalingDisplays;
        final List<Integer> sizeDisplays;
        final List<Integer> preferredModeDisplays;
        final List<Integer> rotationDisplays;

        Snapshot(
                List<Integer> scalingDisplays,
                List<Integer> sizeDisplays,
                List<Integer> preferredModeDisplays,
                List<Integer> rotationDisplays) {
            this.scalingDisplays = scalingDisplays;
            this.sizeDisplays = sizeDisplays;
            this.preferredModeDisplays = preferredModeDisplays;
            this.rotationDisplays = rotationDisplays;
        }

        boolean isEmpty() {
            return scalingDisplays.isEmpty()
                    && sizeDisplays.isEmpty()
                    && preferredModeDisplays.isEmpty()
                    && rotationDisplays.isEmpty();
        }
    }

    private final Object lock = new Object();
    private final Set<Integer> scalingDisplays = new LinkedHashSet<>();
    private final Set<Integer> sizeDisplays = new LinkedHashSet<>();
    private final Set<Integer> preferredModeDisplays = new LinkedHashSet<>();
    private final Set<Integer> rotationDisplays = new LinkedHashSet<>();
    private volatile File backupFile;

    ExternalDisplayOverrideJournal() {
        this(null);
    }

    ExternalDisplayOverrideJournal(File backupFile) {
        this.backupFile = backupFile;
    }

    void setBackupFile(File backupFile) {
        synchronized (lock) {
            this.backupFile = backupFile;
            if (backupFile != null && !isEmptyLocked()) {
                persistLocked();
            }
        }
    }

    boolean hasScalingOverride(int displayId) {
        synchronized (lock) {
            return scalingDisplays.contains(displayId);
        }
    }

    void markScaling(int displayId, boolean active) {
        if (displayId <= 0) return;
        synchronized (lock) {
            boolean changed = active ? scalingDisplays.add(displayId) : scalingDisplays.remove(displayId);
            if (changed) syncFileLocked();
        }
    }

    void markSize(int displayId, boolean active) {
        if (displayId <= 0) return;
        synchronized (lock) {
            boolean changed = active ? sizeDisplays.add(displayId) : sizeDisplays.remove(displayId);
            if (changed) syncFileLocked();
        }
    }

    void markPreferredMode(int displayId, boolean active) {
        if (displayId <= 0) return;
        synchronized (lock) {
            boolean changed = active ? preferredModeDisplays.add(displayId) : preferredModeDisplays.remove(displayId);
            if (changed) syncFileLocked();
        }
    }

    void markRotation(int displayId, boolean active) {
        if (displayId <= 0) return;
        synchronized (lock) {
            boolean changed = active ? rotationDisplays.add(displayId) : rotationDisplays.remove(displayId);
            if (changed) syncFileLocked();
        }
    }

    /** Clears all in-memory overrides and returns a snapshot for shutdown restoration. */
    Snapshot drainAll() {
        synchronized (lock) {
            Snapshot snap = new Snapshot(
                    new ArrayList<>(scalingDisplays),
                    new ArrayList<>(sizeDisplays),
                    new ArrayList<>(preferredModeDisplays),
                    new ArrayList<>(rotationDisplays));
            scalingDisplays.clear();
            sizeDisplays.clear();
            preferredModeDisplays.clear();
            rotationDisplays.clear();
            deleteFileQuietlyLocked();
            return snap;
        }
    }

    /**
     * Loads any leftover external display overrides persisted by a previously crashed daemon,
     * invokes {@code resetter} for each category, and removes the stale backup file.
     *
     * @return total number of override entries recovered across all categories.
     */
    int recoverFromPreviousCrash(OverrideResetter resetter) {
        Snapshot snap;
        synchronized (lock) {
            snap = loadFromFileLocked();
            deleteFileQuietlyLocked();
        }
        if (snap == null || snap.isEmpty()) return 0;
        applySnapshot(snap, resetter);
        int count = snap.scalingDisplays.size()
                + snap.sizeDisplays.size()
                + snap.preferredModeDisplays.size()
                + snap.rotationDisplays.size();
        System.out.println("OPALDESK_EXT_DISPLAY_OVERRIDES_RECOVERED count=" + count);
        return count;
    }

    static void applySnapshot(Snapshot snap, OverrideResetter resetter) {
        if (snap == null || resetter == null) return;
        for (int id : snap.scalingDisplays) {
            if (id > 0) runQuietly(() -> resetter.resetScaling(id));
        }
        for (int id : snap.sizeDisplays) {
            if (id > 0) runQuietly(() -> resetter.resetSize(id));
        }
        for (int id : snap.preferredModeDisplays) {
            if (id > 0) runQuietly(() -> resetter.resetPreferredMode(id));
        }
        for (int id : snap.rotationDisplays) {
            if (id > 0) runQuietly(() -> resetter.resetRotation(id));
        }
    }

    private static void runQuietly(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
        }
    }

    private boolean isEmptyLocked() {
        return scalingDisplays.isEmpty()
                && sizeDisplays.isEmpty()
                && preferredModeDisplays.isEmpty()
                && rotationDisplays.isEmpty();
    }

    private void syncFileLocked() {
        if (backupFile == null) return;
        if (isEmptyLocked()) {
            deleteFileQuietlyLocked();
        } else {
            persistLocked();
        }
    }

    private void persistLocked() {
        File file = backupFile;
        if (file == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("scaling=").append(joinInts(scalingDisplays)).append('\n');
        sb.append("size=").append(joinInts(sizeDisplays)).append('\n');
        sb.append("edid=").append(joinInts(preferredModeDisplays)).append('\n');
        sb.append("rotation=").append(joinInts(rotationDisplays)).append('\n');
        try {
            AtomicFiles.writeAtomicUtf8(file, sb.toString(), AtomicFiles.MODE_OWNER_RW);
        } catch (IOException e) {
            System.err.println("OPALDESK_EXT_DISPLAY_BACKUP_SAVE_WARN: " + e.getMessage());
        }
    }

    private Snapshot loadFromFileLocked() {
        File file = backupFile;
        if (file == null || !file.isFile()) return null;
        List<Integer> scaling = Collections.emptyList();
        List<Integer> size = Collections.emptyList();
        List<Integer> edid = Collections.emptyList();
        List<Integer> rotation = Collections.emptyList();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String ln;
            while ((ln = br.readLine()) != null) {
                int eq = ln.indexOf('=');
                if (eq <= 0) continue;
                String k = ln.substring(0, eq).trim();
                String v = ln.substring(eq + 1).trim();
                if ("scaling".equals(k)) scaling = parsePositiveInts(v);
                else if ("size".equals(k)) size = parsePositiveInts(v);
                else if ("edid".equals(k)) edid = parsePositiveInts(v);
                else if ("rotation".equals(k)) rotation = parsePositiveInts(v);
            }
        } catch (IOException e) {
            System.err.println("OPALDESK_EXT_DISPLAY_BACKUP_LOAD_WARN: " + e.getMessage());
            return null;
        }
        return new Snapshot(scaling, size, edid, rotation);
    }

    private void deleteFileQuietlyLocked() {
        File file = backupFile;
        if (file != null && file.exists() && !file.delete()) {
            System.err.println("OPALDESK_EXT_DISPLAY_BACKUP_DELETE_WARN path=" + file.getAbsolutePath());
        }
    }

    private static String joinInts(Set<Integer> values) {
        if (values.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Integer id : values) {
            if (id == null || id <= 0) continue;
            if (!first) sb.append(',');
            sb.append(id);
            first = false;
        }
        return sb.toString();
    }

    private static List<Integer> parsePositiveInts(String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        Set<Integer> seen = new LinkedHashSet<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            try {
                int val = Integer.parseInt(t);
                if (val > 0) seen.add(val);
            } catch (NumberFormatException ignored) {
            }
        }
        return seen.isEmpty() ? Collections.emptyList() : new ArrayList<>(seen);
    }
}
