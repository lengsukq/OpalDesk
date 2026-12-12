package io.github.lengsukq.opalcast

import org.junit.Assert.assertEquals
import org.junit.Test

class OpalCastProtocolVersionTest {
    @Test
    fun androidReceiverUsesCurrentWireProtocolVersion() {
        assertEquals(2, BuildConfig.OPALCAST_PROTOCOL_VERSION)
    }
}
