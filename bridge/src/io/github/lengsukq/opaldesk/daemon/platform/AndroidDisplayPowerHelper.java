package io.github.lengsukq.opaldesk.daemon.platform;

import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Display;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;
import io.github.lengsukq.opaldesk.daemon.util.ShellCommand;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Manages primary physical display power state (blackout / wake) and secondary external display
 * EDID mode, refresh rate, forced logical size, and forced scaling overrides.
 */
final class AndroidDisplayPowerHelper {
    private static final int DISPLAY_MODE_FLAG_ANISOTROPY_CORRECTION = 1 << 2;
    private static final int POWER_MODE_OFF = 0;
    private static final int POWER_MODE_NORMAL = 2;
    private static final int WAKE_REASON_APPLICATION = 2;
    private static final int USER_ACTIVITY_EVENT_OTHER = 0;
    private static final int USER_ACTIVITY_FLAGS = 0;
    private static final String WAKE_DETAILS = "opaldesk:wake";
    private static final long WAKE_KEYEVENT_TIMEOUT_MS = 2500L;

    interface DisplayPowerBackend {
        boolean setSurfaceControlPowerMode(boolean screenOn);
        boolean wakeUpPowerManager(long uptimeMillis);
        boolean triggerUserActivity(long uptimeMillis);
        boolean sendWakeupKeyEvent();
        default DisplayBrightnessRestorer.BrightnessSnapshot captureCurrentBrightness() {
            return DisplayBrightnessRestorer.BrightnessSnapshot.defaultSnapshot();
        }
        default boolean restoreSurfaceControlBrightness(float brightness) {
            return false;
        }
        default boolean refreshDisplayPowerControllerBrightness(
                DisplayBrightnessRestorer.BrightnessSnapshot snapshot) {
            return false;
        }
        default int sdkInt() { return 0; }
        long uptimeMillis();
    }

    boolean notifyHostBlackoutDismissed(String token) {
        synchronized (screenTransitionLock) {
            if (blackOverlay == null || !blackOverlay.matchesToken(token)) return true;
            return pseudoScreenOff ? setPseudoScreenOff(false) : blackOverlay.hide();
        }
    }

    private final AndroidServices services;
    private final Object displayPowerLock = new Object();
    private final Object screenTransitionLock = new Object();
    interface BlackOverlay {
        boolean show();
        boolean hide();
        boolean matchesToken(String token);
    }

    private BlackOverlay blackOverlay;
    private volatile boolean pseudoScreenOff;
    private volatile java.util.function.BooleanSupplier preferPseudoBlackout = () -> false;
    private volatile java.util.function.BooleanSupplier allowPseudoBlackout = () -> false;
    private int pendingMirrorCaptures;
    private final ExternalDisplayOverrideJournal overrideJournal = new ExternalDisplayOverrideJournal();
    private final DisplayPowerBackend powerBackend;
    private final HostScreenWakeMonitor wakeMonitor;
    private volatile File blackoutBackupFile;
    private volatile Consumer<Boolean> hostScreenPowerChangeListener;
    private volatile boolean hostScreenOff = false;
    private boolean isolatedPowerOffUnavailable;
    private volatile Method surfaceControlSetPowerModeMethod;
    private volatile Object iPowerManager;
    private volatile DisplayBrightnessRestorer.BrightnessSnapshot savedBrightness =
            DisplayBrightnessRestorer.BrightnessSnapshot.defaultSnapshot();

    AndroidDisplayPowerHelper(AndroidServices services) {
        this(services, null, new HostScreenWakeMonitor());
    }

    AndroidDisplayPowerHelper(
            AndroidServices services,
            DisplayPowerBackend powerBackend,
            HostScreenWakeMonitor wakeMonitor) {
        this.services = services;
        this.powerBackend = (powerBackend != null) ? powerBackend : new DefaultDisplayPowerBackend();
        this.wakeMonitor = (wakeMonitor != null) ? wakeMonitor : new HostScreenWakeMonitor();
    }

    void setOverrideBackupFile(File backupFile) {
        overrideJournal.setBackupFile(backupFile);
    }

    void setBlackoutBackupFile(File backupFile) {
        this.blackoutBackupFile = backupFile;
    }

    void setHostScreenPowerChangeListener(Consumer<Boolean> listener) {
        this.hostScreenPowerChangeListener = listener;
    }

    int recoverExternalDisplayOverridesFromPreviousCrash() {
        return overrideJournal.recoverFromPreviousCrash(createOverrideResetter());
    }

    /**
     * Startup crash recovery: if a previous daemon crashed while primary physical display blackout
     * was active, restores the recorded brightness and wakes Display 0 immediately.
     */
    boolean recoverHostBlackoutFromPreviousCrash() {
        File file = this.blackoutBackupFile;
        if (file == null || !file.isFile()) {
            return false;
        }
        boolean active = false;
        int rawBrightness = DisplayBrightnessRestorer.INVALID_RAW_BRIGHTNESS;
        float normalizedBrightness = DisplayBrightnessRestorer.DEFAULT_BRIGHTNESS;
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            for (String rawLine : lines) {
                if (rawLine == null) continue;
                String line = rawLine.trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if ("active".equals(key)) {
                    active = "1".equals(val) || "true".equalsIgnoreCase(val);
                } else if ("rawBrightness".equals(key)) {
                    try { rawBrightness = Integer.parseInt(val); } catch (NumberFormatException ignored) {}
                } else if ("normalizedBrightness".equals(key)) {
                    try { normalizedBrightness = Float.parseFloat(val); } catch (NumberFormatException ignored) {}
                }
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("OPALDESK_BLACKOUT_BACKUP_LOAD_WARN: " + e.getMessage());
            active = true;
        }
        if (!active) {
            deleteBlackoutBackupQuietly();
            return false;
        }
        synchronized (displayPowerLock) {
            savedBrightness = new DisplayBrightnessRestorer.BrightnessSnapshot(rawBrightness, normalizedBrightness);
            hostScreenOff = true;
        }
        boolean recovered = setPrimaryPhysicalDisplayPower(true);
        if (recovered) {
            System.out.println("OPALDESK_HOST_BLACKOUT_RECOVERED rawBrightness=" + rawBrightness);
        }
        return recovered;
    }

    boolean isHostScreenOff() {
        return hostScreenOff || pseudoScreenOff;
    }

    boolean setPrimaryPhysicalDisplayPower(boolean screenOn) {
        synchronized (screenTransitionLock) {
            if (pseudoScreenOff) return !screenOn || setPseudoScreenOff(false);
            if (!screenOn && !hostScreenOff &&
                    (preferPseudoBlackout.getAsBoolean() || !wakeMonitor.hasReadableWakeDevice())) {
                if (pendingMirrorCaptures > 0 || !allowPseudoBlackout.getAsBoolean()) {
                    System.out.println("OPALDESK_PSEUDO_BLACKOUT_UNAVAILABLE mode=mirror_or_no_extended_session");
                    return false;
                }
                return setPseudoScreenOff(true);
            }
            boolean ok = setActualPhysicalDisplayPower(screenOn);
            if (ok || screenOn || hostScreenOff) return ok;
            if (pendingMirrorCaptures > 0 || !allowPseudoBlackout.getAsBoolean()) {
                System.out.println("OPALDESK_PSEUDO_BLACKOUT_FALLBACK_SKIPPED reason=mirror_or_no_extended_session");
                return false;
            }
            boolean fallbackOk = setPseudoScreenOff(true);
            System.out.println("OPALDESK_PSEUDO_BLACKOUT_FALLBACK reason=physical_off_failed ok=" + fallbackOk);
            return fallbackOk;
        }
    }

    void configurePseudoBlackout(java.util.function.BooleanSupplier preferred,
            java.util.function.BooleanSupplier allowed, BlackOverlay overlay) {
        preferPseudoBlackout = preferred;
        allowPseudoBlackout = allowed;
        blackOverlay = overlay;
    }

    boolean beginMirrorCapture() {
        synchronized (screenTransitionLock) {
            if (pseudoScreenOff && !setPseudoScreenOff(false)) return false;
            if (blackOverlay != null && !blackOverlay.hide()) return false;
            pendingMirrorCaptures++;
            return true;
        }
    }

    void endMirrorCapture() {
        synchronized (screenTransitionLock) {
            if (pendingMirrorCaptures > 0) pendingMirrorCaptures--;
        }
    }

    private boolean setPseudoScreenOff(boolean off) {
        if (blackOverlay == null) return false;
        boolean ok = off
                ? blackOverlay.show()
                : blackOverlay.hide();
        if (!ok) return false;
        pseudoScreenOff = off;
        if (off) startWakeMonitor(); else wakeMonitor.stop();
        Consumer<Boolean> listener = hostScreenPowerChangeListener;
        if (listener != null) {
            try { listener.accept(off); } catch (RuntimeException ignored) {}
        }
        System.out.println("OPALDESK_PSEUDO_BLACKOUT active=" + off);
        return true;
    }

    private boolean setActualPhysicalDisplayPower(boolean screenOn) {
        boolean surfaceControlOk = false;
        boolean powerManagerOk = false;
        boolean brightnessOk = false;
        boolean wakeUpOk = false;
        boolean userActivityOk = false;
        boolean keyEventOk = false;
        boolean ok;
        boolean stateChanged = false;
        boolean newHostScreenOff;
        int api = powerBackend.sdkInt();
        synchronized (displayPowerLock) {
            boolean prevHostScreenOff = hostScreenOff;
            if (!screenOn) {
                try {
                    DisplayBrightnessRestorer.BrightnessSnapshot snap = powerBackend.captureCurrentBrightness();
                    if (snap != null) {
                        savedBrightness = snap;
                    }
                } catch (RuntimeException ignored) {
                    savedBrightness = DisplayBrightnessRestorer.BrightnessSnapshot.defaultSnapshot();
                }
                // Write-ahead crash-recovery journal BEFORE turning off the physical panel.
                persistBlackoutBackupQuietly(savedBrightness);
            }
            surfaceControlOk = powerBackend.setSurfaceControlPowerMode(screenOn);
            if (screenOn) {
                DisplayBrightnessRestorer.BrightnessSnapshot snap =
                        (savedBrightness != null) ? savedBrightness : DisplayBrightnessRestorer.BrightnessSnapshot.defaultSnapshot();
                boolean scBrightOk = powerBackend.restoreSurfaceControlBrightness(snap.normalized);
                boolean dpcBrightOk = powerBackend.refreshDisplayPowerControllerBrightness(snap);
                brightnessOk = scBrightOk || dpcBrightOk;
                long nowMs = powerBackend.uptimeMillis();
                wakeUpOk = powerBackend.wakeUpPowerManager(nowMs);
                userActivityOk = powerBackend.triggerUserActivity(nowMs);
                if (!wakeUpOk || !userActivityOk) {
                    keyEventOk = powerBackend.sendWakeupKeyEvent();
                }
                powerManagerOk = wakeUpOk || userActivityOk || keyEventOk;
                ok = surfaceControlOk || powerManagerOk;
                if (ok) {
                    deleteBlackoutBackupQuietly();
                }
            } else {
                ok = surfaceControlOk;
                if (!ok) {
                    deleteBlackoutBackupQuietly();
                }
            }
            if (ok) {
                hostScreenOff = !screenOn;
                stateChanged = (prevHostScreenOff != hostScreenOff);
            }
            newHostScreenOff = hostScreenOff;
        }
        if (ok) {
            if (!screenOn) {
                startWakeMonitor();
            } else {
                wakeMonitor.stop();
            }
        } else if (screenOn) {
            System.err.println("OPALDESK_HOST_SCREEN_WAKE_FAILED surfaceControl=" + surfaceControlOk
                    + " wakeUp=" + wakeUpOk + " userActivity=" + userActivityOk
                    + " keyEvent=" + keyEventOk + " brightOk=" + brightnessOk
                    + " hostScreenOff=" + newHostScreenOff);
            if (newHostScreenOff && !wakeMonitor.isActive()) {
                startWakeMonitor();
            }
        }
        if (stateChanged) {
            Consumer<Boolean> listener = this.hostScreenPowerChangeListener;
            if (listener != null) {
                try {
                    listener.accept(newHostScreenOff);
                } catch (RuntimeException ignored) {
                }
            }
        }
        System.out.println("OPALDESK_HOST_SCREEN_POWER on=" + screenOn
                + " api=" + api
                + " scOk=" + surfaceControlOk
                + " pmOk=" + powerManagerOk
                + " brightOk=" + brightnessOk
                + " ok=" + ok);
        return ok;
    }

    private void persistBlackoutBackupQuietly(DisplayBrightnessRestorer.BrightnessSnapshot snap) {
        File file = this.blackoutBackupFile;
        if (file == null) return;
        DisplayBrightnessRestorer.BrightnessSnapshot safe =
                (snap != null) ? snap : DisplayBrightnessRestorer.BrightnessSnapshot.defaultSnapshot();
        String content = "active=1\n"
                + "rawBrightness=" + safe.rawSetting + "\n"
                + "normalizedBrightness=" + String.format(Locale.US, "%.4f", safe.normalized) + "\n";
        try {
            AtomicFiles.writeAtomicUtf8(file, content, AtomicFiles.MODE_OWNER_RW);
        } catch (IOException e) {
            System.err.println("OPALDESK_BLACKOUT_BACKUP_SAVE_WARN: " + e.getMessage());
        }
    }

    private void deleteBlackoutBackupQuietly() {
        File file = this.blackoutBackupFile;
        if (file != null && file.exists() && !file.delete()) {
            System.err.println("OPALDESK_BLACKOUT_BACKUP_DELETE_WARN path=" + file.getAbsolutePath());
        }
    }

    private void startWakeMonitor() {
        wakeMonitor.start(() -> setPrimaryPhysicalDisplayPower(true));
    }

    private final class DefaultDisplayPowerBackend implements DisplayPowerBackend {
        @Override
        public boolean setSurfaceControlPowerMode(boolean screenOn) {
            int powerMode = screenOn ? POWER_MODE_NORMAL : POWER_MODE_OFF;
            IBinder token = resolvePrimaryPhysicalDisplayTokenLocked();
            Method setPowerMode = resolveSetDisplayPowerModeLocked();
            if (token == null || setPowerMode == null) {
                if (Build.VERSION.SDK_INT < 34 || (!screenOn && isolatedPowerOffUnavailable)) return false;
                boolean success = IsolatedDisplayControl.execute(queryDefaultPhysicalDisplayId(),
                        "power", Integer.toString(powerMode));
                if (!success) isolatedPowerOffUnavailable = true;
                return success;
            }
            try {
                setPowerMode.invoke(null, token, powerMode);
                return true;
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_HOST_SCREEN_POWER_ERR mode=" + powerMode + ": " + AndroidServices.unwrapMessage(e));
                return false;
            }
        }

        @Override
        public boolean wakeUpPowerManager(long uptimeMillis) {
            return invokePowerManagerWakeUp(resolvePowerManagerLocked(), uptimeMillis);
        }

        @Override
        public boolean triggerUserActivity(long uptimeMillis) {
            return invokePowerManagerUserActivity(resolvePowerManagerLocked(), uptimeMillis);
        }

        @Override
        public boolean sendWakeupKeyEvent() {
            ShellCommand.Result res = ShellCommand.runWithTimeout(
                    new String[]{"input", "keyevent", "224"}, WAKE_KEYEVENT_TIMEOUT_MS);
            return isCmdDisplaySuccess(res);
        }

        @Override
        public DisplayBrightnessRestorer.BrightnessSnapshot captureCurrentBrightness() {
            return DisplayBrightnessRestorer.captureCurrentBrightness();
        }

        @Override
        public boolean restoreSurfaceControlBrightness(float brightness) {
            IBinder token = resolvePrimaryPhysicalDisplayTokenLocked();
            if (token == null) {
                if (Build.VERSION.SDK_INT < 34 || isolatedPowerOffUnavailable) return false;
                return IsolatedDisplayControl.execute(queryDefaultPhysicalDisplayId(),
                        "brightness", Float.toString(brightness));
            }
            return DisplayBrightnessRestorer.restoreSurfaceControlBrightness(token, brightness);
        }

        @Override
        public boolean refreshDisplayPowerControllerBrightness(
                DisplayBrightnessRestorer.BrightnessSnapshot snapshot) {
            return DisplayBrightnessRestorer.refreshDisplayPowerControllerBrightness(snapshot);
        }

        @Override
        public int sdkInt() {
            return Build.VERSION.SDK_INT;
        }

        @Override
        public long uptimeMillis() {
            return SystemClock.uptimeMillis();
        }
    }

    private Object resolvePowerManagerLocked() {
        if (iPowerManager != null) return iPowerManager;
        Object pm = AndroidServices.getServiceInterface("power", "android.os.IPowerManager$Stub");
        if (pm != null) {
            iPowerManager = pm;
        }
        return pm;
    }

    static boolean invokePowerManagerWakeUp(Object powerManager, long uptimeMillis) {
        if (powerManager == null) return false;
        Class<?> cls = powerManager.getClass();
        try {
            Method m4 = AndroidServices.findMethodOrNull(cls, "wakeUp", long.class, int.class, String.class, String.class);
            if (m4 != null) {
                m4.invoke(powerManager, uptimeMillis, WAKE_REASON_APPLICATION, WAKE_DETAILS, AndroidServices.SHELL_PACKAGE);
                return true;
            }
            Method m3 = AndroidServices.findMethodOrNull(cls, "wakeUp", long.class, String.class, String.class);
            if (m3 != null) {
                m3.invoke(powerManager, uptimeMillis, WAKE_DETAILS, AndroidServices.SHELL_PACKAGE);
                return true;
            }
            Method m5 = AndroidServices.findMethodOrNull(cls, "wakeUp", long.class, int.class, String.class, String.class, int.class);
            if (m5 != null) {
                m5.invoke(powerManager, uptimeMillis, WAKE_REASON_APPLICATION, WAKE_DETAILS, AndroidServices.SHELL_PACKAGE, Display.DEFAULT_DISPLAY);
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_POWER_WAKEUP_WARN: " + AndroidServices.unwrapMessage(e));
        }
        return false;
    }

    static boolean invokePowerManagerUserActivity(Object powerManager, long uptimeMillis) {
        if (powerManager == null) return false;
        Class<?> cls = powerManager.getClass();
        try {
            Method m4 = AndroidServices.findMethodOrNull(cls, "userActivity", int.class, long.class, int.class, int.class);
            if (m4 != null) {
                m4.invoke(powerManager, Display.DEFAULT_DISPLAY, uptimeMillis, USER_ACTIVITY_EVENT_OTHER, USER_ACTIVITY_FLAGS);
                return true;
            }
            Method m3 = AndroidServices.findMethodOrNull(cls, "userActivity", long.class, int.class, int.class);
            if (m3 != null) {
                m3.invoke(powerManager, uptimeMillis, USER_ACTIVITY_EVENT_OTHER, USER_ACTIVITY_FLAGS);
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_POWER_USER_ACTIVITY_WARN: " + AndroidServices.unwrapMessage(e));
        }
        return false;
    }

    private Method resolveSetDisplayPowerModeLocked() {
        if (surfaceControlSetPowerModeMethod != null) return surfaceControlSetPowerModeMethod;
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Method m = sc.getDeclaredMethod("setDisplayPowerMode", IBinder.class, int.class);
            m.setAccessible(true);
            surfaceControlSetPowerModeMethod = m;
            return m;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_SC_POWER_METHOD_WARN: " + AndroidServices.unwrapMessage(e));
            return null;
        }
    }

    private IBinder resolvePrimaryPhysicalDisplayTokenLocked() {
        long preferredPhysicalId = queryDefaultPhysicalDisplayId();
        // Never load libandroid_servers into the shell daemon. OEM JNI_OnLoad can
        // abort the process (not a catchable Java exception), including during
        // crash recovery before the engine publishes its Binder. Use only the
        // already-loaded framework SurfaceControl APIs here.
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            if (preferredPhysicalId != 0L) {
                try {
                    Method getTok = sc.getDeclaredMethod("getPhysicalDisplayToken", long.class);
                    getTok.setAccessible(true);
                    IBinder tok = (IBinder) getTok.invoke(null, preferredPhysicalId);
                    if (tok != null) return tok;
                } catch (ReflectiveOperationException ignored) {
                }
            }
            try {
                Method getIds = sc.getDeclaredMethod("getPhysicalDisplayIds");
                Method getTok = sc.getDeclaredMethod("getPhysicalDisplayToken", long.class);
                getIds.setAccessible(true);
                getTok.setAccessible(true);
                long[] ids = (long[]) getIds.invoke(null);
                if (ids != null && ids.length > 0) {
                    IBinder tok = (IBinder) getTok.invoke(null, ids[0]);
                    if (tok != null) return tok;
                }
            } catch (ReflectiveOperationException ignored) {
            }
            try {
                Method getInternal = sc.getDeclaredMethod("getInternalDisplayToken");
                getInternal.setAccessible(true);
                IBinder tok = (IBinder) getInternal.invoke(null);
                if (tok != null) return tok;
            } catch (ReflectiveOperationException ignored) {
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_SC_TOKEN_WARN: " + AndroidServices.unwrapMessage(e));
        }
        return null;
    }

    private long queryDefaultPhysicalDisplayId() {
        if (services.displayManager == null) return 0L;
        try {
            Display d0 = services.displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (d0 == null) return 0L;
            String uid = VirtualDisplayFactory.getUniqueId(d0);
            if (uid != null && uid.startsWith("local:")) {
                return Long.parseLong(uid.substring("local:".length()).trim());
            }
        } catch (RuntimeException ignored) {
        }
        return 0L;
    }

    /** Explicit per-display rotation, never falls back to the primary display or a global setting. */
    synchronized boolean setWiredDisplayRotation(int displayId, int rotation) {
        if (displayId <= Display.DEFAULT_DISPLAY || rotation < 0 || rotation > 3 || services.displayManager == null) return false;
        try {
            Display display = services.displayManager.getDisplay(displayId);
            if (display == null || !display.isValid() || (display.getFlags() & Display.FLAG_PRIVATE) != 0) return false;
            // TYPE_EXTERNAL (2) covers USB-C DisplayPort and HDMI; reject wireless/virtual displays.
            Object type = Display.class.getMethod("getType").invoke(display);
            if (!(type instanceof Integer) || ((Integer) type) != 2) return false;
            if (display.getRotation() == rotation) return true;
            overrideJournal.markRotation(displayId, true);
            ShellCommand.Result result = ShellCommand.runWithTimeout(3000L, "/system/bin/wm",
                    "user-rotation", "-d", Integer.toString(displayId), "lock", Integer.toString(rotation));
            if (!result.isSuccess()) {
                overrideJournal.markRotation(displayId, false);
                return false;
            }
            // Some vendor WMS implementations accept the command but ignore it. Verify the actual
            // logical display rotation rather than reporting success just from the exit code.
            for (int i = 0; i < 16; i++) {
                Display current = services.displayManager.getDisplay(displayId);
                if (current == null || !current.isValid()) return false;
                if (current.getRotation() == rotation) return true;
                SystemClock.sleep(100L);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_EXT_ROTATION_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
        }
        return false;
    }

    boolean clearWiredDisplayRotation(int displayId) {
        if (displayId <= Display.DEFAULT_DISPLAY) return false;
        overrideJournal.markRotation(displayId, false);
        ShellCommand.Result result = ShellCommand.runWithTimeout(
                2500L, "/system/bin/wm", "user-rotation", "-d", Integer.toString(displayId), "free");
        return result != null && result.isSuccess();
    }

    @SuppressWarnings("deprecation")
    boolean setExternalDisplayMode(int displayId, int width, int height, float fps, int scalingModePref) {
        if (displayId <= 0 || services.displayManager == null) return false;
        try {
            Display disp = services.displayManager.getDisplay(displayId);
            if (disp == null) return false;
            Display.Mode curMode = disp.getMode();
            int nativeW = (curMode != null) ? curMode.getPhysicalWidth() : 0;
            int nativeH = (curMode != null) ? curMode.getPhysicalHeight() : 0;
            android.util.DisplayMetrics extMetrics = new android.util.DisplayMetrics();
            try { disp.getRealMetrics(extMetrics); } catch (RuntimeException ignored) {}

            Display.Mode[] modes = disp.getSupportedModes();
            int modeCount = (modes != null) ? modes.length : 0;
            int[] widths = new int[modeCount];
            int[] heights = new int[modeCount];
            float[] rates = new float[modeCount];
            boolean[] syntheticFlags = new boolean[modeCount];
            for (int i = 0; i < modeCount; i++) {
                widths[i] = modes[i].getPhysicalWidth();
                heights[i] = modes[i].getPhysicalHeight();
                rates[i] = modes[i].getRefreshRate();
                syntheticFlags[i] = isSyntheticOrAnisotropyMode(modes[i]);
            }

            boolean hasAnisotropy = DisplayGeometryUtil.hasExternalPixelAnisotropy(
                    nativeW, nativeH, extMetrics.xdpi, extMetrics.ydpi, widths, heights, syntheticFlags);

            if (width <= 0 || height <= 0) {
                return resetExternalDisplayMode(displayId, disp, nativeW, nativeH, extMetrics, hasAnisotropy, scalingModePref);
            }

            boolean disableScaling = DisplayGeometryUtil.shouldDisableScalingForNativeAnisotropy(
                    width, height, nativeW, nativeH, hasAnisotropy, scalingModePref);
            if (disableScaling) {
                int[] aligned = DisplayGeometryUtil.alignExternalForcedSize(width, height);
                if (aligned == null) return false;
                if (fps > 1f && modeCount > 0) {
                    int fpsIdx = DisplayGeometryUtil.selectBestEdidModeIndex(
                            widths, heights, rates, syntheticFlags, nativeW, nativeH, fps);
                    if (fpsIdx >= 0 && !syntheticFlags[fpsIdx]) {
                        applyUserPreferredDisplayMode(disp, displayId, modes[fpsIdx]);
                    }
                }
                boolean forcedOk = setForcedExternalDisplaySize(displayId, aligned[0], aligned[1]);
                boolean scalingOffOk = setForcedExternalDisplayScalingMode(displayId, 1);
                System.out.println("OPALDESK_SET_DISP_MODE_NATIVE_1TO1 id=" + displayId
                        + " req=" + width + "x" + height + "@" + fps
                        + " native=" + nativeW + "x" + nativeH
                        + " dpi=" + Math.round(extMetrics.xdpi) + "x" + Math.round(extMetrics.ydpi)
                        + " anisotropy=" + hasAnisotropy
                        + " applied=" + aligned[0] + "x" + aligned[1]
                        + " scalingOff=" + scalingOffOk + " ok=" + forcedOk);
                return forcedOk;
            }

            if (overrideJournal.hasScalingOverride(displayId)
                    || scalingModePref == BridgeProtocol.EXTERNAL_SCALING_FORCE_SYSTEM_AUTO) {
                setForcedExternalDisplayScalingMode(displayId, 0);
            }

            int exactIdx = DisplayGeometryUtil.selectBestEdidModeIndex(
                    widths, heights, rates, syntheticFlags, width, height, fps);
            if (exactIdx >= 0) {
                clearForcedExternalDisplaySize(displayId);
                if (applyUserPreferredDisplayMode(disp, displayId, modes[exactIdx])) {
                    System.out.println("OPALDESK_SET_DISP_MODE_EDID id=" + displayId
                            + " mode=" + widths[exactIdx] + "x" + heights[exactIdx] + "@" + rates[exactIdx]
                            + " synthetic=" + syntheticFlags[exactIdx]);
                    return true;
                }
            }

            int[] aligned = DisplayGeometryUtil.alignExternalForcedSize(width, height);
            if (aligned == null) return false;
            if (fps > 1f && modeCount > 0) {
                int fpsIdx = DisplayGeometryUtil.selectBestEdidModeForRefreshRate(
                        widths, heights, rates, nativeW, nativeH, fps);
                if (fpsIdx >= 0) {
                    applyUserPreferredDisplayMode(disp, displayId, modes[fpsIdx]);
                }
            }
            boolean forcedOk = setForcedExternalDisplaySize(displayId, aligned[0], aligned[1]);
            System.out.println("OPALDESK_SET_DISP_MODE_FORCED id=" + displayId
                    + " req=" + width + "x" + height + "@" + fps
                    + " applied=" + aligned[0] + "x" + aligned[1] + " ok=" + forcedOk);
            return forcedOk;
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_SET_DISP_MODE_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private boolean resetExternalDisplayMode(
            int displayId, Display disp, int nativeW, int nativeH,
            android.util.DisplayMetrics extMetrics, boolean hasAnisotropy, int scalingModePref) {
        boolean clearedForced = clearForcedExternalDisplaySize(displayId);
        boolean clearedEdid = clearUserPreferredDisplayMode(disp, displayId);
        boolean scalingReset = setForcedExternalDisplayScalingMode(displayId, 0);
        boolean appliedNative1To1 = false;
        boolean recoveredMirror = false;
        int afterW = 0;
        int afterH = 0;

        if (scalingModePref == BridgeProtocol.EXTERNAL_SCALING_NATIVE_1TO1 && nativeW >= 320 && nativeH >= 320) {
            int[] alignedNative = DisplayGeometryUtil.alignExternalForcedSize(nativeW, nativeH);
            if (alignedNative != null) {
                boolean pinned = setForcedExternalDisplaySize(displayId, alignedNative[0], alignedNative[1]);
                boolean offOk = setForcedExternalDisplayScalingMode(displayId, 1);
                appliedNative1To1 = pinned && offOk;
            }
        } else {
            android.os.SystemClock.sleep(60L);
            Display freshDisp = services.displayManager.getDisplay(displayId);
            android.graphics.Point afterPt = new android.graphics.Point();
            if (freshDisp != null) {
                try { freshDisp.getRealSize(afterPt); } catch (RuntimeException ignored) {}
            }
            afterW = afterPt.x;
            afterH = afterPt.y;
            int[] primaryState = services.getPrimaryDisplayState();
            boolean mirrorCollapsed = DisplayGeometryUtil.isMirroredPrimaryDisplayCollapse(
                    nativeW, nativeH, afterW, afterH, primaryState[0], primaryState[1]);
            boolean autoDisableScaling = DisplayGeometryUtil.shouldDisableScalingForNativeAnisotropy(
                    nativeW, nativeH, nativeW, nativeH, hasAnisotropy, scalingModePref);
            if (autoDisableScaling && nativeW >= 320 && nativeH >= 320) {
                int[] alignedNative = DisplayGeometryUtil.alignExternalForcedSize(nativeW, nativeH);
                if (alignedNative != null) {
                    boolean pinned = setForcedExternalDisplaySize(displayId, alignedNative[0], alignedNative[1]);
                    boolean offOk = setForcedExternalDisplayScalingMode(displayId, 1);
                    appliedNative1To1 = pinned && offOk;
                }
            } else if (mirrorCollapsed && nativeW >= 320 && nativeH >= 320) {
                int[] alignedNative = DisplayGeometryUtil.alignExternalForcedSize(nativeW, nativeH);
                if (alignedNative != null) {
                    recoveredMirror = setForcedExternalDisplaySize(displayId, alignedNative[0], alignedNative[1]);
                }
            }
        }

        System.out.println("OPALDESK_RESET_DISP_MODE id=" + displayId
                + " native=" + nativeW + "x" + nativeH
                + " dpi=" + Math.round(extMetrics.xdpi) + "x" + Math.round(extMetrics.ydpi)
                + " anisotropy=" + hasAnisotropy
                + " forcedCleared=" + clearedForced
                + " edidCleared=" + clearedEdid
                + " scalingReset=" + scalingReset
                + " after=" + afterW + "x" + afterH
                + " mirrorRecovered=" + recoveredMirror
                + " native1to1=" + appliedNative1To1);
        return clearedForced || clearedEdid || scalingReset || appliedNative1To1 || recoveredMirror;
    }

    static boolean isSyntheticOrAnisotropyMode(Display.Mode mode) {
        if (mode == null) return false;
        try {
            Method mSynth = AndroidServices.findMethodOrNull(Display.Mode.class, "isSynthetic");
            if (mSynth != null && Boolean.TRUE.equals(mSynth.invoke(mode))) return true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        try {
            Method mFlags = AndroidServices.findMethodOrNull(Display.Mode.class, "getFlags");
            if (mFlags != null) {
                Object val = mFlags.invoke(mode);
                if (val instanceof Number
                        && ((((Number) val).intValue()) & DISPLAY_MODE_FLAG_ANISOTROPY_CORRECTION) != 0) {
                    return true;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return false;
    }

    boolean setExternalDisplayRefreshRate(int displayId, float fps) {
        if (displayId <= 0 || services.displayManager == null || fps <= 1f) return false;
        try {
            Display disp = services.displayManager.getDisplay(displayId);
            if (disp == null) return false;
            Display.Mode[] modes = disp.getSupportedModes();
            if (modes == null || modes.length == 0) return false;
            int[] widths = new int[modes.length];
            int[] heights = new int[modes.length];
            float[] rates = new float[modes.length];
            for (int i = 0; i < modes.length; i++) {
                widths[i] = modes[i].getPhysicalWidth();
                heights[i] = modes[i].getPhysicalHeight();
                rates[i] = modes[i].getRefreshRate();
            }
            Display.Mode cur = disp.getMode();
            int curW = (cur != null) ? cur.getPhysicalWidth() : 0;
            int curH = (cur != null) ? cur.getPhysicalHeight() : 0;
            int idx = DisplayGeometryUtil.selectBestEdidModeForRefreshRate(widths, heights, rates, curW, curH, fps);
            if (idx < 0) return false;
            boolean ok = applyUserPreferredDisplayMode(disp, displayId, modes[idx]);
            if (ok) {
                System.out.println("OPALDESK_SET_EXT_FPS_EDID id=" + displayId
                        + " mode=" + widths[idx] + "x" + heights[idx] + "@" + rates[idx]);
            }
            return ok;
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_SET_EXT_FPS_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            return false;
        }
    }

    private boolean applyUserPreferredDisplayMode(Display disp, int displayId, Display.Mode chosen) {
        if (displayId <= 0 || chosen == null) return false;
        overrideJournal.markPreferredMode(displayId, true);
        boolean ok = invokeSetUserPreferredDisplayMode(disp, displayId, chosen);
        if (!ok) {
            overrideJournal.markPreferredMode(displayId, false);
        }
        return ok;
    }

    private boolean invokeSetUserPreferredDisplayMode(Display disp, int displayId, Display.Mode chosen) {
        if (disp != null) {
            try {
                Method dispSet = AndroidServices.findMethodOrNull(Display.class, "setUserPreferredDisplayMode", Display.Mode.class);
                if (dispSet != null) { dispSet.invoke(disp, chosen); return true; }
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_SET_EDID_DISP_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        try {
            Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgCls.getMethod("getInstance").invoke(null);
            Method dmgSet = AndroidServices.findMethodOrNull(dmgCls, "setUserPreferredDisplayMode", int.class, Display.Mode.class);
            if (dmg != null && dmgSet != null) { dmgSet.invoke(dmg, displayId, chosen); return true; }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_SET_EDID_DMG_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
        }
        try {
            Method setM = AndroidServices.findMethodOrNull(DisplayManager.class, "setUserPreferredDisplayMode", int.class, Display.Mode.class);
            if (setM != null && services.displayManager != null) {
                setM.invoke(services.displayManager, displayId, chosen);
                return true;
            }
            if (services.iDisplayManager != null) {
                for (Method m : services.iDisplayManager.getClass().getMethods()) {
                    if (!"setUserPreferredDisplayMode".equals(m.getName())) continue;
                    int pc = m.getParameterCount();
                    if (pc == 2) { m.invoke(services.iDisplayManager, displayId, chosen); return true; }
                    if (pc == 3 && m.getParameterTypes()[2] == boolean.class) {
                        m.invoke(services.iDisplayManager, displayId, chosen, true);
                        return true;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_SET_EDID_MODE_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
        }
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                new String[]{
                        "/system/bin/cmd", "display", "set-user-preferred-display-mode",
                        Integer.toString(chosen.getPhysicalWidth()),
                        Integer.toString(chosen.getPhysicalHeight()),
                        String.format(Locale.US, "%.2f", chosen.getRefreshRate()),
                        Integer.toString(displayId)
                }, 2500L);
        return isCmdDisplaySuccess(res);
    }

    private boolean clearUserPreferredDisplayMode(Display disp, int displayId) {
        if (displayId <= 0) return false;
        overrideJournal.markPreferredMode(displayId, false);
        if (disp != null) {
            try {
                Method dispClear = AndroidServices.findMethodOrNull(Display.class, "clearUserPreferredDisplayMode");
                if (dispClear != null) { dispClear.invoke(disp); return true; }
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_CLEAR_EDID_DISP_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        try {
            Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgCls.getMethod("getInstance").invoke(null);
            Method dmgSet = AndroidServices.findMethodOrNull(dmgCls, "setUserPreferredDisplayMode", int.class, Display.Mode.class);
            if (dmg != null && dmgSet != null) { dmgSet.invoke(dmg, displayId, null); return true; }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_CLEAR_EDID_DMG_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
        }
        try {
            Method clearM = AndroidServices.findMethodOrNull(DisplayManager.class, "clearUserPreferredDisplayMode", int.class);
            if (clearM != null && services.displayManager != null) {
                clearM.invoke(services.displayManager, displayId);
                return true;
            }
            if (services.iDisplayManager != null) {
                for (Method m : services.iDisplayManager.getClass().getMethods()) {
                    if ("clearUserPreferredDisplayMode".equals(m.getName()) && m.getParameterCount() == 1) {
                        m.invoke(services.iDisplayManager, displayId);
                        return true;
                    }
                }
                for (Method m : services.iDisplayManager.getClass().getMethods()) {
                    if (!"setUserPreferredDisplayMode".equals(m.getName())) continue;
                    int pc = m.getParameterCount();
                    if (pc == 2) { m.invoke(services.iDisplayManager, displayId, null); return true; }
                    if (pc == 3 && m.getParameterTypes()[2] == boolean.class) {
                        m.invoke(services.iDisplayManager, displayId, null, true);
                        return true;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("OPALDESK_CLEAR_EDID_MODE_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
        }
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                new String[]{"/system/bin/cmd", "display", "clear-user-preferred-display-mode", Integer.toString(displayId)},
                2500L);
        return isCmdDisplaySuccess(res);
    }

    private static boolean isCmdDisplaySuccess(ShellCommand.Result res) {
        if (res == null || !res.isSuccess()) return false;
        String out = (res.output != null) ? res.output.toLowerCase(Locale.US) : "";
        return !out.contains("error") && !out.contains("exception") && !out.contains("unknown command");
    }

    boolean setForcedExternalDisplayScalingMode(int displayId, int mode) {
        if (displayId <= 0) return false;
        int safeMode = (mode == 1) ? 1 : 0;
        overrideJournal.markScaling(displayId, safeMode == 1);
        if (services.iWindowManager != null && services.setForcedDisplayScalingModeMethod != null) {
            try {
                services.setForcedDisplayScalingModeMethod.invoke(services.iWindowManager, displayId, safeMode);
                return true;
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_FORCED_SCALING_BINDER_WARN id=" + displayId
                        + " mode=" + safeMode + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        String arg = (safeMode == 1) ? "off" : "auto";
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                new String[]{"/system/bin/cmd", "window", "scaling", arg, "-d", Integer.toString(displayId)}, 2500L);
        boolean ok = isCmdDisplaySuccess(res);
        if (!ok && safeMode == 1) {
            overrideJournal.markScaling(displayId, false);
        }
        return ok;
    }

    boolean setForcedExternalDisplaySize(int displayId, int width, int height) {
        if (displayId <= 0 || width <= 0 || height <= 0) return false;
        overrideJournal.markSize(displayId, true);
        if (services.iWindowManager != null && services.setForcedDisplaySizeMethod != null) {
            try {
                services.setForcedDisplaySizeMethod.invoke(services.iWindowManager, displayId, width, height);
                return true;
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_FORCED_SIZE_BINDER_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                new String[]{"/system/bin/cmd", "window", "size", width + "x" + height, "-d", Integer.toString(displayId)},
                2500L);
        if (res.isSuccess()) {
            return true;
        }
        overrideJournal.markSize(displayId, false);
        return false;
    }

    boolean clearForcedExternalDisplaySize(int displayId) {
        if (displayId <= 0) return false;
        overrideJournal.markSize(displayId, false);
        if (services.iWindowManager != null && services.clearForcedDisplaySizeMethod != null) {
            try {
                services.clearForcedDisplaySizeMethod.invoke(services.iWindowManager, displayId);
                return true;
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_CLEAR_FORCED_SIZE_BINDER_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                new String[]{"/system/bin/cmd", "window", "size", "reset", "-d", Integer.toString(displayId)},
                2500L);
        return res.isSuccess();
    }

    void clearAllForcedExternalDisplaySizes() {
        ExternalDisplayOverrideJournal.Snapshot snap = overrideJournal.drainAll();
        ExternalDisplayOverrideJournal.applySnapshot(snap, createOverrideResetter());
    }

    /**
     * Discovers connected physical external displays left in the disabled state (for example on
     * Android 15–17 after dismissing or cancelling the system "Mirror display?" prompt) and
     * enables them via {@code IDisplayManager.enableConnectedDisplay} / {@code DisplayManager} /
     * {@code cmd display enable-display}.
     *
     * @return number of previously disabled physical external displays successfully enabled
     */
    synchronized int enableDisabledConnectedExternalDisplays() {
        Set<Integer> enabledIds = new HashSet<>();
        Set<Integer> standbyPowerOffIds = new LinkedHashSet<>();
        boolean primaryDisplayOn = false;
        if (services.displayManager != null) {
            try {
                Display d0 = services.displayManager.getDisplay(Display.DEFAULT_DISPLAY);
                if (d0 != null) {
                    primaryDisplayOn = d0.getState() != Display.STATE_OFF;
                }
                Display[] active = services.displayManager.getDisplays();
                if (active != null) {
                    for (Display d : active) {
                        if (d == null || d.getDisplayId() < 0) continue;
                        int id = d.getDisplayId();
                        enabledIds.add(id);
                        int type = queryDisplayTypeReflective(d);
                        if (ConnectedDisplayEnablerPolicy.isStandbyExternalDisplayForWake(
                                id, d.getName(), type, d.getState(), primaryDisplayOn)) {
                            standbyPowerOffIds.add(id);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }

        Set<Integer> candidates = new LinkedHashSet<>();

        // Path 1: DisplayManager.getDisplays(DISPLAY_CATEGORY_ALL_INCLUDING_DISABLED)
        if (services.displayManager != null) {
            try {
                Display[] all = services.displayManager.getDisplays(
                        ConnectedDisplayEnablerPolicy.DISPLAY_CATEGORY_ALL_INCLUDING_DISABLED);
                if (all != null) {
                    for (Display d : all) {
                        if (d == null) continue;
                        int id = d.getDisplayId();
                        int type = queryDisplayTypeReflective(d);
                        if (ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                                id, d.getName(), type, enabledIds.contains(id))) {
                            candidates.add(id);
                        }
                    }
                }
            } catch (RuntimeException e) {
                System.err.println("OPALDESK_EXT_ENABLE_ALL_CAT_WARN: " + AndroidServices.unwrapMessage(e));
            }
        }

        // Path 2: IDisplayManager.getDisplayIds(true) + getDisplayInfo(id)
        if (services.iDisplayManager != null) {
            try {
                Method getIdsM = AndroidServices.findMethodOrNull(
                        services.iDisplayManager.getClass(), "getDisplayIds", boolean.class);
                Method getInfoM = AndroidServices.findMethodOrNull(
                        services.iDisplayManager.getClass(), "getDisplayInfo", int.class);
                if (getIdsM != null) {
                    Object rawIds = getIdsM.invoke(services.iDisplayManager, true);
                    if (rawIds instanceof int[]) {
                        for (int id : (int[]) rawIds) {
                            if (id <= 0 || enabledIds.contains(id) || candidates.contains(id)) continue;
                            int type = ConnectedDisplayEnablerPolicy.TYPE_UNKNOWN;
                            String name = "";
                            if (getInfoM != null) {
                                Object info = getInfoM.invoke(services.iDisplayManager, id);
                                if (info != null) {
                                    type = readIntFieldQuietly(info, "type", ConnectedDisplayEnablerPolicy.TYPE_UNKNOWN);
                                    name = readStringFieldQuietly(info, "name");
                                }
                            }
                            if (ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                                    id, name, type, false)) {
                                candidates.add(id);
                            }
                        }
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_EXT_ENABLE_IDM_LIST_WARN: " + AndroidServices.unwrapMessage(e));
            }
        }

        // Path 3: Shell fallback via `cmd display get-displays`
        if (candidates.isEmpty()) {
            ShellCommand.Result res = ShellCommand.runWithTimeout(
                    2500L, "/system/bin/cmd", "display", "get-displays", "-t", "EXTERNAL");
            if (res != null && res.isSuccess() && res.output != null && !res.output.isEmpty()) {
                candidates.addAll(ConnectedDisplayEnablerPolicy
                        .parseDisabledExternalDisplayIdsFromCmdOutput(res.output, enabledIds));
            }
        }
        if (candidates.isEmpty()) {
            ShellCommand.Result res = ShellCommand.runWithTimeout(
                    2500L, "/system/bin/cmd", "display", "get-displays", "-c",
                    ConnectedDisplayEnablerPolicy.DISPLAY_CATEGORY_ALL_INCLUDING_DISABLED);
            if (res != null && res.isSuccess() && res.output != null && !res.output.isEmpty()) {
                candidates.addAll(ConnectedDisplayEnablerPolicy
                        .parseDisabledExternalDisplayIdsFromCmdOutput(res.output, enabledIds));
            }
        }

        if (!primaryDisplayOn || isHostScreenOff()) return 0;
        int enabledCount = 0;
        for (int displayId : candidates) {
            if (enableSingleConnectedDisplay(displayId)) {
                enabledCount++;
            }
        }
        for (int displayId : standbyPowerOffIds) {
            if (candidates.contains(displayId)) continue;
            if (powerOnSingleExternalDisplay(displayId)) {
                enabledCount++;
            }
        }
        if (!candidates.isEmpty() || !standbyPowerOffIds.isEmpty()) {
            System.out.println("OPALDESK_EXT_ENABLE_SCAN disabled=" + candidates.size()
                    + " standby=" + standbyPowerOffIds.size()
                    + " woken=" + enabledCount);
        }
        return enabledCount;
    }

    private boolean powerOnSingleExternalDisplay(int displayId) {
        if (displayId <= 0) return false;
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                2500L, "/system/bin/cmd", "display", "power-on", Integer.toString(displayId));
        boolean ok = isCmdDisplaySuccess(res);
        System.out.println("OPALDESK_POWER_ON_EXT_DISPLAY id=" + displayId + " ok=" + ok);
        return ok;
    }

    private boolean enableSingleConnectedDisplay(int displayId) {
        if (displayId <= 0) return false;
        if (services.iDisplayManager != null) {
            try {
                Method m = AndroidServices.findMethodOrNull(
                        services.iDisplayManager.getClass(), "enableConnectedDisplay", int.class);
                if (m != null) {
                    m.invoke(services.iDisplayManager, displayId);
                    System.out.println("OPALDESK_ENABLE_CONNECTED_DISPLAY id=" + displayId + " ok=true via=IDisplayManager");
                    return true;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_ENABLE_DISP_IDM_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        if (services.displayManager != null) {
            try {
                Method m = AndroidServices.findMethodOrNull(
                        DisplayManager.class, "enableConnectedDisplay", int.class);
                if (m != null) {
                    m.invoke(services.displayManager, displayId);
                    System.out.println("OPALDESK_ENABLE_CONNECTED_DISPLAY id=" + displayId + " ok=true via=DisplayManager");
                    return true;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("OPALDESK_ENABLE_DISP_DM_WARN id=" + displayId + ": " + AndroidServices.unwrapMessage(e));
            }
        }
        try {
            Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgCls.getMethod("getInstance").invoke(null);
            Method m = AndroidServices.findMethodOrNull(dmgCls, "enableConnectedDisplay", int.class);
            if (dmg != null && m != null) {
                m.invoke(dmg, displayId);
                System.out.println("OPALDESK_ENABLE_CONNECTED_DISPLAY id=" + displayId + " ok=true via=DisplayManagerGlobal");
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        ShellCommand.Result res = ShellCommand.runWithTimeout(
                2500L, "/system/bin/cmd", "display", "enable-display", Integer.toString(displayId));
        boolean ok = isCmdDisplaySuccess(res);
        System.out.println("OPALDESK_ENABLE_CONNECTED_DISPLAY id=" + displayId + " ok=" + ok + " via=cmd");
        return ok;
    }

    private static int queryDisplayTypeReflective(Display d) {
        if (d == null) return ConnectedDisplayEnablerPolicy.TYPE_UNKNOWN;
        try {
            Method m = AndroidServices.findMethodOrNull(Display.class, "getType");
            if (m != null) {
                Object val = m.invoke(d);
                if (val instanceof Number) return ((Number) val).intValue();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return ConnectedDisplayEnablerPolicy.TYPE_UNKNOWN;
    }

    private static int readIntFieldQuietly(Object target, String fieldName, int fallback) {
        try {
            Field f = target.getClass().getField(fieldName);
            Object val = f.get(target);
            if (val instanceof Number) return ((Number) val).intValue();
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return fallback;
    }

    private static String readStringFieldQuietly(Object target, String fieldName) {
        try {
            Field f = target.getClass().getField(fieldName);
            Object val = f.get(target);
            if (val instanceof String) return (String) val;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return "";
    }

    private ExternalDisplayOverrideJournal.OverrideResetter createOverrideResetter() {
        return new ExternalDisplayOverrideJournal.OverrideResetter() {
            @Override
            public void resetScaling(int displayId) {
                setForcedExternalDisplayScalingMode(displayId, 0);
            }

            @Override
            public void resetSize(int displayId) {
                clearForcedExternalDisplaySize(displayId);
            }

            @Override
            public void resetPreferredMode(int displayId) {
                Display disp = null;
                if (services != null && services.displayManager != null) {
                    try {
                        disp = services.displayManager.getDisplay(displayId);
                    } catch (RuntimeException ignored) {
                    }
                }
                clearUserPreferredDisplayMode(disp, displayId);
            }

            @Override
            public void resetRotation(int displayId) {
                clearWiredDisplayRotation(displayId);
            }
        };
    }
}
