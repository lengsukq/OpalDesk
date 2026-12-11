package io.github.lengsukq.opaldesk.daemon;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.input.DexImeManager;
import io.github.lengsukq.opaldesk.daemon.input.ExternalMouseRouter;
import io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver;
import io.github.lengsukq.opaldesk.daemon.input.ImmsDumpInspector;
import io.github.lengsukq.opaldesk.daemon.input.MouseRoutingPolicy;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeBinderService;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.ipc.DaemonControlSocket;
import io.github.lengsukq.opaldesk.daemon.ipc.HelperClientBridge;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidDisplayDriver;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.RootEnhancer;
import io.github.lengsukq.opaldesk.daemon.platform.TaskApiAdapter;
import io.github.lengsukq.opaldesk.daemon.platform.TaskStackObserver;
import io.github.lengsukq.opaldesk.daemon.stream.OpalCastCompositorBridge;
import io.github.lengsukq.opaldesk.daemon.util.DaemonLogBuffer;
import io.github.lengsukq.opaldesk.daemon.video.AospVirtualCameraHost;
import io.github.lengsukq.opaldesk.daemon.video.RootCameraBridge;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Entry point and lifecycle coordinator for the OpalDesk v2 Universal Compositor Shell Daemon.
 *
 * <p>100% OEM-agnostic and rootless-first ({@code uid=2000}, {@code u:r:shell:s0}).
 * Preserves exact CLI ({@code --verify-helper}, {@code --stop}, optional {@code --root-enhance}),
 * fail-closed root privilege drop, single-instance {@code @io.github.lengsukq.opaldesk.daemon.ctl}
 * abstract socket, and zero-roundtrip scene state push.
 */
public final class OpalDeskDaemon implements Runnable {
    private static final long RECONCILE_TICK_MS = 2000L;
    private static final int TASK_RECONCILE_EVERY_N_TICKS = 5;
    private static final long NEED_BINDER_DEBOUNCE_MS = 500L;

    private final AndroidServices services;
    private final DaemonConfig config;
    private final Handler mainHandler;
    private final ExecutorService bgExec;
    private final HelperClientBridge helperBridge;
    private final AndroidDisplayDriver displayDriver;
    private final PerDisplayInputRouter inputRouter;
    private final ExternalMouseRouter mouseRouter;
    private final io.github.lengsukq.opaldesk.daemon.input.BetaPeripheralRouter betaPeripheralRouter;
    private final DexImeManager imeManager;
    private final VirtualDisplayPool vdPool;
    private final CompositorEngine compositor;
    private final OpalCastCompositorBridge remoteBridge;
    private final TaskStackObserver taskStackObserver;

    private final AtomicBoolean shutdownDone = new AtomicBoolean(false);
    private final AtomicLong imeProbeGen = new AtomicLong(0L);
    private final AtomicInteger lastHandledImmsShowSeq = new AtomicInteger(-1);
    private volatile boolean explicitControlShutdown = false;
    private volatile long lastNeedBinderRxMs = 0L;

    private OpalDeskDaemon(AndroidServices services, RootEnhancer.EnhancementReport rootReport) {
        this.services = services;
        this.config = new DaemonConfig();
        this.config.loadAll();
        if (rootReport != null) {
            this.config.markRootEnhanced(rootReport.rootEnhanced, rootReport.secureCaptureHint);
        }

        this.mainHandler = new Handler(Looper.getMainLooper());
        this.bgExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OpalDaemonBg");
            t.setDaemon(true);
            return t;
        });

        if (services != null) {
            services.configureCrashRecoveryBackups(
                    config.getAudioBackupFile(),
                    config.getExtDisplayBackupFile(),
                    config.getBlackoutBackupFile());
        }
        TaskApiAdapter taskApi = new TaskApiAdapter(services.iActivityTaskManager);
        this.displayDriver = new AndroidDisplayDriver(services, taskApi, config.getCompatBackupFile());
        this.inputRouter = new PerDisplayInputRouter(services, config);
        this.mouseRouter = new ExternalMouseRouter(services, config, mainHandler);
        this.inputRouter.setHostMouseAnchoredProvider(this.mouseRouter::isHostMouseDisplayAnchored);
        this.helperBridge = new HelperClientBridge(services, config);
        this.imeManager = new DexImeManager(config, new DexImeManager.SystemImeBridge() {
            @Override
            public String getDefaultInputMethodId() {
                return services != null ? services.getDefaultInputMethodId() : "";
            }

            @Override
            public java.util.List<String> listEnabledInputMethodIds() {
                return services != null ? services.listEnabledInputMethodIds() : java.util.Collections.emptyList();
            }

            @Override
            public boolean setDefaultInputMethodId(String imeId) {
                return services != null && services.setDefaultInputMethodId(imeId);
            }

            @Override
            public int getShowImeWithHardKeyboard() {
                return services != null ? services.getShowImeWithHardKeyboard() : -1;
            }

            @Override
            public boolean setShowImeWithHardKeyboard(int value) {
                return services != null && services.setShowImeWithHardKeyboard(value);
            }
        });
        this.displayDriver.setInputRouter(this.inputRouter);
        this.vdPool = new VirtualDisplayPool(
                displayDriver,
                config.getMaxActiveDisplays(),
                config.isSecureCaptureEnabled());
        this.vdPool.setResourceMode(config.getResourceMode());
        this.compositor = new CompositorEngine(
                config,
                vdPool,
                displayDriver,
                this::pushSceneSnapshotAsync);
        this.betaPeripheralRouter = new io.github.lengsukq.opaldesk.daemon.input.BetaPeripheralRouter(
                services,
                new File(config.getExtImePolicyBackupFile().getParentFile(), "beta-peripheral-lock.journal"),
                compositor::getFocusedLiveWindow, mouseRouter::getObservedExternalDisplayId);
        this.betaPeripheralRouter.setNativeRoutingSuspendedSupplier(mouseRouter::isNativeRoutingSuspended);
        this.mouseRouter.setNativeRoutingActiveSupplier(betaPeripheralRouter::isNativeCompatibilityActive);
        this.mouseRouter.setPeripheralRoutingListener(betaPeripheralRouter::requestRefresh);
        this.compositor.setComboKeyboardOuterSupplier(this.mouseRouter::hasComboKeyboardBoundToOuterDisplay);
        this.mouseRouter.setComboKeyboardStateListener(() -> bgExec.execute(
                () -> helperBridge.pushSceneState(compositor.toSceneJson(), compositor.getStateSeq())));
        this.compositor.setBackReconcileScheduler(winId -> {
            mainHandler.postDelayed(() -> bgExec.execute(() -> compositor.reconcileWindowAfterBack(winId)), 240L);
            mainHandler.postDelayed(() -> bgExec.execute(() -> {
                if (compositor.reconcileWindowAfterBack(winId)) {
                    // A video exit can resize its VD and then rotate the local host.
                    // One bounded normal reconciliation after the grace period; never
                    // reuse the old Back observation to minimize a newly focused window.
                    mainHandler.postDelayed(() -> bgExec.execute(compositor::reconcileWithSystemTasks),
                            CompositorEngine.RESIZE_RECONCILE_GRACE_MS + 100L);
                }
            }), 560L);
        });
        this.inputRouter.setDexInteractionListener((dispId, isTouch) -> {
            if (imeManager.reclaimBridgeImeIfYielded()) {
                bgExec.execute(this::syncWindowImePolicy);
            }
        });
        this.inputRouter.setTapUpListener(this::scheduleImeFallbackProbe);
        this.remoteBridge = new OpalCastCompositorBridge(
                services,
                config,
                compositor,
                displayDriver,
                inputRouter,
                mouseRouter);
        this.remoteBridge.setPairingEventConsumer(helperBridge::pushPairingEvent);
        this.remoteBridge.setNotificationActionConsumer(helperBridge::dispatchNotificationAction);
        this.remoteBridge.setMediaActionConsumer(helperBridge::pushMediaAction);
        this.remoteBridge.setCallActionConsumer(helperBridge::dispatchCallAction);
        this.remoteBridge.setInputActionConsumer(helperBridge::dispatchInputBindingAction);
        this.remoteBridge.setDirectImeTextCommitter(helperBridge::commitTextViaBridgeIme);
        this.remoteBridge.setBridgeImeActiveSupplier(this.imeManager::isBridgeImeConfiguredOrActive);
        this.remoteBridge.setSyncRemoteImeCallback(
                () -> imeManager.setRemoteSessionActive(remoteBridge.hasAnyRemoteImeRoutedSession()));
        this.remoteBridge.setRemoteStateChangeListener(() -> {
            helperBridge.pushRemoteStateChanged();
            bgExec.execute(() -> {
                imeManager.setRemoteSessionActive(remoteBridge.hasAnyRemoteImeRoutedSession());
                syncWindowImePolicy();
                reconcileOrientationCompat();
            });
        });
        if (services != null) {
            services.configurePseudoBlackout(config::isPseudoBlackoutPreferred,
                    () -> remoteBridge.hasActiveDesktopSession() && !remoteBridge.hasActiveMirrorSession(),
                    new io.github.lengsukq.opaldesk.daemon.platform.HostScreenBlackOverlay(services, helperBridge));
            services.setHostScreenPowerChangeListener(screenOff -> {
                helperBridge.pushRemoteStateChanged();
                bgExec.execute(() -> {
                    imeManager.setRemoteSessionActive(remoteBridge.hasAnyRemoteImeRoutedSession());
                    syncWindowImePolicy();
                    remoteBridge.onHostScreenPowerChanged();
                });
            });
        }
        this.mouseRouter.setPhysicalKeyboardListener(connected -> bgExec.execute(() -> {
            if (!connected) inputRouter.releaseAllHeldKeys();
            syncWindowImePolicy();
            helperBridge.pushRemoteStateChanged();
        }));
        java.util.concurrent.atomic.AtomicBoolean hadPhysicalExternalDisplay =
                new java.util.concurrent.atomic.AtomicBoolean(mouseRouter.hasPhysicalExternalDisplay());
        this.mouseRouter.setExternalImeContextListener(() -> {
            boolean hasDisplay = mouseRouter.hasPhysicalExternalDisplay();
            boolean disconnected = hadPhysicalExternalDisplay.getAndSet(hasDisplay) && !hasDisplay;
            bgExec.execute(() -> {
                if (disconnected && !mouseRouter.hasPhysicalExternalDisplay()) inputRouter.releaseLocalInputSequences();
                syncWindowImePolicy();
                helperBridge.pushRemoteStateChanged();
                if (services != null && !config.shuttingDown && config.isPreferLocalAudio()
                        && !mouseRouter.hasPhysicalExternalDisplay()) {
                    services.restoreHostAudioRouteOnShutdown();
                }
                if (services != null && services.isHostScreenOff()
                        && !mouseRouter.hasPhysicalExternalDisplay()
                        && !remoteBridge.hasAnyActiveSession()) {
                    services.setPrimaryPhysicalDisplayPower(true);
                }
            });
        });
        this.mouseRouter.setExternalDisplayAddedListener(() -> {
            if (services == null || !config.isForcePhoneSpeaker()) return;
            mainHandler.postDelayed(() -> bgExec.execute(() -> {
                if (!config.shuttingDown && config.isForcePhoneSpeaker()
                        && mouseRouter.hasPhysicalExternalDisplay()) services.setForcePhoneSpeaker(true, config.isPreferLocalAudio());
            }), 350L);
            mainHandler.postDelayed(() -> bgExec.execute(() -> {
                if (!config.shuttingDown && config.isForcePhoneSpeaker()
                        && mouseRouter.hasPhysicalExternalDisplay()) services.reapplyForcePhoneSpeakerIfEnabled();
            }), 1000L);
        });
        this.displayDriver.setAllSurfacesDetachedListener(() -> {
            if (services != null && MouseRoutingPolicy.shouldRestoreDefaultDisplayFocusOnLocalExit(
                    mouseRouter.isLocalDesktopPinned(),
                    mouseRouter.getBoundDisplayId(),
                    remoteBridge.hasActiveDesktopSession())) {
                services.restoreDefaultDisplayTopFocus();
            }
            if (services != null && services.isHostScreenOff()
                    && !mouseRouter.hasPhysicalExternalDisplay()
                    && !remoteBridge.hasAnyActiveSession()) {
                services.setPrimaryPhysicalDisplayPower(true);
            }
        });
        this.taskStackObserver = new TaskStackObserver(
                services.iActivityTaskManager,
                mainHandler,
                () -> bgExec.execute(() -> {
                    compositor.reconcileWithSystemTasks();
                    remoteBridge.refreshHostTopAppIfChanged();
                }),
                requests -> {
                    if (config.isFollowAppOrientation() && compositor.getWindowCount() > 0) {
                        bgExec.execute(() -> taskApi.dispatchAppOrientations(requests, compositor));
                    }
                });

        BridgeBinderService binderService = new BridgeBinderService(
                services,
                config,
                helperBridge,
                compositor,
                inputRouter,
                mouseRouter,
                taskApi,
                remoteBridge,
                this::performShutdownCleanup);
        binderService.bindImeControls(displayDriver, imeManager, () -> bgExec.execute(this::syncWindowImePolicy));
        binderService.bindBetaPeripheralRouter(betaPeripheralRouter);
        helperBridge.setControlBinder(binderService);
        helperBridge.setOnHelperBound(() -> {
            String pending = remoteBridge.getPendingPairingJson();
            if (pending != null && !pending.isEmpty()) {
                helperBridge.pushPairingEvent(pending);
            }
            bgExec.execute(() -> {
                imeManager.setRemoteSessionActive(remoteBridge.hasAnyRemoteImeRoutedSession());
                syncWindowImePolicy();
            });
        });
        helperBridge.setOnHelperDeath(() -> {
            // Detach orphaned surfaces, wake host screen if dimmed, restore IME & disconnect remote
            // desktop whose ExternalDesktopActivity hosted inside the dead Helper process.
            try {
                if (services != null && services.isHostScreenOff()) {
                    services.setPrimaryPhysicalDisplayPower(true);
                }
            } catch (RuntimeException ignored) {
            }
            betaPeripheralRouter.shutdown();
            // Remote session ownership still follows its existing disconnect path.
            compositor.detachAfterHelperDeath();
            mouseRouter.releaseToLocal();
            inputRouter.releaseAllDisplays();
            imeManager.setClientDexSessionActive(false);
            imeManager.setRemoteSessionActive(false);
            if (remoteBridge.hasActiveDesktopSession()) {
                remoteBridge.disconnectDesktopSession("helper_process_died");
            }
            bgExec.execute(this::syncWindowImePolicy);
            if (services != null) {
                services.restoreDefaultDisplayTopFocus();
                services.restoreHostAudioRouteOnShutdown();
            }
        });
    }

    @SuppressWarnings("deprecation")
    public static void main(String[] args) {
        try {
            RootEnhancer.EnhancementReport report = RootEnhancer.maybeApplyPreDropEnhancements(args);
            dropRootFailClosed(args);
            if (args != null && args.length > 0) {
                if ("--verify-helper".equals(args[0])) {
                    Looper.prepareMainLooper();
                    int vUid = HelperClientBridge.verifyHelperUid(AndroidServices.createSystemContext());
                    System.exit(vUid > 0 ? 0 : 3);
                    return;
                }
                if ("--stop".equals(args[0])) {
                    DaemonControlSocket.sendShutdown(6500);
                    System.exit(0);
                    return;
                }
            }
            if (!DaemonControlSocket.acquireAndStart()) {
                System.err.println("OPALDESK_LOCK_BUSY another daemon instance holds @" + BridgeProtocol.CTL_SOCKET_NAME);
                System.exit(2);
                return;
            }
            io.github.lengsukq.opaldesk.daemon.util.DaemonBuildIdentity.captureAtStartup();
            io.github.lengsukq.opaldesk.daemon.util.DaemonStorage.prepare();
            try {
                io.github.lengsukq.opaldesk.daemon.stream.FileTransferReceiver.initializeUploadJournal(
                    new File(io.github.lengsukq.opaldesk.daemon.util.DaemonStorage.CACHE, "upload-journal"));
            } catch (IOException e) {
                System.err.println("OPALCAST_UPLOAD_JOURNAL_WARN " + e.getMessage());
            }
            DaemonLogBuffer.installSystemStreamTee();
            int restoredPrevLines = DaemonLogBuffer.loadPreviousAbnormalLogFile(
                    new File(io.github.lengsukq.opaldesk.daemon.util.DaemonStorage.PREVIOUS_LOG),
                    DaemonLogBuffer.MAX_PREV_CRASH_LINES);
            if (restoredPrevLines > 0) {
                System.err.println("OPALDESK_PREV_ABNORMAL_LOG_RESTORED lines=" + restoredPrevLines);
            }
            Looper.prepareMainLooper();
            installUncaughtExceptionHandler();

            OpalDeskDaemon daemon = new OpalDeskDaemon(AndroidServices.createForDaemon(), report);
            DaemonControlSocket.bindHandlers(
                    () -> daemon.config.shuttingDown,
                    daemon.helperBridge::isTrustedCaller,
                    () -> {
                        daemon.explicitControlShutdown = true;
                        daemon.performShutdownCleanup();
                    },
                    () -> daemon.helperBridge.enqueuePushBinder(false));
            daemon.start();
            runResilientMainLooper(daemon.config);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void runResilientMainLooper(DaemonConfig cfg) {
        final long windowMs = 5_000L;
        final int maxRapidRecoveries = 8;
        long windowStartMs = 0L;
        int rapidCount = 0;
        while (cfg == null || !cfg.shuttingDown) {
            try {
                Looper.loop();
                return;
            } catch (RuntimeException re) {
                long now = SystemClock.uptimeMillis();
                if (windowStartMs == 0L || now - windowStartMs > windowMs) {
                    windowStartMs = now;
                    rapidCount = 1;
                } else {
                    rapidCount++;
                }
                System.err.println("OPALDESK_MAIN_LOOPER_RECOVERED count=" + rapidCount + ": " + re);
                re.printStackTrace(System.err);
                System.err.flush();
                if (rapidCount >= maxRapidRecoveries) {
                    System.err.println("OPALDESK_MAIN_LOOPER_ABORT too many rapid failures (" + rapidCount + ")");
                    System.err.flush();
                    throw re;
                }
            }
        }
    }

    private void start() {
        taskStackObserver.start();
        betaPeripheralRouter.recover();
        mouseRouter.start();
        imeManager.recoverFromPreviousCrashIfNeeded();
        displayDriver.recoverFromPreviousCrashIfNeeded();
        AospVirtualCameraHost.cleanupStaleCompanionAssociation();
        RootCameraBridge.cleanupStaleFeedFiles(new File(RootCameraBridge.FEED_DIR_PATH));
        if (!config.isRootEnhanced()) {
            RootEnhancer.restoreSavedSettings(config.getRootEnhanceBackupFile());
        }
        if (services != null) {
            services.recoverHostBlackoutFromPreviousCrash();
            services.recoverHostAudioRouteFromPreviousCrash();
            services.recoverExternalDisplayOverridesFromPreviousCrash();
            services.observeHostAudioDevices(mainHandler, () -> {
                if (!config.shuttingDown) bgExec.execute(() -> {
                    if (!config.shuttingDown && config.isForcePhoneSpeaker() && config.isPreferLocalAudio()
                            && mouseRouter.hasPhysicalExternalDisplay()) {
                        services.setForcePhoneSpeaker(true, true);
                    }
                });
            });
        }
        syncWindowImePolicy();
        remoteBridge.start();
        helperBridge.enqueuePushBinder(true);
        for (long delayMs : new long[]{350L, 1000L, 2200L}) {
            mainHandler.postDelayed(() -> {
                if (!config.shuttingDown && !helperBridge.isHelperAlive()) {
                    helperBridge.enqueuePushBinder(true);
                }
            }, delayMs);
        }

        registerNeedBinderReceiver();
        Runtime.getRuntime().addShutdownHook(new Thread(this::performShutdownCleanup, "OpalShutdownHook"));

        String injectorKind = (services != null && services.systemInputInjector != null)
                ? services.systemInputInjector.kind.name()
                : "NONE";
        boolean uhidRw = probeUhidReadWrite();
        String svcFlags = (services == null) ? "null"
                : ("im=" + (services.iInputManager != null ? 1 : 0)
                + ",wm=" + (services.iWindowManager != null ? 1 : 0)
                + ",atm=" + (services.iActivityTaskManager != null ? 1 : 0)
                + ",idm=" + (services.iDisplayManager != null ? 1 : 0));
        String startupBanner = "OPALDESK_UNIVERSAL_COMPOSITOR_DAEMON_STARTED uid=" + android.os.Process.myUid()
                + " api=" + Build.VERSION.SDK_INT
                + " maxVd=" + config.getMaxActiveDisplays()
                + " rootEnhanced=" + config.isRootEnhanced()
                + " injector=" + injectorKind
                + " uhidRw=" + uhidRw
                + " physKbd=" + mouseRouter.hasPhysicalKeyboard()
                + " svc=" + svcFlags
                + " ctx=" + readSeLinuxContextQuietly();
        DaemonLogBuffer.recordStickyHeader(startupBanner);
        System.out.println(startupBanner);
        System.out.flush();

        bgExec.execute(helperBridge::grantHelperPrivileges);
        mainHandler.postDelayed(this, RECONCILE_TICK_MS);
    }

    private int reconcileTickCounter = 0;

    @Override
    public void run() {
        if (config.shuttingDown) return;
        try {
            long now = SystemClock.uptimeMillis();
            helperBridge.maybePushBinderOnTick(now);
            vdPool.setConfiguredMaxDisplays(config.getMaxActiveDisplays());
            int tick = ++reconcileTickCounter;
            if (tick % TASK_RECONCILE_EVERY_N_TICKS == 0) {
                bgExec.execute(() -> {
                    long total = -1, available = -1;
                    try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader("/proc/meminfo"))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.startsWith("MemTotal:")) total = Long.parseLong(line.split("\\s+")[1]);
                            if (line.startsWith("MemAvailable:")) available = Long.parseLong(line.split("\\s+")[1]);
                            if (total > 0 && available >= 0) break;
                        }
                        // Remote sessions and active device media are protected conservatively.
                        boolean protect = remoteBridge.hasAnyActiveSession();
                        try {
                            android.media.AudioManager am = (android.media.AudioManager) services.context.getSystemService(android.content.Context.AUDIO_SERVICE);
                            protect |= am == null || am.isMusicActive() || am.getMode() != android.media.AudioManager.MODE_NORMAL;
                        } catch (Exception ignored) { protect = true; }
                        compositor.updateMemoryPressure(available, total, protect);
                    } catch (Exception ignored) {
                        // Unavailable telemetry must not alter the existing hard-quota policy.
                    }
                });
            }
            if (compositor.getWindowCount() > 0 && (tick % TASK_RECONCILE_EVERY_N_TICKS == 0)) {
                bgExec.execute(compositor::reconcileWithSystemTasks);
            }
            if (remoteBridge.hasDesktopOrCompanionSession()) {
                bgExec.execute(remoteBridge::refreshHostTopAppIfChanged);
            }
        } catch (Throwable t) {
            System.err.println("OPALDESK_TICK_WARN: " + t.getMessage());
        }
        if (!config.shuttingDown) {
            mainHandler.postDelayed(this, RECONCILE_TICK_MS);
        }
    }

    private void pushSceneSnapshotAsync() {
        helperBridge.pushSceneState(compositor.toSceneJson(), compositor.getStateSeq());
        if (remoteBridge != null) {
            bgExec.execute(remoteBridge::onCompositorWindowsChanged);
        }
        bgExec.execute(this::syncFocusedWindowKeyboardRouting);
        bgExec.execute(this::reconcileOrientationCompat);
    }

    private void reconcileOrientationCompat() {
        Set<String> activePkgs = new HashSet<>();
        for (CompositorEngine.WindowAppTarget target : compositor.getOpenWindowAppTargets()) {
            if (target != null && !target.pkg.isEmpty()) {
                activePkgs.add(target.pkg);
            }
        }
        if (remoteBridge != null) {
            activePkgs.addAll(remoteBridge.getActiveStandalonePackages());
        }
        displayDriver.reconcileOrientationCompatForActivePackages(activePkgs);
    }

    private void syncFocusedWindowKeyboardRouting() {
        if (mouseRouter == null) return;
        betaPeripheralRouter.requestRefresh();
        boolean remoteDesktop = remoteBridge != null && remoteBridge.hasActiveDesktopSession();
        mouseRouter.setRemoteDesktopActive(remoteDesktop);
        WindowSession focused = compositor.getFocusedLiveWindow();
        if (focused != null && focused.displayId > 0 && focused.vdUniqueId != null && !focused.vdUniqueId.isEmpty()
                && MouseRoutingPolicy.shouldPrewarmUhidKeyboardForFocusedWindow(
                        mouseRouter.hasComboKeyboardBoundToOuterDisplay(), remoteDesktop)) {
            inputRouter.prewarmKeyboardForDisplay(focused.displayId, focused.vdUniqueId);
        }
    }

    private void syncWindowImePolicy() {
        if (config.shuttingDown) return;
        boolean hasPhysKbd = mouseRouter != null && mouseRouter.hasPhysicalKeyboard();
        boolean hasPhysicalExt = mouseRouter != null && mouseRouter.hasPhysicalExternalDisplay();
        boolean remoteDesktop = remoteBridge != null && remoteBridge.hasActiveDesktopSession();
        boolean bridgeImeActive = imeManager != null && imeManager.isBridgeImeConfiguredOrActive();
        boolean lockedSystemIme = ImeDisplayPolicyResolver.hasLockedSystemIme(config);
        int desiredPolicy = ImeDisplayPolicyResolver.resolveWindowDisplayImePolicy(
                hasPhysKbd,
                remoteDesktop,
                true,
                config.getDexImeDisplayMode(),
                config.isMuteHostImeOnCast(),
                hasPhysicalExt,
                bridgeImeActive,
                config.getShowImeWithHardKeyboard(),
                lockedSystemIme);
        displayDriver.updateWindowImePolicy(desiredPolicy);
        inputRouter.setPhysicalKeyboardConnected(hasPhysKbd);
        if (!hasPhysKbd) {
            inputRouter.releasePhysicalKeyboardUhidDevices();
        }
        if (mouseRouter != null) {
            mouseRouter.setRemoteDesktopActive(remoteDesktop);
            syncFocusedWindowKeyboardRouting();
            mouseRouter.resyncExternalDisplayImePolicy();
        }
        if (remoteBridge != null) {
            remoteBridge.syncRemoteDisplayImePolicies();
        }
    }

    private void scheduleImeFallbackProbe(int windowId, int displayId, long tapDownUptimeMs, boolean isTouch) {
        boolean hasPhysKbd = mouseRouter != null && mouseRouter.hasPhysicalKeyboard();
        boolean hasPhysicalExt = mouseRouter != null && mouseRouter.hasPhysicalExternalDisplay();
        boolean remoteDesktop = remoteBridge != null && remoteBridge.hasActiveDesktopSession();
        boolean bridgeImeActive = imeManager != null && imeManager.isBridgeImeConfiguredOrActive();
        boolean lockedSystemIme = ImeDisplayPolicyResolver.hasLockedSystemIme(config);
        if (config.shuttingDown || windowId <= 0 || displayId <= 0
                || !ImeDisplayPolicyResolver.shouldRunFallbackImeProbe(
                        inputRouter.isLocalImeActive(),
                        hasPhysKbd,
                        remoteDesktop,
                        config.getDexImeDisplayMode(),
                        hasPhysicalExt,
                        bridgeImeActive,
                        isTouch,
                        config.getShowImeWithHardKeyboard(),
                        lockedSystemIme)) {
            return;
        }
        final long gen = imeProbeGen.incrementAndGet();
        mainHandler.postDelayed(
                () -> bgExec.execute(() -> runImeFallbackProbe(gen, windowId, displayId, tapDownUptimeMs, isTouch)),
                110L);
        mainHandler.postDelayed(
                () -> bgExec.execute(() -> runImeFallbackProbe(gen, windowId, displayId, tapDownUptimeMs, isTouch)),
                260L);
        mainHandler.postDelayed(
                () -> bgExec.execute(() -> runImeFallbackProbe(gen, windowId, displayId, tapDownUptimeMs, isTouch)),
                480L);
        mainHandler.postDelayed(
                () -> bgExec.execute(() -> runImeFallbackProbe(gen, windowId, displayId, tapDownUptimeMs, isTouch)),
                800L);
    }

    private void runImeFallbackProbe(long gen, int windowId, int displayId, long tapDownUptimeMs, boolean isTouch) {
        boolean hasPhysKbd = mouseRouter != null && mouseRouter.hasPhysicalKeyboard();
        boolean hasExtTouch = mouseRouter != null && mouseRouter.hasExternalTouchscreen();
        boolean hasPhysicalExt = mouseRouter != null && mouseRouter.hasPhysicalExternalDisplay();
        boolean remoteDesktopActive = remoteBridge != null && remoteBridge.hasActiveDesktopSession();
        boolean bridgeImeActive = imeManager != null && imeManager.isBridgeImeConfiguredOrActive();
        boolean lockedSystemIme = ImeDisplayPolicyResolver.hasLockedSystemIme(config);
        int dexMode = config.getDexImeDisplayMode();
        int hardKbdSoftMode = config.getShowImeWithHardKeyboard();
        if (config.shuttingDown || imeProbeGen.get() != gen
                || !ImeDisplayPolicyResolver.shouldRunFallbackImeProbe(
                        inputRouter.isLocalImeActive(),
                        hasPhysKbd,
                        remoteDesktopActive,
                        dexMode,
                        hasPhysicalExt,
                        bridgeImeActive,
                        isTouch,
                        hardKbdSoftMode,
                        lockedSystemIme)) {
            return;
        }
        WindowSession ws = compositor.getWindowSnapshot(windowId);
        if (ws == null || !ws.isLive() || !ws.focused || ws.displayId != displayId) return;

        ImmsDumpInspector.Snapshot snap = AndroidServices.inspectInputMethodService(displayId);
        if (snap == null || imeProbeGen.get() != gen) return;

        long nowUptime = SystemClock.uptimeMillis();
        if (remoteDesktopActive) {
            // While casting desktop to a remote receiver (e.g. Phone -> Tablet), always summon the
            // receiver's soft keyboard — even if Android 16 opened a fallback IME on the sender phone!
            if (ImmsDumpInspector.shouldTriggerRemoteCastIme(
                    snap, displayId, lastHandledImmsShowSeq.get(), tapDownUptimeMs, nowUptime)) {
                lastHandledImmsShowSeq.set(snap.latestShowSeq);
                imeProbeGen.compareAndSet(gen, gen + 1L);
                int rawType = snap.effectiveInputType(displayId);
                int hostType = ImmsDumpInspector.sanitizeHostInputType(rawType);
                System.out.println("OPALDESK_REMOTE_IME_FORWARD win=" + windowId
                        + " display=" + displayId
                        + " seq=" + snap.latestShowSeq
                        + " inputShown=" + snap.inputShown
                        + " hostType=0x" + Integer.toHexString(hostType));
                remoteBridge.sendDesktopImeRequest(true, hostType);
            }
            return;
        }

        boolean bridgeOverShown = MouseRoutingPolicy.shouldBridgeHostImeWhenSystemInputShown(
                false, hasPhysicalExt, hasPhysKbd, hasExtTouch, dexMode, isTouch, hardKbdSoftMode);
        if (snap.inputShown && !bridgeOverShown) {
            // Native cross-display fallback IME opened cleanly on Display 0 (e.g. local DeX or
            // non-touch external monitor in AUTO/FALLBACK_HOST mode) — do not interfere.
            if (snap.latestShowSeq > lastHandledImmsShowSeq.get()) {
                lastHandledImmsShowSeq.set(snap.latestShowSeq);
            }
            imeProbeGen.compareAndSet(gen, gen + 1L);
            return;
        }

        boolean shouldTrigger = bridgeOverShown
                ? ImmsDumpInspector.shouldTriggerRemoteCastIme(
                        snap, displayId, lastHandledImmsShowSeq.get(), tapDownUptimeMs, nowUptime)
                : ImmsDumpInspector.shouldTriggerHostImeBridge(
                        snap, displayId, lastHandledImmsShowSeq.get(), tapDownUptimeMs, nowUptime);
        if (shouldTrigger) {
            lastHandledImmsShowSeq.set(snap.latestShowSeq);
            imeProbeGen.compareAndSet(gen, gen + 1L);
            int rawType = snap.effectiveInputType(displayId);
            int hostType = ImmsDumpInspector.sanitizeHostInputType(rawType);
            System.out.println("OPALDESK_IME_AUTO_BRIDGE win=" + windowId
                    + " display=" + displayId
                    + " seq=" + snap.latestShowSeq
                    + " reason=" + snap.latestShowReason
                    + " inputShown=" + snap.inputShown
                    + " extBridge=" + bridgeOverShown
                    + " isTouch=" + isTouch
                    + " rawType=0x" + Integer.toHexString(rawType)
                    + " hostType=0x" + Integer.toHexString(hostType));
            helperBridge.pushImeRequest(windowId, true, hostType);
        }
    }

    private void performShutdownCleanup() {
        config.shuttingDown = true;
        if (!shutdownDone.compareAndSet(false, true)) return;
        try {
            if (services != null && services.isHostScreenOff()) {
                services.setPrimaryPhysicalDisplayPower(true);
            }
        } catch (RuntimeException ignored) {
        }
        // Unbind hardware mice FIRST before tearing down VirtualDisplays so InputReader never sees
        // an active UniqueIdAssociation pointing at a destroyed VirtualDisplay.
        try {
            imeManager.onDaemonShutdown();
        } catch (RuntimeException ignored) {
        }
        try {
            betaPeripheralRouter.shutdown();
        } catch (RuntimeException ignored) {
        }
        try {
            mouseRouter.shutdown();
        } catch (RuntimeException ignored) {
        }
        try {
            remoteBridge.shutdown();
        } catch (RuntimeException ignored) {
        }
        try {
            taskStackObserver.stop();
        } catch (RuntimeException ignored) {
        }
        try {
            compositor.closeAllWindows(false);
        } catch (RuntimeException ignored) {
        }
        try {
            config.flushPendingWindowBounds();
        } catch (RuntimeException ignored) {
        }
        try {
            inputRouter.releaseAllDisplays();
        } catch (RuntimeException ignored) {
        }
        try {
            displayDriver.shutdown();
        } catch (RuntimeException ignored) {
        }
        try {
            RootEnhancer.restoreSavedSettings(config.getRootEnhanceBackupFile());
        } catch (RuntimeException ignored) {
        }
        try {
            if (services != null) {
                services.clearAllForcedExternalDisplaySizes();
                services.stopObservingHostAudioDevices();
                services.restoreHostAudioRouteOnShutdown();
                services.restoreDefaultDisplayTopFocus();
            }
        } catch (RuntimeException ignored) {
        }
        if (explicitControlShutdown) {
            System.out.println(DaemonLogBuffer.CLEAN_SHUTDOWN_MARKER + " reason=ctl_stop");
            System.out.flush();
        }
    }

    private void registerNeedBinderReceiver() {
        IntentFilter flt = new IntentFilter(BridgeProtocol.ACTION_NEED_BINDER);
        BroadcastReceiver rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !BridgeProtocol.ACTION_NEED_BINDER.equals(i.getAction())) return;
                if (Build.VERSION.SDK_INT >= 34 && !helperBridge.isTrustedCaller(getSentFromUid())) return;
                long now = SystemClock.uptimeMillis();
                if (now - lastNeedBinderRxMs < NEED_BINDER_DEBOUNCE_MS) return;
                lastNeedBinderRxMs = now;
                helperBridge.enqueuePushBinder(false);
            }
        };
        registerReceiverOnContext(services.context, rx, flt);
        if (services.systemContext != null && services.systemContext != services.context) {
            registerReceiverOnContext(services.systemContext, rx, flt);
        }
    }

    private static void registerReceiverOnContext(Context ctx, BroadcastReceiver rx, IntentFilter flt) {
        if (ctx == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, flt, Context.RECEIVER_EXPORTED);
            else ctx.registerReceiver(rx, flt);
        } catch (RuntimeException ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static void dropRootFailClosed(String[] args) {
        int initUid = android.os.Process.myUid();
        int osUid = -1;
        try { osUid = android.system.Os.getuid(); } catch (RuntimeException ignored) {}
        if (initUid != 0 && osUid != 0) return;
        try {
            dropSupplementaryGroupsQuietly();
            android.system.Os.setgid(2000);
            android.system.Os.setuid(2000);
            int curUid = android.system.Os.getuid(), curEuid = android.system.Os.geteuid();
            int curGid = android.system.Os.getgid(), curEgid = android.system.Os.getegid();
            if (android.os.Process.myUid() != 2000 || curUid != 2000 || curEuid != 2000 || curGid != 2000 || curEgid != 2000) {
                System.err.println("OPALDESK_FATAL_DROP_ROOT_INCOMPLETE uid=" + curUid + " gid=" + curGid);
                System.exit(1);
                return;
            }
            if (!writeSeLinuxCurrentContext("/proc/thread-self/attr/current")) {
                writeSeLinuxCurrentContext("/proc/self/attr/current");
            }
            System.out.println("OPALDESK_ROOT_DROPPED_TO_SHELL uid=2000 gid=2000");
            // app_process/ART and framework singletons can cache the UID present at
            // process initialization (notably AttributionSource on vendor ROMs).
            // Re-exec only after the verified irreversible privilege drop, so all
            // framework/Binder state is initialized as shell from the beginning.
            // exec preserves the process PID, environment and supplementary groups.
            String[] originalArgs = args == null ? new String[0] : args;
            String[] argv = new String[originalArgs.length + 3];
            argv[0] = "/system/bin/app_process";
            argv[1] = "/data/local/tmp";
            argv[2] = OpalDeskDaemon.class.getName();
            System.arraycopy(originalArgs, 0, argv, 3, originalArgs.length);
            String[] envp = System.getenv().entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .toArray(String[]::new);
            System.out.println("OPALDESK_SHELL_IDENTITY_REEXEC uid=2000");
            android.system.Os.execve(argv[0], argv, envp);
            // execve never returns on success. Do not fall back to a stale VM.
            throw new IllegalStateException("shell identity re-exec returned");
        } catch (Throwable t) {
            System.err.println("OPALDESK_FATAL_DROP_ROOT_FAILED: " + t);
            System.exit(1);
        }
    }

    private static boolean writeSeLinuxCurrentContext(String attrPath) {
        try (FileOutputStream out = new FileOutputStream(attrPath)) {
            out.write("u:r:shell:s0\0".getBytes(StandardCharsets.US_ASCII));
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    // Standard AOSP adbd/shell non-privileged supplementary groups (strictly excludes uid 0 / system 1000).
    // Preserving AID_INET (3003), AID_UHID (3011), and AID_INPUT (1004) is required on
    // CONFIG_ANDROID_PARANOID_NETWORK kernels so Wi-Fi TLS/UDP listeners, /dev/uhid, and wake evdev
    // work seamlessly after dropping from uid=0 to uid=2000.
    private static final int[][] SHELL_DROP_GROUP_CANDIDATES = new int[][]{
            {2000, 1004, 1007, 1011, 1015, 1028, 3001, 3002, 3003, 3006, 3009, 3011},
            {2000, 1004, 3003, 3011},
            {2000, 3003, 3011},
            {2000, 3003},
            {2000}
    };

    private static void dropSupplementaryGroupsQuietly() {
        try {
            Object osObj = Class.forName("libcore.io.Libcore").getField("os").get(null);
            if (osObj == null) return;
            for (Method m : osObj.getClass().getMethods()) {
                if ("setgroups".equals(m.getName()) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == int[].class) {
                    for (int[] groups : SHELL_DROP_GROUP_CANDIDATES) {
                        try {
                            m.invoke(osObj, (Object) groups);
                            return;
                        } catch (ReflectiveOperationException | RuntimeException ignored) {
                        }
                    }
                    return;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
    }

    private static boolean probeUhidReadWrite() {
        try {
            return android.system.Os.access("/dev/uhid",
                    android.system.OsConstants.R_OK | android.system.OsConstants.W_OK);
        } catch (Throwable ignored) {
            java.io.File f = new java.io.File("/dev/uhid");
            return f.canRead() && f.canWrite();
        }
    }

    private static String readSeLinuxContextQuietly() {
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/attr/current")) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n <= 0) return "unknown";
            int end = 0;
            while (end < n && buf[end] != 0 && buf[end] != '\n' && buf[end] != '\r') {
                end++;
            }
            String s = new String(buf, 0, end, StandardCharsets.US_ASCII).trim();
            return s.isEmpty() ? "unknown" : s;
        } catch (IOException | RuntimeException e) {
            return "unknown";
        }
    }

    private static void installUncaughtExceptionHandler() {
        Thread mainThread = Thread.currentThread();
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            System.err.println("OPALDESK_UNCAUGHT_EXCEPTION thread="
                    + (thread != null ? thread.getName() : "unknown") + ": " + throwable);
            if (throwable != null) throwable.printStackTrace(System.err);
            System.err.println("OPALDESK_UNCAUGHT_END");
            System.err.flush();
            System.out.flush();
            if (thread == mainThread && prev != null) prev.uncaughtException(thread, throwable);
        });
    }
}
