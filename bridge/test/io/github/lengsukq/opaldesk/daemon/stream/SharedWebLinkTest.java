package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import static org.junit.Assert.*;

public class SharedWebLinkTest {
    @Test public void rejectsUnsafeSchemesAndAmbiguousAuthorities() {
        assertEquals("https://example.com/a?q=1", SharedWebLink.validated("https://example.com/a?q=1"));
        for (String raw : new String[]{"javascript:alert(1)", "file:///sdcard/a", "intent://a", "https://u:p@example.com", "https://example.com\\evil", "https://example.com\n", "https:///path", "https://example.com:65536"})
            assertNull(raw, SharedWebLink.validated(raw));
    }
    @Test public void linkInvitationsCannotBePulledAsFiles() {
        try (HostShareOffers offers = new HostShareOffers()) {
            offers.register(1, "Tablet");
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}").matcher(offers.targetsJson());
            assertTrue(match.find());
            HostShareOffers.Offer offer = offers.createLink(match.group(), "https://example.com/");
            assertNotNull(offer); assertNull(offers.acquire(1, HostShareOffers.PREFIX + offer.id));
            assertFalse(offers.remove(2, offer.id)); assertTrue(offers.remove(1, offer.id));
            assertFalse(offers.allowRemoteLink(2)); assertFalse(offers.allowRemoteLink(1));
            assertTrue(offers.setRemoteLinksAllowed(match.group(), true)); assertTrue(offers.allowRemoteLink(1)); assertFalse(offers.allowRemoteLink(1));
            assertTrue(offers.setRemoteLinksAllowed(match.group(), false)); assertFalse(offers.remoteLinksAllowed(1));
        }
    }
}
