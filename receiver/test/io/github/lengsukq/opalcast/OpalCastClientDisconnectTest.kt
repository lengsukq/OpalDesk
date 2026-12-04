package io.github.lengsukq.opalcast

import io.github.lengsukq.opalcast.net.OpalCastClient
import io.github.lengsukq.opalcast.net.OpalCastWireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class OpalCastClientDisconnectTest {

    @Test
    fun authenticatedSoTimeoutIsBoundedAndStopFlushesSysDisconnectBeforeClose() {
        assertEquals(20_000, OpalCastClient.AUTHENTICATED_SO_TIMEOUT_MS)

        val captured = ByteArrayOutputStream()
        var flushed = false
        val trackingOut = object : OutputStream() {
            override fun write(b: Int) { captured.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { captured.write(b, off, len) }
            override fun flush() { flushed = true }
        }
        val client = OpalCastClient(
            host = "127.0.0.1",
            port = 19878,
            savedAuthToken = "",
            clientId = "rx-test-client",
            reqWidth = 1280,
            reqHeight = 720,
            reqDpi = 240,
            reqFps = 60,
            listener = object : OpalCastClient.Listener {
                override fun onAuthenticated(peerName: String, authToken: String, permanent: Boolean, certFingerprint: String) {}
                override fun onVideoSizeChanged(width: Int, height: Int, fps: Int) {}
                override fun onError(message: String) {}
                override fun onDisconnected(reason: String) {}
            },
        )
        val txThread = client.startSendLoopForTest(trackingOut)
        client.stop()
        txThread.join(500L)

        assertTrue("SYS_DISCONNECT must be flushed before stop() closes socket", flushed)
        val rx = OpalCastWireCodec().readFrame(ByteArrayInputStream(captured.toByteArray()))
        assertEquals(OpalCastWireCodec.TYPE_SYSTEM_ACTION, rx?.type)
        assertEquals(OpalCastClient.SYS_DISCONNECT, rx?.payload?.get(0)?.toInt()?.and(0xFF))
    }
}
