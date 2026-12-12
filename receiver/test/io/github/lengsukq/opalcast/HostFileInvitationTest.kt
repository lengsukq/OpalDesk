package io.github.lengsukq.opalcast

import io.github.lengsukq.opalcast.net.HostFileInvitation
import org.junit.Assert.*
import org.junit.Test

class HostFileInvitationTest {
    @Test fun invitationPathAndExpiryAreScoped() {
        val id = "01234567-89ab-cdef-0123-456789abcdef"
        val offer = HostFileInvitation(id, "document.pdf", 42, 1000)
        assertEquals("/__opal_offer__/$id", offer.path)
        assertTrue(offer.isLive(999))
        assertFalse(offer.isLive(1000))
    }
}
