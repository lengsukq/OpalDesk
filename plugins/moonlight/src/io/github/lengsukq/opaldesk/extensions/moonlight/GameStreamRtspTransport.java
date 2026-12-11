package io.github.lengsukq.opaldesk.extensions.moonlight;

import io.github.lengsukq.opaldesk.daemon.stream.gamestream.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Per-launch TCP RTSP listener, accepting only the authenticated launch peer.
 * Moonlight opens a new TCP connection for each RTSP transaction.
 */
public final class GameStreamRtspTransport implements AutoCloseable {
    private final ServerSocket server;
    private final Inet4Address peer;
    private final GameStreamRtspNegotiation negotiation;
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    private volatile boolean closed;
    private volatile Socket active;
    private Thread worker;

    public GameStreamRtspTransport(Inet4Address bind, int port, Inet4Address peer,
            GameStreamRtspNegotiation negotiation) throws IOException {
        if (bind == null || peer == null || negotiation == null
                || !(bind.isSiteLocalAddress() || bind.isLoopbackAddress())
                || !(peer.isSiteLocalAddress() || peer.isLoopbackAddress())
                || bind.isLoopbackAddress() != peer.isLoopbackAddress()) {
            throw new IllegalArgumentException("Private launch endpoints required");
        }
        this.peer = peer;
        this.negotiation = negotiation;
        ServerSocket candidate = new ServerSocket();
        try {
            candidate.bind(new InetSocketAddress(bind, port), 4);
            candidate.setSoTimeout(500);
            server = candidate;
        } catch (IOException | RuntimeException ex) {
            candidate.close();
            throw ex;
        }
    }
    public int port() { return server.getLocalPort(); }
    public synchronized void start() {
        if (closed || worker != null) throw new IllegalStateException("RTSP listener unavailable");
        worker = new Thread(this::run, "OpalGameStreamRtsp");
        worker.setDaemon(true);
        worker.start();
    }

    private void run() {
        boolean playing = false;
        try {
            while (!closed && System.nanoTime() < deadline) {
                Socket accepted;
                try { accepted = server.accept(); }
                catch (SocketTimeoutException timeout) { continue; }
                try (Socket socket = accepted) {
                    if (!peer.equals(socket.getInetAddress())) continue;
                    active = socket;
                    if (closed) break;
                    socket.setTcpNoDelay(true);
                    socket.setSoTimeout(1000);
                    String request = read(socket.getInputStream());
                    String reply = negotiation.handle(peer.getHostAddress(), request);
                    socket.getOutputStream().write(reply.getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    if (request.startsWith("PLAY ") && reply.startsWith("RTSP/1.0 200 ")) {
                        playing = true;
                        break;
                    }
                } catch (IOException malformed) {
                    // Discard only this connection; the launch has a bounded deadline.
                } finally {
                    active = null;
                }
            }
        } catch (IOException ignored) {
        } finally {
            try { server.close(); } catch (IOException ignored) {}
            if (!playing) negotiation.close();
        }
    }

    static String read(InputStream in) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        ByteArrayOutputStream headers = new ByteArrayOutputStream(256);
        int tail = 0;
        while (tail != 0x0d0a0d0a) {
            if (headers.size() >= 8192 || System.nanoTime() >= deadline) throw new IOException("RTSP headers limit");
            int ch = in.read();
            if (ch < 0) throw new IOException("Incomplete RTSP request");
            headers.write(ch);
            tail = (tail << 8) | ch;
        }
        String header = headers.toString(StandardCharsets.US_ASCII.name());
        int length = 0;
        boolean seen = false;
        for (String line : header.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if ("transfer-encoding".equals(key)) throw new IOException("Unsupported transfer encoding");
            if ("content-length".equals(key)) {
                String raw = line.substring(colon + 1).trim();
                if (seen || !raw.matches("[0-9]{1,5}")) throw new IOException("Invalid RTSP body length");
                seen = true;
                length = Integer.parseInt(raw);
                if (length > 16384) throw new IOException("RTSP body limit");
            }
        }
        byte[] body = new byte[length];
        int pos = 0;
        while (pos < length) {
            if (System.nanoTime() >= deadline) throw new IOException("RTSP body deadline");
            int n = in.read(body, pos, length - pos);
            if (n < 0) throw new IOException("Incomplete RTSP body");
            pos += n;
        }
        return header + new String(body, StandardCharsets.UTF_8);
    }

    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) {}
        Socket socket = active;
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        negotiation.close();
    }
}
