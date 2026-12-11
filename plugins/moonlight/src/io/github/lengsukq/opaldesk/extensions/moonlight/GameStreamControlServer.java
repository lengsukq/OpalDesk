package io.github.lengsukq.opaldesk.extensions.moonlight;

import io.github.lengsukq.opaldesk.daemon.plugin.sdk.MoonlightControlPlane;

import io.github.lengsukq.opaldesk.daemon.security.SelfSignedCertGenerator;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;

/**
 * Bounded HTTP/HTTPS control transport. Explicit private IPv4 interface and prefix only,
 * no wildcard/public listeners, no UPnP, no HTTP bodies, no remote PIN submission.
 * This is not yet connected to the production daemon lifecycle.
 */
public final class GameStreamControlServer implements AutoCloseable {
    private static final int MAX_REQUEST_LINE = 20 * 1024;
    private static final int MAX_HEADERS = 8 * 1024;
    private static final int MAX_CONNECTIONS = 16;
    private static final int READ_TIMEOUT_MS = 5_000;

    private final Inet4Address address;
    private final int prefix;
    private final GameStreamPairingCoordinator pairing;
    private final GameStreamControlApi api;
    private final GameStreamTrustStore trust;
    private final SSLContext sslContext;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers;
    private final ServerSocket http;
    private final SSLServerSocket https;
    private volatile boolean closed;
    private boolean started;

    public GameStreamControlServer(Inet4Address address, int prefix, int httpPort, int httpsPort,
            SelfSignedCertGenerator.ServerIdentity identity, GameStreamTrustStore trust,
            GameStreamPairingCoordinator pairing, String hostname) throws Exception {
        this(address, prefix, httpPort, httpsPort, identity, trust, pairing, hostname, null);
    }

    private static String tlsFailureSummary(Throwable failure) {
        StringBuilder out = new StringBuilder();
        for (int depth = 0; failure != null && depth < 4; depth++, failure = failure.getCause()) {
            if (depth > 0) out.append(" <- ");
            out.append(failure.getClass().getSimpleName());
            String message = failure.getMessage();
            if (message != null) {
                // TLS exceptions contain protocol diagnostics, not HTTP query strings.
                // Bound the output and strip control characters.
                message = message.replaceAll("[\\p{Cntrl}]", " ");
                out.append(": ").append(message.substring(0, Math.min(240, message.length())));
            }
        }
        return out.toString();
    }

    public GameStreamControlServer(Inet4Address address, int prefix, int httpPort, int httpsPort,
            SelfSignedCertGenerator.ServerIdentity identity, GameStreamTrustStore trust,
            GameStreamPairingCoordinator pairing, String hostname,
            MoonlightControlPlane.DesktopBackend desktop) throws Exception {
        if (!isLocalAddress(address) || prefix < 8 || prefix > 32) {
            throw new IllegalArgumentException("Explicit private LAN address and prefix required");
        }
        this.address = address;
        this.prefix = prefix;
        this.pairing = pairing;
        this.trust = trust;
        this.api = new GameStreamControlApi(identity, pairing, trust, hostname, desktop);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(identity.keyStore, identity.password);
        sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), new TrustManager[]{trust}, new SecureRandom());
        http = new ServerSocket();
        https = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket();
        try {
            http.bind(new InetSocketAddress(address, httpPort), MAX_CONNECTIONS);
            https.bind(new InetSocketAddress(address, httpsPort), MAX_CONNECTIONS);
            https.setNeedClientAuth(true);
            // Compatibility preview: use TLS 1.2 for GameStream RSA client
            // authentication, avoiding TLS 1.3-only RSA-PSS negotiation differences.
            // Existing OpalCast TLS configuration is not affected.
            if (!java.util.Arrays.asList(https.getSupportedProtocols()).contains("TLSv1.2"))
                throw new IOException("TLS 1.2 unavailable");
            https.setEnabledProtocols(new String[]{"TLSv1.2"});
        } catch (Exception error) {
            closeQuietly(http);
            closeQuietly(https);
            throw error;
        }
        workers = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(12), r -> daemonThread(r, "OpalGameStreamControl"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public int httpPort() { return http.getLocalPort(); }
    public int httpsPort() { return https.getLocalPort(); }

    public synchronized void start() {
        if (closed || started) throw new IllegalStateException("Control server unavailable");
        started = true;
        daemonThread(() -> accept(http), "OpalGameStreamHttp").start();
        daemonThread(() -> accept(https), "OpalGameStreamHttps").start();
    }

    private void accept(ServerSocket listener) {
        while (!closed) {
            Socket socket = null;
            try {
                socket = listener.accept();
                synchronized (this) {
                    if (closed || !sameSubnet(socket.getInetAddress())
                            || clients.size() >= MAX_CONNECTIONS) {
                        closeQuietly(socket);
                        continue;
                    }
                    clients.add(socket);
                    final Socket accepted = socket;
                    workers.execute(() -> serve(accepted));
                }
            } catch (Exception e) {
                if (socket != null) {
                    clients.remove(socket);
                    closeQuietly(socket);
                }
                if (socket == null) return;
            }
        }
    }

    private void serve(Socket socket) {
        try (Socket ignored = socket) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            X509Certificate cert = null;
            if (socket instanceof SSLSocket) {
                SSLSocket tls = (SSLSocket) socket;
                tls.startHandshake();
                java.security.cert.Certificate[] chain = tls.getSession().getPeerCertificates();
                if (chain.length < 1 || chain.length > 8 || !(chain[0] instanceof X509Certificate)) return;
                cert = (X509Certificate) chain[0];
                if (!trust.isTrusted(cert)) return;
            }
            InputStream in = new BufferedInputStream(socket.getInputStream());
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_TIMEOUT_MS);
            String request = line(in, MAX_REQUEST_LINE, deadline);
            String[] parts = request.split(" ", -1);
            if (parts.length != 3 || !"GET".equals(parts[0])
                    || !("HTTP/1.1".equals(parts[2]) || "HTTP/1.0".equals(parts[2]))) {
                send(socket, GameStreamControlApi.error(400, "Invalid HTTP request"));
                return;
            }
            int headerBytes = 0;
            for (;;) {
                String header = line(in, MAX_HEADERS - headerBytes, deadline);
                if (header.isEmpty()) break;
                headerBytes += header.length() + 2;
                int sep = header.indexOf(':');
                if (sep <= 0) throw new IOException("Invalid header");
                String name = header.substring(0, sep).trim();
                String value = header.substring(sep + 1).trim();
                if ("Transfer-Encoding".equalsIgnoreCase(name)
                        || ("Content-Length".equalsIgnoreCase(name) && !"0".equals(value))) {
                    throw new IOException("Request bodies not supported");
                }
            }
            String target = parts[1];
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            if (!path.matches("/[a-zA-Z0-9]+")) throw new IOException("Invalid endpoint");
            Map<String, String> params = q < 0 ? new HashMap<>() : query(target.substring(q + 1));
            String response = api.handle(path, params, socket.getInetAddress().getHostAddress(),
                    address.getHostAddress(), httpPort(), httpsPort(), cert);
            if (!closed) send(socket, response);
        } catch (Exception failure) {
            // Log only the exception class; request paths contain sensitive pairing data.
            if (!closed) {
                if (failure instanceof javax.net.ssl.SSLException) {
                    System.err.println("OPALDESK_GAMESTREAM_TLS_FAILED " + tlsFailureSummary(failure));
                } else {
                    System.err.println("OPALDESK_GAMESTREAM_CONTROL_FAILED " + failure.getClass().getSimpleName());
                }
            }
        } finally {
            clients.remove(socket);
        }
    }

    private static void send(Socket socket, String xml) throws IOException {
        byte[] body = xml.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 200 OK\r\nContent-Type: application/xml; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + body.length + "\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String line(InputStream in, int limit, long deadline) throws IOException {
        if (limit <= 0) throw new IOException("HTTP size limit");
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(256, limit));
        while (System.nanoTime() < deadline) {
            int ch = in.read();
            if (ch == -1) throw new IOException("Incomplete HTTP request");
            if (ch == '\r') {
                if (in.read() != '\n') throw new IOException("Invalid HTTP line ending");
                return out.toString(StandardCharsets.US_ASCII.name());
            }
            if (ch < 32 && ch != '\t' || ch > 126 || out.size() >= limit) {
                throw new IOException("Invalid or oversized HTTP line");
            }
            out.write(ch);
        }
        throw new IOException("HTTP request timeout");
    }

    private static Map<String, String> query(String raw) throws Exception {
        Map<String, String> result = new HashMap<>();
        if (raw.isEmpty()) return result;
        String[] pairs = raw.split("&", -1);
        if (pairs.length > 64) throw new IOException("Too many query parameters");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) throw new IOException("Invalid query parameter");
            String key = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
            String value = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            if (!key.matches("[A-Za-z0-9_]{1,64}") || result.putIfAbsent(key, value) != null) {
                throw new IOException("Invalid or duplicate query parameter");
            }
        }
        return result;
    }

    private boolean sameSubnet(InetAddress peer) {
        if (!isLocalAddress(peer) || address.isLoopbackAddress() != peer.isLoopbackAddress()) return false;
        byte[] a = address.getAddress(), b = peer.getAddress();
        int full = prefix / 8, bits = prefix % 8;
        for (int i = 0; i < full; i++) if (a[i] != b[i]) return false;
        return bits == 0 || (((a[full] ^ b[full]) & (0xff << (8 - bits))) == 0);
    }

    private static boolean isLocalAddress(InetAddress addr) {
        return addr instanceof Inet4Address && (addr.isSiteLocalAddress() || addr.isLoopbackAddress());
    }

    private static Thread daemonThread(Runnable r, String name) {
        Thread thread = new Thread(r, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try { closeable.close(); } catch (Exception ignored) {}
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        pairing.close();
        closeQuietly(http);
        closeQuietly(https);
        for (Socket socket : clients) closeQuietly(socket);
        clients.clear();
        workers.shutdownNow();
    }
}
