package io.github.lengsukq.opalcast.net

import android.annotation.SuppressLint
import android.content.Context
import io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore
import android.net.Network
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import io.github.lengsukq.opalcast.BuildConfig
import io.github.lengsukq.opalcast.compat.AndroidApiCompat
import io.github.lengsukq.opalcast.media.CastCameraCapturer
import io.github.lengsukq.opalcast.media.CastMicCapturer
import io.github.lengsukq.opalcast.policy.InputGuardPolicy
import io.github.lengsukq.opalcast.policy.ReceiverPolicy
import io.github.lengsukq.opalcast.policy.UplinkCoalescer
import io.github.lengsukq.opalcast.policy.UplinkFrame
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin OpalCast v1.1 TLS Binary Receiver Client (100% wire-compatible with OpalDesk
 * `RemoteStreamServer` & `OpalCastProtocol`), built for Android 5.0–17 (API 21–37).
 * Hardware video/audio decoding is delegated to [OpalCastMediaDecoder].
 */
class OpalCastClient(
    private val host: String,
    private val port: Int,
    private val savedAuthToken: String,
    private val clientId: String,
    private val reqWidth: Int,
    private val reqHeight: Int,
    private val reqDpi: Int,
    private val reqFps: Int,
    private val sessionRole: String = SESSION_ROLE_DESKTOP,
    private val appPackage: String = "",
    private val appActivity: String = "",
    private val appUserId: Int = 0,
    private val audioEnabled: Boolean = defaultAudioEnabled(sessionRole),
    private val initialDisplayMode: Int = DISPLAY_MODE_DEX,
    private val targetNetwork: Network? = null,
    private val isUsbTether: Boolean = (targetNetwork != null),
    private val preferredCodec: String = "",
    private val preferredBitrateKbps: Int = 0,
    private val defaultDisconnectReason: String = "Disconnected",
    private val defaultRejectedMessage: String = "Connection rejected by host",
    private val listener: Listener,
    private val pinContext: Context? = null,
    private val expectedDeviceFingerprint: String = "",
    private val usbAdbFingerprint: String = "",
    private val usbAdbSecret: String = "",
) {
    data class RemoteAppEntry(
        val pkg: String,
        val cls: String,
        val label: String,
        val openCount: Int = 0,
        val userId: Int = 0,
        val profileType: String = "",
    ) {
        val isSecondaryProfile: Boolean get() = userId > 0
        val appKey: String get() = ReceiverPolicy.formatAppKey(pkg, userId)
    }

    internal fun sendScopedClipboardImage(png: ByteArray): Boolean {
        if (sessionRole != SESSION_ROLE_COMPANION || remoteFiles?.isOnline() != true ||
            closed.get() || stopping.get() || !ClipboardPng.valid(png) ||
            outQueue.remainingCapacity() < 224) return false
        val payload = ByteBuffer.allocate(9 + png.size).put(1.toByte())
            .putLong(textSeq.incrementAndGet()).put(png).array()
        return outQueue.offer(UplinkFrame(OpalCastWireCodec.TYPE_INPUT_TEXT, 1,
            safeElapsedRealtimeNanos() / 1000L, payload))
    }

    internal fun sendScopedClipboardText(text: String, automatic: Boolean = false): Boolean {
        if (sessionRole != SESSION_ROLE_COMPANION || remoteFiles?.isOnline() != true ||
            closed.get() || stopping.get() || text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > 256 * 1024) return false
        val payload = OpalCastWireCodec.encodeTextEvent(text, textSeq.incrementAndGet(), false)
        if (automatic) payload[0] = 2
        return outQueue.offer(UplinkFrame(OpalCastWireCodec.TYPE_INPUT_TEXT, 0, safeElapsedRealtimeNanos() / 1000L, payload))
    }

    internal fun sendNotificationAction(action: JSONObject): Boolean {
        if (sessionRole != SESSION_ROLE_COMPANION || remoteFiles?.isOnline() != true ||
            closed.get() || stopping.get()) return false
        return outQueue.offer(UplinkFrame(0x31, 0, safeElapsedRealtimeNanos() / 1000L,
            action.toString().toByteArray(Charsets.UTF_8)))
    }

    internal fun sendMediaAction(op: String): Boolean {
        if (sessionRole != SESSION_ROLE_COMPANION || remoteFiles?.isOnline() != true ||
            closed.get() || stopping.get() || !RemoteMediaState.validAction(op)) return false
        return outQueue.offer(UplinkFrame(0x32, 0, safeElapsedRealtimeNanos() / 1000L,
            JSONObject().put("op", op).toString().toByteArray(Charsets.UTF_8)))
    }

    interface Listener {
        fun onWaitingForApproval() {}
        fun onNotificationEvent(payload: ByteArray) {}
        fun onMediaState(payload: ByteArray) {}
        fun onDeviceStatus(payload: JSONObject) {}
        fun onClipboardText(text: String) {}
        fun onClipboardImage(png: ByteArray) {}
        fun onAuthenticationRejected(message: String) {}
        fun onAuthenticated(peerName: String, authToken: String, permanent: Boolean, certFingerprint: String)
        fun onAppListReceived(apps: List<RemoteAppEntry>) {}
        fun onRemoteImeRequest(show: Boolean, inputType: Int) {}
        fun onRemoteMicState(active: Boolean, supported: Boolean, message: String) {}
        fun onRemoteCameraState(
            active: Boolean,
            supported: Boolean,
            rootRequired: Boolean,
            message: String,
            facing: String = "",
        ) {}
        fun onRemoteBlackoutChanged(blackout: Boolean) {}
        fun onRemoteFullscreenChanged(windowTitle: String) {}
        fun onDisplayModeChanged(displayMode: Int) {}
        fun onVideoSizeChanged(width: Int, height: Int, fps: Int)
        fun onError(message: String)
        fun onDisconnected(reason: String)
    }

    companion object {
        private const val TAG = "OpalCastClient"

        const val SESSION_ROLE_DESKTOP = "desktop"
        const val SESSION_ROLE_STANDALONE_APP = "standalone_app"
        const val SESSION_ROLE_APP_CATALOG = "app_catalog"
        const val SESSION_ROLE_COMPANION = "companion"

        internal fun defaultAudioEnabled(sessionRole: String): Boolean =
            sessionRole == SESSION_ROLE_DESKTOP || sessionRole == SESSION_ROLE_STANDALONE_APP

        const val DISPLAY_MODE_DEX = 0
        const val DISPLAY_MODE_MIRROR = 1

        const val SYS_HOME = 1
        const val SYS_HOME_EXIT_FULLSCREEN_ONLY = 1
        const val SYS_BACK = 2
        const val SYS_RECENTS = 3
        const val SYS_TOGGLE_DISPLAY_MODE = 4
        const val SYS_TOGGLE_BLACKOUT = 5
        const val SYS_DISCONNECT = 8

        private const val MAX_TX_BATCH = 32
        private const val IDR_THROTTLE_MS = 500L
        private const val SOCKET_CONNECT_TIMEOUT_MS = 6_000
        internal const val AUTHENTICATED_SO_TIMEOUT_MS = 20_000
        internal const val DISCONNECT_FLUSH_TIMEOUT_MS = 120L
        private const val SOCKET_RECV_BUF_BYTES = 512 * 1024
        private const val USB_TETHER_SOCKET_RECV_BUF_BYTES = 1024 * 1024
        private const val SOCKET_SEND_BUF_BYTES = 256 * 1024
        private const val REALTIME_MEDIA_TRAFFIC_CLASS = 0xB8
        private const val CLIENT_PLATFORM_ANDROID = "android"
        private const val MAX_MANUAL_BITRATE_KBPS = 100_000

        internal fun isOnMainThread(): Boolean = try {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() == main
        } catch (_: Throwable) {
            false
        }

        internal fun safeElapsedRealtimeNanos(): Long = try {
            SystemClock.elapsedRealtimeNanos()
        } catch (_: Throwable) {
            System.nanoTime()
        }

        internal fun safeUptimeMillis(): Long = try {
            SystemClock.uptimeMillis()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }

        val sharedSideBackDedup = InputGuardPolicy.SideBackKeyDeduplicator()

        private fun openConnectedTlsSocket(
            sslSocketFactory: SSLSocketFactory,
            targetHost: String,
            targetPort: Int,
            boundSocketFactory: SocketFactory? = null,
            targetAddress: InetSocketAddress? = null,
        ): SSLSocket {
            return if (boundSocketFactory != null) {
                val raw = boundSocketFactory.createSocket()
                try {
                    configureTransportSocket(raw, highThroughput = true)
                    raw.connect(targetAddress ?: InetSocketAddress(targetHost, targetPort), SOCKET_CONNECT_TIMEOUT_MS)
                    sslSocketFactory.createSocket(raw, targetHost, targetPort, true) as SSLSocket
                } catch (t: Throwable) {
                    try { raw.close() } catch (_: Throwable) {}
                    throw t
                }
            } else {
                val ssl = sslSocketFactory.createSocket() as SSLSocket
                try {
                    configureTransportSocket(ssl, highThroughput = false)
                    ssl.connect(targetAddress ?: InetSocketAddress(targetHost, targetPort), SOCKET_CONNECT_TIMEOUT_MS)
                    ssl
                } catch (t: Throwable) {
                    try { ssl.close() } catch (_: Throwable) {}
                    throw t
                }
            }
        }

        private fun configureTransportSocket(sock: Socket, highThroughput: Boolean) {
            sock.tcpNoDelay = true
            try { sock.trafficClass = REALTIME_MEDIA_TRAFFIC_CLASS } catch (_: Throwable) {}
            val recvBuf = if (highThroughput) USB_TETHER_SOCKET_RECV_BUF_BYTES else SOCKET_RECV_BUF_BYTES
            try { sock.receiveBufferSize = recvBuf } catch (_: Throwable) {}
            try { sock.sendBufferSize = SOCKET_SEND_BUF_BYTES } catch (_: Throwable) {}
        }
    }

    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val isMediaSession = sessionRole == SESSION_ROLE_DESKTOP || sessionRole == SESSION_ROLE_STANDALONE_APP
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val authCompleted = AtomicBoolean(false)
    private val outQueue = LinkedBlockingQueue<UplinkFrame>(256)
    internal val remoteFiles = if (sessionRole == SESSION_ROLE_COMPANION) RemoteFileSession { type, payload ->
        var accepted = false
        val deadline = safeUptimeMillis() + 10_000
        while (!accepted && running.get() && !stopping.get() && !closed.get() &&
            !Thread.currentThread().isInterrupted && safeUptimeMillis() < deadline) {
            if (outQueue.remainingCapacity() > 224) {
                accepted = outQueue.offer(UplinkFrame(type, 0, safeElapsedRealtimeNanos() / 1000L, payload))
            } else Thread.sleep(10)
        }
        accepted
    } else null
    private val textSeq = AtomicLong(1L)
    private val lastIdrRequestMs = AtomicLong(0L)
    private val lastRxActivityMs = AtomicLong(0L)
    private var lastGenericMouseButtons = 0
    private var suppressNonPrimaryTouchUp = false
    private var lastTouchDownButtons = MotionEvent.BUTTON_PRIMARY
    private val wireCodec = OpalCastWireCodec()

    @Volatile
    private var socket: SSLSocket? = null
    private val usbForward = io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(host)
    @Volatile private var usbPipe: io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.Pipe? = null

    @Volatile
    private var pendingUdpSocket: DatagramSocket? = null

    @Volatile
    private var udpReceiver: OpalCastUdpReceiver? = null

    private val mediaDecoder = OpalCastMediaDecoder(
        initialWidth = reqWidth,
        initialHeight = reqHeight,
        initialFps = reqFps,
        isActive = { running.get() && !closed.get() },
        onDisplayModeChanged = { listener.onDisplayModeChanged(it) },
        onVideoSizeChanged = { w, h, fps -> listener.onVideoSizeChanged(w, h, fps) },
        onRequestKeyFrame = ::requestKeyFrame,
        onRequestKeyFrameThrottled = ::requestKeyFrameThrottled,
        onAv1DecodeFailed = { av1FallbackRetry.request(safeUptimeMillis()) },
    )

    val remoteWidth: Int get() = mediaDecoder.remoteWidth
    val remoteHeight: Int get() = mediaDecoder.remoteHeight
    val remoteFps: Int get() = mediaDecoder.remoteFps
    fun submittedVideoFrameCount(): Long = mediaDecoder.submittedFrameCount()
    fun activeVideoCodecLabel(): String = mediaDecoder.activeCodecLabel()

    fun attachSurface(surface: Surface?) {
        mediaDecoder.attachSurface(surface)
    }

    fun start() {
        if (!started.compareAndSet(false, true) || stopping.get() || closed.get()) return
        if (isMediaSession && !CastTargetGate.shared.acquire(this, CastTargetGate.endpoint(host, port))) {
            closed.set(true)
            listener.onError("Another device is casting. Disconnect it first.")
            listener.onDisconnected("Another device is casting. Disconnect it first.")
            return
        }
        if (!running.compareAndSet(false, true)) return
        Thread(::ioLoop, "OpalCastRx").apply {
            isDaemon = true
            start()
        }
    }

    internal fun startSendLoopForTest(out: OutputStream): Thread {
        running.set(true)
        closed.set(false)
        stopping.set(false)
        return Thread({ sendLoop(out) }, "OpalCastTxTest").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        val flushLatch = if (running.get() && !closed.get()) {
            val latch = CountDownLatch(1)
            val disconnectFrame = UplinkFrame(
                type = OpalCastWireCodec.TYPE_SYSTEM_ACTION,
                flags = 0,
                tsUs = safeElapsedRealtimeNanos() / 1000L,
                payload = OpalCastWireCodec.encodeSystemAction(SYS_DISCONNECT, 0),
                onFlushed = { latch.countDown() },
            )
            if (outQueue.offer(disconnectFrame)) latch else null
        } else {
            null
        }
        val tearDown = Runnable {
            if (flushLatch != null) {
                try {
                    flushLatch.await(DISCONNECT_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            running.set(false)
            closed.set(true)
            runCatching { udpReceiver?.stop() }
            runCatching { pendingUdpSocket?.close() }
            runCatching { socket?.close() }
            runCatching { usbPipe?.close() }
            remoteFiles?.disconnect()
            runCatching { usbPipe?.close() }
            mediaDecoder.releaseAll()
            remoteFiles?.disconnect()
        }
        if (isOnMainThread()) {
            Thread(tearDown, "OpalCastClientStop").apply {
                isDaemon = true
                start()
            }
        } else {
            tearDown.run()
        }
    }

    fun requestKeyFrame() {
        enqueue(OpalCastWireCodec.TYPE_REQUEST_IDR, 0, ByteArray(0))
    }

    fun requestAppList() {
        enqueue(OpalCastWireCodec.TYPE_LIST_APPS, 0, ByteArray(0))
    }

    fun sendMicConfig(
        enabled: Boolean,
        sampleRate: Int = CastMicCapturer.DEFAULT_SAMPLE_RATE,
        channels: Int = CastMicCapturer.DEFAULT_CHANNELS,
    ) {
        val json = JSONObject().apply {
            put("enabled", enabled)
            put("codec", "pcm16")
            put("sampleRate", sampleRate)
            put("channels", channels)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        enqueue(OpalCastWireCodec.TYPE_MIC_CONFIG, 0, json)
    }

    fun sendMicFrame(pcm: ByteArray) {
        if (closed.get() || pcm.isEmpty() || outQueue.remainingCapacity() <= 32) return
        outQueue.offer(UplinkFrame(OpalCastWireCodec.TYPE_MIC_FRAME, 0, SystemClock.elapsedRealtimeNanos() / 1000L, pcm))
    }

    fun sendCameraConfig(
        enabled: Boolean,
        width: Int = CastCameraCapturer.DEFAULT_WIDTH,
        height: Int = CastCameraCapturer.DEFAULT_HEIGHT,
        fps: Int = CastCameraCapturer.DEFAULT_FPS,
        facing: String = "front",
    ) {
        val json = JSONObject().apply {
            put("enabled", enabled)
            put("codec", "mjpeg")
            put("width", width)
            put("height", height)
            put("fps", fps)
            put("facing", facing)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        enqueue(OpalCastWireCodec.TYPE_CAMERA_CONFIG, 0, json)
    }

    fun sendCameraFrame(jpeg: ByteArray) {
        if (closed.get() || jpeg.isEmpty() || outQueue.remainingCapacity() <= 32) return
        outQueue.offer(UplinkFrame(OpalCastWireCodec.TYPE_CAMERA_FRAME, 0, SystemClock.elapsedRealtimeNanos() / 1000L, jpeg))
    }

    fun sendResizeConfig(width: Int, height: Int, dpi: Int, fps: Int = reqFps, bitrateKbps: Int = 0) {
        val alignedW = (width.coerceIn(320, 3840) and 7.inv()).coerceAtLeast(320)
        val alignedH = (height.coerceIn(320, 3840) and 7.inv()).coerceAtLeast(320)
        val wireDpi = if (dpi <= 0) 0 else dpi.coerceIn(120, 560)
        val resolvedBitrate = if (bitrateKbps > 0) {
            bitrateKbps.coerceIn(ReceiverPolicy.MIN_BITRATE_KBPS, MAX_MANUAL_BITRATE_KBPS)
        } else {
            0
        }
        enqueue(
            OpalCastWireCodec.TYPE_RESIZE_CONFIG,
            0,
            OpalCastWireCodec.encodeResizeConfig(alignedW, alignedH, wireDpi, fps, resolvedBitrate),
        )
    }

    fun sendSystemAction(action: Int, arg: Int = 0) {
        enqueue(OpalCastWireCodec.TYPE_SYSTEM_ACTION, 0, OpalCastWireCodec.encodeSystemAction(action, arg))
    }

    fun sendKeyEvent(action: Int, keyCode: Int, metaState: Int, repeat: Int = 0) {
        enqueue(OpalCastWireCodec.TYPE_INPUT_KEY, 0, OpalCastWireCodec.encodeKeyEvent(action, keyCode, metaState, repeat))
    }

    fun sendTextEvent(text: String, commitPaste: Boolean = true) {
        if (text.isEmpty()) return
        enqueue(OpalCastWireCodec.TYPE_INPUT_TEXT, 0, OpalCastWireCodec.encodeTextEvent(text, textSeq.incrementAndGet(), commitPaste))
    }

    fun sendTouchEvent(ev: MotionEvent, viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0) return
        val count = ev.pointerCount.coerceIn(1, 10)
        val bb = ByteBuffer.allocate(3 + count * 16).order(ByteOrder.BIG_ENDIAN)
        bb.put((ev.actionMasked and 0xFF).toByte())
        bb.put((ev.actionIndex and 0xFF).toByte())
        bb.put((count and 0xFF).toByte())
        val frameSize = mediaDecoder.remoteFrameSize
        for (i in 0 until count) {
            val rx = frameSize.mapX(ev.getX(i), viewW)
            val ry = frameSize.mapY(ev.getY(i), viewH)
            bb.putInt(ev.getPointerId(i))
            bb.putFloat(rx)
            bb.putFloat(ry)
            bb.putFloat(ev.getPressure(i).coerceIn(0f, 1f))
        }
        enqueue(OpalCastWireCodec.TYPE_INPUT_TOUCH, 0, bb.array())
    }

    fun handleGenericMouseMotion(ev: MotionEvent?, viewW: Int, viewH: Int): Boolean {
        if (ev == null || !isMouseMotion(ev)) return false
        if (AndroidApiCompat.isMouseButtonPress(ev)) {
            val rawAct = AndroidApiCompat.extractActionButton(ev)
            val resolvedAct = if (rawAct != 0) rawAct else (ev.buttonState and lastGenericMouseButtons.inv())
            lastGenericMouseButtons = ev.buttonState
            if (resolvedAct == MotionEvent.BUTTON_BACK) {
                sharedSideBackDedup.tryClaimSideButtonBack(SystemClock.uptimeMillis())
            }
            if (resolvedAct != 0 && resolvedAct != MotionEvent.BUTTON_PRIMARY) {
                sendMouseEvent(ev, viewW, viewH, overrideActionButton = resolvedAct)
            }
            return true
        }
        if (AndroidApiCompat.isMouseButtonRelease(ev)) {
            val rawAct = AndroidApiCompat.extractActionButton(ev)
            val resolvedAct = if (rawAct != 0) rawAct else (lastGenericMouseButtons and ev.buttonState.inv())
            lastGenericMouseButtons = ev.buttonState
            if (resolvedAct != 0 && resolvedAct != MotionEvent.BUTTON_PRIMARY) {
                sendMouseEvent(ev, viewW, viewH, overrideActionButton = resolvedAct)
            }
            return true
        }
        return when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_EXIT,
            MotionEvent.ACTION_SCROLL,
            -> {
                sendMouseEvent(ev, viewW, viewH)
                true
            }
            else -> false
        }
    }

    fun sendMouseEvent(ev: MotionEvent, viewW: Int, viewH: Int, overrideActionButton: Int = 0) {
        if (viewW <= 0 || viewH <= 0) return
        val masked = ev.actionMasked
        val isBtnPress = AndroidApiCompat.isMouseButtonPress(ev)
        val isBtnRelease = AndroidApiCompat.isMouseButtonRelease(ev)
        if (!isBtnPress && !isBtnRelease) {
            if (AndroidApiCompat.supportsActionButtonEvents()) {
                if (masked == MotionEvent.ACTION_DOWN && ev.buttonState != 0 &&
                    (ev.buttonState and MotionEvent.BUTTON_PRIMARY) == 0
                ) {
                    suppressNonPrimaryTouchUp = true
                    return
                }
                if ((masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) && suppressNonPrimaryTouchUp) {
                    suppressNonPrimaryTouchUp = false
                    return
                }
            } else if (masked == MotionEvent.ACTION_DOWN) {
                lastTouchDownButtons = if (ev.buttonState != 0) ev.buttonState else MotionEvent.BUTTON_PRIMARY
                if ((lastTouchDownButtons and MotionEvent.BUTTON_BACK) != 0) {
                    sharedSideBackDedup.tryClaimSideButtonBack(SystemClock.uptimeMillis())
                }
            }
        }
        val frameSize = mediaDecoder.remoteFrameSize
        val rx = frameSize.mapX(ev.x, viewW)
        val ry = frameSize.mapY(ev.y, viewH)
        val mouseAction = when {
            masked == MotionEvent.ACTION_DOWN || isBtnPress -> 1
            masked == MotionEvent.ACTION_UP || isBtnRelease -> 2
            masked == MotionEvent.ACTION_SCROLL -> 3
            masked == MotionEvent.ACTION_HOVER_EXIT -> 4
            else -> 0
        }
        val actBtn = when {
            overrideActionButton != 0 -> overrideActionButton
            isBtnPress || isBtnRelease -> AndroidApiCompat.extractActionButton(ev)
            masked == MotionEvent.ACTION_DOWN ->
                if (ev.buttonState != 0) ev.buttonState else MotionEvent.BUTTON_PRIMARY
            masked == MotionEvent.ACTION_UP ->
                if (ev.buttonState != 0) ev.buttonState else lastTouchDownButtons
            else -> 0
        }
        val normButtons = when {
            isBtnPress && ev.buttonState == 0 && actBtn != 0 -> actBtn
            (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_MOVE) && ev.buttonState == 0 ->
                MotionEvent.BUTTON_PRIMARY
            else -> ev.buttonState
        }
        if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
            lastTouchDownButtons = MotionEvent.BUTTON_PRIMARY
        }
        val hScroll = if (masked == MotionEvent.ACTION_SCROLL) ev.getAxisValue(MotionEvent.AXIS_HSCROLL) else 0f
        val vScroll = if (masked == MotionEvent.ACTION_SCROLL) ev.getAxisValue(MotionEvent.AXIS_VSCROLL) else 0f

        enqueue(
            OpalCastWireCodec.TYPE_INPUT_MOUSE,
            0,
            OpalCastWireCodec.encodeMouseEvent(mouseAction, rx, ry, normButtons, actBtn, hScroll, vScroll),
        )
    }

    fun isMouseMotion(ev: MotionEvent): Boolean =
        (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)

    private fun enqueue(type: Int, flags: Int, payload: ByteArray) {
        if (stopping.get() || closed.get()) return
        outQueue.offer(UplinkFrame(type, flags, safeElapsedRealtimeNanos() / 1000L, payload))
    }

    private var effectiveAuthToken = savedAuthToken

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun openTlsSocket(): Pair<SSLSocket, String> {
        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, trustAll, SecureRandom())
        val ssl = openConnectedTlsSocket(
            sslSocketFactory = ctx.socketFactory,
            targetHost = host,
            targetPort = port,
            boundSocketFactory = targetNetwork?.socketFactory,
            targetAddress = Ipv6TlsPinStore.resolveEnrolledDomainEndpoint(pinContext, host, port),
        )
        try {
            val secureProtocols = ReceiverPolicy.filterSecureTlsProtocols(ssl.supportedProtocols)
            if (secureProtocols.isNotEmpty()) ssl.enabledProtocols = secureProtocols
            ssl.soTimeout = 10_000
            ssl.startHandshake()
            val peerCert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
            val fp = if (peerCert != null) OpalCastWireCodec.sha256Hex(peerCert.encoded) else ""
            if (usbAdbFingerprint.isNotEmpty() && (host != "127.0.0.1" ||
                    !io.github.lengsukq.opaldesk.net.UsbAdbReceiverLaunch.validSecret(usbAdbSecret) ||
                    !io.github.lengsukq.opaldesk.net.UsbAdbReceiverLaunch.validFingerprint(usbAdbFingerprint) ||
                    !usbAdbFingerprint.equals(fp, ignoreCase = true))) {
                throw javax.net.ssl.SSLHandshakeException("USB sender certificate mismatch")
            }
            if (expectedDeviceFingerprint.isNotBlank() && !expectedDeviceFingerprint.equals(fp, ignoreCase = true)) {
                val message = "Device certificate mismatch"
                listener.onAuthenticationRejected(message)
                throw javax.net.ssl.SSLHandshakeException(message)
            }
            effectiveAuthToken = if (usbAdbFingerprint.isNotEmpty()) "" else
                Ipv6TlsPinStore.validateBeforeAuth(pinContext, host, ssl, fp, savedAuthToken)
            ssl.soTimeout = 70_000
            return ssl to fp
        } catch (t: Throwable) {
            try { ssl.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun ioLoop() {
        if (isMediaSession) runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        var disconnectReason = defaultDisconnectReason
        try {
            val effectiveCodec = when {
                preferredCodec.equals(ReceiverPolicy.WIRE_CODEC_H264, ignoreCase = true) -> ReceiverPolicy.WIRE_CODEC_H264
                preferredCodec.equals(ReceiverPolicy.WIRE_CODEC_HEVC, ignoreCase = true) -> ReceiverPolicy.WIRE_CODEC_HEVC
                preferredCodec.equals(ReceiverPolicy.WIRE_CODEC_AV1, ignoreCase = true) ->
                    if (AndroidApiCompat.supportsAv1Stream(reqWidth, reqHeight, reqFps))
                        ReceiverPolicy.WIRE_CODEC_AV1
                    else AndroidApiCompat.resolvePreferredCastCodec(ReceiverPolicy.CODEC_PREF_AUTO)
                else -> AndroidApiCompat.resolvePreferredCastCodec(ReceiverPolicy.CODEC_PREF_AUTO)
            }
            val pipe = if (usbForward) io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.open(host) else null
            usbPipe = pipe
            val tls = if (pipe == null) openTlsSocket() else null
            val ssl = tls?.first
            val peerFp = tls?.second ?: io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.identity(host)
            if (usbForward) effectiveAuthToken = ""
            socket = ssl
            // stop() may have run while DNS/TLS was in flight.
            if (stopping.get() || closed.get() || !running.get()) return
            if (stopping.get() || closed.get() || !running.get()) return
            val input = BufferedInputStream(pipe?.input ?: requireNotNull(ssl).inputStream, 131_072)
            val output = BufferedOutputStream(pipe?.output ?: requireNotNull(ssl).outputStream, 65_536)

            val initialBitrateKbps = if (preferredBitrateKbps > 0) {
                preferredBitrateKbps.coerceIn(ReceiverPolicy.MIN_BITRATE_KBPS, MAX_MANUAL_BITRATE_KBPS)
            } else 0
            val localUdp = if (isMediaSession && !usbForward && usbAdbFingerprint.isEmpty()) OpalCastUdpReceiver.openLocalSocket(targetNetwork) else null
            pendingUdpSocket = localUdp
            val helloJson = JSONObject().apply {
                put("protocolVersion", BuildConfig.OPALCAST_PROTOCOL_VERSION)
                put("clientName", Build.MODEL ?: "Android")
                put("clientId", clientId)
                put("preferredCodec", effectiveCodec)
                if (effectiveCodec == ReceiverPolicy.WIRE_CODEC_AV1) {
                    put("av1FallbackHevc", AndroidApiCompat.probeLocalHardwareDecoders().hasHardwareHevc)
                }
                put("width", reqWidth)
                put("height", reqHeight)
                put("dpi", reqDpi)
                put("fps", reqFps)
                put("bitrateKbps", initialBitrateKbps)
                put("displayMode", initialDisplayMode)
                put("audioEnabled", audioEnabled)
                put("authToken", effectiveAuthToken)
                put("pinCode", if (usbForward) "" else if (usbAdbFingerprint.isEmpty()) Ipv6TlsPinStore.invitationFor(host, requireNotNull(ssl), peerFp) else "usb-adb:$usbAdbSecret")
                put("transportHint", if (usbForward) "usb_adb_android" else ReceiverPolicy.resolveTransportHint(isUsbTether))
                put("clientPlatform", CLIENT_PLATFORM_ANDROID)
                put("sessionRole", sessionRole)
                if (sessionRole == SESSION_ROLE_COMPANION) put("companionEvents", false)
                if (localUdp != null && localUdp.localPort > 0) {
                    put("udpMediaPort", localUdp.localPort)
                    put("udpFecPct", OpalCastUdpReceiver.DEFAULT_FEC_PCT)
                }
                if (appPackage.isNotEmpty()) put("appPackage", appPackage)
                if (appActivity.isNotEmpty()) put("appActivity", appActivity)
                if (appUserId > 0) put("appUserId", appUserId)
            }.toString().toByteArray(StandardCharsets.UTF_8)
            wireCodec.writeFrame(output, OpalCastWireCodec.TYPE_HELLO, 0, SystemClock.elapsedRealtimeNanos() / 1000L, helloJson)
            output.flush()

            if (usbForward || usbAdbFingerprint.isNotEmpty()) {
                // ADB and reverse lease authentication do not require wireless pairing.
            } else if (effectiveAuthToken.isBlank()) {
                listener.onWaitingForApproval()
            } else {
                Thread({
                    SystemClock.sleep(320L)
                    if (!authCompleted.get() && running.get() && !closed.get()) {
                        listener.onWaitingForApproval()
                    }
                }, "OpalCastApprovalHint").apply {
                    isDaemon = true
                    start()
                }
            }

            val txThread = Thread({ sendLoop(output) }, "OpalCastTx").apply {
                isDaemon = true
                start()
            }
            val audioThread = if (isMediaSession && audioEnabled) {
                mediaDecoder.startAudioThread()
            } else {
                null
            }

            lastRxActivityMs.set(SystemClock.uptimeMillis())
            while (running.get() && !closed.get()) {
                val frame = wireCodec.readFrame(input) ?: break
                lastRxActivityMs.set(SystemClock.uptimeMillis())
                handleDownlinkFrame(frame, peerFp, ssl)
            }
            txThread.interrupt()
            audioThread?.interrupt()
        } catch (t: Throwable) {
            if (!closed.get()) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "Cast session error (role=$sessionRole): $msg")
                disconnectReason = msg
                listener.onError(msg)
            }
        } finally {
            running.set(false)
            closed.set(true)
            runCatching { udpReceiver?.stop() }
            runCatching { pendingUdpSocket?.close() }
            runCatching { socket?.close() }
            mediaDecoder.releaseAll()
            if (isMediaSession) CastTargetGate.shared.release(this)
            listener.onDisconnected(disconnectReason)
        }
    }

    private val av1FallbackRetry = io.github.lengsukq.opaldesk.net.Av1FallbackRetry()

    private fun sendLoop(out: OutputStream) {
        var lastPingMs = safeUptimeMillis()
        var pingSeq = 1L
        val rawBatch = ArrayList<UplinkFrame>(MAX_TX_BATCH)
        val coalescedBatch = ArrayList<UplinkFrame>(MAX_TX_BATCH)
        val pingPayload = ByteArray(8)
        try {
            while (running.get() && !closed.get()) {
                val first = outQueue.poll(1000L, TimeUnit.MILLISECONDS)
                var wroteAny = false
                coalescedBatch.clear()
                if (first != null) {
                    rawBatch.clear()
                    rawBatch.add(first)
                    outQueue.drainTo(rawBatch, MAX_TX_BATCH - 1)
                    UplinkCoalescer.coalesceBatch(rawBatch, coalescedBatch)
                    for (i in 0 until coalescedBatch.size) {
                        val pkt = coalescedBatch[i]
                        wireCodec.writeFrame(out, pkt.type, pkt.flags, pkt.tsUs, pkt.payload)
                    }
                    wroteAny = true
                }
                val now = safeUptimeMillis()
                // Control request bypasses the bounded input queue; VIDEO_CONFIG acknowledges it.
                if (!stopping.get()) when (av1FallbackRetry.poll(now)) {
                    io.github.lengsukq.opaldesk.net.Av1FallbackRetry.Action.SEND -> {
                        wireCodec.writeFrame(out, OpalCastWireCodec.TYPE_REQUEST_IDR,
                            io.github.lengsukq.opaldesk.net.Av1DecoderCapabilities.DOWNGRADE_FLAG, now * 1000L, ByteArray(0))
                        wroteAny = true
                    }
                    io.github.lengsukq.opaldesk.net.Av1FallbackRetry.Action.TIMEOUT -> {
                        listener.onError("AV1 codec downgrade timed out")
                        runCatching { socket?.close() }
                        runCatching { usbPipe?.close() }
                        break
                    }
                    else -> Unit
                }
                val idleMs = now - lastRxActivityMs.get()
                val pingIntervalMs = if (idleMs >= 3_500L) 4_000L else 10_000L
                if (now - lastPingMs >= pingIntervalMs && !stopping.get()) {
                    lastPingMs = now
                    val id = pingSeq++
                    OpalCastWireCodec.writePingId(pingPayload, id)
                    wireCodec.writeFrame(out, OpalCastWireCodec.TYPE_PING, 0, now * 1000L, pingPayload)
                    wroteAny = true
                }
                if (wroteAny) {
                    out.flush()
                    for (i in 0 until coalescedBatch.size) {
                        coalescedBatch[i].onFlushed?.invoke()
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            for (i in 0 until coalescedBatch.size) {
                coalescedBatch[i].onFlushed?.invoke()
            }
            while (true) {
                val pending = outQueue.poll() ?: break
                pending.onFlushed?.invoke()
            }
        }
    }

    private fun handleDownlinkFrame(frame: OpalCastRxFrame, peerFp: String, ssl: SSLSocket?) {
        when (frame.type) {
            OpalCastWireCodec.TYPE_AUTH_RESULT -> {
                authCompleted.set(true)
                try { ssl?.soTimeout = AUTHENTICATED_SO_TIMEOUT_MS } catch (_: Throwable) {}
                if (frame.payload.isEmpty()) return
                val ok = frame.payload[0].toInt() != 0
                val jsonText = if (frame.payload.size > 1) {
                    String(frame.payload, 1, frame.payload.size - 1, StandardCharsets.UTF_8)
                } else {
                    "{}"
                }
                val obj = try { JSONObject(jsonText) } catch (_: Throwable) { JSONObject() }
                if (ok) {
                    remoteFiles?.connected()
                    val peerName = obj.optString("deviceName", host)
                    val token = obj.optString("authToken", "")
                    val permanent = obj.optBoolean("permanent", token.isNotEmpty())
                    val fp = peerFp
                    val approvedToken = if (permanent) token.ifBlank { effectiveAuthToken } else token
                    if (ssl != null && usbAdbFingerprint.isEmpty()) Ipv6TlsPinStore.rememberAfterApproval(pinContext, host, ssl, peerFp, token, permanent)
                    val udpPort = obj.optInt("udpMediaPort", 0)
                    val udpSid = obj.optInt("udpSessionId", 0)
                    val udpKeyB64 = obj.optString("udpKeyBase64", "")
                    if (isMediaSession && udpPort > 0 && udpKeyB64.isNotBlank()) {
                        val sock = pendingUdpSocket
                        val key = OpalCastUdpReceiver.decodeBase64(udpKeyB64)
                        if (sock != null && key != null && key.size == 16) {
                            pendingUdpSocket = null
                            val rx = OpalCastUdpReceiver(
                                sock, host, udpPort, udpSid, key,
                                onVideoFrame = { p, l, f, ts -> mediaDecoder.handleVideoFrame(p, l, f, ts) },
                                onAudioFrame = { p, ts -> mediaDecoder.enqueueAudioFrame(p, ts) },
                                onVideoFrameGap = { mediaDecoder.onFrameGapDetected() },
                            )
                            udpReceiver = rx
                            rx.start()
                        }
                    }
                    listener.onAuthenticated(peerName, approvedToken, permanent, fp)
                } else {
                    val err = obj.optString("message", defaultRejectedMessage)
                    listener.onAuthenticationRejected(err)
                    listener.onError(err)
                    stop()
                }
            }
            OpalCastWireCodec.TYPE_DEVICE_STATE -> OpalCastWireCodec.routeDeviceState(frame.payload, listener)
            0x1B, 0x1C, 0x13 -> remoteFiles?.receive(frame.type, frame.payload)
            0x19 -> if (sessionRole == SESSION_ROLE_COMPANION && remoteFiles?.isOnline() == true &&
                frame.payload.size <= 512 * 1024) listener.onNotificationEvent(frame.payload.copyOf())
            0x1A -> if (sessionRole == SESSION_ROLE_COMPANION && remoteFiles?.isOnline() == true &&
                frame.payload.size <= 2 * 1024 * 1024) listener.onMediaState(frame.payload)
            0x11 -> if (sessionRole == SESSION_ROLE_COMPANION && remoteFiles?.isOnline() == true) {
                if (frame.flags and 1 != 0 && frame.payload.size in 32..(ClipboardPng.MAX_BYTES + 8)) {
                    val png = frame.payload.copyOfRange(8, frame.payload.size)
                    if (ClipboardPng.valid(png)) listener.onClipboardImage(png)
                } else if (frame.flags and 1 == 0 && frame.payload.size in 8..(256 * 1024 + 8)) {
                    listener.onClipboardText(String(frame.payload, 8, frame.payload.size - 8, Charsets.UTF_8))
                }
            }
            OpalCastWireCodec.TYPE_APP_LIST -> OpalCastWireCodec.routeAppList(frame.payload, listener)
            OpalCastWireCodec.TYPE_IME_REQUEST -> OpalCastWireCodec.routeImeRequest(frame.payload, listener)
            OpalCastWireCodec.TYPE_MIC_STATE -> OpalCastWireCodec.routeMicState(frame.payload, listener)
            OpalCastWireCodec.TYPE_CAMERA_STATE -> OpalCastWireCodec.routeCameraState(frame.payload, listener)
            OpalCastWireCodec.TYPE_VIDEO_CONFIG -> if (isMediaSession) {
                if (frame.payload.size >= 11) av1FallbackRetry.acknowledge(frame.payload[0].toInt() and 0xFF)
                mediaDecoder.handleVideoConfig(frame.payload)
            }
            OpalCastWireCodec.TYPE_VIDEO_FRAME -> if (isMediaSession) mediaDecoder.handleVideoFrame(frame.payload, frame.length, frame.flags, frame.timestampUs)
            OpalCastWireCodec.TYPE_AUDIO_CONFIG -> if (isMediaSession) mediaDecoder.handleAudioConfig(frame.payload)
            OpalCastWireCodec.TYPE_AUDIO_FRAME -> if (isMediaSession) mediaDecoder.enqueueAudioFrame(frame.payload, frame.timestampUs)
            OpalCastWireCodec.TYPE_PONG -> lastRxActivityMs.set(safeUptimeMillis())
        }
    }

    private fun requestKeyFrameThrottled() {
        val nowMs = SystemClock.uptimeMillis()
        val prev = lastIdrRequestMs.get()
        if (prev == 0L || nowMs - prev >= IDR_THROTTLE_MS) {
            if (lastIdrRequestMs.compareAndSet(prev, nowMs)) requestKeyFrame()
        }
    }
}
