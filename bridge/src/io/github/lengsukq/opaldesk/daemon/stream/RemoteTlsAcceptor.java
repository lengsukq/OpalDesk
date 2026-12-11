package io.github.lengsukq.opaldesk.daemon.stream;

import io.github.lengsukq.opaldesk.daemon.plugin.OfficialPluginRuntime;
import io.github.lengsukq.opaldesk.daemon.plugin.PublicIpv6PluginPolicy;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.SystemClock;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.security.PairingApprovalCoordinator;
import io.github.lengsukq.opaldesk.daemon.security.SelfSignedCertGenerator;
import io.github.lengsukq.opaldesk.daemon.sink.DisplaySink;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Manages the ADB {@link LocalServerSocket} and on-demand Wi-Fi / USB-tethering
 * {@link SSLServerSocket} accept loops, TLS identity, and bind-scope reconciliation
 * for {@link RemoteStreamServer}.
 */
final class RemoteTlsAcceptor {
    interface ClientDispatch {
        void onUsbClientAccepted(LocalSocket client);
        void onWifiClientAccepted(SSLSocket client);
        default void onUsbReverseClientAccepted(SSLSocket client, String secret) {
            ClientSession.closeTransportQuietly(client);
        }
    }

    int usbReverseState(String secret) {
        synchronized (lifecycleLock) {
            return usbReverseListener != null && usbReverseListener.secret().equals(secret)
                    ? usbReverseListener.state(sessions) : -1;
        }
    }

    RemoteStreamServer.UsbReverseConfig openUsbReverse() {
        synchronized (lifecycleLock) {
            if (stopped || usbReverseListener != null) return null;
            try {
                if (tlsIdentity == null) {
                    String lanIp = RemoteStreamServer.detectLanIpv4Address();
                    List<String> sans = (lanIp != null && !lanIp.isEmpty())
                            ? Collections.singletonList(lanIp) : null;
                    tlsIdentity = SelfSignedCertGenerator.loadOrCreate(certStoreFile, deviceName, sans);
                }
                UsbReverseTlsListener listener = new UsbReverseTlsListener(
                        SelfSignedCertGenerator.createServerSSLContext(tlsIdentity),
                        dispatch::onUsbReverseClientAccepted);
                usbReverseListener = listener;
                listener.start();
                return new RemoteStreamServer.UsbReverseConfig(listener.port(), getCertFingerprint(), listener.secret());
            } catch (Exception e) {
                if (usbReverseListener != null) usbReverseListener.close();
                usbReverseListener = null;
                return null;
            }
        }
    }

    boolean closeUsbReverse(String secret) {
        synchronized (lifecycleLock) {
            if (usbReverseListener == null || !usbReverseListener.secret().equals(secret)) return false;
            usbReverseListener.close();
            usbReverseListener = null;
            return true;
        }
    }

    long installPublicIpv6Plugin(java.io.InputStream source) throws java.io.IOException, java.security.GeneralSecurityException {
        synchronized (lifecycleLock) {
            if (wifiEnabled && wifiBindScope == BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6) {
                throw new IllegalStateException("disable_required");
            }

            return OfficialPluginRuntime.installIpv6(source);
        }
    }

    void uninstallPublicIpv6Plugin() throws java.io.IOException, java.security.GeneralSecurityException {
        synchronized (lifecycleLock) {
            OfficialPluginRuntime.uninstallIpv6();
            if (wifiEnabled && wifiBindScope == BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6) {
                wifiBindScope = BridgeProtocol.TLS_BIND_SCOPE_ALL;
                closePublicClientsLocked();
            }
        }
    }

    private final File certStoreFile;
    private final String deviceName;
    private final RemoteSessionRegistry sessions;
    private final PairingApprovalCoordinator pairingCoordinator;
    private final ClientDispatch dispatch;

    private final Object lifecycleLock = new Object();
    private volatile boolean stopped = false;

    private LocalServerSocket usbServerSocket;
    private Thread usbAcceptThread;
    private UsbReverseTlsListener usbReverseListener;

    private volatile boolean wifiEnabled = false;
    private volatile int wifiPort = RemoteStreamServer.DEFAULT_WIFI_PORT;
    private volatile int wifiBindScope = BridgeProtocol.TLS_BIND_SCOPE_ALL;
    private volatile String activeBindHost = "";
    private volatile SelfSignedCertGenerator.ServerIdentity tlsIdentity;
    private SSLServerSocket wifiServerSocket;
    private Thread wifiAcceptThread;
    // Socket identity is fixed at accept, even if interfaces change during authentication.
    private final java.util.Map<SSLSocket, java.util.concurrent.ScheduledFuture<?>> publicIpv6Clients = new java.util.HashMap<>();
    private final java.util.Set<SSLSocket> authenticatedPublicClients = new java.util.HashSet<>();
    private final java.util.concurrent.ScheduledExecutorService publicDeadlines =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "OpalPublicIpv6Deadline");
                t.setDaemon(true);
                return t;
            });
    private final PublicIpv6Invitation invitation = new PublicIpv6Invitation();
    // Accessed only under lifecycleLock. No policy means no off-link exposure.
    private PublicIpv6PluginPolicy publicPolicy;

    RemoteTlsAcceptor(
            File certStoreFile,
            String deviceName,
            RemoteSessionRegistry sessions,
            PairingApprovalCoordinator pairingCoordinator,
            ClientDispatch dispatch) {
        this.certStoreFile = certStoreFile;
        this.deviceName = deviceName;
        this.sessions = sessions;
        this.pairingCoordinator = pairingCoordinator;
        this.dispatch = dispatch;
    }

    boolean isStopped() { return stopped; }
    boolean isWifiEnabled() { return wifiEnabled; }
    int getWifiPort() { return wifiPort; }
    int getWifiBindScope() { return wifiEnabled ? wifiBindScope : BridgeProtocol.TLS_BIND_SCOPE_ALL; }
    String getActiveBindHost() { return wifiEnabled ? activeBindHost : ""; }

    String publicInvite() {
        synchronized (lifecycleLock) {
            return wifiEnabled && wifiBindScope == BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6 && publicPolicy != null
                    ? invitation.current(publicPolicy.invitationTtlMs) : "";
        }
    }

    boolean isPublicClient(SSLSocket socket) {
        synchronized (lifecycleLock) { return publicIpv6Clients.containsKey(socket); }
    }

    boolean allowPublicPairing(SSLSocket socket, String code) {
        synchronized (lifecycleLock) {
            if (socket.isClosed() || !wifiEnabled
                    || wifiBindScope != BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6 || publicPolicy == null
                    || !invitation.consume(code)) return false;
            if (publicIpv6Clients.containsKey(socket)) schedulePublicDeadlineLocked(socket, publicPolicy.approvalDeadlineMs);
            return true;
        }
    }

    boolean allowReversePairing(SSLSocket socket) {
        synchronized (lifecycleLock) {
            if (!publicIpv6Clients.containsKey(socket) || socket.isClosed()
                    || !wifiEnabled || wifiBindScope != BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6 || publicPolicy == null) return false;
            schedulePublicDeadlineLocked(socket, publicPolicy.approvalDeadlineMs);
            return true;
        }
    }

    boolean markPublicAuthenticated(SSLSocket socket) {
        synchronized (lifecycleLock) {
            if (!publicIpv6Clients.containsKey(socket) || socket.isClosed()
                    || !wifiEnabled || wifiBindScope != BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6 || publicPolicy == null
                    || authenticatedPublicClients.size() >= publicPolicy.activeLimit) return false;
            java.util.concurrent.ScheduledFuture<?> deadline = publicIpv6Clients.put(socket, null);
            if (deadline != null) deadline.cancel(false);
            authenticatedPublicClients.add(socket);
            return true;
        }
    }

    private void schedulePublicDeadlineLocked(SSLSocket socket, long millis) {
        // A previously scheduled timeout may already be waiting on lifecycleLock.
        // Check task identity before closing a socket whose deadline was extended.
        final java.util.concurrent.ScheduledFuture<?>[] current = new java.util.concurrent.ScheduledFuture<?>[1];
        current[0] = publicDeadlines.schedule(() -> {
            synchronized (lifecycleLock) {
                if (publicIpv6Clients.get(socket) == current[0] && !authenticatedPublicClients.contains(socket)) {
                    pairingCoordinator.cancelPeer(socket.getInetAddress().getHostAddress());
                    ClientSession.closeTransportQuietly(socket);
                    releasePublicClientLocked(socket);
                }
            }
        }, millis, java.util.concurrent.TimeUnit.MILLISECONDS);
        java.util.concurrent.ScheduledFuture<?> old = publicIpv6Clients.put(socket, current[0]);
        if (old != null) old.cancel(false);
    }

    private void releasePublicClientLocked(SSLSocket socket) {
        java.util.concurrent.ScheduledFuture<?> old = publicIpv6Clients.remove(socket);
        if (old != null) old.cancel(false);
        authenticatedPublicClients.remove(socket);
    }

    private void closePublicClientsLocked() {
        publicPolicy = null;
        invitation.clear();
        for (SSLSocket client : new ArrayList<>(publicIpv6Clients.keySet())) {
            pairingCoordinator.cancelPeer(client.getInetAddress().getHostAddress());
            ClientSession.closeTransportQuietly(client);
            releasePublicClientLocked(client);
        }
    }

    String getCertFingerprint() {
        SelfSignedCertGenerator.ServerIdentity id = tlsIdentity;
        return (id != null && id.certFingerprintSha256 != null) ? id.certFingerprintSha256 : "";
    }

    void startUsbListener() {
        synchronized (lifecycleLock) {
            if (stopped || usbServerSocket != null) return;
            try {
                usbServerSocket = new LocalServerSocket(RemoteStreamServer.USB_SOCKET_NAME);
                usbAcceptThread = new Thread(this::usbAcceptLoop, "ExtUsbStreamAccept");
                usbAcceptThread.setDaemon(true);
                usbAcceptThread.start();
                System.out.println("OPALDESK_USB_STREAM_LISTENING @" + RemoteStreamServer.USB_SOCKET_NAME);
            } catch (Throwable t) {
                System.err.println("OPALDESK_USB_STREAM_BIND_FAILED: " + t);
            }
        }
    }

    RemoteStreamServer.WifiConfigStatus configureWifi(boolean enable, int requestedPort, int requestedBindScope) {
        int effectiveScope = BridgeProtocol.normalizeTlsBindScope(requestedBindScope);
        synchronized (lifecycleLock) {
            if (requestedPort >= 1024 && requestedPort <= 65535) {
                wifiPort = requestedPort;
            }
            if (!enable) {
                stopWifiListenerLocked();
                sessions.disconnectMatching(s -> DisplaySink.isTlsNetworkSink(s.sinkType), "TLS stream server disabled");
                return new RemoteStreamServer.WifiConfigStatus(
                        false, wifiPort, getCertFingerprint(), BridgeProtocol.TLS_BIND_SCOPE_ALL);
            }
            if (stopped) {
                return new RemoteStreamServer.WifiConfigStatus(
                        false, wifiPort, getCertFingerprint(), BridgeProtocol.TLS_BIND_SCOPE_ALL, "engine_unavailable");
            }

            PublicIpv6PluginPolicy requestedPolicy = null;
            if (effectiveScope == BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6) {
                requestedPolicy = OfficialPluginRuntime.ipv6PolicyForActivation();
                if (requestedPolicy == null) effectiveScope = BridgeProtocol.TLS_BIND_SCOPE_ALL;
            }
            String targetBindHost = "";
            if (effectiveScope == BridgeProtocol.TLS_BIND_SCOPE_USB_TETHER_ONLY) {
                NetworkInterfaceClassifier.Endpoint usbEp = RemoteStreamServer.detectUsbTetherEndpoint();
                if (!usbEp.isPresent()) {
                    System.err.println("OPALDESK_USB_TETHER_BIND_ABORTED reason=no_active_usb_tether_interface");
                    stopWifiListenerLocked();
                    sessions.disconnectMatching(
                            s -> DisplaySink.isTlsNetworkSink(s.sinkType),
                            "No active USB tethering interface");
                    return new RemoteStreamServer.WifiConfigStatus(
                            false, wifiPort, getCertFingerprint(), BridgeProtocol.TLS_BIND_SCOPE_ALL, "usb_tether_missing");
                }
                targetBindHost = usbEp.ipv4;
            }

            if (wifiEnabled && wifiServerSocket != null && !wifiServerSocket.isClosed()
                    && wifiServerSocket.getLocalPort() == wifiPort
                    && targetBindHost.equals(activeBindHost)) {
                // LAN and public IPv6 share a socket. Scope toggles must not restart LAN streams.
                if (wifiBindScope != effectiveScope) {
                    wifiBindScope = effectiveScope;
                    if (effectiveScope != BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6) closePublicClientsLocked();
                }
                publicPolicy = requestedPolicy;
                return new RemoteStreamServer.WifiConfigStatus(true, wifiPort, getCertFingerprint(), wifiBindScope);
            }

            stopWifiListenerLocked();
            if (effectiveScope == BridgeProtocol.TLS_BIND_SCOPE_USB_TETHER_ONLY) {
                sessions.disconnectMatching(
                        s -> s.sinkType == DisplaySink.SINK_REMOTE_WIFI,
                        "Switched to USB tethering only mode");
            }
            try {
                if (tlsIdentity == null) {
                    String lanIp = RemoteStreamServer.detectLanIpv4Address();
                    List<String> extraSans = (lanIp != null && !lanIp.isEmpty())
                            ? Collections.singletonList(lanIp) : null;
                    tlsIdentity = SelfSignedCertGenerator.loadOrCreate(certStoreFile, deviceName, extraSans);
                }
                SSLContext sslCtx = SelfSignedCertGenerator.createServerSSLContext(tlsIdentity);
                SSLServerSocket ss = (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket();
                // Own the socket immediately, so any configuration/bind failure closes it.
                wifiServerSocket = ss;
                ss.setReuseAddress(true);
                InetSocketAddress bindAddr = targetBindHost.isEmpty()
                        ? new InetSocketAddress(wifiPort)
                        : new InetSocketAddress(InetAddress.getByName(targetBindHost), wifiPort);
                ss.bind(bindAddr, 8);
                applySecureTlsProtocols(ss.getSupportedProtocols(), ss::setEnabledProtocols);

                wifiBindScope = effectiveScope;
                publicPolicy = requestedPolicy;
                activeBindHost = targetBindHost;
                wifiEnabled = true;
                wifiAcceptThread = new Thread(() -> wifiAcceptLoop(ss), "ExtWifiStreamAccept");
                wifiAcceptThread.setDaemon(true);
                wifiAcceptThread.start();
                System.out.println("OPALDESK_WIFI_TLS_LISTENING port=" + wifiPort
                        + " scope=" + (effectiveScope == BridgeProtocol.TLS_BIND_SCOPE_USB_TETHER_ONLY ? "usb_tether_only" : "all")
                        + (targetBindHost.isEmpty() ? "" : " bind=" + targetBindHost)
                        + " fp=" + tlsIdentity.certFingerprintSha256.substring(0, 12));
            } catch (Throwable t) {
                System.err.println("OPALDESK_WIFI_TLS_START_FAILED: " + t);
                stopWifiListenerLocked();
                return new RemoteStreamServer.WifiConfigStatus(false, wifiPort, getCertFingerprint(),
                        getWifiBindScope(), WifiListenFailure.classify(t));
            }
            return new RemoteStreamServer.WifiConfigStatus(wifiEnabled, wifiPort, getCertFingerprint(), getWifiBindScope());
        }
    }

    void reconcileUsbTetherBindIfNeeded() {
        if (!wifiEnabled || wifiBindScope != BridgeProtocol.TLS_BIND_SCOPE_USB_TETHER_ONLY) return;
        synchronized (lifecycleLock) {
            if (!wifiEnabled || wifiBindScope != BridgeProtocol.TLS_BIND_SCOPE_USB_TETHER_ONLY) return;
            NetworkInterfaceClassifier.Endpoint cur = RemoteStreamServer.detectUsbTetherEndpoint();
            if (!cur.isPresent()) {
                System.out.println("OPALDESK_USB_TETHER_LOST closing USB-only listener");
                stopWifiListenerLocked();
                sessions.disconnectMatching(
                        s -> DisplaySink.isTlsNetworkSink(s.sinkType),
                        "USB tethering disconnected");
                return;
            }
            if (!cur.ipv4.equals(activeBindHost)) {
                System.out.println("OPALDESK_USB_TETHER_IP_CHANGED " + activeBindHost + "->" + cur.ipv4 + " rebinding");
                configureWifi(true, wifiPort, BridgeProtocol.TLS_BIND_SCOPE_USB_TETHER_ONLY);
            }
        }
    }

    void shutdown() {
        synchronized (lifecycleLock) {
            stopped = true;
            if (usbReverseListener != null) usbReverseListener.close();
            usbReverseListener = null;
            stopWifiListenerLocked();
            publicDeadlines.shutdownNow();
            if (usbServerSocket != null) {
                ClientSession.closeTransportQuietly(usbServerSocket);
                usbServerSocket = null;
            }
        }
    }

    private void usbAcceptLoop() {
        while (!stopped) {
            LocalServerSocket srv = this.usbServerSocket;
            if (srv == null) break;
            try {
                LocalSocket client = srv.accept();
                if (stopped) {
                    ClientSession.closeTransportQuietly(client);
                    break;
                }
                Credentials cred = null;
                try { cred = client.getPeerCredentials(); } catch (IOException e) {
                    System.err.println("OPALDESK_USB_CRED_ERR: " + e.getMessage());
                }
                int peerUid = (cred != null) ? cred.getUid() : -1;
                if (peerUid != 0 && peerUid != 2000) {
                    System.err.println("OPALDESK_USB_STREAM_REJECT_UID uid=" + peerUid);
                    ClientSession.closeTransportQuietly(client);
                    continue;
                }
                Thread handler = new Thread(() -> dispatch.onUsbClientAccepted(client), "ExtUsbClient");
                handler.setDaemon(true);
                handler.start();
            } catch (Throwable t) {
                if (!stopped) {
                    System.err.println("OPALDESK_USB_ACCEPT_ERR: " + t.getMessage());
                    SystemClock.sleep(200);
                }
            }
        }
    }

    private void wifiAcceptLoop(SSLServerSocket serverSock) {
        while (!stopped && wifiEnabled && !serverSock.isClosed()) {
            try {
                Socket raw = serverSock.accept();
                if (stopped || !wifiEnabled || !(raw instanceof SSLSocket)) {
                    ClientSession.closeTransportQuietly(raw);
                    continue;
                }
                SSLSocket ssl = (SSLSocket) raw;
                boolean publicIpv6 = PublicIpv6Policy.isOffLinkGlobalPeer(ssl.getInetAddress(), ssl.getLocalAddress());
                synchronized (lifecycleLock) {
                    if (stopped || !wifiEnabled || wifiServerSocket != serverSock
                            || (publicIpv6 && (wifiBindScope != BridgeProtocol.TLS_BIND_SCOPE_PUBLIC_IPV6 || publicPolicy == null
                            || publicIpv6Clients.size() - authenticatedPublicClients.size() >= publicPolicy.pendingLimit))) {
                        ClientSession.closeTransportQuietly(ssl);
                        continue;
                    }
                    if (publicIpv6) schedulePublicDeadlineLocked(ssl, publicPolicy.initialDeadlineMs);
                }
                Thread handler = new Thread(() -> {
                    try { dispatch.onWifiClientAccepted(ssl); }
                    finally {
                        if (publicIpv6) {
                            synchronized (lifecycleLock) { releasePublicClientLocked(ssl); }
                        }
                    }
                }, "ExtWifiClient");
                handler.setDaemon(true);
                handler.start();
            } catch (Throwable t) {
                if (!stopped && wifiEnabled && !serverSock.isClosed()) {
                    System.err.println("OPALDESK_WIFI_ACCEPT_ERR: " + t.getMessage());
                    SystemClock.sleep(150);
                }
            }
        }
    }

    private void stopWifiListenerLocked() {
        wifiEnabled = false;
        wifiBindScope = BridgeProtocol.TLS_BIND_SCOPE_ALL;
        activeBindHost = "";
        pairingCoordinator.cancelAll();
        closePublicClientsLocked();
        SSLServerSocket ss = wifiServerSocket;
        wifiServerSocket = null;
        ClientSession.closeTransportQuietly(ss);
    }

    static void applySecureTlsProtocols(String[] supported, Consumer<String[]> setter) {
        List<String> list = new ArrayList<>();
        if (supported != null) {
            for (String p : supported) {
                if ("TLSv1.3".equals(p) || "TLSv1.2".equals(p)) list.add(p);
            }
        }
        if (!list.isEmpty()) setter.accept(list.toArray(new String[0]));
    }
}
