package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CompositorEngineTest {

    @Test public void directRemoteTargetRejectsStaleTaskAndFullscreenChanges() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "direct-input.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 220);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.direct", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(wid);
        // Test the renderer's exact, confirmed target validation independently of device layout.
        ws.focused = true;
        ws.presentation = BridgeProtocol.PRES_FULLSCREEN;
        ws.taskConfirmedDisplayId = ws.displayId;
        assertTrue(ws.taskId > 0);
        io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap hit =
                new io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap(1, 100, 10, 1920, 1080,
                        wid, ws.displayId, ws.taskId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight,
                        ws.presentation, ws.frame, ws.frame, new IntRect(0, 0, 1920, 1080));
        assertTrue(ws == engine.getDirectRemoteWindow(hit));
        ws.taskConfirmedDisplayId = -1;
        assertNull(engine.getDirectRemoteWindow(hit));
        ws.taskConfirmedDisplayId = ws.displayId;
        ws.contentWidth++;
        assertNull(engine.getDirectRemoteWindow(hit));
        ws.contentWidth--;
        ws.stageParked = true;
        assertNull(engine.getDirectRemoteWindow(hit));
        ws.stageParked = false;
        ws.presentation = BridgeProtocol.PRES_FLOATING;
        assertNull(engine.getDirectRemoteWindow(hit));
        int otherId = engine.openOrFocusWindow("com.example.blocker", "", 600, 100, 1200, 600);
        WindowSession other = engine.getWindowSnapshot(otherId);
        other.focused = false;
        ws.focused = true;
        var withBlocker = new io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap(1, 100, 10, 1920, 1080,
                wid, ws.displayId, ws.taskId, ws.vdUniqueId, ws.contentWidth, ws.contentHeight,
                ws.presentation, ws.frame, ws.frame, new IntRect(0, 0, 1920, 1080),
                java.util.Collections.singletonMap(otherId, other.frame));
        assertTrue(ws == engine.getDirectRemoteWindow(withBlocker));
        other.frame = new IntRect(610, 100, 1210, 600);
        assertNull(engine.getDirectRemoteWindow(withBlocker));
    }

    @Test public void migratedHostTaskIsDetachedWithoutRemovingOrForceStoppingIt() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "migrate-host.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 220);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.migrate", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        WindowSession ws = engine.getWindowSnapshot(wid);
        int tid = ws.taskId;
        runtime.topTaskByDisplay.remove(ws.displayId);
        runtime.visibleTaskByDisplay.remove(ws.displayId);
        runtime.runningBgTasks.remove(tid);
        runtime.taskDisplayOverride.put(tid, 0);
        engine.reconcileWithSystemTasks(ws.lastLaunchAtMs + 5000L);
        assertNull(engine.getWindowSnapshot(wid));
        assertFalse(runtime.removedTasks.contains(tid));
        assertTrue(runtime.forceStoppedPackages.isEmpty());
        assertTrue(runtime.aliveTasks.contains(tid));
    }


    @Test public void helperDeathReusesOriginalTaskAndDisplayWithoutResize() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "reattach.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.recover", "", 0, 0, 0, 0);
        int display = engine.attachWindowSurface(wid, new Object(), 800, 600, 240, 60);
        WindowSession ws = engine.getWindowSnapshot(wid);
        int task = ws.taskId;
        runtime.taskDisplayOverride.put(task, display);
        runtime.visibleTaskByDisplay.remove(display);
        int launches = runtime.launchCount, resizes = driver.resizeCount;
        engine.detachAfterHelperDeath();
        engine.reconcileWithSystemTasks(System.currentTimeMillis() + 10_000);
        assertEquals(display, engine.getWindowSnapshot(wid).displayId);
        assertEquals(display, engine.attachWindowSurface(wid, new Object(), 800, 600, 240, 60));
        assertEquals(task, engine.getWindowSnapshot(wid).taskId);
        assertEquals(launches, runtime.launchCount);
        assertEquals(resizes, driver.resizeCount);
        assertEquals(0, driver.releaseDisplayCount);
        assertTrue(runtime.aliveTasks.contains(task));
    }

    @Test public void windowMemoryCoalescesBurstAndSeparatesInstanceKeys() throws Exception {
        File file = new File(tmpDir.getRoot(), "bounds.conf");
        DaemonConfig cfg = new DaemonConfig(file);
        String pkg = "com.example.geometry";
        File bounds = new File(tmpDir.getRoot(), "opaldesk_app_bounds.conf");
        cfg.rememberWindowBounds(pkg, new IntRect(100, 100, 800, 600), 1920, 1200, BridgeProtocol.PRES_FLOATING, true);
        String first = new String(java.nio.file.Files.readAllBytes(bounds.toPath()), StandardCharsets.UTF_8);
        cfg.rememberWindowBounds(pkg, new IntRect(200, 100, 1000, 600), 1920, 1200, BridgeProtocol.PRES_FLOATING, true);
        cfg.rememberWindowBounds(pkg + "#w1", new IntRect(500, 100, 1300, 700), 1920, 1200, BridgeProtocol.PRES_FLOATING, true);
        cfg.rememberWindowBounds(pkg + "#u999", new IntRect(800, 100, 1600, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING, true);
        assertEquals(first, new String(java.nio.file.Files.readAllBytes(bounds.toPath()), StandardCharsets.UTF_8));
        cfg.flushPendingWindowBounds();
        DaemonConfig loaded = new DaemonConfig(file);
        loaded.loadAll();
        assertEquals(200f/1920, loaded.getSavedWindowBounds(pkg).leftRatio, 0.001f);
        assertEquals(500f/1920, loaded.getSavedWindowBounds(pkg + "#w1").leftRatio, 0.001f);
        assertEquals(800f/1920, loaded.getSavedWindowBounds(pkg + "#u999").leftRatio, 0.001f);
        assertFalse(DaemonConfig.isValidWindowBoundsKey(pkg + "#w0"));
        assertFalse(DaemonConfig.isValidWindowBoundsKey(pkg + "#../../"));
    }

    @Test public void pinnedResolutionSurvivesAttachAndWindowResizeAndCanReset() {
        File file = new File(tmpDir.getRoot(), "render.conf");
        DaemonConfig cfg = new DaemonConfig(file);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        String pkg = "com.example.render";
        assertFalse(cfg.setAppRenderResolution(pkg, 4096, 4096));
        assertFalse(cfg.setAppRenderResolution(pkg, 1279, 720));
        assertTrue(cfg.setAppRenderResolution(pkg, 1280, 720));
        DaemonConfig loaded = new DaemonConfig(file);
        loaded.loadAll();
        assertEquals(1280, loaded.getAppRenderResolution(pkg)[0]);
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 800, 600, 240, 60);
        WindowSession ws = engine.getWindowSnapshot(wid);
        assertTrue(ws.renderResolutionPinned);
        assertEquals(1280, ws.contentWidth);
        assertEquals(720, ws.contentHeight);
        engine.updateWindowFrame(wid, 100, 100, 900, 900, BridgeProtocol.PRES_FLOATING);
        engine.resizeWindowDisplay(wid, 640, 480, 240);
        assertEquals(1280, ws.contentWidth);
        assertEquals(720, ws.contentHeight);
        assertTrue(cfg.setAppRenderResolution(pkg, 0, 0));
        engine.reapplyAppDpi(pkg);
        assertFalse(ws.renderResolutionPinned);
        assertNull(cfg.getAppRenderResolution(pkg));
    }

    @Test public void independentWindowSlotsDoNotOverwriteEachOther() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "slots.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        FakeRuntime runtime = new FakeRuntime();
        runtime.independentSupported = true;
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        String pkg = "com.example.slots";
        int a = engine.openOrFocusWindow(pkg, "", 0, 100, 100, 800, 600);
        int c = engine.openOrFocusWindow(pkg, "", 0, 500, 100, 1300, 700, true);
        int u = engine.openOrFocusWindow(pkg, "", 999, 800, 100, 1600, 900);
        assertEquals(0, engine.getWindowSnapshot(a).geometryInstanceSlot);
        assertEquals(1, engine.getWindowSnapshot(c).geometryInstanceSlot);
        assertEquals(0, engine.getWindowSnapshot(u).geometryInstanceSlot);
        engine.closeAllWindows(false);
        cfg.flushPendingWindowBounds();
        assertTrue(cfg.getSavedWindowBounds(pkg).leftRatio < cfg.getSavedWindowBounds(pkg + "#w1").leftRatio);
        assertTrue(cfg.getSavedWindowBounds(pkg + "#w1").leftRatio < cfg.getSavedWindowBounds(pkg + "#u999").leftRatio);
        int reopened = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0, 0);
        int reopened2 = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0, 0, true);
        assertTrue(engine.getWindowSnapshot(reopened).frame.left < engine.getWindowSnapshot(reopened2).frame.left);
    }

    @Test public void restoringExactSlotsIsIdempotentAndPreservesSparseInstance() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "restore-instance.conf"));
        FakeRuntime runtime = new FakeRuntime();
        runtime.independentSupported = true;
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        String pkg = "com.example.restore";
        int second = engine.restoreWindowInstance(pkg, "", 0, 400, 100, 1200, 700, 3, true);
        int first = engine.restoreWindowInstance(pkg, "", 0, 100, 100, 800, 600, 0, false);
        assertTrue(second > 0 && first > 0 && first != second);
        assertEquals(3, engine.getWindowSnapshot(second).geometryInstanceSlot);
        assertEquals(0, engine.getWindowSnapshot(first).geometryInstanceSlot);
        assertEquals(second, engine.restoreWindowInstance(pkg, "", 0, 400, 100, 1200, 700, 3, true));
        assertEquals(first, engine.restoreWindowInstance(pkg, "", 0, 100, 100, 800, 600, 0, true));
        assertEquals(2, engine.getWindowCount());
    }

    @Test public void helperRecoveryProtectsLeasesAtAdmissionAndOnlyFocusesOriginalWindow() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "recover-capacity.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 2, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 2, false), runtime, null);
        int a = engine.openOrFocusWindow("com.example.a", "", 0, 0, 0, 0);
        int da = engine.attachWindowSurface(a, new Object(), 800, 600, 240, 60);
        int b = engine.openOrFocusWindow("com.example.b", "", 0, 0, 0, 0);
        int db = engine.attachWindowSurface(b, new Object(), 800, 600, 240, 60);
        WindowSession wa = engine.getWindowSnapshot(a), wb = engine.getWindowSnapshot(b);
        runtime.taskDisplayOverride.put(wa.taskId, da);
        runtime.taskDisplayOverride.put(wb.taskId, db);
        engine.detachAfterHelperDeath();
        int focuses = runtime.focusDisplayCount;
        assertEquals(da, engine.attachWindowSurface(a, new Object(), 800, 600, 240, 60));
        assertEquals(focuses, runtime.focusDisplayCount);
        assertEquals(db, engine.attachWindowSurface(b, new Object(), 800, 600, 240, 60));
        assertEquals(focuses + 1, runtime.focusDisplayCount);
        engine.detachAfterHelperDeath();
        int c = engine.openOrFocusWindow("com.example.c", "", 0, 0, 0, 0);
        assertEquals(-1, engine.attachWindowSurface(c, new Object(), 800, 600, 240, 60));
        assertEquals(da, wa.displayId);
        assertEquals(db, wb.displayId);
        assertEquals(0, driver.releaseDisplayCount);
    }

    @Test public void recoveryGenerationRejectsTaskObservationFromOldSurface() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "recover-generation.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int id = engine.openOrFocusWindow("com.example.race", "", 0, 0, 0, 0);
        int d = engine.attachWindowSurface(id, new Object(), 800, 600, 240, 60);
        WindowSession ws = engine.getWindowSnapshot(id);
        int task = ws.taskId;
        runtime.taskDisplayOverride.put(task, d);
        runtime.visibleTaskByDisplay.remove(d);
        long now = System.currentTimeMillis();
        ws.lastLaunchAtMs = now - 10000;
        ws.lastActiveAtMs = now - 10000;
        ws.emptyDisplayTicks = 4;
        ws.emptySinceMs = now - 10000;
        runtime.onRunningTaskQuery = () -> {
            runtime.onRunningTaskQuery = null;
            engine.detachAfterHelperDeath();
            engine.attachWindowSurface(id, new Object(), 800, 600, 240, 60);
        };
        engine.reconcileWithSystemTasks(now);
        assertEquals(BridgeProtocol.STATE_LIVE, ws.state);
        assertEquals(task, ws.taskId);
        assertTrue(runtime.aliveTasks.contains(task));
    }

    @Test public void failedResolutionWriteDoesNotPublishNewValue() throws Exception {
        File file = new File(tmpDir.getRoot(), "render-failure.conf");
        DaemonConfig cfg = new DaemonConfig(file);
        String pkg = "com.example.render";
        assertTrue(cfg.setAppRenderResolution(pkg, 1280, 720));
        File stored = new File(tmpDir.getRoot(), "opaldesk_app_render_resolutions.conf");
        assertTrue(stored.delete());
        assertTrue(stored.mkdir());
        assertTrue(new File(stored, "prevent-replace").createNewFile());
        assertFalse(cfg.setAppRenderResolution(pkg, 1600, 900));
        assertEquals(1280, cfg.getAppRenderResolution(pkg)[0]);
        assertFalse(cfg.setAppRenderResolution(pkg, 0, 0));
        assertEquals(720, cfg.getAppRenderResolution(pkg)[1]);
    }

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private static class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
        final AtomicInteger nextDisplayId = new AtomicInteger(200);
        final List<String> events = new ArrayList<>();
        int resizeCount = 0;
        int detachSurfaceCount = 0;
        int releaseDisplayCount = 0;
        boolean failDetach;

        @Override
        public boolean detachVirtualDisplaySurface(Object handle) {
            if (failDetach) return false;
            setVirtualDisplaySurface(handle, null);
            return true;
        }

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, float fps, Object surface, boolean allowSecure) {
            int id = nextDisplayId.getAndIncrement();
            events.add("createVd:" + id);
            return new CreatedDisplay("vd-" + id, id, "uid-" + id);
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
            resizeCount++;
        }

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {
            if (surface == null) {
                detachSurfaceCount++;
                events.add("detachSurface:" + handle);
            } else {
                events.add("attachSurface:" + handle);
            }
        }

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {
            releaseDisplayCount++;
            events.add("releaseVd:" + displayId);
        }

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return ("jpeg-" + taskId).getBytes(StandardCharsets.UTF_8);
        }
    }

    @Test
    public void testBackDuringVideoOrientationRestoreDoesNotMinimizeOrDetachSurface() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "back-video-rotation.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1200, 2608, 320);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", 0, 0, 0, 0);
        int display = engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(wid);
        int task = ws.taskId;
        assertTrue(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 0, true));
        assertTrue(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 1, true));
        assertTrue(ws.contentHeight > ws.contentWidth);
        int releases = runtime.releasedSurfaceCount;
        int launches = runtime.launchCount;
        runtime.visibleTaskByDisplay.remove(display);
        assertTrue(engine.reconcileWindowAfterBack(wid));
        assertEquals(BridgeProtocol.STATE_LIVE, ws.state);
        // Some OEMs temporarily report neither a visible nor a running activity.
        runtime.runningBgTasks.remove(task);
        assertTrue(engine.reconcileWindowAfterBack(wid));
        assertTrue(ws == engine.getWindowSnapshot(wid));
        assertEquals(BridgeProtocol.STATE_LIVE, ws.state);
        assertEquals(display, ws.displayId);
        assertEquals(releases, runtime.releasedSurfaceCount);
        assertEquals(launches, runtime.launchCount);
        assertEquals(0, ws.emptyDisplayTicks);
        runtime.runningBgTasks.add(task);
        runtime.visibleTaskByDisplay.put(display, task);
        assertFalse(engine.reconcileWindowAfterBack(wid));
        engine.reconcileWithSystemTasks(ws.lastResizeAtMs + CompositorEngine.RESIZE_RECONCILE_GRACE_MS + 100L);
        assertEquals(BridgeProtocol.STATE_LIVE, ws.state);
        // A genuine root Back after the transition still minimizes.
        ws.lastResizeAtMs = System.currentTimeMillis() - CompositorEngine.RESIZE_RECONCILE_GRACE_MS - 100L;
        runtime.visibleTaskByDisplay.remove(display);
        assertFalse(engine.reconcileWindowAfterBack(wid));
        assertEquals(BridgeProtocol.STATE_MINIMIZED, ws.state);
    }

    @Test
    public void testBackTaskQueryCannotCommitObservationAcrossResize() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "back-query-race.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", 0, 0, 0, 0);
        int display = engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        WindowSession ws = engine.getWindowSnapshot(wid);
        ws.lastResizeAtMs = 0L;
        runtime.visibleTaskByDisplay.remove(display);
        runtime.onRunningTaskQuery = () -> ws.markResized(System.currentTimeMillis());
        assertTrue(engine.reconcileWindowAfterBack(wid));
        assertEquals(BridgeProtocol.STATE_LIVE, ws.state);
        assertEquals(0, runtime.releasedSurfaceCount);
    }

    @Test
    public void testVideoLandscapeRequestOnPortraitCanvasWithFullscreenAndMaximized() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "portrait-video.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1200, 2608, 320);
        CompositorEngine engine = new CompositorEngine(cfg,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.video", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(wid);
        assertTrue(engine.updateWindowFrame(wid, 100, 200, 900, 1700, BridgeProtocol.PRES_FLOATING));
        assertFalse(ws.manualOrientationOverride);
        IntRect original = ws.frame;
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, "com.example.video/.Player", 0, true));
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, ws.presentation);
        assertTrue(ws.contentWidth > ws.contentHeight);
        assertTrue(ws.frame.left >= 0 && ws.frame.right <= 1200 && ws.frame.bottom <= 2608);
        assertEquals(original.width(), ws.restoreFrame.width());
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2608, 1200, 320);
        engine.refitAppOrientationWindows();
        assertEquals(2608, ws.frame.width());
        assertEquals(1200, ws.frame.height());
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, "com.example.video/.Player", -1, true));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1200, 2608, 320);
        engine.refitAppOrientationWindows();
        assertTrue(ws.contentHeight > ws.contentWidth);
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null));
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, "com.example.video/.Player", 6, true));
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, ws.presentation);
        assertTrue(ws.contentWidth > ws.contentHeight);
        cfg.updateDisplayPrefs(-1, -1, -1, -1, 0);
        engine.restoreAutomaticOrientationWindows();
        assertTrue(ws.contentHeight > ws.contentWidth);
        assertEquals(Integer.MIN_VALUE, ws.orientationRequest);
    }

    private static final class FakeRuntime implements CompositorEngine.AppRuntimeBridge {
        final AtomicInteger nextTaskId = new AtomicInteger(900);
        final Set<Integer> aliveTasks = new HashSet<>();
        final Set<Integer> runningBgTasks = new HashSet<>();
        final Map<Integer, Integer> taskDisplayOverride = new HashMap<>();

        @Override public int inspectTaskDisplayId(int taskId) {
            return taskDisplayOverride.getOrDefault(taskId, -1);
        }
        final Map<Integer, Integer> topTaskByDisplay = new HashMap<>();
        final Map<Integer, List<Integer>> allTasksByDisplay = new HashMap<>();
        final Map<Integer, Integer> visibleTaskByDisplay = new HashMap<>();
        final Set<Integer> removedTasks = new HashSet<>();
        final List<String> forceStoppedPackages = new ArrayList<>();
        final List<String> events;
        int launchCount = 0;
        Integer forcedLaunchResult = null;
        boolean independentSupported = false;
        int independentLaunchCount = 0;
        int focusDisplayCount = 0;
        int allSurfacesDetachedCount = 0;
        int releasedSurfaceCount = 0;
        Runnable onRunningTaskQuery;

        FakeRuntime() {
            this(new ArrayList<>());
        }

        FakeRuntime(List<String> sharedEvents) {
            this.events = sharedEvents;
        }

        @Override
        public String resolveAppLabel(String pkg) {
            return "Label:" + pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            launchCount++;
            if (forcedLaunchResult != null) return forcedLaunchResult;
            int tid = (existingTaskId > 0) ? existingTaskId : nextTaskId.getAndIncrement();
            aliveTasks.add(tid);
            runningBgTasks.add(tid);
            topTaskByDisplay.put(displayId, tid);
            visibleTaskByDisplay.put(displayId, tid);
            events.add("launch:" + tid + "@d" + displayId);
            return tid;
        }

        @Override
        public boolean supportsIndependentLaunch(String pkg, String cls, int userId) { return independentSupported; }

        @Override
        public boolean taskIdentityMatches(int taskId, String pkg, int userId) { return aliveTasks.contains(taskId); }

        @Override
        public int findOwnedVisibleTask(int displayId, String pkg, int userId, int ownedTaskId) {
            int found = topTaskByDisplay.getOrDefault(displayId, -1);
            return found > 0 && (ownedTaskId <= 0 || ownedTaskId == found) ? found : -1;
        }


        @Override
        public int launchIndependentFullscreenApp(String pkg, String cls, int userId, int displayId, int ownedTaskId) {
            independentLaunchCount++;
            return launchOrMoveFullscreenApp(pkg, cls, displayId, ownedTaskId);
        }

        @Override
        public int launchExplicitActivityOnDisplay(String pkg, String cls, int displayId) {
            launchCount++;
            int tid = topTaskByDisplay.getOrDefault(displayId, nextTaskId.getAndIncrement());
            aliveTasks.add(tid);
            runningBgTasks.add(tid);
            topTaskByDisplay.put(displayId, tid);
            visibleTaskByDisplay.put(displayId, tid);
            events.add("explicit:" + cls + "@d" + displayId);
            return tid;
        }

        @Override
        public int findTopTaskIdOnDisplay(int displayId, String expectedPkg) {
            return topTaskByDisplay.getOrDefault(displayId, -1);
        }

        @Override
        public List<Integer> findAllTaskIdsOnDisplay(int displayId) {
            List<Integer> extra = allTasksByDisplay.get(displayId);
            if (extra != null) return new ArrayList<>(extra);
            Integer top = topTaskByDisplay.get(displayId);
            if (top != null && top > 0) return java.util.Collections.singletonList(top);
            return java.util.Collections.emptyList();
        }

        @Override
        public int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg) {
            Integer top = topTaskByDisplay.get(displayId);
            if (top == null || top <= 0) return -1;
            return visibleTaskByDisplay.getOrDefault(displayId, -1);
        }

        @Override
        public boolean isTaskRunningWithActivities(int taskId, int displayId) {
            if (onRunningTaskQuery != null) onRunningTaskQuery.run();
            if (aliveTasks.contains(taskId) && runningBgTasks.contains(taskId)) {
                return true;
            }
            Integer dispTid = topTaskByDisplay.get(displayId);
            return dispTid != null && aliveTasks.contains(dispTid) && runningBgTasks.contains(dispTid);
        }

        @Override
        public Set<Integer> collectAliveTaskIds() {
            return new HashSet<>(aliveTasks);
        }

        @Override
        public void removeTask(int taskId) {
            aliveTasks.remove(taskId);
            removedTasks.add(taskId);
            events.add("removeTask:" + taskId);
        }

        @Override
        public void forceStopPackage(String pkg) {
            forceStoppedPackages.add(pkg);
            events.add("forceStop:" + pkg);
        }

        @Override
        public void focusDisplay(int displayId) {
            focusDisplayCount++;
            events.add("focusDisplay:" + displayId);
        }

        @Override
        public void onAllClientSurfacesDetached() {
            allSurfacesDetachedCount++;
            events.add("allSurfacesDetached");
        }

        @Override
        public void onDisplayReleased(int displayId) {
            topTaskByDisplay.remove(displayId);
            events.add("onDisplayReleased:" + displayId);
        }

        @Override
        public void releaseSurfaceHandle(Object surface) { releasedSurfaceCount++; }
    }

    @Test
    public void testFailedSurfaceDetachRetainsHandleUntilSuccessfulRetry() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "detach.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("org.mozilla.firefox", "", 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        int released = runtime.releasedSurfaceCount;
        driver.failDetach = true;
        assertFalse(engine.detachWindowSurface(wid, false));
        try {
            engine.detachAllClientSurfaces();
            throw new AssertionError("Unconfirmed detach must fail cleanup");
        } catch (IllegalStateException expected) {
            assertEquals(released, runtime.releasedSurfaceCount);
        }
        driver.failDetach = false;
        engine.detachAllClientSurfaces();
        assertEquals(released + 1, runtime.releasedSurfaceCount);
        assertNotNull(engine.getWindowSnapshot(wid));
    }

    @Test
    public void testWidgetActionAllocatesDisplayWithoutLaunchingHomeOrForceStopping() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.prepareWidgetActionWindow("org.mozilla.firefox", 0);
        assertTrue(wid > 0);
        assertEquals(wid, engine.prepareWidgetActionWindow("org.mozilla.firefox", 0));
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        WindowSession pending = engine.getWindowSnapshot(wid);
        assertTrue(pending.widgetActionOnly);
        assertEquals(-1, pending.taskId);
        assertEquals(0, runtime.launchCount);
        assertTrue(runtime.forceStoppedPackages.isEmpty());
        engine.reconcileWithSystemTasks(pending.widgetActionUntilMs - 1L);
        assertNotNull(engine.getWindowSnapshot(wid));
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertTrue(runtime.forceStoppedPackages.isEmpty());
    }

    @Test
    public void testUnattachedWidgetWindowExpiresWithoutAffectingOtherApps() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int normal = engine.openOrFocusWindow("com.example.normal", "", 0, 0, 0, 0);
        int wid = engine.prepareWidgetActionWindow("org.mozilla.firefox", 0);
        engine.reconcileWithSystemTasks(engine.getWindowSnapshot(wid).widgetActionUntilMs + 1L);
        assertNull(engine.getWindowSnapshot(wid));
        assertNotNull(engine.getWindowSnapshot(normal));
        assertEquals(0, runtime.launchCount);
        assertTrue(runtime.forceStoppedPackages.isEmpty());
    }

    @Test
    public void testFreshRejectedLaunchClosesOnlyItsWindowWithoutForceStop() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, () -> {});
        int wid = engine.openOrFocusWindow("org.mozilla.firefox", "", 0, 0, 0, 0);
        runtime.forcedLaunchResult = CompositorEngine.LAUNCH_REJECTED;
        assertEquals(-1, engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f));
        assertNull(engine.getWindowSnapshot(wid));
        assertEquals(1, driver.releaseDisplayCount);
        assertTrue(runtime.forceStoppedPackages.isEmpty());
        assertTrue(runtime.removedTasks.isEmpty());
        runtime.forcedLaunchResult = -1;
        int pending = engine.openOrFocusWindow("org.mozilla.firefox", "", 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(pending, new Object(), 0, 0, 0, 60f) > 0);
        assertNotNull(engine.getWindowSnapshot(pending));
    }

    @Test
    public void testAsyncSurfaceAttachUsesLatestCommittedGeometry() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), new FakeRuntime(), () -> {});
        int wid = engine.openOrFocusWindow("org.mozilla.firefox", "", 0, 0, 0, 0);
        assertTrue(engine.resizeWindowDisplay(wid, 800, 600, 260));
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        WindowSession current = engine.getWindowSnapshot(wid);
        assertEquals(800, current.contentWidth);
        assertEquals(600, current.contentHeight);
        assertEquals(260, current.contentDpi);
    }

    @Test
    public void testTransientStageLayoutRestoresNormalGeometryAndDoesNotStealFocus() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "stage.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int w1 = engine.openOrFocusWindow("com.example.notes", "", 0, 0, 0, 0);
        engine.updateWindowFrame(w1, 200, 160, 1000, 760, BridgeProtocol.PRES_FLOATING);
        IntRect original = engine.getWindowSnapshot(w1).frame;
        int w2 = engine.openOrFocusWindow("com.example.browser", "", 0, 0, 0, 0);
        assertTrue(engine.getWindowSnapshot(w2).focused);
        assertTrue(engine.updateWindowFrame(w1, 300, 100, 1900, 1100, BridgeProtocol.PRES_STAGE_AREA));
        assertEquals(new IntRect(300, 100, 1900, 1100), engine.getWindowSnapshot(w1).frame);
        assertTrue(engine.getWindowSnapshot(w2).focused);
        assertTrue(engine.updateWindowFrame(w1, 500, 200, 1300, 800, BridgeProtocol.PRES_STAGE_AREA));
        assertTrue(engine.updateWindowFrame(w1, 0, 0, 0, 0, BridgeProtocol.PRES_STAGE_RESTORE));
        assertEquals(original, engine.getWindowSnapshot(w1).frame);
        assertTrue(engine.getWindowSnapshot(w2).focused);
        assertTrue(engine.updateWindowFrame(w1, 0, 0, 0, 0, BridgeProtocol.PRES_STAGE_RESTORE));
        assertEquals(original, engine.getWindowSnapshot(w1).frame);
    }

    @Test
    public void testStageRestorePreservesMaximizedPresentationAndFloatingRestoreFrame() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "stage2.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int w = engine.openOrFocusWindow("com.example.notes", "", 0, 0, 0, 0);
        engine.updateWindowFrame(w, 200, 160, 1000, 760, BridgeProtocol.PRES_FLOATING);
        IntRect floating = engine.getWindowSnapshot(w).frame;
        engine.performWindowAction(w, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        IntRect maximized = engine.getWindowSnapshot(w).frame;
        assertTrue(engine.updateWindowFrame(w, 300, 100, 1900, 1100, BridgeProtocol.PRES_STAGE_AREA));
        assertEquals(BridgeProtocol.PRES_FLOATING, engine.getWindowSnapshot(w).presentation);
        assertTrue(engine.updateWindowFrame(w, 0, 0, 0, 0, BridgeProtocol.PRES_STAGE_RESTORE));
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, engine.getWindowSnapshot(w).presentation);
        assertEquals(maximized, engine.getWindowSnapshot(w).frame);
        engine.performWindowAction(w, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        assertEquals(floating, engine.getWindowSnapshot(w).frame);
    }

    @Test
    public void testMoveWithoutSizeChangePerformsZeroVirtualDisplayResizes() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime();
        AtomicInteger dirtyEvents = new AtomicInteger();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, dirtyEvents::incrementAndGet);

        int w1 = engine.openOrFocusWindow("org.mozilla.firefox", "", 0, 0, 0, 0);
        assertTrue(w1 > 0);
        int dispId = engine.attachWindowSurface(w1, new Object(), 1000, 700, 200, 120f);
        assertTrue(dispId >= 200);
        assertEquals(0, driver.resizeCount);

        WindowSession before = engine.getWindowSnapshot(w1);
        int width = before.frame.width();
        int height = before.frame.height();

        // Pure translation move (same width & height): MUST NOT resize the underlying VirtualDisplay!
        assertTrue(engine.updateWindowFrame(w1, 240, 160, 240 + width, 160 + height, BridgeProtocol.PRES_FLOATING));
        assertEquals("Pure window translation must trigger 0 VirtualDisplay resizes", 0, driver.resizeCount);

        // Snap left & toggle maximize: MUST resize VirtualDisplay and preserve restoreFrame
        IntRect savedFloating = engine.getWindowSnapshot(w1).frame;
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null));
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, engine.getWindowSnapshot(w1).presentation);
        assertEquals(1, driver.resizeCount);

        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null));
        assertEquals(BridgeProtocol.PRES_FLOATING, engine.getWindowSnapshot(w1).presentation);
        assertEquals(savedFloating, engine.getWindowSnapshot(w1).frame);

        // Toggle true app fullscreen: fills full canvas edge-to-edge (0, 0, 1920, 1200) with zero header subtraction
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        WindowSession fsWin = engine.getWindowSnapshot(w1);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fsWin.presentation);
        assertEquals(new IntRect(0, 0, 1920, 1200), fsWin.frame);
        assertEquals(1920, fsWin.contentWidth);
        assertEquals(1200, fsWin.contentHeight);

        // Toggle fullscreen off -> cleanly restores floating frame
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        assertEquals(BridgeProtocol.PRES_FLOATING, engine.getWindowSnapshot(w1).presentation);
        assertEquals(savedFloating, engine.getWindowSnapshot(w1).frame);
    }

    @Test
    public void testProfilePersistenceLruHibernationWakeAndDeadTaskCleanup() throws Exception {
        File confF = new File(tmpDir.getRoot(), "main.conf");
        File profF = new File(tmpDir.getRoot(), "profiles.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 2, false);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        // Reject blocked system packages
        assertEquals(-1, engine.openOrFocusWindow("com.android.systemui", "", 0, 0, 0, 0));
        assertEquals(-1, engine.openOrFocusWindow(BridgeBuildConfig.HELPER_PACKAGE, "", 0, 0, 0, 0));

        int w1 = engine.openOrFocusWindow("com.tiktok.lite", "", 0, 0, 0, 0);
        int w2 = engine.openOrFocusWindow("com.Slack", "", 0, 0, 0, 0);
        int w3 = engine.openOrFocusWindow("org.telegram.messenger", "", 0, 0, 0, 0);

        assertFalse("Obsolete window profile file must not be created", profF.exists());
        assertTrue(engine.attachWindowSurface(w1, "surf1", 540, 1080, 320, 60f) > 0);
        Thread.sleep(5L);
        assertTrue(engine.attachWindowSurface(w2, "surf2", 1200, 800, 200, 60f) > 0);
        Thread.sleep(5L);

        // Attaching 3rd window on maxVd=2 pool hibernates w1 with a cached JPEG snapshot
        assertTrue(engine.attachWindowSurface(w3, "surf3", 1024, 768, 220, 60f) > 0);
        WindowSession s1 = engine.getWindowSnapshot(w1);
        assertEquals(BridgeProtocol.STATE_HIBERNATED, s1.state);
        assertNotNull(engine.getHibernatedSnapshotBytes(w1));

        String json = engine.toSceneJson();
        assertTrue(json.contains("\"pkg\":\"com.tiktok.lite\""));
        assertTrue(json.contains("\"state\":\"HIBERNATED\""));
        assertTrue(json.contains("\"activeVdCount\":2"));

        // Waking hibernated w1 must transition state back to LIVE so client mounts TextureView
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_WAKE, null));
        assertEquals(BridgeProtocol.STATE_LIVE, engine.getWindowSnapshot(w1).state);

        // Minimizing and restoring w2 via openOrFocusWindow must also transition back to LIVE
        assertTrue(engine.performWindowAction(w2, BridgeProtocol.WIN_ACTION_MINIMIZE, null));
        assertEquals(BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(w2).state);
        assertEquals(w2, engine.openOrFocusWindow("com.Slack", "", 0, 0, 0, 0));
        assertEquals(BridgeProtocol.STATE_LIVE, engine.getWindowSnapshot(w2).state);

        // Simulate w3's underlying Android task exiting on its own -> reconcile cleans up window w3
        WindowSession s3 = engine.getWindowSnapshot(w3);
        s3.lastActiveAtMs = System.currentTimeMillis() - 5000L;
        runtime.aliveTasks.remove(s3.taskId);
        runtime.topTaskByDisplay.remove(s3.displayId);
        engine.reconcileWithSystemTasks();
        assertNull("Exited task window should be auto-removed during reconciliation", engine.getWindowSnapshot(w3));
    }

    @Test
    public void stageParkingKeepsOriginalTaskSurfaceAndDisplayAcrossSwitches() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "stage-park.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2560, 1600, 360);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);
        int wid = engine.openOrFocusWindow("com.example.stage", "", 0, 0, 0, 0);
        int display = engine.attachWindowSurface(wid, new Object(), 800, 600, 240, 60f);
        int task = engine.getWindowSnapshot(wid).taskId;
        int detachBefore = driver.detachSurfaceCount;
        for (int i = 0; i < 4; i++) {
            assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_STAGE_PARK, null));
            WindowSession parked = engine.getWindowSnapshot(wid);
            assertTrue(parked.stageParked);
            assertTrue(parked.isMinimized());
            assertTrue(parked.isLive());
            assertEquals(display, parked.displayId);
            assertEquals(task, parked.taskId);
            assertEquals(0L, parked.minimizedAtMs);
            assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_FOCUS, null));
            assertFalse(engine.getWindowSnapshot(wid).stageParked);
        }
        assertEquals(1, runtime.launchCount);
        assertEquals(detachBefore, driver.detachSurfaceCount);
        assertEquals(0, driver.releaseDisplayCount);
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_STAGE_PARK, null));
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_MINIMIZE, null));
        assertFalse(engine.getWindowSnapshot(wid).stageParked);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(wid).state);
        assertTrue(driver.detachSurfaceCount > detachBefore);
    }

    @Test
    public void testFullscreenMinimizeKeepsVirtualDisplayAliveAndCloseRemovesTaskBeforeDisplay() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c2.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2560, 1600, 360);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("tv.danmaku.bili", "", 0, 0, 0, 0);
        int dispId = engine.attachWindowSurface(w1, new Object(), 788, 1078, 306, 60f);
        assertEquals(1, runtime.launchCount);
        WindowSession floating = engine.getWindowSnapshot(w1);
        IntRect savedFrame = floating.frame;
        int tid = floating.taskId;

        // Enter fullscreen, then click "Return to Desktop" (minimizeAllWindows)
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, engine.getWindowSnapshot(w1).presentation);

        engine.minimizeAllWindows();
        WindowSession minWin = engine.getWindowSnapshot(w1);
        assertNotNull("Minimizing from fullscreen must NOT close the window", minWin);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, minWin.state);
        assertEquals(BridgeProtocol.PRES_FLOATING, minWin.presentation);
        assertEquals(savedFrame, minWin.frame);
        assertEquals("VirtualDisplay MUST stay leased on minimize so Android never bounces app to Phone Display 0",
                dispId, minWin.displayId);
        assertEquals(0, driver.releaseDisplayCount);
        assertTrue(driver.detachSurfaceCount >= 1);
        assertTrue(runtime.removedTasks.isEmpty());

        // Restore from Dock: reuses exact VirtualDisplay lease with 0 relaunch
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_FOCUS, null));
        assertEquals(BridgeProtocol.STATE_LIVE, engine.getWindowSnapshot(w1).state);
        int resumedDispId = engine.attachWindowSurface(w1, new Object(), minWin.contentWidth, minWin.contentHeight, minWin.contentDpi, 60f);
        assertEquals(dispId, resumedDispId);
        assertEquals("Resuming minimized window must reuse task without relaunch", 1, runtime.launchCount);
        assertEquals(1, runtime.focusDisplayCount);

        // Close window: task MUST be removed BEFORE VirtualDisplay is released
        driver.events.clear();
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertNull(engine.getWindowSnapshot(w1));
        int rmIdx = driver.events.indexOf("removeTask:" + tid);
        int relIdx = driver.events.indexOf("releaseVd:" + dispId);
        assertTrue("removeTask must be called on close", rmIdx >= 0);
        assertTrue("releaseVd must be called on close", relIdx >= 0);
        assertTrue("removeTask MUST execute before releaseVd to prevent Display 0 bounce", rmIdx < relIdx);
    }

    @Test
    public void testBackAtRootPreventsBlankWindowOnMoveToBackAndFinish() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c3.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2560, 1600, 360);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        // 1. Sub-page Back: task remains visible -> window stays LIVE
        int w1 = engine.openOrFocusWindow("com.tencent.mm", "", 0, 0, 0, 0);
        int d1 = engine.attachWindowSurface(w1, new Object(), 720, 1280, 280, 60f);
        engine.reconcileWindowAfterBack(w1);
        assertEquals(BridgeProtocol.STATE_LIVE, engine.getWindowSnapshot(w1).state);

        // 2. Root Back with moveTaskToBack(true): display loses visible task while task still runs in bg -> minimize cleanly
        runtime.visibleTaskByDisplay.remove(d1);
        engine.reconcileWindowAfterBack(w1);
        WindowSession minWs = engine.getWindowSnapshot(w1);
        assertNotNull("Backgrounded task should minimize to Dock instead of showing blank white screen", minWs);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, minWs.state);

        // Reopening from Dock must bring the hidden task back via launchOrMoveFullscreenApp (not skip relaunch!)
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_FOCUS, null));
        int launchesBeforeWake = runtime.launchCount;
        engine.attachWindowSurface(w1, new Object(), 720, 1280, 280, 60f);
        assertEquals("Waking a moveTaskToBack window must re-surface it", launchesBeforeWake + 1, runtime.launchCount);

        // 3. Root Back with finish(): task no longer visible AND no running activities (even if still in recent tasks) -> close cleanly
        int tid1 = engine.getWindowSnapshot(w1).taskId;
        runtime.visibleTaskByDisplay.remove(d1);
        runtime.runningBgTasks.remove(tid1);
        engine.reconcileWindowAfterBack(w1);
        assertNull("Exited app must close window cleanly instead of leaving a blank white window",
                engine.getWindowSnapshot(w1));
    }

    @Test
    public void reloadWindowRefreshesLaunchGracePeriodAndPreservesDisplay() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c4.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2560, 1600, 360);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("com.tencent.mm", "", 0, 0, 0, 0);
        int d1 = engine.attachWindowSurface(w1, new Object(), 1236, 1738, 480, 60f);
        WindowSession before = engine.getWindowSnapshot(w1);
        before.lastLaunchAtMs = 1L;
        before.emptyDisplayTicks = 2;

        int launchesBefore = runtime.launchCount;
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_RELOAD_APP, null));

        WindowSession after = engine.getWindowSnapshot(w1);
        assertNotNull("Reloading an app must never prematurely close the window", after);
        assertEquals("Reload must keep the same VirtualDisplay alive", d1, after.displayId);
        assertEquals(0, after.emptyDisplayTicks);
        assertTrue("Reload must refresh lastLaunchAtMs grace window", after.lastLaunchAtMs > 1L);
        assertEquals(launchesBefore + 1, runtime.launchCount);
    }

    @Test
    public void transientFullscreenActivityHandoffDoesNotPrematurelyMinimizeOrCloseWindow() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "c5.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2560, 1600, 360);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("com.limelight", "", 0, 0, 0, 0);
        int d1 = engine.attachWindowSurface(w1, new Object(), 1920, 1080, 240, 120f);
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));

        WindowSession ws = engine.getWindowSnapshot(w1);
        long t0 = 100_000L;
        ws.lastLaunchAtMs = t0 - 10_000L;
        ws.lastActiveAtMs = t0 - 500L;

        // Simulate Moonlight / UU远程 launching its fullscreen streaming Activity:
        // top visible task momentarily disappears across three rapid 40ms TaskStackObserver callbacks.
        runtime.visibleTaskByDisplay.remove(d1);
        engine.reconcileWithSystemTasks(t0);
        engine.reconcileWithSystemTasks(t0 + 40L);
        engine.reconcileWithSystemTasks(t0 + 180L);

        WindowSession duringTransition = engine.getWindowSnapshot(w1);
        assertNotNull("Rapid TaskStackObserver callbacks must NOT close streaming window", duringTransition);
        assertEquals("Fullscreen streaming window must remain LIVE during sub-900ms Activity handoff",
                BridgeProtocol.STATE_LIVE, duringTransition.state);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, duringTransition.presentation);

        // Streaming Activity becomes visible at +320ms -> emptySinceMs & emptyDisplayTicks reset cleanly!
        int streamTid = 999;
        runtime.aliveTasks.add(streamTid);
        runtime.runningBgTasks.add(streamTid);
        runtime.topTaskByDisplay.put(d1, streamTid);
        runtime.visibleTaskByDisplay.put(d1, streamTid);
        engine.reconcileWithSystemTasks(t0 + 320L);
        assertEquals(0, engine.getWindowSnapshot(w1).emptyDisplayTicks);
        assertEquals(0L, engine.getWindowSnapshot(w1).emptySinceMs);
        assertEquals(streamTid, engine.getWindowSnapshot(w1).taskId);

        // Simulate lobby task finishing right after spawning NEW_TASK fullscreen stream on same display:
        // aliveTasks no longer has streamTid (999), while new task 1005 is running on d1 but briefly invisible!
        runtime.aliveTasks.remove(streamTid);
        runtime.runningBgTasks.remove(streamTid);
        int newStreamTid = 1005;
        runtime.aliveTasks.add(newStreamTid);
        runtime.runningBgTasks.add(newStreamTid);
        runtime.topTaskByDisplay.put(d1, newStreamTid);
        runtime.visibleTaskByDisplay.remove(d1);
        ws.lastActiveAtMs = t0 - 3_000L;
        engine.reconcileWithSystemTasks(t0 + 400L);
        assertNotNull("Finishing lobby task while new stream task runs on same display must NOT close window",
                engine.getWindowSnapshot(w1));
        assertEquals(BridgeProtocol.STATE_LIVE, engine.getWindowSnapshot(w1).state);

        runtime.visibleTaskByDisplay.put(d1, newStreamTid);
        engine.reconcileWithSystemTasks(t0 + 520L);
        assertEquals(newStreamTid, engine.getWindowSnapshot(w1).taskId);

        // Detaching last client surface (e.g. exiting DesktopActivity) triggers Display 0 focus restore callback
        int beforeDetachCb = runtime.allSurfacesDetachedCount;
        assertTrue(engine.detachWindowSurface(w1, false));
        assertEquals(beforeDetachCb + 1, runtime.allSurfacesDetachedCount);

        // Re-attach and verify helper-death detachAllClientSurfaces also triggers Display 0 focus restore
        engine.attachWindowSurface(w1, new Object(), 1920, 1080, 240, 120f);
        ws.lastLaunchAtMs = t0 - 10_000L;
        ws.lastActiveAtMs = t0 - 500L;
        engine.detachAllClientSurfaces();
        assertEquals(beforeDetachCb + 2, runtime.allSurfacesDetachedCount);

        // Later, if the app truly moves itself to background for >= EMPTY_DISPLAY_SETTLE_MS, it minimizes cleanly
        runtime.visibleTaskByDisplay.remove(d1);
        engine.reconcileWithSystemTasks(t0 + 5_000L);
        assertEquals(BridgeProtocol.STATE_LIVE, engine.getWindowSnapshot(w1).state);
        engine.reconcileWithSystemTasks(t0 + 5_000L + CompositorEngine.EMPTY_DISPLAY_SETTLE_MS + 50L);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(w1).state);
    }

    @Test
    public void testCustomGlobalAndPerAppDpiOverridesAndReapply() throws Exception {
        File confF = new File(tmpDir.getRoot(), "dpi_main.conf");
        File profF = new File(tmpDir.getRoot(), "dpi_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        cfg.setGlobalCustomDpi(260);
        cfg.setAppCustomDpi("com.tencent.mm", 340);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("org.mozilla.firefox", "", 0, 0, 0, 0);
        assertEquals(260, engine.getWindowSnapshot(w1).contentDpi);

        int w2 = engine.openOrFocusWindow("com.tencent.mm", "", 0, 0, 0, 0);
        assertEquals(340, engine.getWindowSnapshot(w2).contentDpi);

        engine.attachWindowSurface(w2, new Object(), 0, 0, 0, 60f);
        assertEquals(340, engine.getWindowSnapshot(w2).contentDpi);
        cfg.setAppCustomDpi("com.tencent.mm", 300);
        engine.reapplyAppDpi("com.tencent.mm");
        assertEquals(300, engine.getWindowSnapshot(w2).contentDpi);
        assertTrue(driver.resizeCount >= 1);

        DaemonConfig reloaded = new DaemonConfig(confF);
        reloaded.loadAll();
        assertEquals(260, reloaded.getGlobalCustomDpi());
        assertEquals(300, reloaded.getAppCustomDpi("com.tencent.mm"));
        assertEquals(260, reloaded.resolveEffectiveCustomDpi("org.mozilla.firefox"));
        assertEquals(300, reloaded.resolveEffectiveCustomDpi("com.tencent.mm"));
    }

    @Test
    public void testPerAppLastClosedWindowBoundsPersistenceAndRestore() throws Exception {
        File confF = new File(tmpDir.getRoot(), "bounds_main.conf");
        File profF = new File(tmpDir.getRoot(), "bounds_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2000, 1000, 240);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("com.example.notes", "", 0, 0, 0, 0);
        assertTrue(engine.updateWindowFrame(w1, 200, 120, 1000, 720, BridgeProtocol.PRES_FLOATING));
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertNull(engine.getWindowSnapshot(w1));

        DaemonConfig reloaded = new DaemonConfig(confF);
        reloaded.loadAll();
        CompositorEngine engine2 = new CompositorEngine(reloaded, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int w2 = engine2.openOrFocusWindow("com.example.notes", "", 0, 0, 0, 0);
        IntRect restored = engine2.getWindowSnapshot(w2).frame;
        assertEquals(200, restored.left);
        assertEquals(120, restored.top);
        assertEquals(800, restored.width());
        assertEquals(600, restored.height());
    }

    @Test
    public void testOpenOrFocusWindowSwitchesSettingsSubActivityInPlace() throws Exception {
        File confF = new File(tmpDir.getRoot(), "settings_main.conf");
        File profF = new File(tmpDir.getRoot(), "settings_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);

        List<String> events = new ArrayList<>();
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        String wifiCls = "com.android.settings.Settings$WifiSettingsActivity";
        String btCls = "com.android.settings.Settings$BluetoothSettingsActivity";
        int w1 = engine.openOrFocusWindow("com.android.settings", wifiCls, 0, 0, 0, 0);
        int dispId = engine.attachWindowSurface(w1, new Object(), 900, 700, 240, 60f);
        assertTrue(dispId > 0);
        assertEquals(wifiCls, engine.getWindowSnapshot(w1).activityClass);

        // Switching an already-live Settings window to Bluetooth should dispatch explicit activity launch on same display.
        int w2 = engine.openOrFocusWindow("com.android.settings", btCls, 0, 0, 0, 0);
        assertEquals(w1, w2);
        assertEquals(btCls, engine.getWindowSnapshot(w1).activityClass);
        assertTrue(events.contains("explicit:" + btCls + "@d" + dispId));

        // Minimize, then open Wi-Fi again: re-attaching surface must launch the updated Wi-Fi activity.
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_MINIMIZE, null));
        int w3 = engine.openOrFocusWindow("com.android.settings", wifiCls, 0, 0, 0, 0);
        assertEquals(w1, w3);
        int dispId2 = engine.attachWindowSurface(w1, new Object(), 900, 700, 240, 60f);
        assertEquals(dispId, dispId2);
        assertTrue(events.contains("explicit:" + wifiCls + "@d" + dispId));
    }

    @Test
    public void testCloseRemovesAllTasksOnDisplayBeforeReleaseAndSkipsForceStopForSettings() throws Exception {
        // Guard against AOSP constant mismatch (1 = REMOVE_CONTENT_MODE_MOVE_TO_PRIMARY, 2 = DESTROY)
        assertEquals(2, BridgeProtocol.REMOVE_CONTENT_MODE_DESTROY);

        File confF = new File(tmpDir.getRoot(), "close_all_tasks_main.conf");
        File profF = new File(tmpDir.getRoot(), "close_all_tasks_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        // 1. Settings window with TWO tasks hosted on the same VirtualDisplay (e.g. SubSettings + WifiSettings)
        int wSettings = engine.openOrFocusWindow(
                "com.android.settings",
                "com.android.settings.Settings$WifiSettingsActivity",
                0, 0, 0, 0);
        int dSettings = engine.attachWindowSurface(wSettings, new Object(), 900, 700, 240, 60f);
        int primaryTid = engine.getWindowSnapshot(wSettings).taskId;
        int secondaryTid = 8966;
        runtime.aliveTasks.add(secondaryTid);
        runtime.allTasksByDisplay.put(dSettings, java.util.Arrays.asList(primaryTid, secondaryTid));

        driver.events.clear();
        assertTrue(engine.performWindowAction(wSettings, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertNull(engine.getWindowSnapshot(wSettings));

        int rmPrimary = driver.events.indexOf("removeTask:" + primaryTid);
        int rmSecondary = driver.events.indexOf("removeTask:" + secondaryTid);
        int relSettings = driver.events.indexOf("releaseVd:" + dSettings);
        assertTrue("Primary task must be removed before VirtualDisplay release", rmPrimary >= 0 && rmPrimary < relSettings);
        assertTrue("Secondary task on same VirtualDisplay must ALSO be removed before release",
                rmSecondary >= 0 && rmSecondary < relSettings);
        assertFalse("Closing com.android.settings must NOT call am force-stop",
                runtime.forceStoppedPackages.contains("com.android.settings"));

        // 2. Normal third-party media app MUST still be force-stopped on explicit close
        int wMedia = engine.openOrFocusWindow("tv.danmaku.bili", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wMedia, new Object(), 1200, 800, 240, 60f);
        assertTrue(engine.performWindowAction(wMedia, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertTrue("Closing third-party media app should still force-stop background playback",
                runtime.forceStoppedPackages.contains("tv.danmaku.bili"));
    }

    @Test
    public void testDefaultPortraitWindowCanRotateToLandscapeAndBack() {
        File confF = new File(tmpDir.getRoot(), "orient_main.conf");
        File profF = new File(tmpDir.getRoot(), "orient_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int wid = engine.openOrFocusWindow("com.ss.android.ugc.aweme", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);

        WindowSession before = engine.getWindowSnapshot(wid);
        assertTrue("New desktop window starts portrait", before.contentHeight > before.contentWidth);

        // Manual orientation switching remains available.
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_ORIENTATION, null));
        WindowSession landscape = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FLOATING, landscape.presentation);
        assertTrue("First toggle rotates to landscape", landscape.contentWidth > landscape.contentHeight);

        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_ORIENTATION, null));
        WindowSession portrait = engine.getWindowSnapshot(wid);
        assertTrue("Second toggle restores portrait orientation", portrait.contentHeight > portrait.contentWidth);
    }

    @Test
    public void testAppOrientationRequestsAreTransientAndRespectManualOverride() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "app-orientation.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.video", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(wid);
        IntRect original = ws.frame;
        int task = ws.taskId, display = ws.displayId;
        assertTrue(ws.contentHeight > ws.contentWidth);
        assertFalse(engine.onAppOrientationRequested(task, display + 1, "com.example.video/.Player", 0, true));
        assertFalse(engine.onAppOrientationRequested(task, display, "com.android.permissioncontroller/.Dialog", 0, true));
        assertTrue(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 6, true));
        assertTrue(ws.contentWidth > ws.contentHeight);
        assertNotNull(ws.preAutoOrientationFrame);
        int count = driver.resizeCount;
        assertFalse(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 6, true));
        assertFalse(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 1, false));
        assertEquals(count, driver.resizeCount);
        assertTrue(engine.onAppOrientationRequested(task, display, "com.example.video/.Home", -1, false));
        assertEquals(original.left, ws.frame.left);
        assertEquals(original.top, ws.frame.top);
        assertEquals(original.width(), ws.frame.width());
        assertEquals(original.height(), ws.frame.height());
        assertNull(ws.preAutoOrientationFrame);
        assertTrue(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 0, true));
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_ORIENTATION, null));
        assertTrue(ws.manualOrientationOverride);
        assertFalse(engine.onAppOrientationRequested(task, display, "com.example.video/.Player", 8, true));
        assertTrue(ws.contentHeight > ws.contentWidth);
    }

    @Test
    public void testAutomaticRotationDoesNotOverwriteRememberedBoundsAndCanBeDisabled() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "app-orientation-memory.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        CompositorEngine engine = new CompositorEngine(cfg,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.game", "", 0, 0, 0, 0);
        engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(wid);
        IntRect original = ws.frame;
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, "com.example.game/.Game", 0, false));
        cfg.updateDisplayPrefs(-1, -1, -1, -1, 0);
        engine.restoreAutomaticOrientationWindows();
        assertNull(ws.preAutoOrientationFrame);
        assertTrue(ws.contentHeight > ws.contentWidth);
        assertFalse(engine.onAppOrientationRequested(ws.taskId, ws.displayId, "com.example.game/.Game", 0, true));
        cfg.updateDisplayPrefs(-1, -1, -1, -1, 1);
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, "com.example.game/.Game", 0, true));
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, null));
        int reopened = engine.openOrFocusWindow("com.example.game", "", 0, 0, 0, 0);
        WindowSession remembered = engine.getWindowSnapshot(reopened);
        assertEquals(original.width(), remembered.frame.width());
        assertEquals(original.height(), remembered.frame.height());
        assertTrue(remembered.contentHeight > remembered.contentWidth);
    }

    @Test
    public void testRememberedWindowBoundsSurviveEmptySlotSyncAndDaemonRestart() {
        File conf = new File(tmpDir.getRoot(), "memory.conf");
        DaemonConfig cfg = new DaemonConfig(conf);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        CompositorEngine engine = new CompositorEngine(cfg,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.memory", "", 280, 160, 900, 860);
        WindowSession first = engine.getWindowSnapshot(wid);
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, null));
        cfg.mergeWindowBounds(java.util.Collections.emptyMap());
        cfg.updateDisplayPrefs(-1, -1, -1, WindowSnapGeometry.PRESET_DESKTOP);
        DaemonConfig reloaded = new DaemonConfig(conf);
        reloaded.loadAll();
        assertEquals(WindowSnapGeometry.PRESET_DESKTOP, reloaded.getDefaultWindowPreset());
        CompositorEngine restored = new CompositorEngine(reloaded,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int reopenedId = restored.openOrFocusWindow("com.example.memory", "", 0, 0, 0, 0);
        WindowSession reopened = restored.getWindowSnapshot(reopenedId);
        assertEquals(first.frame.left, reopened.frame.left);
        assertEquals(first.frame.top, reopened.frame.top);
        assertEquals(first.frame.width(), reopened.frame.width());
        assertEquals(first.frame.height(), reopened.frame.height());
        int freshId = restored.openOrFocusWindow("com.example.newapp", "", 0, 0, 0, 0);
        WindowSession fresh = restored.getWindowSnapshot(freshId);
        assertTrue(fresh.contentWidth > fresh.contentHeight);
    }

    @Test
    public void userAdjustedWindowRetainsItsSizeAfterReopenAndAppOrientationRequest() {
        File conf = new File(tmpDir.getRoot(), "user-layout-memory.conf");
        DaemonConfig cfg = new DaemonConfig(conf);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        CompositorEngine engine = new CompositorEngine(cfg,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        String pkg = "com.example.map";
        int wid = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0);
        assertTrue(engine.updateWindowFrame(wid, 100, 120, 1100, 720, BridgeProtocol.PRES_FLOATING));
        IntRect expected = engine.getWindowSnapshot(wid).frame;
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, null));
        DaemonConfig loaded = new DaemonConfig(conf);
        loaded.loadAll();
        assertTrue(loaded.getSavedWindowBounds(pkg).userAdjusted);
        CompositorEngine reopened = new CompositorEngine(loaded,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int next = reopened.openOrFocusWindow(pkg, "", 0, 0, 0, 0);
        reopened.attachWindowSurface(next, new Object(), 0, 0, 0, 60f);
        reopened.reconcileWithSystemTasks();
        WindowSession ws = reopened.getWindowSnapshot(next);
        assertEquals(expected.width(), ws.frame.width());
        assertEquals(expected.height(), ws.frame.height());
        assertFalse(reopened.onAppOrientationRequested(ws.taskId, ws.displayId, pkg + "/.Map", 1, true));
        assertEquals(expected.width(), ws.frame.width());
        assertEquals(expected.height(), ws.frame.height());
    }

    @Test
    public void untouchedWindowStillFollowsAppAfterReopen() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "untouched-memory.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        CompositorEngine engine = new CompositorEngine(cfg,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        String pkg = "com.example.video";
        int id = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0);
        assertTrue(engine.performWindowAction(id, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertFalse(cfg.getSavedWindowBounds(pkg).userAdjusted);
        int reopened = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0);
        engine.attachWindowSurface(reopened, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(reopened);
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, pkg + "/.Video", 0, true));
        assertTrue(ws.contentWidth > ws.contentHeight);
    }

    @Test
    public void explicitTaskLayoutSupersedesTransientAppOrientation() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "restored-layout.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1080, 240);
        CompositorEngine engine = new CompositorEngine(cfg,
                new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        String pkg = "com.example.map";
        int id = engine.openOrFocusWindow(pkg, "", 0, 0, 0, 0);
        engine.attachWindowSurface(id, new Object(), 0, 0, 0, 60f);
        engine.reconcileWithSystemTasks();
        WindowSession ws = engine.getWindowSnapshot(id);
        assertTrue(engine.onAppOrientationRequested(ws.taskId, ws.displayId, pkg + "/.Home", 0, true));
        assertNotNull(ws.preAutoOrientationFrame);
        assertTrue(engine.updateWindowFrame(id, 100, 120, 1100, 720, BridgeProtocol.PRES_FLOATING));
        assertNull(ws.preAutoOrientationFrame);
        IntRect restored = ws.frame;
        assertFalse(engine.onAppOrientationRequested(ws.taskId, ws.displayId, pkg + "/.Map", 1, true));
        assertEquals(restored.width(), ws.frame.width());
        assertEquals(restored.height(), ws.frame.height());
    }

    @Test
    public void testUpdateWindowFrameDoesNotChurnZOrderWhenAlreadyTopFocused() {
        File confF = new File(tmpDir.getRoot(), "zorder_main.conf");
        File profF = new File(tmpDir.getRoot(), "zorder_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1440, 3200, 560);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("com.example.one", "", 0, 0, 0, 0);
        int w2 = engine.openOrFocusWindow("com.example.two", "", 0, 0, 0, 0);
        WindowSession s1Before = engine.getWindowSnapshot(w1);
        WindowSession s2Before = engine.getWindowSnapshot(w2);
        assertTrue("Second opened window must start above first", s2Before.zOrder > s1Before.zOrder);

        // Moving or resizing the already-top focused window keeps its zOrder unchanged
        assertTrue(engine.updateWindowFrame(w2, 100, 200, 1000, 1400, BridgeProtocol.PRES_FLOATING));
        WindowSession s2AfterMove = engine.getWindowSnapshot(w2);
        assertEquals("Top window zOrder must not churn on drag/resize release", s2Before.zOrder, s2AfterMove.zOrder);
        assertTrue(s2AfterMove.focused);

        // Moving or focusing the lower window promotes it strictly above w2
        assertTrue(engine.updateWindowFrame(w1, 120, 240, 1020, 1440, BridgeProtocol.PRES_FLOATING));
        WindowSession s1AfterFocus = engine.getWindowSnapshot(w1);
        assertTrue("Lower window must rise strictly above previous top window", s1AfterFocus.zOrder > s2AfterMove.zOrder);
        assertTrue(s1AfterFocus.focused);
        assertFalse(engine.getWindowSnapshot(w2).focused);
    }

    @Test
    public void testSnapFocusedWindowQuickSplitTwoAndSwitchNextWindow() {
        File confF = new File(tmpDir.getRoot(), "snap_main.conf");
        File profF = new File(tmpDir.getRoot(), "snap_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        // Empty workspace returns false
        assertFalse(engine.snapFocusedWindow(true));
        assertFalse(engine.applyQuickSplitTwo());
        assertFalse(engine.switchNextWindow());

        // Single window: snap right, snap left, and quick split -> snaps left
        int w1 = engine.openOrFocusWindow("com.example.alpha", "", 0, 0, 0, 0);
        engine.attachWindowSurface(w1, new Object(), 1000, 700, 240, 60f);

        DisplayGeometryUtil.IntRect expectedLeft =
                WindowSnapGeometry.computeSnapFrame(BridgeProtocol.PRES_SNAP_LEFT, 1920, 1200, 240);
        DisplayGeometryUtil.IntRect expectedRight =
                WindowSnapGeometry.computeSnapFrame(BridgeProtocol.PRES_SNAP_RIGHT, 1920, 1200, 240);

        assertTrue(engine.snapFocusedWindow(false));
        WindowSession s1Right = engine.getWindowSnapshot(w1);
        assertEquals(BridgeProtocol.PRES_SNAP_RIGHT, s1Right.presentation);
        assertEquals(expectedRight.left, s1Right.frame.left);
        assertEquals(expectedRight.right, s1Right.frame.right);

        assertTrue(engine.snapFocusedWindow(true));
        WindowSession s1Left = engine.getWindowSnapshot(w1);
        assertEquals(BridgeProtocol.PRES_SNAP_LEFT, s1Left.presentation);
        assertEquals(expectedLeft.left, s1Left.frame.left);
        assertEquals(expectedLeft.right, s1Left.frame.right);

        // Single window applyQuickSplitTwo snaps to left half
        assertTrue(engine.snapFocusedWindow(false));
        assertTrue(engine.applyQuickSplitTwo());
        assertEquals(BridgeProtocol.PRES_SNAP_LEFT, engine.getWindowSnapshot(w1).presentation);

        // Two windows applyQuickSplitTwo places focused window left and second window right
        int w2 = engine.openOrFocusWindow("com.example.beta", "", 0, 0, 0, 0);
        engine.attachWindowSurface(w2, new Object(), 1000, 700, 240, 60f);
        assertTrue(engine.applyQuickSplitTwo());
        WindowSession s2Split = engine.getWindowSnapshot(w2);
        WindowSession s1Split = engine.getWindowSnapshot(w1);
        assertEquals(BridgeProtocol.PRES_SNAP_LEFT, s2Split.presentation);
        assertEquals(expectedLeft.left, s2Split.frame.left);
        assertEquals(BridgeProtocol.PRES_SNAP_RIGHT, s1Split.presentation);
        assertEquals(expectedRight.right, s1Split.frame.right);
        assertTrue(s2Split.focused);

        // switchNextWindow cycles focus cleanly between w2 -> w1 -> w2
        assertTrue(engine.switchNextWindow());
        assertTrue(engine.getWindowSnapshot(w1).focused);
        assertFalse(engine.getWindowSnapshot(w2).focused);
        assertTrue(engine.switchNextWindow());
        assertTrue(engine.getWindowSnapshot(w2).focused);
    }

    @Test
    public void responsiveLayoutResizesAndScalesWithoutForceStop() throws Exception {
        File confF = new File(tmpDir.getRoot(), "responsive_main.conf");
        File profF = new File(tmpDir.getRoot(), "responsive_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2560, 1600, 240);
        cfg.updateDisplayPrefs(cfg.getTargetFps(), 100, DisplayGeometryUtil.WINDOW_SUPERSAMPLE_NATIVE_1X);
        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("com.tencent.mm", "",
                100, 100, 700, 1000);
        int d1 = engine.attachWindowSurface(w1, new Object(), 0, 0, 0, 60f);
        WindowSession before = engine.getWindowSnapshot(w1);
        int originalFrameWidth = before.frame.width();
        int originalFrameHeight = before.frame.height();
        int oldTid = before.taskId;
        int launchesBefore = runtime.launchCount;
        assertEquals(240, before.contentDpi);
        assertEquals(w1, engine.openOrFocusWindow("com.tencent.mm", "",
                100, 100, 700, 1000));
        // A removed profile command must not select a different layout or change window geometry.
        assertFalse(engine.performWindowAction(w1, 9, null)); // retired profile action
        WindowSession afterLegacy = engine.getWindowSnapshot(w1);
        assertEquals(originalFrameWidth, afterLegacy.frame.width());
        assertEquals(originalFrameHeight, afterLegacy.frame.height());

        cfg.setAppCustomDpi("com.tencent.mm",
                io.github.lengsukq.opaldesk.input.DisplayTuningBounds.encodeAppScalePercent(125));
        engine.reapplyAppDpi("com.tencent.mm");
        WindowSession scaled = engine.getWindowSnapshot(w1);
        assertEquals(300, scaled.contentDpi);
        assertEquals(originalFrameWidth, scaled.frame.width());
        assertEquals(originalFrameHeight, scaled.frame.height());
        assertEquals(d1, scaled.displayId);
        assertEquals(oldTid, scaled.taskId);
        assertEquals(launchesBefore, runtime.launchCount);
        assertFalse(runtime.removedTasks.contains(oldTid));
        assertFalse(runtime.forceStoppedPackages.contains("com.tencent.mm"));

        int scaledContentWidth = scaled.contentWidth;
        assertTrue(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null));
        WindowSession maximized = engine.getWindowSnapshot(w1);
        assertEquals(300, maximized.contentDpi);
        assertTrue(maximized.contentWidth > scaledContentWidth);
        assertEquals(d1, maximized.displayId);
        DaemonConfig reloaded = new DaemonConfig(confF);
        reloaded.loadAll();
        assertEquals(125, reloaded.resolveEffectiveWindowScalePct("com.tencent.mm"));
        assertEquals(0, reloaded.resolveEffectiveCustomDpi("com.tencent.mm"));

        int settings = engine.openOrFocusWindow("com.android.settings", "", 0, 0, 0, 0);
        engine.attachWindowSurface(settings, new Object(), 0, 0, 0, 60f);
        cfg.setAppCustomDpi("com.android.settings",
                io.github.lengsukq.opaldesk.input.DisplayTuningBounds.encodeAppScalePercent(90));
        engine.reapplyAppDpi("com.android.settings");
        assertFalse(runtime.forceStoppedPackages.contains("com.android.settings"));
    }

    @Test
    public void repeatedOrientationChangesDuringOffSurfaceResizeTransientNeverAutoMinimize() throws Exception {
        File confF = new File(tmpDir.getRoot(), "profile_switch_grace_main.conf");
        File profF = new File(tmpDir.getRoot(), "profile_switch_grace_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);

        RecordingDriver driver = new RecordingDriver();
        VirtualDisplayPool pool = new VirtualDisplayPool(driver, 4, false);
        FakeRuntime runtime = new FakeRuntime(driver.events);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int wSettings = engine.openOrFocusWindow("com.android.settings", "", 0, 0, 0, 0);
        int dSettings = engine.attachWindowSurface(wSettings, new Object(), 618, 1274, 240, 60f);
        WindowSession ws = engine.getWindowSnapshot(wSettings);
        int tid = ws.taskId;

        // Simulate window already past initial launch grace period
        long now = System.currentTimeMillis();
        ws.lastLaunchAtMs = now - 10_000L;
        ws.lastActiveAtMs = now - 5_000L;

        // Simulate consecutive orientation changes where TaskStackObserver fires reconcile while
        // off-surface resize momentarily drops the visible task (runningBg remains true).
        for (int i = 0; i < 4; i++) {
            assertTrue(engine.performWindowAction(wSettings, BridgeProtocol.WIN_ACTION_TOGGLE_ORIENTATION, null));
            long resizeTs = engine.getWindowSnapshot(wSettings).lastResizeAtMs;
            assertTrue("Orientation change must record lastResizeAtMs", resizeTs > 0L);
            assertEquals(0, engine.getWindowSnapshot(wSettings).emptyDisplayTicks);
            assertEquals(0L, engine.getWindowSnapshot(wSettings).emptySinceMs);

            runtime.visibleTaskByDisplay.remove(dSettings);
            runtime.runningBgTasks.add(tid);
            engine.reconcileWithSystemTasks(resizeTs + 100L);
            engine.reconcileWithSystemTasks(resizeTs + CompositorEngine.EMPTY_DISPLAY_SETTLE_MS + 100L);

            WindowSession after = engine.getWindowSnapshot(wSettings);
            assertNotNull("Repeated orientation change must never close window", after);
            assertEquals("Repeated orientation change must never auto-minimize during resize grace window",
                    BridgeProtocol.STATE_LIVE, after.state);
            assertEquals(0, after.emptyDisplayTicks);
        }

        // Once well past resize grace period, a genuine background move still minimizes after settle
        long afterGrace = engine.getWindowSnapshot(wSettings).lastResizeAtMs + CompositorEngine.RESIZE_RECONCILE_GRACE_MS + 500L;
        engine.reconcileWithSystemTasks(afterGrace);
        engine.reconcileWithSystemTasks(afterGrace + CompositorEngine.EMPTY_DISPLAY_SETTLE_MS + 50L);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(wSettings).state);
    }

    @Test
    public void slowVirtualDisplayResizeDoesNotBlockSceneQueriesOrPoolReads() throws Exception {
        java.util.concurrent.CountDownLatch resizeEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowResizeFinish = new java.util.concurrent.CountDownLatch(1);
        RecordingDriver blockingDriver = new RecordingDriver() {
            @Override
            public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
                super.resizeVirtualDisplay(handle, width, height, dpi);
                resizeEntered.countDown();
                try {
                    allowResizeFinish.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        FakeRuntime runtime = new FakeRuntime();
        File confF = new File(tmpDir.getRoot(), "resize_nonblock_main.conf");
        File profF = new File(tmpDir.getRoot(), "resize_nonblock_prof.conf");
        DaemonConfig cfg = new DaemonConfig(confF);
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        VirtualDisplayPool pool = new VirtualDisplayPool(blockingDriver, 4, false);
        CompositorEngine engine = new CompositorEngine(cfg, pool, runtime, null);

        int w1 = engine.openOrFocusWindow("com.tencent.mm", "", 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(w1, new Object(), 1000, 700, 240, 60f) > 0);

        java.util.concurrent.atomic.AtomicBoolean resizeResult = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread resizer = new Thread(() -> {
            resizeResult.set(engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null));
        }, "TestSlowResizer");
        resizer.start();

        assertTrue("Resize thread must enter driver.resizeVirtualDisplay",
                resizeEntered.await(3, java.util.concurrent.TimeUnit.SECONDS));

        // While driver.resizeVirtualDisplay is blocked mid-flight, another thread MUST be able to
        // read scene JSON, window snapshots, and active display count immediately without blocking!
        java.util.concurrent.CountDownLatch readerDone = new java.util.concurrent.CountDownLatch(1);
        Thread reader = new Thread(() -> {
            String json = engine.toSceneJson();
            WindowSession snap = engine.getWindowSnapshot(w1);
            int activeCount = engine.getActiveDisplayCount();
            if (json != null && !json.isEmpty() && snap != null && activeCount == 1) {
                readerDone.countDown();
            }
        }, "TestSceneReader");
        reader.start();

        try {
            assertTrue("Scene queries & pool reads MUST NOT block while VirtualDisplay resize is in flight",
                    readerDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            allowResizeFinish.countDown();
        }
        resizer.join(3000L);
        assertTrue(resizeResult.get());
    }
    @Test
    public void independentWindowsUseDistinctDisplaysAndClosingOneKeepsTheOther() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "multi.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        FakeRuntime runtime = new FakeRuntime();
        runtime.independentSupported = true;
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        String pkg = "com.example.multi";
        int first = engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0);
        int d1 = engine.attachWindowSurface(first, new Object(), 800,600,240,60);
        int t1 = runtime.topTaskByDisplay.get(d1);
        int second = engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0,true);
        int d2 = engine.attachWindowSurface(second, new Object(), 800,600,240,60);
        int t2 = runtime.topTaskByDisplay.get(d2);
        assertTrue(first != second);
        assertTrue(d1 != d2);
        assertTrue(t1 != t2);
        assertTrue(runtime.independentLaunchCount > 0);
        engine.performWindowAction(second, BridgeProtocol.WIN_ACTION_RELOAD_APP, null);
        assertTrue(runtime.aliveTasks.contains(t1));
        assertTrue(runtime.forceStoppedPackages.isEmpty());
        engine.performWindowAction(second, BridgeProtocol.WIN_ACTION_CLOSE, null);
        assertTrue(runtime.aliveTasks.contains(t1));
        assertFalse(runtime.removedTasks.contains(t1));
        assertTrue(runtime.forceStoppedPackages.isEmpty());
    }

    @Test
    public void incompatibleIndependentLaunchDoesNotReuseOrCloseOriginal() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "deny.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        String pkg = "com.example.single";
        int original = engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0);
        assertEquals(CompositorEngine.LAUNCH_REJECTED, engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0,true));
        assertEquals(original,engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0));
        assertTrue(runtime.removedTasks.isEmpty());
    }

    @Test
    public void independentReloadFailureDoesNotReportSuccessOrStopSibling() throws Exception {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "reload-fail.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        FakeRuntime runtime = new FakeRuntime();
        runtime.independentSupported = true;
        CompositorEngine engine = new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        String pkg = "com.example.multi";
        int first = engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0);
        int d1 = engine.attachWindowSurface(first, new Object(), 800,600,240,60);
        int t1 = runtime.topTaskByDisplay.get(d1);
        int second = engine.openOrFocusWindow(pkg, "", 0, 0,0,0,0,true);
        engine.attachWindowSurface(second, new Object(), 800,600,240,60);
        runtime.forcedLaunchResult = CompositorEngine.LAUNCH_REJECTED;
        assertFalse(engine.performWindowAction(second, BridgeProtocol.WIN_ACTION_RELOAD_APP, null));
        assertTrue(runtime.aliveTasks.contains(t1));
        assertFalse(runtime.removedTasks.contains(t1));
        assertTrue(runtime.forceStoppedPackages.isEmpty());
    }
}
