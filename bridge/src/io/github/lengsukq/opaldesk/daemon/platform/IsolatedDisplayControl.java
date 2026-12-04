package io.github.lengsukq.opaldesk.daemon.platform;

import android.os.Build;
import android.os.IBinder;
import io.github.lengsukq.opaldesk.daemon.util.ShellCommand;
import java.lang.reflect.Method;

/**
 * One-shot worker. The system-server library must NEVER be loaded in the daemon.
 * Some OEM builds abort inside JNI_OnLoad, before Java can catch anything.
 */
public final class IsolatedDisplayControl {
    private static final String OK = "OPALDESK_ISOLATED_DISPLAY_OK";
    private IsolatedDisplayControl() {}

    static boolean execute(long physicalId, String operation, String value) {
        String cp = System.getenv("CLASSPATH");
        if (cp == null || cp.isEmpty()) cp = System.getProperty("java.class.path", "");
        if (cp.isEmpty()) return false;
        ShellCommand.Result result = ShellCommand.runWithTimeout(3000L,
                "/system/bin/env", "CLASSPATH=" + cp, "/system/bin/app_process",
                "/data/local/tmp", IsolatedDisplayControl.class.getName(),
                Long.toString(physicalId), operation, value);
        boolean ok = result.isSuccess() && result.output.contains(OK);
        if (!ok) System.err.println("OPALDESK_ISOLATED_DISPLAY_FAILED op=" + operation
                + " exit=" + result.exitCode + " timeout=" + result.timedOut);
        return ok;
    }

    public static void main(String[] args) {
        boolean ok = false;
        try {
            if (args.length != 3 || Build.VERSION.SDK_INT < 34) throw new IllegalArgumentException();
            long physicalId = Long.parseLong(args[0]);
            Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method create = factory.getDeclaredMethod("createClassLoader", String.class,
                    String.class, String.class, ClassLoader.class, int.class, boolean.class, String.class);
            create.setAccessible(true);
            ClassLoader cl = (ClassLoader) create.invoke(null, "/system/framework/services.jar",
                    null, null, ClassLoader.getSystemClassLoader(), Build.VERSION.SDK_INT, true, null);
            Class<?> dc = cl.loadClass("com.android.server.display.DisplayControl");
            loadNative(dc);
            Method tokenMethod = dc.getDeclaredMethod("getPhysicalDisplayToken", long.class);
            tokenMethod.setAccessible(true);
            if (physicalId == 0L) {
                Method idsMethod = dc.getDeclaredMethod("getPhysicalDisplayIds");
                idsMethod.setAccessible(true);
                long[] ids = (long[]) idsMethod.invoke(null);
                // If the main panel is unknown, never accidentally turn off another monitor.
                if (ids == null || ids.length != 1) throw new IllegalStateException("ambiguous physical display");
                physicalId = ids[0];
            }
            IBinder token = (IBinder) tokenMethod.invoke(null, physicalId);
            if (token == null) throw new IllegalStateException("missing display token");
            if ("power".equals(args[1])) {
                int mode = Integer.parseInt(args[2]);
                if (mode != 0 && mode != 2) throw new IllegalArgumentException();
                Method set = Class.forName("android.view.SurfaceControl")
                        .getDeclaredMethod("setDisplayPowerMode", IBinder.class, int.class);
                set.setAccessible(true);
                set.invoke(null, token, mode);
                ok = true;
            } else if ("brightness".equals(args[1])) {
                ok = DisplayBrightnessRestorer.restoreSurfaceControlBrightness(token, Float.parseFloat(args[2]));
            }
        } catch (Throwable t) {
            System.err.println("OPALDESK_ISOLATED_DISPLAY_ERROR " + t.getClass().getSimpleName());
        }
        if (ok) System.out.println(OK);
        System.exit(ok ? 0 : 1);
    }

    private static void loadNative(Class<?> dc) throws Exception {
        try {
            Method m = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            m.setAccessible(true);
            m.invoke(Runtime.getRuntime(), dc, "android_servers");
            return;
        } catch (NoSuchMethodException ignored) {}
        Method m = Runtime.class.getDeclaredMethod("loadLibrary0", ClassLoader.class, Class.class, String.class);
        m.setAccessible(true);
        m.invoke(Runtime.getRuntime(), dc.getClassLoader(), dc, "android_servers");
    }
}
