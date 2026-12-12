package io.github.lengsukq.opalcast

import io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore
import org.junit.Assert.assertEquals
import org.junit.Test

class LanTrustTokenTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)

    @Test
    fun reusesKnownCertificateAfterRouteChanges() {
        assertEquals("permanent", Ipv6TlsPinStore.selectLanToken(a, "permanent"))
    }

    @Test
    fun rejectsUnverifiedOrReassignedHostCredentials() {
        assertEquals("", Ipv6TlsPinStore.selectLanToken(a.take(12), "permanent"))
        assertEquals("", Ipv6TlsPinStore.selectLanToken(b, ""))
    }

    @Test
    fun requiresCertificateBoundCredentialEvenAtKnownAddress() {
        assertEquals("", Ipv6TlsPinStore.selectLanToken(a, ""))
        assertEquals("", Ipv6TlsPinStore.selectLanToken(a, null))
    }
}
