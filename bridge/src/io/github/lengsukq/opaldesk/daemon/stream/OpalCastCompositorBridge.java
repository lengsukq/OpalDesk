package io.github.lengsukq.opaldesk.daemon.stream;

import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.view.Display;

import io.github.lengsukq.opaldesk.daemon.BridgeBuildConfig;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.input.ExternalMouseRouter;
import io.github.lengsukq.opaldesk.daemon.input.ImeDisplayPolicyResolver;
import io.github.lengsukq.opaldesk.daemon.input.InputBindingEngine;
import io.github.lengsukq.opaldesk.daemon.input.MouseRoutingPolicy;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidDisplayDriver;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.platform.HotspotController;
import io.github.lengsukq.opaldesk.daemon.security.PairingApprovalCoordinator;
import io.github.lengsukq.opaldesk.daemon.security.TrustStoreManager;
import io.github.lengsukq.opaldesk.daemon.sink.DisplaySink;
import io.github.lengsukq.opaldesk.daemon.sink.RemoteStreamSink;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Clean OpalCast v1.1 MacOS Streaming Bridge wired directly onto the v1.0.0 Universal Compositor.
 *
 * <p>Coordinates {@link OpalCastInputAdapter}, {@link OpalCastAppCatalogBuilder},
 * {@link OpalCastWifiUpgradeCoordinator}, {@link OpalCastStandaloneSessionHandler}, and
 * {@link OpalCastDisplayModeCoordinator} behind the public bridge facade.
 */
public final class OpalCastCompositorBridge implements RemoteStreamServer.SessionListener {
    public static final int WIRELESS_MAX_BITRATE_KBPS = DisplayGeometryUtil.WIRELESS_MAX_BITRATE_KBPS;
    public static final int WIRED_MAX_BITRATE_KBPS = DisplayGeometryUtil.WIRED_MAX_BITRATE_KBPS;
    private static final File TRUST_FILE = new File(io.github.lengsukq.opaldesk.daemon.util.DaemonStorage.CONFIG + "/opaldesk_trusted_clients.conf");
    private static final File CERT_FILE = new File(io.github.lengsukq.opaldesk.daemon.util.DaemonStorage.CONFIG + "/opaldesk_tls_cert.p12");

    public static int resolveMaxBitrateKbpsForSink(int sinkType) {
        return DisplayGeometryUtil.resolveMaxBitrateKbpsForSink(sinkType);
    }

    private boolean canWriteClipboard(int sessionId, ActiveRemoteSession session, int mode) {
        return sessions.get(sessionId) == session && !session.closed
                && (mode == OpalCastProtocol.TEXT_MODE_SET_CLIPBOARD_ONLY
                    || (mode == OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY
                        && session.companion && clipboardPollOwner() == sessionId)
                    || (mode == OpalCastProtocol.TEXT_MODE_COMMIT_PASTE && !session.companion));
    }

    public boolean isGameStreamEnabled() { return gameStreamHost.isEnabled(); }
    public boolean isGameStreamActive() { return gameStreamHost.active(); }

    public static final class RemoteStatusSnapshot {
        public final boolean connected;
        public final int sinkType;
        public final String peerName;
        public final int width;
        public final int height;
        public final int fpsX100;
        public final int bitrateKbps;
        public final boolean wifiEnabled;
        public final int wifiPort;
        public final String certFingerprint;
        public final boolean activeSessionPermanent;
        public final int trustedCount;
        public final String lanIp;
        public final int desktopDisplayId;
        public final String usbTetherIp;
        public final String usbTetherInterface;
        public final int tlsBindScope;
        public final String standalonePackagesCsv;

        public RemoteStatusSnapshot(
                boolean connected, int sinkType, String peerName,
                int width, int height, int fpsX100, int bitrateKbps,
                boolean wifiEnabled, int wifiPort, String certFingerprint,
                boolean activeSessionPermanent, int trustedCount, String lanIp,
                int desktopDisplayId) {
            this(connected, sinkType, peerName, width, height, fpsX100, bitrateKbps,
                    wifiEnabled, wifiPort, certFingerprint, activeSessionPermanent,
                    trustedCount, lanIp, desktopDisplayId, "", "", BridgeProtocol.TLS_BIND_SCOPE_ALL, "");
        }

        public RemoteStatusSnapshot(
                boolean connected, int sinkType, String peerName,
                int width, int height, int fpsX100, int bitrateKbps,
                boolean wifiEnabled, int wifiPort, String certFingerprint,
                boolean activeSessionPermanent, int trustedCount, String lanIp,
                int desktopDisplayId, String usbTetherIp, String usbTetherInterface,
                int tlsBindScope) {
            this(connected, sinkType, peerName, width, height, fpsX100, bitrateKbps,
                    wifiEnabled, wifiPort, certFingerprint, activeSessionPermanent,
                    trustedCount, lanIp, desktopDisplayId, usbTetherIp, usbTetherInterface,
                    tlsBindScope, "");
        }

        public RemoteStatusSnapshot(
                boolean connected, int sinkType, String peerName,
                int width, int height, int fpsX100, int bitrateKbps,
                boolean wifiEnabled, int wifiPort, String certFingerprint,
                boolean activeSessionPermanent, int trustedCount, String lanIp,
                int desktopDisplayId, String usbTetherIp, String usbTetherInterface,
                int tlsBindScope, String standalonePackagesCsv) {
            this.connected = connected;
            this.sinkType = sinkType;
            this.peerName = peerName != null ? peerName : "";
            this.width = width;
            this.height = height;
            this.fpsX100 = fpsX100;
            this.bitrateKbps = bitrateKbps;
            this.wifiEnabled = wifiEnabled;
            this.wifiPort = wifiPort;
            this.certFingerprint = certFingerprint != null ? certFingerprint : "";
            this.activeSessionPermanent = activeSessionPermanent;
            this.trustedCount = Math.max(0, trustedCount);
            this.lanIp = lanIp != null ? lanIp : "";
            this.desktopDisplayId = desktopDisplayId;
            this.usbTetherIp = usbTetherIp != null ? usbTetherIp : "";
            this.usbTetherInterface = usbTetherInterface != null ? usbTetherInterface : "";
            this.tlsBindScope = BridgeProtocol.normalizeTlsBindScope(tlsBindScope);
            this.standalonePackagesCsv = standalonePackagesCsv != null ? standalonePackagesCsv : "";
        }
    }

    private int clipboardPollOwner() {
        int desktop = desktopSessionId;
        ActiveRemoteSession main = sessions.get(desktop);
        if (main != null && !main.closed && !main.companion) return desktop;
        // A pop-out cast owns input even when there is no primary desktop.
        for (ActiveRemoteSession session : sessions.values()) if (!session.closed && !session.companion) return -1;
        int selected = companionClipboardSubscriber;
        ActiveRemoteSession session = sessions.get(selected);
        return session != null && !session.closed && session.companion ? selected : -1;
    }

    private ClipboardSyncService.ClipboardHost clipboardTarget(int sessionId) {
        return new ClipboardSyncService.ClipboardHost() {
            public void sendClipboardPush(long seq, String text) { server.sendClipboardPush(sessionId, seq, text); }
            public void sendClipboardImagePush(long seq, byte[] png) { server.sendClipboardImagePush(sessionId, seq, png); }
        };
    }

    private void pollOwnedClipboard() {
        try {
            int owner = clipboardPollOwner();
            ActiveRemoteSession session = sessions.get(owner);
            if (session == null || session.closed) { lastClipboardPollOwner = -1; return; }
            if (lastClipboardPollOwner != owner) {
                clipboard.primeClipboard(); lastClipboardPollOwner = owner; return;
            }
            clipboard.pollAndroidClipboardOnce(clipboardTarget(owner), () -> clipboardPollOwner() == owner && sessions.get(owner) == session, sessionLifecycleLock);
        } catch (RuntimeException e) { System.err.println("OPALDESK_CLIPBOARD_POLL_ERR: " + e.getClass().getSimpleName()); }
    }

    private void sendClipboardSubscription(int sessionId, boolean active, String key) {
        server.sendCompanionControlEvent(sessionId, new SimpleJson.ObjectBuilder()
                .put("action", "clipboard_subscription").put("active", active).put("key", key).build()
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void updateClipboardSubscription(int sessionId, boolean enable, String key) {
        ActiveRemoteSession session;
        boolean subscribed = false;
        synchronized (sessionLifecycleLock) {
            session = sessions.get(sessionId);
            if (session == null || session.closed || !session.companion) return;
            int previous = companionClipboardSubscriber;
            String previousKey = companionClipboardKey;
            if (!enable) {
                if (previous == sessionId && (key.isEmpty() || key.equals(previousKey))) {
                    companionClipboardSubscriber = -1; companionClipboardKey = "";
                }
            } else if (sessions.values().stream().noneMatch(v -> !v.closed && !v.companion)) {
                companionClipboardSubscriber = sessionId;
                companionClipboardKey = key;
                subscribed = true;
                if (previous >= 0 && previous != sessionId) sendClipboardSubscription(previous, false, previousKey);
            }
            sendClipboardSubscription(sessionId, subscribed, key);
        }
        if (subscribed && clipboardPollOwner() == sessionId)
            clipboard.pushCurrentClipboard(clipboardTarget(sessionId), () -> clipboardPollOwner() == sessionId, sessionLifecycleLock);
    }

    static final class HeldKeyTarget {
        final int keyCode;
        final int windowId;
        final int displayId;
        final String uniqueId;
        final int width;
        final int height;
        final int taskId;

        HeldKeyTarget(int keyCode, int windowId, int displayId, String uniqueId, int width, int height, int taskId) {
            this.keyCode = keyCode;
            this.windowId = windowId;
            this.displayId = displayId;
            this.uniqueId = uniqueId != null ? uniqueId : "";
            this.width = width;
            this.height = height;
            this.taskId = taskId;
        }

        boolean matchesWindow(WindowSession ws) {
            return ws != null && ws.isLive() && ws.windowId == windowId && ws.displayId == displayId
                    && (taskId < 0 || ws.taskId == taskId) && uniqueId.equals(ws.vdUniqueId == null ? "" : ws.vdUniqueId);
        }
    }

    static final class ActiveRemoteSession {
        final int sessionId;
        final int sinkType;
        final boolean standalone;
        final boolean companion;
        final String appPackage;
        final String appActivity;
        final int appUserId;
        final String clientPlatform;
        final Object lock = new Object();
        final Object mediaTransitionLock = new Object();
        final Object inputStateLock = new Object();
        final SessionMediaQueue mediaQueue = new SessionMediaQueue();
        final io.github.lengsukq.opaldesk.daemon.input.InputBindingEngine.HeldState bindingHeldState =
                new io.github.lengsukq.opaldesk.daemon.input.InputBindingEngine.HeldState();

        volatile int width = 1920;
        volatile int height = 1080;
        volatile int dpi = 220;
        volatile int initialWidth = 1920;
        volatile int initialHeight = 1080;
        volatile int initialDpi = 220;
        volatile int dexWidth = 1920;
        volatile int dexHeight = 1080;
        volatile int dexDpi = 220;
        volatile int dexRequestedBitrateKbps = 0;
        volatile int displayMode = OpalCastProtocol.DISPLAY_MODE_DEX;
        volatile int mirrorSourceWidth = 1080;
        volatile int mirrorSourceHeight = 1920;
        volatile int mirrorSourceDpi = 420;
        volatile int mirrorRotation = 0;
        volatile String mirrorTargetUniqueId = "";
        volatile float fps = 60f;
        volatile float requestedNativeFps = 60f;
        volatile int bitrateKbps = 12_000;
        volatile int codecPref = RemoteStreamSink.CODEC_PREF_AUTO_HEVC;
        volatile int displayId = -1;
        volatile String vdUniqueId = "";
        volatile boolean vdTrusted = false;
        volatile VirtualDisplay vd;
        volatile RemoteStreamSink sink;
        volatile FileTransferReceiver fileReceiver;
        volatile long mouseDownTimeMs = 0L;
        volatile long touchDownTimeMs = 0L;
        volatile int mouseButtons = 0;
        // One synthesized mouse stream per display. An active drag owns it until release.
        int mouseOwner = 0;
        io.github.lengsukq.opaldesk.daemon.input.RemoteInputHitMap directMouseHit;
        boolean directMouseCancelled;
        final io.github.lengsukq.opaldesk.daemon.input.RemoteTouchSequence directTouch =
                new io.github.lengsukq.opaldesk.daemon.input.RemoteTouchSequence();
        long airMouseOwnerToken = 0L;
        volatile float lastMouseX = 0f;
        volatile float lastMouseY = 0f;
        volatile int mouseTargetDisplayId = -1;
        volatile String mouseTargetUniqueId = "";
        volatile int mouseTargetWidth = 0;
        volatile int mouseTargetHeight = 0;
        volatile int touchTargetDisplayId = -1;
        volatile String touchTargetUniqueId = "";
        volatile int touchTargetWidth = 0;
        volatile int touchTargetHeight = 0;
        final Map<Integer, HeldKeyTarget> heldKeys = new LinkedHashMap<>();
        final Map<Integer, float[]> activeTouchPointers = new LinkedHashMap<>();
        // Accessed under inputStateLock. No new touch sequence until the old target accepts CANCEL.
        boolean touchCancelPending;
        volatile int lastKeyMetaState = 0;
        final AtomicInteger lastImeShowSeq = new AtomicInteger(-1);
        final AtomicLong imeProbeGen = new AtomicLong(0L);
        volatile String lastPushedFullscreenTitle = "";
        volatile boolean audioRequested = false;
        volatile boolean closed = false;
        // Closing the transport and releasing its resources are separate transitions.
        private boolean resourceCleanupClaimed = false;
        private long geometryGeneration = 0;
        private int geometryTransitionDepth = 0;
        private io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot inputGeometry;
        volatile boolean setupComplete = false;
        int encoderRecoveryAttempts = 0;

        ActiveRemoteSession(
                int sessionId, int sinkType, boolean standalone, boolean companion,
                String pkg, String cls, int appUserId, String clientPlatform) {
            this.sessionId = sessionId;
            this.sinkType = sinkType;
            this.standalone = standalone;
            this.companion = companion;
            this.appPackage = pkg != null ? pkg : "";
            this.appActivity = cls != null ? cls : "";
            this.appUserId = Math.max(0, appUserId);
            this.clientPlatform = clientPlatform != null ? clientPlatform : "";
        }

        boolean isMirror() { return !standalone && !companion && displayMode == OpalCastProtocol.DISPLAY_MODE_MIRROR; }
        void beginGeometryTransition() {
            synchronized (inputStateLock) {
                synchronized (lock) {
                    geometryTransitionDepth++;
                    inputGeometry = null;
                }
            }
        }

        void endGeometryTransition() {
            synchronized (lock) {
                if (geometryTransitionDepth > 0) geometryTransitionDepth--;
            }
        }

        io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot readInputGeometry() {
            synchronized (lock) {
                if (closed || companion || geometryTransitionDepth != 0 || (sink != null && !sink.isActive())) return null;
                int id = inputTargetDisplayId();
                if (id < 0) return null;
                String uid = inputTargetUniqueId();
                int tw = inputTargetWidth(), th = inputTargetHeight();
                int rot = isMirror() ? mirrorRotation : 0;
                if (inputGeometry == null || !inputGeometry.matches(id, uid, width, height, tw, th, dpi, rot, fps)) {
                    inputGeometry = new io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot(
                            ++geometryGeneration, id, uid, width, height, tw, th, dpi, rot, fps);
                }
                return inputGeometry;
            }
        }

        boolean isInputGeometryCurrent(io.github.lengsukq.opaldesk.input.DisplayGeometrySnapshot snapshot) {
            return snapshot != null && snapshot == readInputGeometry();
        }
        boolean claimResourceCleanup() {
            synchronized (lock) {
                closed = true;
                if (resourceCleanupClaimed) return false;
                resourceCleanupClaimed = true;
                return true;
            }
        }

        HeldKeyTarget getHeldKeyTarget(int keyCode) {
            synchronized (inputStateLock) {
                return heldKeys.get(keyCode);
            }
        }

        void rememberHeldKeyTarget(HeldKeyTarget target) {
            synchronized (inputStateLock) {
                if (!closed) heldKeys.putIfAbsent(target.keyCode, target);
            }
        }

        void forgetHeldKeyTarget(int keyCode) {
            synchronized (inputStateLock) {
                heldKeys.remove(keyCode);
            }
        }
        int inputTargetDisplayId() { return isMirror() ? Display.DEFAULT_DISPLAY : displayId; }
        String inputTargetUniqueId() { return isMirror() ? mirrorTargetUniqueId : vdUniqueId; }
        int inputTargetWidth() { return isMirror() ? Math.max(2, mirrorSourceWidth) : Math.max(2, width); }
        int inputTargetHeight() { return isMirror() ? Math.max(2, mirrorSourceHeight) : Math.max(2, height); }
    }

    public interface DirectImeTextCommitter {
        boolean tryCommitText(String text, int expectedDisplayId, String expectedPkg, boolean rejectSelfPackage);
    }
    public interface NotificationActionConsumer { void accept(String op, String key, String replyText, int actionIndex); }
    public interface MediaActionConsumer { void accept(String op, long positionMs); }
    public interface CallActionConsumer { boolean dispatch(String op, String number, String smsText); }
    public interface InputActionConsumer { boolean dispatch(String actionId); }

    private final AndroidServices services;
    private final DaemonConfig config;
    private final CompositorEngine compositor;
    private final PerDisplayInputRouter inputRouter;
    private final ExternalMouseRouter mouseRouter;
    private final RemoteStreamServer server;
    private final GameStreamHost gameStreamHost;
    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "OpalCastWorker");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.atomic.AtomicBoolean uploadSweepPending = new java.util.concurrent.atomic.AtomicBoolean();
    private void scheduleUploadSweep() {
        if (!uploadSweepPending.compareAndSet(false, true)) return;
        try {
            fileIoWorker.execute(() -> {
                try {
                    for (ActiveRemoteSession session : sessions.values()) {
                        FileTransferReceiver receiver = session.fileReceiver;
                        if (receiver != null) receiver.expireIdleUploads();
                    }
                } finally { uploadSweepPending.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { uploadSweepPending.set(false); }
    }
    private final java.util.concurrent.ScheduledExecutorService clipboardPollWorker =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "OpalCastClipboardPoll"); t.setDaemon(true); return t;
            });
    private volatile int companionClipboardSubscriber = -1;
    // Guarded by sessionLifecycleLock, used for acknowledgements and stale unsubscriptions.
    private String companionClipboardKey = "";
    // Only the poll worker reads/writes this; route changes are checked again before sending.
    private int lastClipboardPollOwner = -1;
    private final ExecutorService fileIoWorker = new java.util.concurrent.ThreadPoolExecutor(
            4, 4, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(32), r -> {
        Thread t = new Thread(r, "OpalCastFileIo");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService apkInstallWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OpalCastApkInstall");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService imeWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OpalCastIme"); t.setDaemon(true); return t;
    });
    private final ExecutorService textAndClipboardWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OpalCastTextClip");
        t.setDaemon(true);
        return t;
    });

    private final ClipboardSyncService clipboard = new ClipboardSyncService();
    private final RemoteFileManager fileManager = new RemoteFileManager();
    private final HostShareOffers hostShareOffers = new HostShareOffers();
    private final RemoteApkInstaller apkInstaller = new RemoteApkInstaller();
    private final CompanionNotificationRelay notificationRelay;
    private final CompanionCallRelay callRelay;
    private final Object sessionLifecycleLock = new Object();
    private final Set<Integer> activeTransportSessionIds = new HashSet<>();
    private final Map<Integer, ActiveRemoteSession> sessions = new ConcurrentHashMap<>();
    private volatile byte[] lastMediaStatePayload = null;
    private volatile int desktopSessionId = -1;
    private volatile boolean localHostTextFieldFocused = false;
    private final RemoteMediaDevicesCoordinator mediaDevices;
    private final OpalCastAppCatalogBuilder appCatalog;
    private final OpalCastWifiUpgradeCoordinator wifiCoordinator;
    private final OpalCastStandaloneSessionHandler sessionHandler;
    private final OpalCastDisplayModeCoordinator displayModeCoordinator;
    private final InputBindingEngine inputBindingEngine;
    private final OpalCastInputAdapter inputAdapter;

    private volatile Runnable remoteStateChangeListener;
    private volatile Runnable syncRemoteImeCallback;
    private volatile DirectImeTextCommitter directImeCommitter;
    private volatile NotificationActionConsumer notificationActionConsumer;
    private volatile MediaActionConsumer mediaActionConsumer;
    private volatile CallActionConsumer callActionConsumer;
    private volatile InputActionConsumer inputActionConsumer;
    private volatile java.util.function.BooleanSupplier bridgeImeActiveSupplier = () -> false;

    public OpalCastCompositorBridge(
            AndroidServices services,
            DaemonConfig config,
            CompositorEngine compositor,
            AndroidDisplayDriver displayDriver,
            PerDisplayInputRouter inputRouter,
            ExternalMouseRouter mouseRouter) {
        this.services = services;
        this.config = config;
        this.compositor = compositor;
        this.inputRouter = inputRouter;
        this.mouseRouter = mouseRouter;
        TrustStoreManager trustStore = new TrustStoreManager(TRUST_FILE);
        String devName = (Build.MODEL != null && !Build.MODEL.trim().isEmpty())
                ? Build.MODEL.trim() : "Android Device";
        this.server = new RemoteStreamServer(this, trustStore, CERT_FILE, devName);
        this.mediaDevices = new RemoteMediaDevicesCoordinator(
                services, config, compositor, displayDriver, server, sessions, () -> desktopSessionId, worker,
                this::pushAudioSessionStates);
        this.gameStreamHost = new GameStreamHost(services, config, this::reserveGameStreamDesktop,
                mediaDevices::collectDexAppUids, this::notifyRemoteStateChanged);
        this.appCatalog = new OpalCastAppCatalogBuilder(services, config, displayDriver);
        this.fileManager.setAppStorageStatsProvider(
                RemoteFileManager.createDefaultAppStorageProvider(appCatalog::resolveCachedHostAppLabel));
        this.notificationRelay = new CompanionNotificationRelay(new CompanionNotificationRelay.OutboundSender() {
            @Override public void sendNotificationEventToSession(int sessionId, byte[] jsonUtf8) {
                server.sendNotificationEvent(sessionId, jsonUtf8);
            }
            @Override public void broadcastNotificationEvent(byte[] jsonUtf8) {
                server.broadcastNotificationEvent(jsonUtf8);
            }
        });
        this.callRelay = new CompanionCallRelay(new CompanionCallRelay.OutboundSender() {
            @Override public void sendCallStateToSession(int sessionId, byte[] jsonUtf8) {
                server.sendCallState(sessionId, jsonUtf8);
            }
            @Override public void broadcastCallState(byte[] jsonUtf8) {
                server.broadcastCallState(jsonUtf8);
            }
        });
        this.wifiCoordinator = new OpalCastWifiUpgradeCoordinator(
                config, trustStore, server, new HotspotController(), sessions,
                () -> desktopSessionId, this::getActiveDesktopDisplayId,
                this::getActiveStandalonePackagesCsv, this::notifyRemoteStateChanged);
        this.sessionHandler = new OpalCastStandaloneSessionHandler(
                services, config, compositor, displayDriver, inputRouter, mouseRouter,
                server, mediaDevices, fileManager, sessions, () -> desktopSessionId,
                () -> localHostTextFieldFocused, this::isBridgeImeActive,
                new OpalCastStandaloneSessionHandler.SessionCallbacks() {
                    @Override public boolean isSessionStillAlive(int sid) {
                        synchronized (sessionLifecycleLock) {
                            return activeTransportSessionIds.contains(sid);
                        }
                    }
                    @Override public boolean commitSessionIfAlive(int sid, ActiveRemoteSession session) {
                        synchronized (sessionLifecycleLock) {
                            if (!activeTransportSessionIds.contains(sid)) {
                                if (session != null) session.closed = true;
                                return false;
                            }
                            sessions.put(sid, session);
                            if (!session.companion) {
                                int previous = companionClipboardSubscriber;
                                String previousKey = companionClipboardKey;
                                companionClipboardSubscriber = -1;
                                companionClipboardKey = "";
                                if (previous >= 0) sendClipboardSubscription(previous, false, previousKey);
                            }
                            if (!session.standalone && !session.companion) {
                                desktopSessionId = sid;
                            }
                            return true;
                        }
                    }
                    @Override public void onSyncRemoteImeImmediate() {
                        Runnable cb = syncRemoteImeCallback;
                        if (cb != null) {
                            try { cb.run(); } catch (RuntimeException ignored) {}
                        }
                    }
                    @Override public void onRegisterMirrorListener() { displayModeCoordinator.registerMirrorDisplayListener(); }
                    @Override public void onUnregisterMirrorListener() { displayModeCoordinator.unregisterMirrorDisplayListener(); }
                    @Override public void onRefreshHostTopApp() { refreshHostTopAppIfChanged(); }
                    @Override public void onPushDeviceState(ActiveRemoteSession s) { pushDeviceState(s); }
                    @Override public void onPushCompanionSnapshots(int sid, boolean reqSync) {
                        pushCachedCompanionSnapshotsToSession(sid, reqSync);
                    }
                    @Override public void onCompositorWindowsChanged() {
                        OpalCastCompositorBridge.this.onCompositorWindowsChanged();
                    }
                    @Override public void onRemoteStateChanged() { notifyRemoteStateChanged(); }
                    @Override public void onEncoderFailed(ActiveRemoteSession s) {
                        s.mediaQueue.submit(worker, () -> displayModeCoordinator.recoverFailedEncoder(s));
                    }
                });
        this.displayModeCoordinator = new OpalCastDisplayModeCoordinator(
                services, config, mouseRouter, server, mediaDevices, sessions,
                () -> desktopSessionId, this::isBridgeImeActive, worker,
                this::pushDeviceState, this::notifyRemoteStateChanged, sessionHandler);
        this.inputBindingEngine = new InputBindingEngine();
        if (config != null) {
            try {
                this.inputBindingEngine.setRulesFromJson(config.getInputBindingsJson());
            } catch (RuntimeException ignored) {}
        }
        this.inputAdapter = new OpalCastInputAdapter(
                services, compositor, displayDriver, inputRouter, inputBindingEngine, server, mediaDevices, sessions,
                () -> desktopSessionId, () -> localHostTextFieldFocused, this::isBridgeImeActive,
                worker, this::pushDeviceState, this::notifyRemoteStateChanged,
                displayModeCoordinator::switchDesktopDisplayMode,
                actionId -> {
                    InputActionConsumer consumer = this.inputActionConsumer;
                    return consumer != null && consumer.dispatch(actionId);
                });
        this.displayModeCoordinator.setReleaseHeldInputConsumer(
                s -> inputAdapter.releaseSessionHeldInput(s, false));
        if (this.inputRouter != null) {
            this.inputRouter.setInjectStatusListener(newStatus -> worker.execute(() -> {
                for (ActiveRemoteSession s : new ArrayList<>(sessions.values())) {
                    if (s != null && !s.closed) pushDeviceState(s);
                }
                notifyRemoteStateChanged();
            }));
        }
        clipboardPollWorker.scheduleWithFixedDelay(this::pollOwnedClipboard, 750L, 1000L,
                java.util.concurrent.TimeUnit.MILLISECONDS);
        clipboardPollWorker.scheduleWithFixedDelay(this::scheduleUploadSweep, 15L, 15L,
                java.util.concurrent.TimeUnit.SECONDS);
    }

    public void setLocalHostTextFieldFocused(boolean focused) { this.localHostTextFieldFocused = focused; }

    public void setSyncRemoteImeCallback(Runnable callback) { this.syncRemoteImeCallback = callback; }

    public void setPairingEventConsumer(Consumer<String> consumer) {
        if (consumer == null) {
            server.setPairingChangeListener(null);
            return;
        }
        server.setPairingChangeListener((PairingApprovalCoordinator.PendingRequest req) ->
                consumer.accept(req != null ? req.toJson() : ""));
    }

    public void setRemoteStateChangeListener(Runnable listener) { this.remoteStateChangeListener = listener; }
    public void setDirectImeTextCommitter(DirectImeTextCommitter committer) { this.directImeCommitter = committer; }

    public void setNotificationActionConsumer(NotificationActionConsumer consumer) {
        this.notificationActionConsumer = consumer;
        this.notificationRelay.setActionForwarder(consumer != null ? consumer::accept : null);
    }

    public void setMediaActionConsumer(MediaActionConsumer consumer) { this.mediaActionConsumer = consumer; }

    public void setCallActionConsumer(CallActionConsumer consumer) {
        this.callActionConsumer = consumer;
        this.callRelay.setActionDispatcher(consumer != null ? consumer::dispatch : null);
    }

    public void setInputActionConsumer(InputActionConsumer consumer) { this.inputActionConsumer = consumer; }

    public void setBridgeImeActiveSupplier(java.util.function.BooleanSupplier supplier) {
        this.bridgeImeActiveSupplier = supplier != null ? supplier : () -> false;
    }

    public void onNotificationsSyncedFromHelper(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return;
        worker.execute(() -> notificationRelay.onNotificationsSyncedFromHelper(rawJson));
    }

    public void onCallStateSyncedFromHelper(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return;
        worker.execute(() -> callRelay.onCallStateSyncedFromHelper(rawJson));
    }

    public String triggerHotspotForBleClient(String clientId, String nonceHex, String hmacHex) {
        return wifiCoordinator.triggerHotspotForBleClient(clientId, nonceHex, hmacHex);
    }

    public void onMediaStateSyncedFromHelper(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return;
        worker.execute(() -> {
            try {
                OpalCastProtocol.MediaStateMsg msg =
                        OpalCastProtocol.decodeMediaState(rawJson.getBytes(StandardCharsets.UTF_8));
                byte[] normalized = OpalCastProtocol.encodeMediaState(msg);
                lastMediaStatePayload = normalized;
                server.broadcastMediaState(normalized);
            } catch (OpalCastProtocol.ProtocolException | RuntimeException e) {
                System.err.println("OPALDESK_MEDIA_SYNC_WARN: " + e.getMessage());
            }
        });
    }

    public boolean hasDesktopOrCompanionSession() {
        return hasActiveDesktopSession() || server.hasCompanionSession();
    }

    public void refreshHostTopAppIfChanged() {
        if (!hasDesktopOrCompanionSession()) return;
        if (!appCatalog.refreshHostTopAppIfChanged()) return;
        for (int sid : server.getDesktopAndCompanionSessionIds()) {
            ActiveRemoteSession s = sessions.get(sid);
            if (s != null && !s.closed) pushDeviceState(s);
        }
    }

    private void pushCachedCompanionSnapshotsToSession(int sessionId, boolean requestSyncIfEmpty) {
        if (requestSyncIfEmpty) {
            notificationRelay.pushInitialSnapshotOrRequestSync(sessionId);
        } else {
            notificationRelay.pushCachedSnapshotToSession(sessionId);
        }
        pushCachedMediaStateOnly(sessionId);
        callRelay.pushCachedCallStateToSession(sessionId, true);
    }

    private void pushCachedMediaStateOnly(int sessionId) {
        byte[] media = lastMediaStatePayload;
        if (media != null && media.length > 0) server.sendMediaState(sessionId, media);
    }

    private boolean isBridgeImeActive() {
        java.util.function.BooleanSupplier sup = this.bridgeImeActiveSupplier;
        return sup != null && sup.getAsBoolean();
    }

    private void notifyRemoteStateChanged() {
        Runnable r = remoteStateChangeListener;
        if (r != null) {
            try { r.run(); } catch (RuntimeException ignored) {}
        }
    }

    public String getTrustedPeersJson() { return server.getTrustedPeersJson(); }
    public boolean revokeTrustedClient(String clientId) { return server.revokeTrustedClient(clientId); }
    public String getPendingPairingJson() { return server.getPendingPairingJson(); }
    public boolean respondToPairing(String requestId, int decision) { return server.respondToPairing(requestId, decision); }
    public boolean respondToPairing(String requestId, int decision, String qrProof) {
        return server.respondToPairing(requestId, decision, qrProof);
    }
    public String findReversePairingJson(String proof) { return server.findReversePairingJson(proof); }
    public void start() { server.startUsbListener(); }

    /** This operation is reachable only via the existing authenticated local Binder. */
    public String gameStreamStateJson() {
        try {
            var result = new org.json.JSONObject();
            result.put("available", io.github.lengsukq.opaldesk.daemon.stream.gamestream.GameStreamNativeLibrary.isPackaged());
            result.put("enabled", gameStreamHost.isEnabled());
            result.put("active", gameStreamHost.active());
            result.put("playing", gameStreamHost.isPlaying());
            result.put("stats", gameStreamHost.stats());
            result.put("address", gameStreamHost.bindAddress());
            result.put("discovered", gameStreamHost.discovered());
            result.put("hevc", gameStreamHost.hevcPixels() > 0);
            var limits = gameStreamHost.limits();
            result.put("maxWidth", limits.maxWidth);
            result.put("maxHeight", limits.maxHeight);
            result.put("maxFps", limits.maxFps);
            var request = gameStreamHost.pending();
            if (request != null) {
                var pending = new org.json.JSONObject();
                pending.put("id", request.requestId);
                pending.put("peer", request.peer);
                pending.put("fingerprint", request.clientFingerprint);
                result.put("pending", pending);
            }
            var pins = new org.json.JSONArray();
            for (String pin : gameStreamHost.pins()) pins.put(pin);
            result.put("pins", pins);
            return result.toString();
        } catch (Exception ignored) { return "{}"; }
    }

    public String gameStreamCommand(int op, String id, String pin) {
        try {
            switch (op) {
                case 1: {
                    GameStreamLanDiscovery.Endpoint endpoint = null;
                    for (int attempt = 0; attempt < 4 && endpoint == null; attempt++) {
                        endpoint = GameStreamLanDiscovery.selectEndpoint();
                        if (endpoint == null) android.os.SystemClock.sleep(150);
                    }
                    if (endpoint == null) return "lan_unavailable";
                    return gameStreamHost.enable(endpoint.address, endpoint.prefix) ? "" : "unavailable";
                }
                case 2: gameStreamHost.disable(); return "";
                case 3: return gameStreamHost.approve(id, pin) ? "" : "expired";
                case 4: return gameStreamHost.reject(id) ? "" : "expired";
                case 5: return gameStreamHost.disconnect() ? "" : "unavailable";
                case 6: return gameStreamHost.revoke(id) ? "" : "unavailable";
                default: return "invalid";
            }
        } catch (Exception | LinkageError error) {
            System.err.println("OPALDESK_GAMESTREAM_COMMAND_FAILED op=" + op + " " + error.getClass().getSimpleName());
            return "unavailable";
        }
    }

    /** Authenticated Moonlight host uses the same exclusive registry and DeX lifecycle. */
    private GameStreamDesktopResources reserveGameStreamDesktop() {
        final var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        long desktopToken = ownership.reserveMoonlight();
        if (desktopToken == 0) return null;
        long lease = server.acquireGameStreamLease();
        if (lease == 0) {
            ownership.releaseMoonlight(desktopToken);
            return null;
        }
        try {
            mediaDevices.stopAudio();
            GameStreamDesktopResources desktop = new GameStreamDesktopResources(server, services, config, sessionHandler,
                    inputRouter, bridgeImeActiveSupplier, lease, desktopToken, compositor, inputBindingEngine);
            desktop.setTextCommitter(() -> directImeCommitter);
            return desktop;
        } catch (RuntimeException failure) {
            server.releaseGameStreamLease(lease);
            ownership.releaseMoonlight(desktopToken);
            throw failure;
        }
    }

    public void shutdown() {
        fileManager.cancelAllPulls();
        hostShareOffers.close();
        companionClipboardSubscriber = -1;
        clipboardPollWorker.shutdownNow();
        gameStreamHost.close();
        displayModeCoordinator.unregisterMirrorDisplayListener();
        inputAdapter.shutdown();
        wifiCoordinator.shutdown();
        imeWorker.shutdownNow();
        textAndClipboardWorker.shutdownNow();
        // Queued file tasks must run their finally blocks to release admitted leases.
        fileIoWorker.shutdown();
        apkInstallWorker.shutdown();
        mediaDevices.shutdown();
        if (mouseRouter != null) mouseRouter.releaseToLocal();
        List<ActiveRemoteSession> openSessions;
        synchronized (sessionLifecycleLock) {
            activeTransportSessionIds.clear();
            openSessions = new ArrayList<>(sessions.values());
            sessions.clear();
            desktopSessionId = -1;
            localHostTextFieldFocused = false;
        }
        for (ActiveRemoteSession s : openSessions) {
            if (s != null) {
                synchronized (s.inputStateLock) { s.closed = true; }
                s.mediaQueue.close();
                inputAdapter.releaseSessionHeldInput(s, true);
                sessionHandler.closeSessionResources(s);
            }
        }
        inputBindingEngine.clearActiveHeldState();
        server.shutdown();
    }

    public RemoteStatusSnapshot getStatusSnapshot() {
        RemoteStatusSnapshot base=wifiCoordinator.getStatusSnapshot();
        var g=gameStreamHost.geometry();
        if(g==null)return base;
        // Keep OpalCast connected/sink semantics separate; publish the actual
        // negotiated Moonlight canvas via the existing status fields.
        return new RemoteStatusSnapshot(base.connected,base.sinkType,base.peerName,
                g.width,g.height,g.fps*100,base.bitrateKbps,base.wifiEnabled,base.wifiPort,
                base.certFingerprint,base.activeSessionPermanent,base.trustedCount,base.lanIp,
                g.displayId,base.usbTetherIp,base.usbTetherInterface,base.tlsBindScope,base.standalonePackagesCsv);
    }
    public String getPublicIpv6Invite() { return server.getPublicIpv6Invite(); }

    public RemoteStreamServer.WifiConfigStatus configureWifi(boolean enable, int port) {
        return configureWifi(enable, port, BridgeProtocol.TLS_BIND_SCOPE_ALL);
    }

    public RemoteStreamServer.WifiConfigStatus configureWifi(boolean enable, int port, int bindScope) {
        return wifiCoordinator.configureWifi(enable, port, bindScope);
    }

    public RemoteStreamServer.UsbReverseConfig openUsbReverse() {
        if (server.hasActiveSession() || isGameStreamActive() || isGameStreamEnabled()) return null;
        return server.openUsbReverse();
    }

    public boolean closeUsbReverse(String secret) {
        return server.closeUsbReverse(secret);
    }

    public int usbReverseState(String secret) { return server.usbReverseState(secret); }

    public void installPublicIpv6Plugin(java.io.InputStream source) throws java.io.IOException, java.security.GeneralSecurityException {
        server.installPublicIpv6Plugin(source);
        notifyRemoteStateChanged();
    }

    public void uninstallPublicIpv6Plugin() throws java.io.IOException, java.security.GeneralSecurityException {
        server.uninstallPublicIpv6Plugin();
        notifyRemoteStateChanged();
    }

    public void disconnectActiveClient() {
        gameStreamHost.disconnect();
        server.disconnectActiveClient("user_requested");
    }

    public void disconnectDesktopSession(String reason) {
        if ("helper_process_died".equals(reason)) gameStreamHost.disable();
        else gameStreamHost.disconnect();
        int sid = desktopSessionId;
        if (sid > 0) {
            server.disconnectSession(sid, (reason != null && !reason.isEmpty()) ? reason : "desktop_teardown");
        }
    }

    public void onHostScreenPowerChanged() {
        for (ActiveRemoteSession s : new ArrayList<>(sessions.values())) {
            if (s != null && !s.closed && !s.companion) {
                pushDeviceState(s);
            }
        }
    }

    public boolean reconfigureActiveDesktop(int reqW, int reqH, float reqFps) {
        if (gameStreamHost.active()) return false; // client owns geometry until reconnect
        return displayModeCoordinator.reconfigureActiveDesktop(reqW, reqH, reqFps);
    }

    public boolean hasActiveDesktopSession() {
        if (gameStreamHost.active()) return true;
        int sid = desktopSessionId;
        ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        return s != null && !s.closed;
    }

    public boolean hasAnyActiveSession() {
        if (gameStreamHost.active()) return true;
        for (ActiveRemoteSession s : sessions.values()) {
            if (s != null && !s.closed && !s.companion) return true;
        }
        return false;
    }

    public boolean hasActiveMirrorSession() {
        for (ActiveRemoteSession s : sessions.values()) {
            if (s != null && !s.closed && s.isMirror()) return true;
        }
        return false;
    }

    /**
     * Returns whether any active session should route text input through {@code OpalDeskImeService}.
     * Non-blackout Mirror sessions leave the phone's own IME intact on Display 0; enabling blackout
     * routes Mirror typing through the bridge IME cleanly.
     */
    public boolean hasAnyRemoteImeRoutedSession() {
        boolean hostScreenOff = (services != null && services.isHostScreenOff());
        for (ActiveRemoteSession s : sessions.values()) {
            if (s == null || s.closed || s.companion) continue;
            if (s.standalone || !s.isMirror() || hostScreenOff) {
                return true;
            }
        }
        return false;
    }

    public Set<String> getActiveStandalonePackages() {
        Set<String> pkgs = new LinkedHashSet<>();
        for (ActiveRemoteSession s : sessions.values()) {
            if (s != null && !s.closed && s.standalone && s.appPackage != null && !s.appPackage.isEmpty()) {
                pkgs.add(s.appPackage);
            }
        }
        return pkgs;
    }

    String getActiveStandalonePackagesCsv() {
        Set<String> pkgs = getActiveStandalonePackages();
        if (pkgs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String pkg : pkgs) {
            if (sb.length() > 0) sb.append(',');
            sb.append(pkg);
        }
        return sb.toString();
    }

    public void syncRemoteDisplayImePolicies() {
        if (services == null || config == null) return;
        int mode = config.getDexImeDisplayMode();
        boolean muteHost = config.isMuteHostImeOnCast();
        boolean bridgeImeActive = isBridgeImeActive();
        boolean lockedSystemIme = ImeDisplayPolicyResolver.hasLockedSystemIme(config);
        for (ActiveRemoteSession s : new ArrayList<>(sessions.values())) {
            if (s == null || s.closed || s.companion || s.isMirror() || s.displayId <= 0) continue;
            int policy = ImeDisplayPolicyResolver.resolveRemoteOuterDisplayImePolicy(
                    mode, muteHost, s.vdTrusted, bridgeImeActive, lockedSystemIme);
            boolean ok = services.setDisplayImePolicy(s.displayId, policy);
            System.out.println("OPALDESK_REMOTE_VD_IME_POLICY sid=" + s.sessionId
                    + " displayId=" + s.displayId + " policy=" + policy
                    + " trusted=" + s.vdTrusted + " bridgeIme=" + bridgeImeActive + " ok=" + ok);
        }
    }

    public int getActiveDesktopDisplayId() {
        int moonlightDisplay = gameStreamHost.displayId();
        if (moonlightDisplay > 0) return moonlightDisplay;
        int sid = desktopSessionId;
        ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        return (s != null && !s.closed && !s.isMirror()) ? s.displayId : -1;
    }

    public void sendDesktopImeRequest(boolean show, int inputType) {
        int sid = desktopSessionId;
        ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        if (s != null && !s.closed) server.sendImeRequest(sid, show, inputType);
    }

    public boolean onBridgeImeShowRequested(int imeDisplayId, String pkg, int rawInputType) {
        return inputAdapter.onBridgeImeShowRequested(imeDisplayId, pkg, rawInputType);
    }

    public boolean onBridgeImeHideRequested(int imeDisplayId, String pkg) {
        return inputAdapter.onBridgeImeHideRequested(imeDisplayId, pkg);
    }

    public float getActiveNativeFps() {
        var g=gameStreamHost.geometry();
        if(g!=null)return g.fps;
        int sid = desktopSessionId;
        ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        return (s != null && !s.closed && s.requestedNativeFps > 0f) ? s.requestedNativeFps : 60f;
    }

    public void applyTargetFpsIfActive(int targetFps) {
        int sid = desktopSessionId;
        ActiveRemoteSession s = (sid > 0) ? sessions.get(sid) : null;
        if (s == null || s.closed) return;
        float nextFps = (targetFps > 0) ? (float) targetFps : s.requestedNativeFps;
        if (Math.abs(nextFps - s.fps) < 0.5f) return;
        reconfigureActiveDesktop(0, 0, nextFps);
    }

    public boolean injectHostTrackpadEvent(
            int action, float x, float y, float hScroll, float vScroll, int buttonState) {
        return inputAdapter.injectHostTrackpadEvent(action, x, y, hScroll, vScroll, buttonState);
    }

    public boolean injectHostTrackpadEvent(
            int action, float x, float y, float hScroll, float vScroll, int buttonState, int expectedDisplayId, long airToken) {
        return inputAdapter.injectHostTrackpadEvent(action, x, y, hScroll, vScroll, buttonState, expectedDisplayId, airToken);
    }

    public InputBindingEngine getInputBindingEngine() {
        return inputBindingEngine;
    }

    public void reloadInputBindings(String rulesJson) {
        inputBindingEngine.setRulesFromJson(rulesJson);
    }

    public void setInputBindingCaptureMode(boolean active) {
        inputBindingEngine.setCaptureMode(active);
    }

    public boolean isInputBindingCaptureMode() {
        return inputBindingEngine.isCaptureMode();
    }

    public String pollLastCapturedInputEventJson() {
        String captured = inputBindingEngine.pollLastCapturedEventJson();
        return captured != null ? captured : "";
    }

    public boolean executeInputBindingAction(String actionId) {
        int sid = desktopSessionId;
        return inputAdapter.executeInputBindingAction(actionId, sid > 0 ? sessions.get(sid) : null);
    }

    // ---- RemoteStreamServer.SessionListener ----

    @Override
    public void onSessionConnected(
            int sessionId, int sinkType, String clientId, String clientName, OpalCastProtocol.HelloMsg hello) {
        final boolean desktopAdmission = hello == null || (!hello.isCompanion() && !hello.isAppCatalog());
        final var ownership = io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE;
        if (desktopAdmission && !ownership.reserveRemote(sessionId, hello == null || !hello.isStandaloneApp())) {
            System.out.println("OPALDESK_DESKTOP_ADMISSION_DENIED remote sid=" + sessionId);
            server.disconnectSession(sessionId, "desktop_session_busy");
            return;
        }
        synchronized (sessionLifecycleLock) {
            activeTransportSessionIds.add(sessionId);
        }
        if (hello == null || !hello.isCompanion()) {
            wifiCoordinator.onSessionConnected();
        }
        // The transport reader must not dispatch business frames before setup commits.
        // Run on its own transport thread (not the shared compositor/input worker).
        Runnable setup = () -> {
            try {
                if (!server.beginOpalCastSetup(sessionId)) return;
                try {
                    if (desktopAdmission && !ownership.awaitRemotePredecessor(sessionId, 8000)) {
                        server.disconnectSession(sessionId, "desktop_handoff_timeout");
                        return;
                    }
                    sessionHandler.setupSession(sessionId, sinkType, hello);
                } finally {
                    server.finishOpalCastSetup(sessionId);
                }
            } finally {
                if (desktopAdmission) ownership.finishRemoteSetup(sessionId);
            }
        };
        setup.run();
    }

    @Override
    public void onSessionDisconnected(int sessionId, int sinkType, String sessionRole, String reason) {
        fileManager.disconnectPulls(sessionId);
        hostShareOffers.disconnect(sessionId);
        ActiveRemoteSession s;
        boolean wasDesktop;
        boolean noSessionsRemain;
        synchronized (sessionLifecycleLock) {
            // A transport rejected before admission must not run desktop/global cleanup.
            if (!activeTransportSessionIds.remove(sessionId) && !sessions.containsKey(sessionId)) return;
            s = sessions.remove(sessionId);
            if (companionClipboardSubscriber == sessionId) { companionClipboardSubscriber = -1; companionClipboardKey = ""; }
            wasDesktop = (sessionId == desktopSessionId);
            if (wasDesktop) {
                desktopSessionId = -1;
                localHostTextFieldFocused = false;
            }
            noSessionsRemain = sessions.isEmpty();
        }
        boolean wasCompanion = (s != null && s.companion)
                || OpalCastProtocol.SESSION_ROLE_COMPANION.equalsIgnoreCase(sessionRole);
        if (s != null) {
            synchronized (s.inputStateLock) { s.closed = true; }
            s.mediaQueue.close();
            inputAdapter.releaseSessionHeldInput(s, noSessionsRemain);
        }
        mediaDevices.onSessionDisconnected(sessionId);
        if (wasDesktop) {
            displayModeCoordinator.unregisterMirrorDisplayListener();
            if (mouseRouter != null) mouseRouter.releaseToLocal();
            if (services != null && services.isHostScreenOff()) {
                services.setPrimaryPhysicalDisplayPower(true);
            }
        }
        if (s != null) {
            sessionHandler.closeSessionResources(s);
            if (!wasCompanion) {
                final boolean wasStandalone = s.standalone;
                worker.execute(() -> {
                    mediaDevices.reconcileAudioOwner();
                    if (wasStandalone) onCompositorWindowsChanged();
                });
            }
        }
        if (noSessionsRemain) {
            inputBindingEngine.clearActiveHeldState();
        }
        if (!hasAnyActiveSession()) {
            if (services != null && services.isHostScreenOff()) {
                services.setPrimaryPhysicalDisplayPower(true);
            }
            wifiCoordinator.onAllSessionsDisconnected();
        }
        io.github.lengsukq.opaldesk.daemon.compositor.DesktopOwnership.INSTANCE.finishRemoteDisconnect(sessionId);
        if (!wasCompanion) notifyRemoteStateChanged();
    }

    @Override
    public void onResizeConfig(int sessionId, OpalCastProtocol.ResizeConfig cfg) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s == null || s.companion || cfg == null) return;
        s.mediaQueue.submit(worker, () -> displayModeCoordinator.reconfigureSession(s, cfg));
    }

    @Override
    public void onRequestIdr(int sessionId) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s != null && !s.companion && s.sink != null) s.sink.requestKeyFrame();
    }

    @Override
    public void onAv1DecodeFailed(int sessionId) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s == null || s.companion) return;
        s.mediaQueue.submit(worker, () -> displayModeCoordinator.downgradeAv1Session(s));
    }

    @Override
    public void onMouseEvent(int sessionId, OpalCastProtocol.MouseEventMsg msg) {
        inputAdapter.handleMouseEvent(sessions.get(sessionId), msg);
    }

    @Override
    public void onTouchEvent(int sessionId, OpalCastProtocol.TouchEventMsg msg) {
        inputAdapter.handleTouchEvent(sessions.get(sessionId), msg);
    }

    @Override
    public void onKeyEvent(int sessionId, OpalCastProtocol.KeyEventMsg msg) {
        inputAdapter.handleKeyEvent(sessions.get(sessionId), msg);
    }

    @Override
    public void onTextEvent(int sessionId, OpalCastProtocol.TextEventMsg msg) {
        if (msg == null) return;
        ExecutorService target = msg.mode == OpalCastProtocol.TEXT_MODE_COMMIT_PASTE ? imeWorker : textAndClipboardWorker;
        target.execute(() -> {
            ActiveRemoteSession s = sessions.get(sessionId);
            if (s == null || s.closed) return;
            if (msg.mode == OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY && (!s.companion || clipboardPollOwner() != sessionId)) return;
            if (s.companion && msg.mode != OpalCastProtocol.TEXT_MODE_SET_CLIPBOARD_ONLY && msg.mode != OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY) return;
            if (!s.companion && msg.mode == OpalCastProtocol.TEXT_MODE_COMMIT_PASTE
                    && msg.text != null && !msg.text.isEmpty()
                    && tryDirectImeCommitForSession(s, msg.text)) {
                return;
            }
            if (msg.mode == OpalCastProtocol.TEXT_MODE_COMMIT_PASTE) {
                clipboard.pasteText(msg.text, () -> { if (canWriteClipboard(sessionId, s, msg.mode)) sessionHandler.triggerPasteKey(s); },
                        () -> canWriteClipboard(sessionId, s, msg.mode), sessionLifecycleLock);
            } else if (msg.mode == OpalCastProtocol.TEXT_MODE_SET_CLIPBOARD_ONLY || msg.mode == OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY) {
                clipboard.writeText(msg.text, () -> canWriteClipboard(sessionId, s, msg.mode), sessionLifecycleLock);
            }
        });
    }

    private boolean tryDirectImeCommitForSession(ActiveRemoteSession s, String text) {
        DirectImeTextCommitter committer = this.directImeCommitter;
        if (committer == null) return false;
        if (s.standalone) {
            return s.displayId > 0 && committer.tryCommitText(text, s.displayId, s.appPackage, true);
        }
        if (s.isMirror()) {
            if (services == null || !services.isHostScreenOff()) return false;
            return committer.tryCommitText(text, Display.DEFAULT_DISPLAY, "", false);
        }
        if (localHostTextFieldFocused) {
            return committer.tryCommitText(text, s.displayId, BridgeBuildConfig.HELPER_PACKAGE, false);
        }
        WindowSession focused = (compositor != null) ? compositor.getFocusedLiveWindow() : null;
        if (focused != null && focused.isLive() && focused.displayId > 0) {
            return committer.tryCommitText(text, focused.displayId, focused.pkg, true);
        }
        return s.displayId > 0 && committer.tryCommitText(text, s.displayId, "", false);
    }

    @Override
    public void onImageClipboardEvent(int sessionId, OpalCastProtocol.ImageClipboardEventMsg msg) {
        if (msg == null) return;
        ExecutorService target = msg.mode == OpalCastProtocol.TEXT_MODE_COMMIT_PASTE ? imeWorker : textAndClipboardWorker;
        target.execute(() -> {
            ActiveRemoteSession s = sessions.get(sessionId);
            if (s != null && !s.closed) {
                if (msg.mode == OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY && (!s.companion || clipboardPollOwner() != sessionId)) return;
                if (s.companion && msg.mode != OpalCastProtocol.TEXT_MODE_SET_CLIPBOARD_ONLY && msg.mode != OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY) return;
                if (msg.mode != OpalCastProtocol.TEXT_MODE_COMMIT_PASTE && msg.mode != OpalCastProtocol.TEXT_MODE_SET_CLIPBOARD_ONLY && msg.mode != OpalCastProtocol.TEXT_MODE_AUTO_CLIPBOARD_ONLY) return;
                if (clipboard.writeImage(msg.pngData, () -> canWriteClipboard(sessionId, s, msg.mode), sessionLifecycleLock)
                        && msg.mode == OpalCastProtocol.TEXT_MODE_COMMIT_PASTE) {
                    android.os.SystemClock.sleep(40L);
                    sessionHandler.triggerPasteKey(s);
                }
            }
        });
    }

    @Override
    public void onSystemAction(int sessionId, OpalCastProtocol.SystemActionMsg msg) {
        inputAdapter.handleSystemAction(sessionId, sessions.get(sessionId), msg);
    }

    @Override
    public void onFileTransferChunk(int sessionId, OpalCastProtocol.FileTransferChunkMsg msg) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s != null && s.fileReceiver != null) s.fileReceiver.handleFileTransferChunk(msg);
    }

    @Override
    public void onListApps(int sessionId) {
        worker.execute(() -> server.sendAppList(sessionId, new OpalCastProtocol.AppListMsg(appCatalog.queryInstalledApps())));
    }

    @Override
    public void onWindowAction(int sessionId, OpalCastProtocol.WindowActionMsg msg) {
        if (msg == null || msg.action.isEmpty()) return;
        String act = msg.action.toLowerCase(Locale.ROOT);
        if ("launch".equals(act) || "focus".equals(act) || "open".equals(act)) {
            if (!msg.pkg.isEmpty()) {
                compositor.openOrFocusWindow(msg.pkg, msg.cls, msg.userId, 0, 0, 0, 0);
            }
        } else if ("close_all".equals(act)) {
            compositor.closeAllWindows(true);
        } else {
            inputAdapter.executeInputBindingAction(act, sessions.get(sessionId));
        }
    }

    @Override public void onMicConfig(int sessionId, OpalCastProtocol.MicConfigMsg msg) {
        if (msg != null) worker.execute(() -> mediaDevices.handleMicConfig(sessionId, msg));
    }
    @Override public void onMicFrame(int sessionId, byte[] pcmData, long timestampUs) {
        mediaDevices.feedMicFrame(sessionId, pcmData);
    }
    @Override public void onCameraConfig(int sessionId, OpalCastProtocol.CameraConfigMsg msg) {
        if (msg != null) worker.execute(() -> mediaDevices.handleCameraConfig(sessionId, msg));
    }
    @Override public void onCameraFrame(int sessionId, byte[] jpegData, long timestampUs) {
        mediaDevices.feedCameraFrame(sessionId, jpegData);
    }

    @Override
    public void onNotificationAction(int sessionId, OpalCastProtocol.NotificationActionMsg msg) {
        if (msg == null || msg.op.isEmpty()) return;
        String op = msg.op.toLowerCase(Locale.ROOT);
        if ("clipboard_subscribe".equals(op) || "clipboard_unsubscribe".equals(op)) {
            if (msg.key.length() <= 64) textAndClipboardWorker.execute(() -> updateClipboardSubscription(sessionId, "clipboard_subscribe".equals(op), msg.key));
            return;
        }
        if ("share_ready".equals(op)) {
            ActiveRemoteSession s = sessions.get(sessionId);
            String name = server.companionPeerName(sessionId);
            if (s != null && !s.closed && s.companion && name != null) {
                hostShareOffers.register(sessionId, name);
                if (s.closed || server.companionPeerName(sessionId) == null) hostShareOffers.disconnect(sessionId);
            }
            return;
        }
        if ("share_done".equals(op) || "share_reject".equals(op)) {
            hostShareOffers.remove(sessionId, msg.key);
            return;
        }
        if ("share_open_link".equals(op)) {
            String url = SharedWebLink.validated(msg.replyText);
            ActiveRemoteSession s = sessions.get(sessionId);
            if (url != null && s != null && !s.closed && s.companion && hostShareOffers.allowRemoteLink(sessionId)) {
                worker.execute(() -> {
                    if (sessions.get(sessionId) != s || s.closed || !hostShareOffers.remoteLinksAllowed(sessionId)) { sendLinkResult(sessionId, msg.key, false); return; }
                    android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .addCategory(android.content.Intent.CATEGORY_BROWSABLE).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    boolean opened = false;
                    try { opened = services.startActivityAsShell(intent, null); } catch (RuntimeException ignored) { }
                    sendLinkResult(sessionId, msg.key, opened);
                });
            } else sendLinkResult(sessionId, msg.key, false);
            return;
        }
        if ("clipboard_sync".equals(op)) {
            textAndClipboardWorker.execute(() -> {
                ActiveRemoteSession s = sessions.get(sessionId);
                if (s != null && !s.closed) clipboard.pushCurrentClipboard(clipboardTarget(sessionId), () -> sessions.get(sessionId) == s && !s.closed, sessionLifecycleLock);
            });
            return;
        }
        if ("device_status".equals(op)) {
            worker.execute(() -> {
                ActiveRemoteSession s = sessions.get(sessionId);
                if (s != null && !s.closed && s.companion) pushDeviceState(s);
            });
            return;
        }
        server.markSessionCompanionEventsSubscribed(sessionId);
        worker.execute(() -> {
            notificationRelay.handleRemoteAction(sessionId, msg);
            if ("sync".equals(op)) {
                pushCachedMediaStateOnly(sessionId);
                callRelay.pushCachedCallStateToSession(sessionId, true);
            }
        });
    }

    @Override
    public void onMediaAction(int sessionId, OpalCastProtocol.MediaActionMsg msg) {
        if (msg == null || msg.op.isEmpty()) return;
        if (server.markSessionCompanionEventsSubscribed(sessionId)) {
            worker.execute(() -> pushCachedMediaStateOnly(sessionId));
        }
        MediaActionConsumer mac = mediaActionConsumer;
        if (mac != null) mac.accept(msg.op.toLowerCase(Locale.ROOT), msg.positionMs);
    }

    @Override
    public void onCallAction(int sessionId, OpalCastProtocol.CallActionMsg msg) {
        if (msg == null || msg.op.isEmpty()) return;
        server.markSessionCompanionEventsSubscribed(sessionId);
        worker.execute(() -> callRelay.handleRemoteAction(sessionId, msg));
    }

    @Override
    public void onFileOpRequest(int sessionId, OpalCastProtocol.FileOpRequestMsg msg) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s == null || s.closed || msg == null) return;
        if ("pull_credit".equals(msg.op) || "pull_cancel".equals(msg.op) || "pull_complete".equals(msg.op)) {
            if ("pull_credit".equals(msg.op)) {
                try { fileManager.creditPull(sessionId, msg.transferId, Integer.parseInt(msg.newPath)); }
                catch (NumberFormatException ignored) { }
            } else if ("pull_complete".equals(msg.op)) fileManager.completePull(sessionId, msg.transferId);
            else fileManager.cancelPull(sessionId, msg.transferId);
            return;
        }
        if ("pull".equals(msg.op) || "pull_resume".equals(msg.op)) {
            int transferId = msg.transferId != 0 ? msg.transferId : msg.requestId;
            RemoteFileManager.PullLease lease = fileManager.acquirePull(sessionId, transferId, server.authenticatedFileOwner(sessionId));
            if (lease == null) { rejectFileRequest(sessionId, msg, "File transfer limit reached"); return; }
            HostShareOffers.Offer offer = msg.path.startsWith(HostShareOffers.PREFIX) && s.companion
                    ? hostShareOffers.acquire(sessionId, msg.path) : null;
            if (msg.path.startsWith(HostShareOffers.PREFIX) && offer == null) {
                fileManager.releasePull(lease);
                rejectFileRequest(sessionId, msg, "File invitation unavailable"); return;
            }
            try {
                fileIoWorker.execute(() -> {
                    try {
                        if (offer == null) fileManager.pullPath(msg,
                                resp -> server.sendFileOpResponse(sessionId, resp),
                                chunk -> !s.closed && server.sendFilePullChunk(sessionId, chunk),
                                () -> s.closed, lease);
                        else fileManager.pullSource(msg, msg.path, offer.name, offer.size, offer.source::open,
                                () -> !offer.cancelled, resp -> server.sendFileOpResponse(sessionId, resp),
                                chunk -> !s.closed && server.sendFilePullChunk(sessionId, chunk),
                                () -> s.closed || offer.cancelled, lease);
                    } finally {
                        if (offer != null) hostShareOffers.release(offer);
                        fileManager.releasePull(lease);
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                if (offer != null) hostShareOffers.release(offer);
                fileManager.releasePull(lease);
                rejectFileRequest(sessionId, msg, "File service unavailable");
            }
            return;
        }
        if (msg.path.startsWith(HostShareOffers.PREFIX)) {
            rejectFileRequest(sessionId, msg, "File invitation is read-only"); return;
        }
        try {
            if ("upload_prepare".equals(msg.op)) {
                FileTransferReceiver receiver = s.fileReceiver;
                if (receiver == null) { rejectFileRequest(sessionId, msg, "File service unavailable"); return; }
                if (!receiver.registerPreparation(msg)) { rejectFileRequest(sessionId, msg, "Upload preparation busy"); return; }
                try {
                    fileIoWorker.execute(() -> {
                        try {
                            if (!s.closed) server.sendFileOpResponse(sessionId, receiver.prepareRegisteredUpload(msg));
                        } finally { receiver.abandonPreparation(msg); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    receiver.abandonPreparation(msg);
                    throw rejected;
                }
                return;
            }
            fileIoWorker.execute(() -> fileManager.executeRequest(
                    msg,
                    resp -> server.sendFileOpResponse(sessionId, resp),
                    chunk -> !s.closed && server.sendFilePullChunk(sessionId, chunk),
                    () -> s.closed));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            rejectFileRequest(sessionId, msg, "File service busy");
        }
    }

    public String hostShareTargetsJson() { return hostShareOffers.targetsJson(); }
    public boolean setHostRemoteLinksAllowed(String target, boolean allowed) { return hostShareOffers.setRemoteLinksAllowed(target, allowed); }
    private void sendLinkResult(int sessionId, String key, boolean opened) {
        if (key == null || key.length() > 64) return;
        server.sendCompanionControlEvent(sessionId, new SimpleJson.ObjectBuilder().put("action", "link_result")
                .put("key", key).put("opened", opened).build().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public boolean offerHostLink(String target, String url) {
        HostShareOffers.Offer offer = hostShareOffers.createLink(target, url);
        if (offer == null) return false;
        boolean sent = false;
        try {
            sent = server.sendCompanionControlEvent(offer.session, offer.json().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return sent;
        } finally { if (!sent) hostShareOffers.remove(offer.session, offer.id); }
    }

    /** Only called by the authenticated helper Binder. Keep a read-only regular-file descriptor. */
    public boolean offerHostFile(String target, String name, android.os.ParcelFileDescriptor descriptor) {
        if (descriptor == null || !HostShareOffers.validName(name)) return false;
        android.os.ParcelFileDescriptor retained = null;
        HostShareOffers.Offer published = null;
        try {
            java.io.FileDescriptor fd = descriptor.getFileDescriptor();
            android.system.StructStat stat = android.system.Os.fstat(fd);
            int mode = android.system.Os.fcntlInt(fd, android.system.OsConstants.F_GETFL, 0);
            if (!android.system.OsConstants.S_ISREG(stat.st_mode)
                    || (mode & android.system.OsConstants.O_ACCMODE) != android.system.OsConstants.O_RDONLY
                    || stat.st_size < 0 || stat.st_size > HostShareOffers.MAX_FILE) return false;
            retained = android.os.ParcelFileDescriptor.dup(fd);
            final android.os.ParcelFileDescriptor owned = retained;
            HostShareOffers.Offer offer = hostShareOffers.create(target, name, stat.st_size, new HostShareOffers.Source() {
                @Override public java.io.InputStream open() throws java.io.IOException {
                    android.os.ParcelFileDescriptor copy = android.os.ParcelFileDescriptor.dup(owned.getFileDescriptor());
                    android.os.ParcelFileDescriptor.AutoCloseInputStream input = new android.os.ParcelFileDescriptor.AutoCloseInputStream(copy);
                    try { input.getChannel().position(0); return input; }
                    catch (java.io.IOException | RuntimeException e) { input.close(); throw e; }
                }
                @Override public void close() throws java.io.IOException { owned.close(); }
            });
            if (offer == null) return false;
            published = offer;
            retained = null; // Registry now owns the descriptor.
            if (server.sendCompanionControlEvent(offer.session, offer.json().getBytes(java.nio.charset.StandardCharsets.UTF_8))) return true;
            hostShareOffers.remove(offer.session, offer.id);
        } catch (Exception e) {
            if (published != null) hostShareOffers.remove(published.session, published.id);
            System.err.println("OPALDESK_HOST_SHARE_REJECTED " + e.getClass().getSimpleName());
        } finally {
            if (retained != null) try { retained.close(); } catch (java.io.IOException ignored) { }
        }
        return false;
    }

    private void rejectFileRequest(int sessionId, OpalCastProtocol.FileOpRequestMsg msg, String reason) {
        server.sendFileOpResponse(sessionId, new OpalCastProtocol.FileOpResponseMsg(msg.requestId,
                msg.op, false, reason, msg.path, Collections.emptyList(), null, 0L, ""));
    }

    @Override
    public void onApkInstallRequest(int sessionId, OpalCastProtocol.ApkInstallRequestMsg msg) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s == null || s.closed || msg == null) return;
        apkInstallWorker.execute(() -> apkInstaller.install(
                msg, status -> { if (!s.closed) server.sendApkInstallStatus(sessionId, status); }));
    }

    @Override public void onWifiUpgradeEnabled() { wifiCoordinator.onWifiUpgradeEnabled(); }
    @Override public void onVideoSoftCongestion(int sessionId) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s != null && s.sink != null) s.sink.onSoftNetworkCongestion();
    }
    @Override public void onVideoCongestion(int sessionId) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s != null && s.sink != null) s.sink.onNetworkCongestion();
    }
    @Override public void onVideoQueueHealthy(int sessionId) {
        ActiveRemoteSession s = sessions.get(sessionId);
        if (s != null && s.sink != null) s.sink.maybeRecoverBitrate();
    }

    public static int resolveSessionBitrateKbps(int requestedBitrateKbps, int w, int h, float fps, int codecPref) {
        return resolveSessionBitrateKbps(requestedBitrateKbps, w, h, fps, codecPref, DisplaySink.SINK_REMOTE_WIFI);
    }

    public static int resolveSessionBitrateKbps(
            int requestedBitrateKbps, int w, int h, float fps, int codecPref, int sinkType) {
        return DisplayGeometryUtil.resolveSessionBitrateKbps(
                requestedBitrateKbps, w, h, fps,
                codecPref != RemoteStreamSink.CODEC_PREF_H264,
                resolveMaxBitrateKbpsForSink(sinkType));
    }

    public void onCompositorWindowsChanged() {
        gameStreamHost.syncAudioUids();
        mediaDevices.syncSplitAudioUidsIfActive();
        int deskSid = desktopSessionId;
        if (deskSid > 0) {
            ActiveRemoteSession s = sessions.get(deskSid);
            if (s != null && !s.closed && !s.standalone && !s.isMirror()) {
                String fsTitle = compositor.getFullscreenWindowTitle();
                if (!fsTitle.equals(s.lastPushedFullscreenTitle)) pushDeviceState(s);
            }
        }
    }

    public void applyAudioRouteMode(int mode) { mediaDevices.applyAudioRouteMode(mode); }

    public void applyRemoteMediaPolicy(boolean micEnabled, boolean cameraEnabled) {
        applyRemoteMediaPolicy(micEnabled, cameraEnabled, false, false);
    }

    public void applyRemoteMediaPolicy(
            boolean micEnabled, boolean cameraEnabled, boolean triggerMicStart, boolean triggerCameraStart) {
        mediaDevices.applyRemoteMediaPolicy(micEnabled, cameraEnabled, triggerMicStart, triggerCameraStart);
    }

    private void pushAudioSessionStates() {
        for (ActiveRemoteSession s : new ArrayList<>(sessions.values())) {
            if (s != null && !s.closed && !s.companion) pushDeviceState(s);
        }
    }

    private void pushDeviceState(ActiveRemoteSession s) {
        boolean mirror = s.isMirror();
        String fsTitle = (s.standalone || s.companion || mirror) ? "" : compositor.getFullscreenWindowTitle();
        s.lastPushedFullscreenTitle = fsTitle;
        boolean sessionAudioActive = !s.companion && s.audioRequested
                && mediaDevices.isAudioActiveForSession(s.sessionId);
        CompanionDeviceStatus status = s.companion ? CompanionDeviceStatus.cached(services.context) : null;
        OpalCastProtocol.DeviceState state = new OpalCastProtocol.DeviceState(
                server.getDeviceName(), s.sinkType, s.displayMode, s.width, s.height, s.dpi, s.fps,
                mirror ? s.mirrorRotation : 0, s.bitrateKbps, status == null ? -1 : status.batteryPct, services.isHostScreenOff(),
                sessionAudioActive, inputRouter.getLastInjectStatus(), false, 0,
                s.companion ? "COMPANION" : (mirror ? "MIRROR" : "DEX"),
                "", "", Collections.emptyList(), Collections.emptyList(), fsTitle,
                appCatalog.getHostTopAppPackage(), appCatalog.getHostTopAppLabel());
        if (status != null) server.sendDeviceState(s.sessionId, state, status);
        else server.sendDeviceState(s.sessionId, state);
    }
}
