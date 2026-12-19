package io.github.lengsukq.opaldesk.daemon.input;

import android.os.SystemClock;
import android.view.InputDevice;

import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.input.MouseCrossing;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Optional, default-off daemon monitor that extends {@link MouseCrossingLease} to work even when
 * the pointer leaves OpalDesk's own windows.
 *
 * <p>Opens <em>only</em> the matching dedicated physical mouse's {@code /dev/input/event*} node
 * (never keyboards or touchpads), uses zero polling while idle, queries live coordinates through
 * {@link AndroidServices#getDirectCursorPosition(int)} (Android 16+), and routes every crossing
 * strictly through {@link ExternalMouseRouter#crossMouse(int, int, String, int, boolean)}.
 * Fails closed and returns {@code false} whenever permissions, evdev access, or direct cursor
 * coordinate queries are unavailable so the helper keeps window-based crossing active.
 */
final class GlobalMouseCrossingMonitor {
    private static final String SYSFS_INPUT_ROOT = "/sys/class/input";
    private static final int EVENT_SIZE_64 = 24;
    private static final int EV_KEY = 0x01;
    private static final int EV_REL = 0x02;
    private static final int BTN_LEFT = 0x110;
    private static final int BTN_RIGHT = 0x111;
    private static final int BTN_MIDDLE = 0x112;
    private static final int REL_X = 0x00;
    private static final int REL_Y = 0x01;
    private static final long MIN_EVAL_INTERVAL_MS = 16L;

    private final ExternalMouseRouter router;
    private final AndroidServices services;
    private final GlobalMouseCrossingPolicy policy = new GlobalMouseCrossingPolicy();
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicLong generation = new AtomicLong(0L);
    private final Object lock = new Object();

    private FileInputStream activeStream;
    private Thread readerThread;
    private int activeExternalId = -1;
    private int activeDeviceId = -1;
    private String activeDescriptor = "";
    private volatile boolean buttonsHeld = false;
    private volatile boolean castActive = false;

    GlobalMouseCrossingMonitor(ExternalMouseRouter router, AndroidServices services) {
        this.router = router;
        this.services = services;
    }

    boolean isActive() {
        return active.get();
    }

    boolean startOrUpdate(
            int externalDisplayId,
            int deviceId,
            String descriptor,
            int side,
            int hostW,
            int hostH,
            int extW,
            int extH,
            int offsetPx,
            boolean isCastActive) {
        if (services == null || services.inputManager == null || !services.hasDirectCursorPositionApi()) {
            stop();
            return false;
        }
        if (isCastActive || services.isHostScreenOff() || !router.crossingAllowed(externalDisplayId)) {
            stop();
            return false;
        }
        if (!GlobalMouseCrossingPolicy.SeamConfig.isValid(externalDisplayId, side, hostW, hostH, extW, extH)
                || deviceId <= 0 || descriptor == null || descriptor.isEmpty()) {
            stop();
            return false;
        }
        InputDevice dev = services.inputManager.getInputDevice(deviceId);
        if (dev == null || !descriptor.equals(dev.getDescriptor())
                || !MouseCrossing.dedicated(dev.getName(), dev.getSources(), dev.getKeyboardType(),
                dev.isVirtual(), dev.isExternal())) {
            stop();
            return false;
        }

        int currentDisplay = resolveCurrentDisplay(deviceId, descriptor, externalDisplayId);
        GlobalMouseCrossingPolicy.SeamConfig cfg = new GlobalMouseCrossingPolicy.SeamConfig(
                externalDisplayId, side, hostW, hostH, extW, extH, offsetPx);

        synchronized (lock) {
            this.castActive = isCastActive;
            if (active.get()
                    && activeExternalId == externalDisplayId
                    && activeDeviceId == deviceId
                    && activeDescriptor.equals(descriptor)
                    && activeStream != null) {
                policy.configure(cfg, currentDisplay);
                return true;
            }
        }

        File eventNode = findMatchingMouseEventNode(dev.getName());
        if (eventNode == null) {
            stop();
            return false;
        }

        FileInputStream opened;
        try {
            opened = new FileInputStream(eventNode);
        } catch (IOException | SecurityException e) {
            stop();
            return false;
        }

        stop();
        final long gen = generation.incrementAndGet();
        synchronized (lock) {
            activeExternalId = externalDisplayId;
            activeDeviceId = deviceId;
            activeDescriptor = descriptor;
            activeStream = opened;
            buttonsHeld = false;
            this.castActive = isCastActive;
            policy.configure(cfg, currentDisplay);
            active.set(true);
            Thread t = new Thread(() -> runReader(gen, opened, externalDisplayId, deviceId, descriptor),
                    "OpalGlobalMouseCross");
            t.setDaemon(true);
            readerThread = t;
            t.start();
        }
        return true;
    }

    void stop() {
        FileInputStream toClose;
        synchronized (lock) {
            generation.incrementAndGet();
            active.set(false);
            activeExternalId = -1;
            activeDeviceId = -1;
            activeDescriptor = "";
            buttonsHeld = false;
            toClose = activeStream;
            activeStream = null;
            readerThread = null;
        }
        policy.cancel();
        if (toClose != null) {
            try { toClose.close(); } catch (IOException ignored) {}
        }
    }

    private int resolveCurrentDisplay(int deviceId, String descriptor, int externalDisplayId) {
        int current = router.crossMouse(externalDisplayId, deviceId, descriptor, MouseCrossing.VERIFY, false);
        return (current == 0 || current == externalDisplayId) ? current : -1;
    }

    private void runReader(long gen, FileInputStream fis, int externalId, int deviceId, String descriptor) {
        byte[] buf = new byte[EVENT_SIZE_64 * 16];
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        long lastEvalMs = 0L;
        int currentDisplay = resolveCurrentDisplay(deviceId, descriptor, externalId);
        try {
            while (active.get() && generation.get() == gen) {
                int n = fis.read(buf);
                if (n <= 0) break;
                if (!active.get() || generation.get() != gen) break;
                if (services.isHostScreenOff() || castActive || !router.crossingAllowed(externalId)) {
                    break;
                }
                boolean sawMotion = false;
                for (int off = 0; off + EVENT_SIZE_64 <= n; off += EVENT_SIZE_64) {
                    int type = bb.getShort(off + 16) & 0xFFFF;
                    int code = bb.getShort(off + 18) & 0xFFFF;
                    int value = bb.getInt(off + 20);
                    if (type == EV_KEY && (code == BTN_LEFT || code == BTN_RIGHT || code == BTN_MIDDLE)) {
                        buttonsHeld = (value != 0);
                        if (buttonsHeld) policy.cancel();
                    } else if (type == EV_REL && (code == REL_X || code == REL_Y) && value != 0) {
                        sawMotion = true;
                    }
                }
                if (!sawMotion || buttonsHeld) continue;
                long nowMs = SystemClock.uptimeMillis();
                if (nowMs - lastEvalMs < MIN_EVAL_INTERVAL_MS && !policy.hasPendingDwell()) continue;
                lastEvalMs = nowMs;

                if (currentDisplay < 0) {
                    currentDisplay = resolveCurrentDisplay(deviceId, descriptor, externalId);
                    if (currentDisplay < 0) continue;
                }
                float[] pos = services.getDirectCursorPosition(currentDisplay);
                if (pos == null) {
                    // Direct cursor API denied or unavailable: stop and let Helper fall back cleanly.
                    break;
                }
                GlobalMouseCrossingPolicy.Decision decision =
                        policy.evaluate(currentDisplay, pos[0], pos[1], buttonsHeld, nowMs);
                if (decision != null) {
                    int result = router.crossMouse(
                            externalId, deviceId, descriptor, decision.sourceDisplayId, castActive);
                    if (result == decision.targetDisplayId) {
                        currentDisplay = result;
                        policy.onDisplaySwitched(result, nowMs);
                    } else {
                        break;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Stream closed, device unplugged, or permission revoked.
        } finally {
            if (generation.get() == gen) {
                stop();
            }
        }
    }

    private static File findMatchingMouseEventNode(String targetName) {
        if (targetName == null || targetName.isEmpty()) return null;
        File sysRoot = new File(SYSFS_INPUT_ROOT);
        File[] entries = sysRoot.listFiles();
        if (entries == null) return null;
        String wanted = targetName.trim();
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.startsWith("event")) continue;
            File deviceDir = new File(entry, "device");
            String devName = readFirstLine(new File(deviceDir, "name"));
            if (devName == null || !wanted.equals(devName.trim())) continue;
            File relFile = new File(new File(deviceDir, "capabilities"), "rel");
            String relHex = readFirstLine(relFile);
            if (relHex == null || relHex.trim().equals("0")) continue;
            File node = new File("/dev/input", name);
            if (node.canRead()) return node;
        }
        return null;
    }

    private static String readFirstLine(File file) {
        if (file == null || !file.isFile() || !file.canRead()) return null;
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            String text = new String(bytes, StandardCharsets.UTF_8);
            int nl = text.indexOf('\n');
            return (nl >= 0 ? text.substring(0, nl) : text).trim();
        } catch (IOException | SecurityException e) {
            return null;
        }
    }
}
