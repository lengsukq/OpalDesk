package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig.PackagePolicy;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig.SavedWindowBounds;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.stream.SimpleJson;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Persistence serializer for per-app launch counts, custom DPI overrides,
 * normalized {@link SavedWindowBounds}, DeX IME config, and input binding rules for {@link DaemonConfig}.
 */
public final class WindowProfileStore {
    static final class ImeConfSnapshot {
        final int displayMode;
        final String lockedImeId;
        final boolean muteHostOnCast;
        final int showWithHardKbd;
        final boolean autoBridgeImeOnCast;

        ImeConfSnapshot(
                int displayMode, String lockedImeId, boolean muteHostOnCast,
                int showWithHardKbd, boolean autoBridgeImeOnCast) {
            this.displayMode = displayMode;
            this.lockedImeId = lockedImeId;
            this.muteHostOnCast = muteHostOnCast;
            this.showWithHardKbd = showWithHardKbd;
            this.autoBridgeImeOnCast = autoBridgeImeOnCast;
        }
    }

    private final Object lock;
    private final Object ioLock;
    private final File launchCountsFile;
    private final File appDpisFile;
    private final File appBoundsFile;
    private final File appRenderResolutionsFile;
    private final File imeConfFile;
    private final File inputBindingsFile;

    WindowProfileStore(
            Object lock,
            Object ioLock,
            File launchCountsFile,
            File appDpisFile,
            File appBoundsFile,
            File imeConfFile,
            File inputBindingsFile) {
        this.lock = lock;
        this.ioLock = ioLock;
        this.launchCountsFile = launchCountsFile;
        this.appDpisFile = appDpisFile;
        this.appBoundsFile = appBoundsFile;
        this.appRenderResolutionsFile = new File(appBoundsFile.getParentFile(), "opaldesk_app_render_resolutions.conf");
        this.imeConfFile = imeConfFile;
        this.inputBindingsFile = inputBindingsFile;
    }

    void loadAppLaunchCounts(Map<String, Integer> appLaunchCounts) {
        if (!launchCountsFile.isFile()) return;
        synchronized (lock) {
            appLaunchCounts.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(launchCountsFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    try {
                        int c = Integer.parseInt(ln.substring(eq + 1).trim());
                        if (c > 0) appLaunchCounts.put(pkg, c);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_COUNTS_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppLaunchCounts(Map<String, Integer> appLaunchCounts) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, Integer> e : appLaunchCounts.entrySet()) {
                    if (e.getValue() != null && e.getValue() > 0) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                    }
                }
            }
            try {
                AtomicFiles.writeAtomicUtf8(launchCountsFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_COUNTS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppCustomDpis(Map<String, Integer> appCustomDpis) {
        if (!appDpisFile.isFile()) return;
        synchronized (lock) {
            appCustomDpis.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(appDpisFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    try {
                        int dpi = Integer.parseInt(ln.substring(eq + 1).trim());
                        if (io.github.lengsukq.opaldesk.input.DisplayTuningBounds.normalizeAppDisplayPreference(dpi) > 0) {
                            appCustomDpis.put(pkg, dpi);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_DPIS_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppCustomDpis(Map<String, Integer> appCustomDpis) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, Integer> e : appCustomDpis.entrySet()) {
                    if (e.getValue() != null && io.github.lengsukq.opaldesk.input.DisplayTuningBounds.normalizeAppDisplayPreference(e.getValue()) > 0) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                    }
                }
            }
            try {
                if (sb.length() == 0) Files.deleteIfExists(appDpisFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appDpisFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_DPIS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppRenderResolutions(Map<String, int[]> values) {
        if (!appRenderResolutionsFile.isFile()) return;
        synchronized (ioLock) {
            synchronized (lock) {
                values.clear();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        new FileInputStream(appRenderResolutionsFile), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null && values.size() < 512) {
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        String pkg = line.substring(0, eq);
                        if (!PackagePolicy.isValidPackageName(pkg)) continue;
                        String[] size = line.substring(eq + 1).split(",");
                        if (size.length != 2) continue;
                        try {
                            int w = Integer.parseInt(size[0]), h = Integer.parseInt(size[1]);
                            if (DaemonConfig.isValidAppRenderResolution(w, h)) values.put(pkg, new int[]{w, h});
                        } catch (NumberFormatException ignored) {}
                    }
                } catch (IOException e) { System.err.println("OPALDESK_APP_RESOLUTION_LOAD_WARN: " + e); }
            }
        }
    }

    boolean saveAppRenderResolutions(Map<String, int[]> values) {
        synchronized (ioLock) {
            StringBuilder out = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, int[]> e : values.entrySet()) {
                    out.append(e.getKey()).append('=').append(e.getValue()[0]).append(',')
                            .append(e.getValue()[1]).append('\n');
                }
            }
            try {
                if (out.length() == 0) Files.deleteIfExists(appRenderResolutionsFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appRenderResolutionsFile, out.toString(), AtomicFiles.MODE_OWNER_RW);
                return true;
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_RESOLUTION_SAVE_WARN: " + e);
                return false;
            }
        }
    }

    void loadAppWindowBounds(Map<String, SavedWindowBounds> appWindowBounds) {
        if (!appBoundsFile.isFile()) return;
        synchronized (lock) {
            appWindowBounds.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(appBoundsFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!DaemonConfig.isValidWindowBoundsKey(pkg)) continue;
                    String[] parts = ln.substring(eq + 1).trim().split(",");
                    if (parts.length < 4) continue;
                    try {
                        float l = Float.parseFloat(parts[0].trim());
                        float t = Float.parseFloat(parts[1].trim());
                        float r = Float.parseFloat(parts[2].trim());
                        float b = Float.parseFloat(parts[3].trim());
                        String pres = parts.length >= 5 ? parts[4].trim() : BridgeProtocol.PRES_FLOATING;
                        appWindowBounds.put(pkg, new SavedWindowBounds(l, t, r, b, pres,
                                parts.length < 6 || !"0".equals(parts[5].trim())));
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_BOUNDS_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppWindowBounds(Map<String, SavedWindowBounds> appWindowBounds) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, SavedWindowBounds> e : appWindowBounds.entrySet()) {
                    SavedWindowBounds b = e.getValue();
                    if (b == null) continue;
                    sb.append(e.getKey()).append('=')
                            .append(String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f,",
                                    b.leftRatio, b.topRatio, b.rightRatio, b.bottomRatio))
                            .append(b.presentation).append(',').append(b.userAdjusted ? 1 : 0).append('\n');
                }
            }
            try {
                if (sb.length() == 0) Files.deleteIfExists(appBoundsFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appBoundsFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_BOUNDS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    ImeConfSnapshot loadImeConf() {
        if (!imeConfFile.isFile()) return null;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(imeConfFile), StandardCharsets.UTF_8))) {
            int mode = BridgeProtocol.DEX_IME_DISPLAY_AUTO;
            String locked = "";
            boolean muteCast = false;
            int hardKbd = BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
            boolean autoBridgeCast = true;
            String ln;
            while ((ln = br.readLine()) != null) {
                int eq = ln.indexOf('=');
                if (eq <= 0) continue;
                String k = ln.substring(0, eq).trim();
                String v = ln.substring(eq + 1).trim();
                try {
                    if ("displayMode".equals(k)) {
                        int parsed = Integer.parseInt(v);
                        if (parsed >= BridgeProtocol.DEX_IME_DISPLAY_AUTO
                                && parsed <= BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST) {
                            mode = parsed;
                        }
                    } else if ("lockedImeId".equals(k)) {
                        if (v.isEmpty() || PackagePolicy.isValidImeId(v)) locked = v;
                    } else if ("muteHostOnCast".equals(k)) {
                        muteCast = Integer.parseInt(v) != 0;
                    } else if ("showWithHardKbd".equals(k)) {
                        int parsed = Integer.parseInt(v);
                        hardKbd = (parsed == BridgeProtocol.HARD_KBD_SOFT_IME_HIDE
                                || parsed == BridgeProtocol.HARD_KBD_SOFT_IME_SHOW)
                                ? parsed : BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
                    } else if ("autoBridgeImeOnCast".equals(k)) {
                        autoBridgeCast = Integer.parseInt(v) != 0;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return new ImeConfSnapshot(mode, locked, muteCast, hardKbd, autoBridgeCast);
        } catch (IOException e) {
            System.err.println("OPALDESK_IME_CONF_LOAD_WARN: " + e.getMessage());
            return null;
        }
    }

    void saveImeConf(ImeConfSnapshot snap) {
        synchronized (ioLock) {
            String content = "displayMode=" + snap.displayMode + "\n"
                    + "lockedImeId=" + snap.lockedImeId + "\n"
                    + "muteHostOnCast=" + (snap.muteHostOnCast ? 1 : 0) + "\n"
                    + "showWithHardKbd=" + snap.showWithHardKbd + "\n"
                    + "autoBridgeImeOnCast=" + (snap.autoBridgeImeOnCast ? 1 : 0) + "\n";
            try {
                AtomicFiles.writeAtomicUtf8(imeConfFile, content, AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_IME_CONF_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    String loadInputBindingsJson() {
        if (inputBindingsFile == null || !inputBindingsFile.isFile()) return null;
        try {
            byte[] bytes = Files.readAllBytes(inputBindingsFile.toPath());
            return new String(bytes, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            System.err.println("OPALDESK_INPUT_BINDINGS_LOAD_WARN: " + e.getMessage());
            return null;
        }
    }

    void saveInputBindingsJson(String json) {
        if (inputBindingsFile == null) return;
        synchronized (ioLock) {
            String content = (json != null ? json : "[]") + "\n";
            try {
                AtomicFiles.writeAtomicUtf8(inputBindingsFile, content, AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_INPUT_BINDINGS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    static String toAdvancedStateJson(
            int globalCustomDpi,
            Map<String, Integer> appCustomDpis,
            Map<String, SavedWindowBounds> appWindowBounds) {
        SimpleJson.ObjectBuilder dpisObj = new SimpleJson.ObjectBuilder();
        for (Map.Entry<String, Integer> e : appCustomDpis.entrySet()) {
            dpisObj.put(e.getKey(), e.getValue());
        }
        SimpleJson.ObjectBuilder boundsObj = new SimpleJson.ObjectBuilder();
        for (Map.Entry<String, SavedWindowBounds> e : appWindowBounds.entrySet()) {
            SavedWindowBounds b = e.getValue();
            String entryJson = new SimpleJson.ObjectBuilder()
                    .put("l", Math.round(b.leftRatio * 10000f))
                    .put("t", Math.round(b.topRatio * 10000f))
                    .put("r", Math.round(b.rightRatio * 10000f))
                    .put("b", Math.round(b.bottomRatio * 10000f))
                    .put("p", b.presentation)
                    .put("u", b.userAdjusted ? 1 : 0)
                    .build();
            boundsObj.putRaw(e.getKey(), entryJson);
        }
        return new SimpleJson.ObjectBuilder()
                .put("globalCustomDpi", globalCustomDpi)
                .putRaw("appCustomDpis", dpisObj.build())
                .putRaw("appWindowBounds", boundsObj.build())
                .build();
    }

    public static Map<String, Integer> parseAppDpisPayload(String raw) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String pkg = line.substring(0, eq).trim();
            try {
                int dpi = Integer.parseInt(line.substring(eq + 1).trim());
                if (dpi > 0) out.put(pkg, dpi);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static Map<String, SavedWindowBounds> parseAppBoundsPayload(String raw) {
        Map<String, SavedWindowBounds> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String pkg = line.substring(0, eq).trim();
            String[] parts = line.substring(eq + 1).trim().split(",");
            if (parts.length < 4) continue;
            try {
                float l = Float.parseFloat(parts[0].trim());
                float t = Float.parseFloat(parts[1].trim());
                float r = Float.parseFloat(parts[2].trim());
                float b = Float.parseFloat(parts[3].trim());
                String pres = parts.length >= 5 ? parts[4].trim() : BridgeProtocol.PRES_FLOATING;
                out.put(pkg, new SavedWindowBounds(l, t, r, b, pres,
                        parts.length < 6 || !"0".equals(parts[5].trim())));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }
}
