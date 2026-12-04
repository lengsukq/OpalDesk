package io.github.lengsukq.opaldesk.daemon.stream;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.HotspotController;
import io.github.lengsukq.opaldesk.daemon.security.TrustStoreManager;
import io.github.lengsukq.opaldesk.daemon.sink.DisplaySink;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Coordinates Wi-Fi TLS listener configuration, BLE Instant Hotspot HMAC trigger
 * (with automatic temporary bind-scope / listener revert on timeout or disconnect),
 * pairing/trust-store queries, and remote status snapshot construction.
 */
final class OpalCastWifiUpgradeCoordinator {
    static final long BLE_UPGRADE_CONNECT_TIMEOUT_MS = 90_000L;

    private final DaemonConfig config;
    private final TrustStoreManager trustStore;
    private final RemoteStreamServer server;
    private final HotspotController hotspotController;
    private final Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions;
    private final IntSupplier desktopSessionIdSupplier;
    private final IntSupplier activeDesktopDisplayIdSupplier;
    private final Supplier<String> standalonePackagesCsvSupplier;
    private final Runnable notifyRemoteStateChanged;

    private final Object upgradeLock = new Object();
    private final ScheduledExecutorService revertScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "OpalCastBleWifiRevert");
        t.setDaemon(true);
        return t;
    });
    private boolean bleTemporaryUpgradeActive = false;
    private boolean prevWifiEnabled = false;
    private int prevWifiPort = RemoteStreamServer.DEFAULT_WIFI_PORT;
    private int prevWifiBindScope = BridgeProtocol.TLS_BIND_SCOPE_ALL;
    private ScheduledFuture<?> pendingRevertFuture;

    OpalCastWifiUpgradeCoordinator(
            DaemonConfig config,
            TrustStoreManager trustStore,
            RemoteStreamServer server,
            HotspotController hotspotController,
            Map<Integer, OpalCastCompositorBridge.ActiveRemoteSession> sessions,
            IntSupplier desktopSessionIdSupplier,
            IntSupplier activeDesktopDisplayIdSupplier,
            Supplier<String> standalonePackagesCsvSupplier,
            Runnable notifyRemoteStateChanged) {
        this.config = config;
        this.trustStore = trustStore;
        this.server = server;
        this.hotspotController = hotspotController;
        this.sessions = sessions;
        this.desktopSessionIdSupplier = desktopSessionIdSupplier;
        this.activeDesktopDisplayIdSupplier = activeDesktopDisplayIdSupplier;
        this.standalonePackagesCsvSupplier = standalonePackagesCsvSupplier != null
                ? standalonePackagesCsvSupplier : () -> "";
        this.notifyRemoteStateChanged = notifyRemoteStateChanged != null ? notifyRemoteStateChanged : () -> {};
    }

    String triggerHotspotForBleClient(String clientId, String nonceHex, String hmacHex) {
        int targetPort = (server.getWifiPort() > 0)
                ? server.getWifiPort()
                : RemoteStreamServer.DEFAULT_WIFI_PORT;
        if (!trustStore.verifyHotspotHmac(clientId, nonceHex, hmacHex)) {
            System.err.println("OPALDESK_HOTSPOT_REJECT_UNAUTH clientId="
                    + TrustStoreManager.sanitizeClientId(clientId));
            return HotspotController.HotspotResult.unauthorized(targetPort).toJson();
        }
        boolean temporarilyUpgraded = false;
        synchronized (upgradeLock) {
            boolean wasEnabled = server.isWifiEnabled();
            int oldPort = server.getWifiPort() > 0 ? server.getWifiPort() : RemoteStreamServer.DEFAULT_WIFI_PORT;
            int oldScope = server.getWifiBindScope();
            if (!wasEnabled || oldScope != BridgeProtocol.TLS_BIND_SCOPE_ALL) {
                if (!bleTemporaryUpgradeActive) {
                    prevWifiEnabled = wasEnabled;
                    prevWifiPort = oldPort;
                    prevWifiBindScope = oldScope;
                }
                RemoteStreamServer.WifiConfigStatus st = server.configureWifi(
                        true, targetPort, BridgeProtocol.TLS_BIND_SCOPE_ALL);
                if (st != null && st.port > 0) {
                    targetPort = st.port;
                }
                bleTemporaryUpgradeActive = true;
                temporarilyUpgraded = true;
                scheduleConnectTimeoutRevertLocked();
            } else if (bleTemporaryUpgradeActive) {
                scheduleConnectTimeoutRevertLocked();
            }
        }
        if (temporarilyUpgraded) {
            notifyRemoteStateChanged.run();
        }
        HotspotController.HotspotResult res = hotspotController.triggerHotspot(targetPort);
        System.out.println("OPALDESK_HOTSPOT_TRIGGER clientId="
                + TrustStoreManager.sanitizeClientId(clientId)
                + " status=" + res.status
                + " gw=" + res.gatewayIp
                + " port=" + res.port);
        return res.toJson();
    }

    void onSessionConnected() {
        synchronized (upgradeLock) {
            cancelPendingRevertLocked();
        }
    }

    void onAllSessionsDisconnected() {
        revertTemporaryBleWifiUpgradeIfActive("all_sessions_disconnected");
    }

    void shutdown() {
        synchronized (upgradeLock) {
            cancelPendingRevertLocked();
            bleTemporaryUpgradeActive = false;
        }
        revertScheduler.shutdownNow();
    }

    private void scheduleConnectTimeoutRevertLocked() {
        cancelPendingRevertLocked();
        try {
            pendingRevertFuture = revertScheduler.schedule(
                    () -> revertTemporaryBleWifiUpgradeIfActive("connect_timeout"),
                    BLE_UPGRADE_CONNECT_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
        }
    }

    private void cancelPendingRevertLocked() {
        if (pendingRevertFuture != null) {
            pendingRevertFuture.cancel(false);
            pendingRevertFuture = null;
        }
    }

    private void revertTemporaryBleWifiUpgradeIfActive(String reason) {
        boolean shouldRevert;
        boolean targetEnable;
        int targetPort;
        int targetScope;
        synchronized (upgradeLock) {
            cancelPendingRevertLocked();
            if (!bleTemporaryUpgradeActive) return;
            if ("connect_timeout".equals(reason) && server.hasActiveSession()) {
                return;
            }
            bleTemporaryUpgradeActive = false;
            shouldRevert = true;
            targetEnable = prevWifiEnabled;
            targetPort = prevWifiPort;
            targetScope = prevWifiBindScope;
        }
        if (shouldRevert) {
            System.out.println("OPALDESK_BLE_WIFI_REVERT reason=" + reason
                    + " enable=" + targetEnable + " port=" + targetPort + " scope=" + targetScope);
            server.configureWifi(targetEnable, targetPort, targetScope);
            notifyRemoteStateChanged.run();
        }
    }

    OpalCastCompositorBridge.RemoteStatusSnapshot getStatusSnapshot() {
        server.reconcileUsbTetherBindIfNeeded();
        int desktopSessionId = desktopSessionIdSupplier.getAsInt();
        OpalCastCompositorBridge.ActiveRemoteSession main =
                (desktopSessionId > 0) ? sessions.get(desktopSessionId) : null;
        if (main == null) {
            for (OpalCastCompositorBridge.ActiveRemoteSession candidate : sessions.values()) {
                if (candidate != null && !candidate.closed && !candidate.companion) {
                    main = candidate;
                    break;
                }
            }
        }
        boolean active = server.hasActiveSession() && main != null;
        int w = active ? main.width : config.getCanvasWidth();
        int h = active ? main.height : config.getCanvasHeight();
        int fpsX100 = active ? Math.round(main.fps * 100f) : Math.round(config.getTargetFps() * 100f);
        int kbps = (active && main.sink != null) ? main.sink.getBitrateKbps() : 0;
        List<NetworkInterfaceClassifier.InterfaceSnapshot> nicSnapshots =
                NetworkInterfaceClassifier.snapshotSystemInterfaces();
        String lanIp = NetworkInterfaceClassifier.selectBestLanIp(nicSnapshots);
        NetworkInterfaceClassifier.Endpoint usbEp =
                NetworkInterfaceClassifier.selectUsbTetherEndpoint(nicSnapshots);
        String standaloneCsv = standalonePackagesCsvSupplier.get();
        return new OpalCastCompositorBridge.RemoteStatusSnapshot(
                active,
                active ? server.getActiveSinkType() : DisplaySink.SINK_NONE,
                active ? server.getActivePeerName() : "",
                w, h, fpsX100, kbps,
                server.isWifiEnabled(),
                server.getWifiPort(),
                server.getCertFingerprint(),
                active && server.isActiveSessionPermanent(),
                server.getTrustedCount(),
                lanIp != null ? lanIp : "",
                activeDesktopDisplayIdSupplier.getAsInt(),
                usbEp.ipv4,
                usbEp.interfaceName,
                server.getWifiBindScope(),
                standaloneCsv != null ? standaloneCsv : "");
    }

    RemoteStreamServer.WifiConfigStatus configureWifi(boolean enable, int port, int bindScope) {
        synchronized (upgradeLock) {
            cancelPendingRevertLocked();
            bleTemporaryUpgradeActive = false;
        }
        return server.configureWifi(enable, port > 0 ? port : RemoteStreamServer.DEFAULT_WIFI_PORT, bindScope);
    }

    void onWifiUpgradeEnabled() {
        System.out.println("OPALDESK_REMOTE_WIFI_UPGRADE_ENABLED port=" + server.getWifiPort());
    }
}
