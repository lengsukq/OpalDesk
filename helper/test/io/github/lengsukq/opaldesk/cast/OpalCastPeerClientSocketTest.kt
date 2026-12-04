package io.github.lengsukq.opaldesk.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class OpalCastPeerClientSocketTest {

    private class RecordingSocket(private val failOnConnect: Boolean = false) : Socket() {
        var connectedEndpoint: InetSocketAddress? = null
        var connectedTimeoutMs: Int = -1
        var tcpNoDelayFlag: Boolean = false
        var trafficClassValue: Int = -1
        var recvBufSize: Int = -1
        var closedFlag: Boolean = false

        override fun setTcpNoDelay(on: Boolean) {
            tcpNoDelayFlag = on
        }

        override fun setTrafficClass(tc: Int) {
            trafficClassValue = tc
        }

        override fun setReceiveBufferSize(size: Int) {
            recvBufSize = size
        }
        override fun setSendBufferSize(size: Int) = Unit

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            connectedEndpoint = endpoint as? InetSocketAddress
            connectedTimeoutMs = timeout
            if (failOnConnect) {
                throw IOException("simulated connect failure")
            }
        }

        override fun close() {
            closedFlag = true
        }
    }

    private class RecordingSslSocket(private val failOnConnect: Boolean = false) : SSLSocket() {
        var connectedEndpoint: InetSocketAddress? = null
        var connectedTimeoutMs: Int = -1
        var tcpNoDelayFlag: Boolean = false
        var trafficClassValue: Int = -1
        var recvBufSize: Int = -1
        var closedFlag: Boolean = false

        override fun setTcpNoDelay(on: Boolean) {
            tcpNoDelayFlag = on
        }

        override fun setTrafficClass(tc: Int) {
            trafficClassValue = tc
        }

        override fun setReceiveBufferSize(size: Int) {
            recvBufSize = size
        }
        override fun setSendBufferSize(size: Int) = Unit

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            connectedEndpoint = endpoint as? InetSocketAddress
            connectedTimeoutMs = timeout
            if (failOnConnect) {
                throw IOException("simulated ssl connect failure")
            }
        }

        override fun close() {
            closedFlag = true
        }

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<out String>?) = Unit
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<out String>?) = Unit
        override fun getSession(): SSLSession = throw UnsupportedOperationException()
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun startHandshake() = Unit
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = true
    }

    private class FakeSslSocketFactory(
        private val directSocket: RecordingSslSocket = RecordingSslSocket(),
        private val wrappedSocket: RecordingSslSocket = RecordingSslSocket(),
    ) : SSLSocketFactory() {
        var wrappedRaw: Socket? = null
        var wrappedHost: String? = null
        var wrappedPort: Int = -1
        var wrappedAutoClose: Boolean = false

        override fun getDefaultCipherSuites(): Array<String> = emptyArray()
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun createSocket(): Socket = directSocket

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            wrappedRaw = s
            wrappedHost = host
            wrappedPort = port
            wrappedAutoClose = autoClose
            return wrappedSocket
        }

        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
    }

    @Test
    fun directLanConnectUsesTargetPortNotSocketGetPortZero() {
        val ssl = RecordingSslSocket()
        val factory = FakeSslSocketFactory(directSocket = ssl)

        val result = OpalCastPeerClient.openConnectedTlsSocket(
            sslSocketFactory = factory,
            targetHost = "10.10.10.145",
            targetPort = 19878,
            boundSocketFactory = null,
            connectTimeoutMs = 6_000,
        )

        assertSame(ssl, result)
        assertTrue(ssl.tcpNoDelayFlag)
        assertEquals(0xB8, ssl.trafficClassValue)
        assertEquals(512 * 1024, ssl.recvBufSize)
        assertNotNull(ssl.connectedEndpoint)
        assertEquals("10.10.10.145", ssl.connectedEndpoint!!.hostString)
        assertEquals(19878, ssl.connectedEndpoint!!.port)
        assertEquals(6_000, ssl.connectedTimeoutMs)
    }

    @Test
    fun boundNetworkConnectUsesTargetPortAndWrapsRawSocket() {
        val raw = RecordingSocket()
        val wrapped = RecordingSslSocket()
        val sslFactory = FakeSslSocketFactory(wrappedSocket = wrapped)
        val boundFactory = object : SocketFactory() {
            override fun createSocket(): Socket = raw
            override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                throw UnsupportedOperationException()
        }

        val result = OpalCastPeerClient.openConnectedTlsSocket(
            sslSocketFactory = sslFactory,
            targetHost = "192.168.42.129",
            targetPort = 19878,
            boundSocketFactory = boundFactory,
            connectTimeoutMs = 4_500,
        )

        assertSame(wrapped, result)
        assertTrue(raw.tcpNoDelayFlag)
        assertEquals(1024 * 1024, raw.recvBufSize)
        assertEquals("192.168.42.129", raw.connectedEndpoint?.hostString)
        assertEquals(19878, raw.connectedEndpoint?.port)
        assertEquals(4_500, raw.connectedTimeoutMs)
        assertSame(raw, sslFactory.wrappedRaw)
        assertEquals("192.168.42.129", sslFactory.wrappedHost)
        assertEquals(19878, sslFactory.wrappedPort)
        assertTrue(sslFactory.wrappedAutoClose)
    }

    @Test
    fun closesSocketWhenDirectConnectFails() {
        val ssl = RecordingSslSocket(failOnConnect = true)
        val factory = FakeSslSocketFactory(directSocket = ssl)

        var threw = false
        try {
            OpalCastPeerClient.openConnectedTlsSocket(
                sslSocketFactory = factory,
                targetHost = "10.10.10.145",
                targetPort = 19878,
            )
        } catch (_: IOException) {
            threw = true
        }

        assertTrue(threw)
        assertTrue(ssl.closedFlag)
    }

    @Test
    fun computesAudioTrackBufferTransportHintAndFlushesSysDisconnectBeforeClose() {
        assertEquals(OpalCastPeerClient.TRANSPORT_HINT_WIFI_TLS, OpalCastPeerClient.resolveTransportHint(false))
        assertEquals(OpalCastPeerClient.TRANSPORT_HINT_USB_TETHER, OpalCastPeerClient.resolveTransportHint(true))
        assertEquals(20_000, OpalCastPeerClient.AUTHENTICATED_SO_TIMEOUT_MS)

        // Jitter-resilient AudioTrack buffer (~120ms, at least 2x minBuf) prevents Wi-Fi underrun clicks.
        val audioBuf = OpalCastPeerClient.computeAudioTrackBufferBytes(
            minBufBytes = 7680, sampleRate = 48_000, channels = 2,
        )
        assertTrue("Expected jitter-resilient AudioTrack buffer in 24..36 KiB, got $audioBuf", audioBuf in 24_576..36_864)
        assertEquals(0, audioBuf % 4096)

        val oemMinBuf = OpalCastPeerClient.computeAudioTrackBufferBytes(
            minBufBytes = 15_360, sampleRate = 48_000, channels = 2,
        )
        assertEquals(32_768, oemMinBuf)

        // Item 17: stop() must flush TYPE_SYSTEM_ACTION(SYS_DISCONNECT) BEFORE marking closed & tearing down.
        val captured = java.io.ByteArrayOutputStream()
        var flushed = false
        val trackingOut = object : java.io.OutputStream() {
            override fun write(b: Int) { captured.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { captured.write(b, off, len) }
            override fun flush() { flushed = true }
        }
        val client = OpalCastPeerClient(
            host = "127.0.0.1",
            port = 19878,
            savedAuthToken = "",
            clientId = "test-client",
            reqWidth = 1280,
            reqHeight = 720,
            reqDpi = 240,
            reqFps = 60,
            listener = object : OpalCastPeerClient.Listener {
                override fun onAuthenticated(peerName: String, authToken: String, permanent: Boolean, certFingerprint: String) {}
                override fun onVideoSizeChanged(width: Int, height: Int, fps: Int) {}
                override fun onError(message: String) {}
                override fun onDisconnected(reason: String) {}
            },
        )
        val txThread = client.startSendLoopForTest(trackingOut)
        client.stop()
        txThread.join(500L)

        assertTrue("Expected SYS_DISCONNECT frame to be flushed before stop() returned", flushed)
        val raw = captured.toByteArray()
        assertTrue("Expected OPD1 header + 5-byte SYS_DISCONNECT payload, got ${raw.size} bytes", raw.size >= 23)
        val rx = OpalCastPeerFrameCodec("Test").readFrame(java.io.ByteArrayInputStream(raw))
        assertEquals(0x27, rx?.type)
        assertEquals(OpalCastPeerClient.SYS_DISCONNECT, rx?.payload?.get(0)?.toInt()?.and(0xFF))
    }
}
