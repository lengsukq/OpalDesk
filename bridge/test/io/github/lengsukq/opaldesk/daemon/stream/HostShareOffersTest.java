package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import static org.junit.Assert.*;

public class HostShareOffersTest {
    @Test public void transferDeadlineAndCreditsAreBoundToOriginalTransfer() {
        try (HostShareOffers offers = new HostShareOffers()) {
            offers.register(1, "Tablet");
            HostShareOffers.Offer offer = offers.create(token(offers), "file.bin", 8L * 1024 * 1024, new Source());
            long pending = offer.expires;
            assertSame(offer, offers.acquire(1, HostShareOffers.PREFIX + offer.id));
            assertTrue(offer.expires > pending);
            long accepted = offer.expires;
            RemoteFileManager engine = new RemoteFileManager();
            RemoteFileManager.PullLease lease = engine.acquirePull(1, 7, "device-a");
            assertTrue(lease.reserve(RemoteFileManager.CREDIT_WINDOW, () -> false));
            assertFalse(lease.acknowledge(5 * 1024 * 1024));
            engine.creditPull(2, 7, 1024);
            engine.creditPull(1, 8, 1024);
            assertTrue(lease.acknowledge(1024));
            assertTrue(lease.reserve(1024, () -> false));
            engine.cancelPull(1, 7);
            assertFalse(lease.reserve(1, () -> false));
            assertNull(engine.acquirePull(1, 8, "device-a"));
            assertNull(engine.acquireUpload(2, 8, "device-a"));
            engine.releasePull(lease);
            RemoteFileManager.UploadLease upload = engine.acquireUpload(2, 8, "device-a");
            assertNotNull(upload);
            assertNull(engine.acquirePull(1, 8, "device-a"));
            assertNotNull(engine.acquirePull(3, 9, "device-b"));
            assertNull(engine.acquirePull(4, 10, "device-c"));
            engine.releaseUpload(upload);
            offers.release(offer);
            assertSame(offer, offers.acquire(1, HostShareOffers.PREFIX + offer.id));
            assertEquals(accepted, offer.expires);
            offers.release(offer);
        }
    }
    private static final class Source implements HostShareOffers.Source {
        boolean closed;
        public InputStream open() { return new ByteArrayInputStream(new byte[0]); }
        public void close() { closed = true; }
    }
    @Test public void revokedStreamKeepsAdmissionUntilWorkerExits() {
        try (HostShareOffers offers = new HostShareOffers()) {
            offers.register(1, "Tablet");
            String target = token(offers);
            HostShareOffers.Offer a = offers.create(target, "one", HostShareOffers.MAX_FILE, new Source());
            HostShareOffers.Offer b = offers.create(target, "two", HostShareOffers.MAX_FILE, new Source());
            assertSame(a, offers.acquire(1, HostShareOffers.PREFIX + a.id));
            assertTrue(offers.remove(1, a.id));
            assertNull(offers.acquire(1, HostShareOffers.PREFIX + b.id));
            assertNull(offers.create(target, "three", 1, new Source()));
            offers.release(a);
            assertSame(b, offers.acquire(1, HostShareOffers.PREFIX + b.id));
            assertNotNull(offers.create(target, "three", 1, new Source()));
        }
    }
    private static String token(HostShareOffers offers) {
        String json = offers.targetsJson();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}").matcher(json);
        assertTrue(matcher.find()); return matcher.group();
    }
    @Test public void onlyOriginalSessionCanAcquireAndRemoveOffer() {
        try (HostShareOffers offers = new HostShareOffers()) {
            offers.register(1, "Tablet");
            Source source = new Source();
            HostShareOffers.Offer offer = offers.create(token(offers), "photo.png", 10, source);
            assertNotNull(offer);
            String path = HostShareOffers.PREFIX + offer.id;
            assertNull(offers.acquire(2, path));
            assertFalse(offers.remove(2, offer.id));
            assertSame(offer, offers.acquire(1, path));
            assertNull(offers.acquire(1, path));
            offers.release(offer);
            assertSame(offer, offers.acquire(1, path));
            assertTrue(offers.remove(1, offer.id));
            assertTrue(source.closed);
            assertTrue(offer.cancelled);
            assertNull(offers.acquire(1, path));
        }
    }
    @Test public void disconnectInvalidatesTargetAndClosesSource() {
        try (HostShareOffers offers = new HostShareOffers()) {
            offers.register(1, "Tablet");
            String old = token(offers);
            Source source = new Source();
            assertNotNull(offers.create(old, "document.pdf", 0, source));
            offers.disconnect(1);
            assertTrue(source.closed);
            offers.register(1, "Tablet");
            assertNotEquals(old, token(offers));
            assertNull(offers.create(old, "document.pdf", 0, new Source()));
        }
    }
    @Test public void admissionIsBoundedAndRejectsUnsafeNames() {
        try (HostShareOffers offers = new HostShareOffers()) {
            offers.register(1, "Tablet");
            String target = token(offers);
            for (String name : new String[]{"", "..", "../file", "a/b", "a\\b", ".hidden", "a:b"})
                assertNull(offers.create(target, name, 0, new Source()));
            assertNull(offers.create(target, "valid", HostShareOffers.MAX_FILE + 1, new Source()));
            assertNotNull(offers.create(target, "one", HostShareOffers.MAX_FILE, new Source()));
            assertNotNull(offers.create(target, "two", HostShareOffers.MAX_FILE, new Source()));
            assertNull(offers.create(target, "three", 1, new Source()));
        }
    }
}
