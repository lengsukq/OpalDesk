package io.github.lengsukq.opaldesk.daemon.stream;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Session-scoped, expiring file invitations. Sources are owned read-only descriptors, not public paths. */
final class HostShareOffers implements Closeable {
    static final String PREFIX = "/__opal_offer__/";
    static final long MAX_FILE = 512L * 1024 * 1024;
    private static final long MAX_TOTAL = 1024L * 1024 * 1024;
    private static final int MAX_OFFERS = 8;
    private static final long TTL_MS = 10 * 60_000L;
    static final long TRANSFER_TTL_MS = 30 * 60_000L;
    interface Source extends Closeable { InputStream open() throws IOException; }
    static final class Target {
        final int session;
        final String token = UUID.randomUUID().toString();
        final String name;
        long nextLinkAt;
        boolean remoteLinksAllowed;
        Target(int session, String name) { this.session = session; this.name = name; }
    }
    synchronized boolean allowRemoteLink(int session) {
        Target target = targets.get(session);
        if (target == null || !target.remoteLinksAllowed) return false;
        long now = System.nanoTime();
        if (target.nextLinkAt != 0 && now - target.nextLinkAt < 0) return false;
        target.nextLinkAt = now + TimeUnit.SECONDS.toNanos(2);
        return true;
    }
    static final class Offer {
        final String id = UUID.randomUUID().toString();
        final int session;
        final String name;
        final long size;
        final Source source;
        final String url;
        long expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TTL_MS);
        boolean accepted;
        volatile boolean cancelled;
        boolean active;
        ScheduledFuture<?> expiryTask;
        void signalCancellation() { cancelled = true; }
        Offer(int session, String name, long size, Source source, String url) {
            this.session = session; this.name = name; this.size = size; this.source = source; this.url = url;
        }
        String json() {
            SimpleJson.ObjectBuilder builder = new SimpleJson.ObjectBuilder().put("action", url == null ? "file_offer" : "link_offer").put("id", id)
                    .put("name", name).put("size", size).put("ttlMs", TTL_MS);
            if (url != null) builder.put("url", url);
            return builder.build();
        }
    }
    private final Map<Integer, Target> targets = new LinkedHashMap<>();
    private final Map<String, Offer> offers = new LinkedHashMap<>();
    // Keep in-flight reservations even if the receiver rejects or disconnects mid-stream.
    private final Map<Integer, Offer> active = new LinkedHashMap<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "OpalHostShareExpiry"); t.setDaemon(true); return t;
    });
    private boolean closed;
    HostShareOffers() { timer.setRemoveOnCancelPolicy(true); }
    synchronized void register(int session, String name) {
        if (!closed) targets.computeIfAbsent(session, k -> new Target(session, name));
    }
    synchronized String targetsJson() {
        SimpleJson.ArrayBuilder result = new SimpleJson.ArrayBuilder();
        for (Target target : targets.values()) result.addRaw(new SimpleJson.ObjectBuilder()
                .put("id", target.token).put("name", target.name).put("remoteLinksAllowed", target.remoteLinksAllowed).build());
        return result.build();
    }
    synchronized boolean setRemoteLinksAllowed(String token, boolean allowed) {
        for (Target target : targets.values()) if (target.token.equals(token)) {
            target.remoteLinksAllowed = allowed;
            return true;
        }
        return false;
    }
    synchronized boolean remoteLinksAllowed(int session) {
        Target target = targets.get(session);
        return target != null && target.remoteLinksAllowed;
    }
    static boolean validName(String name) {
        return name != null && name.equals(FileTransferPathGuard.sanitizeFileName(name))
                && name.getBytes(StandardCharsets.UTF_8).length <= 255;
    }
    synchronized Offer create(String token, String name, long size, Source source) {
        if (source == null) return null;
        return createInternal(token, name, size, source, null);
    }
    synchronized Offer createLink(String token, String raw) {
        String url = SharedWebLink.validated(raw);
        return url == null ? null : createInternal(token, "Link", 0, null, url);
    }
    private Offer createInternal(String token, String name, long size, Source source, String url) {
        if (closed || !validName(name) || size < 0 || size > MAX_FILE) return null;
        Target target = targets.values().stream().filter(t -> t.token.equals(token)).findFirst().orElse(null);
        long retired = active.values().stream().filter(o -> o.cancelled).count();
        if (target == null || offers.size() + retired >= MAX_OFFERS) return null;
        long used = offers.values().stream().mapToLong(o -> o.size).sum()
                + active.values().stream().filter(o -> o.cancelled).mapToLong(o -> o.size).sum();
        if (size > MAX_TOTAL - used) return null;
        Offer offer = new Offer(target.session, name, size, source, url);
        offers.put(offer.id, offer);
        scheduleExpiry(offer);
        return offer;
    }
    private void scheduleExpiry(Offer offer) {
        if (offer.expiryTask != null) offer.expiryTask.cancel(false);
        offer.expiryTask = timer.schedule(() -> expire(offer), Math.max(0L, offer.expires - System.nanoTime()), TimeUnit.NANOSECONDS);
    }
    private synchronized void expire(Offer offer) {
        if (offers.get(offer.id) != offer) return;
        if (System.nanoTime() < offer.expires) { scheduleExpiry(offer); return; }
        remove(offer.session, offer.id);
    }
    synchronized Offer acquire(int session, String path) {
        if (path == null || !path.startsWith(PREFIX)) return null;
        Offer offer = offers.get(path.substring(PREFIX.length()));
        if (offer == null || offer.source == null || offer.session != session || offer.active || offer.cancelled
                || System.nanoTime() >= offer.expires) return null;
        if (active.containsKey(session)) return null;
        if (!offer.accepted) {
            offer.accepted = true;
            offer.expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TRANSFER_TTL_MS);
            scheduleExpiry(offer);
        }
        offer.active = true;
        active.put(session, offer);
        return offer;
    }
    synchronized void release(Offer offer) {
        offer.active = false;
        active.remove(offer.session, offer);
    }
    synchronized boolean remove(int session, String id) {
        Offer offer = offers.get(id);
        if (offer == null || offer.session != session) return false;
        offers.remove(id);
        offer.signalCancellation();
        if (offer.expiryTask != null) offer.expiryTask.cancel(false);
        if (offer.source != null) try { offer.source.close(); } catch (IOException ignored) { }
        return true;
    }
    synchronized void disconnect(int session) {
        targets.remove(session);
        for (Offer offer : new ArrayList<>(offers.values())) if (offer.session == session) remove(session, offer.id);
    }
    @Override public synchronized void close() {
        closed = true;
        for (Offer offer : new ArrayList<>(offers.values())) remove(offer.session, offer.id);
        targets.clear(); timer.shutdownNow();
    }
}
