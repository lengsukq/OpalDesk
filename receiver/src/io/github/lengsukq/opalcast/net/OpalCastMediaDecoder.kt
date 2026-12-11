package io.github.lengsukq.opalcast.net

import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.lengsukq.opalcast.compat.AndroidApiCompat
import io.github.lengsukq.opalcast.policy.ReceiverPolicy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.Locale

/**
 * Hardware-accelerated video (`MediaCodec` HEVC/AVC → `Surface`) and low-latency audio
 * (`MediaCodec` AAC → `AudioTrack`) decoding pipeline for [OpalCastClient].
 */
internal class OpalCastMediaDecoder(
    initialWidth: Int,
    initialHeight: Int,
    initialFps: Int,
    private val isActive: () -> Boolean,
    private val onDisplayModeChanged: (Int) -> Unit,
    private val onVideoSizeChanged: (width: Int, height: Int, fps: Int) -> Unit,
    private val onRequestKeyFrame: () -> Unit,
    private val onRequestKeyFrameThrottled: () -> Unit,
    private val onAv1DecodeFailed: () -> Unit = {},
) {
    companion object {
        private const val TAG = "OpalCastMediaDecoder"
        private const val CODEC_H264 = 1
        private const val CODEC_HEVC = 2
        private const val CODEC_AV1 = 3
        private const val MIME_AV1 = "video/av01"
        private const val FLAG_VIDEO_KEYFRAME = 0x01
        private const val DECODER_RETRY_COOLDOWN_MS = 1_000L
        private const val AUDIO_PREFILL_FRAMES = 2
        private const val AUDIO_IDLE_PAUSE_MS = 320L

        private const val KEY_LOW_LATENCY = "low-latency"
        private const val KEY_PRIORITY = "priority"
        private const val KEY_OPERATING_RATE = "operating-rate"
        private const val KEY_QTI_LOW_LATENCY = "vendor.qti-ext-dec-low-latency.enable"
        private const val KEY_QTI_PICTURE_ORDER = "vendor.qti-ext-dec-picture-order.enable"
        private const val KEY_MTK_LOW_LATENCY = "vdec-lowlatency"
        private const val KEY_HISI_LOW_LATENCY = "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req"
        private const val KEY_EXYNOS_LOW_LATENCY = "vendor.rtc-ext-dec-low-latency.enable"
        private const val KEY_AMLOGIC_LOW_LATENCY = "vendor.low-latency.enable"

        private fun buildVendorFallbackPlans(
            codecName: String?,
            remoteFps: Int,
            supportsLowLatency: Boolean,
            sdkInt: Int,
        ): List<Map<String, Int>> {
            val lower = codecName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val vendorKeys = LinkedHashMap<String, Int>()
            when {
                lower.startsWith("omx.qcom") || lower.startsWith("c2.qti") -> {
                    vendorKeys[KEY_QTI_LOW_LATENCY] = 1
                }
                lower.startsWith("omx.mtk") || lower.startsWith("c2.mtk") -> vendorKeys[KEY_MTK_LOW_LATENCY] = 1
                lower.startsWith("omx.hisi") || lower.startsWith("c2.hisi") -> vendorKeys[KEY_HISI_LOW_LATENCY] = 1
                lower.startsWith("omx.exynos") || lower.startsWith("c2.exynos") -> vendorKeys[KEY_EXYNOS_LOW_LATENCY] = 1
                lower.startsWith("omx.amlogic") || lower.startsWith("c2.amlogic") -> vendorKeys[KEY_AMLOGIC_LOW_LATENCY] = 1
            }
            val clampedFps = remoteFps.coerceIn(60, 165)
            val out = ArrayList<Map<String, Int>>(7)
            val seen = HashSet<Map<String, Int>>()
            fun add(m: Map<String, Int>) { if (seen.add(m)) out.add(m) }

            if (vendorKeys.isNotEmpty()) {
                val full = LinkedHashMap<String, Int>()
                if (sdkInt >= 23) full[KEY_PRIORITY] = 0
                if (sdkInt >= 30) full[KEY_LOW_LATENCY] = 1
                full.putAll(vendorKeys)
                if (sdkInt >= 23 && !full.containsKey(KEY_OPERATING_RATE)) full[KEY_OPERATING_RATE] = clampedFps
                add(full)

                val safe = LinkedHashMap<String, Int>()
                if (sdkInt >= 23) safe[KEY_PRIORITY] = 0
                for ((k, v) in vendorKeys) if (k != KEY_OPERATING_RATE) safe[k] = v
                if (safe.isNotEmpty()) add(safe)
            }
            if (sdkInt >= 30 && (supportsLowLatency || vendorKeys.isNotEmpty())) {
                add(linkedMapOf(KEY_PRIORITY to 0, KEY_LOW_LATENCY to 1, KEY_OPERATING_RATE to clampedFps))
                add(linkedMapOf(KEY_PRIORITY to 0, KEY_LOW_LATENCY to 1))
            }
            if (sdkInt >= 23) {
                add(linkedMapOf(KEY_PRIORITY to 0, KEY_OPERATING_RATE to maxOf(120, clampedFps)))
                add(mapOf(KEY_PRIORITY to 0))
            }
            add(emptyMap())
            return out
        }
    }

    @Volatile
    var remoteFrameSize = io.github.lengsukq.opaldesk.input.DisplayGeometryCore.FrameSize(initialWidth, initialHeight)
        private set
    val remoteWidth: Int get() = remoteFrameSize.width
    val remoteHeight: Int get() = remoteFrameSize.height
    @Volatile
    var remoteFps: Int = initialFps
        private set

    private val videoLock = Any()
    private val videoInputLock = Any()
    @Volatile
    private var outputSurface: Surface? = null
    @Volatile
    private var videoCodec: MediaCodec? = null
    @Volatile private var videoMime: String = MediaFormat.MIMETYPE_VIDEO_HEVC
    private val av1FailureSent = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var av1DecodeStats: io.github.lengsukq.opaldesk.net.Av1DecodeStats? = null
    private var pendingCsd: ByteArray? = null
    private var configuredVideoW = 0
    private var configuredVideoH = 0
    private var configuredVideoFps = 0
    private var videoConfigured = false
    @Volatile
    private var awaitingInitialKeyFrame = true
    private var lastQueuedVideoTsUs = Long.MIN_VALUE
    private var lastDecoderConfigureFailMs = 0L
    @Volatile
    private var videoDrainThread: Thread? = null
    private val lastVideoDecodeErrLogMs = AtomicLong(0L)
    private val submittedOutputFrames = AtomicLong(0L)
    fun submittedFrameCount(): Long = submittedOutputFrames.get()
    fun activeCodecLabel(): String = when (videoMime) {
        MIME_AV1 -> "AV1" + (av1DecodeStats?.let { " · ${it.decodeMs()}ms" } ?: "")
        MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
        else -> "H.264"
    }

    private val audioLock = Any()
    private val audioQueue = LinkedBlockingQueue<Pair<ByteArray, Long>>(12)
    private val audioOutBufInfo = MediaCodec.BufferInfo()
    private var audioCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var audioTrackPlaying = false
    private var audioPrefillFrames = 0

    fun attachSurface(surface: Surface?) {
        var needsIdr = false
        synchronized(videoLock) {
            val surfaceChanged = outputSurface !== surface
            outputSurface = surface
            lastDecoderConfigureFailMs = 0L
            if (surface == null || !surface.isValid) {
                releaseVideoDecoderLocked()
                return
            }
            if (surfaceChanged && videoConfigured) {
                releaseVideoDecoderLocked()
            }
            val csd = pendingCsd
            if (csd != null && !videoConfigured) {
                configureVideoDecoderLocked(videoMime, remoteWidth, remoteHeight, csd)
                needsIdr = true
            } else if (surfaceChanged || !videoConfigured) {
                needsIdr = true
            }
        }
        if (needsIdr) onRequestKeyFrame()
    }

    fun startAudioThread(): Thread = Thread(::audioDecodeLoop, "OpalCastAudioDec").apply {
        isDaemon = true
        start()
    }

    fun enqueueAudioFrame(payload: ByteArray, tsUs: Long) {
        if (payload.isEmpty()) return
        if (audioQueue.size >= 8) {
            while (audioQueue.size > 4) {
                if (audioQueue.poll() == null) break
            }
        }
        if (!audioQueue.offer(payload to tsUs)) {
            audioQueue.poll()
            audioQueue.offer(payload to tsUs)
        }
    }

    fun handleVideoConfig(payload: ByteArray) {
        if (payload.size < 11) return
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val codecId = bb.get().toInt() and 0xFF
        val w = bb.short.toInt() and 0xFFFF
        val h = bb.short.toInt() and 0xFFFF
        bb.short
        bb.get()
        val fpsX100 = bb.short.toInt() and 0xFFFF
        val displayMode = bb.get().toInt() and 0xFF
        val csd = if (payload.size > 11) payload.copyOfRange(11, payload.size) else ByteArray(0)
        val mime = when (codecId) {
            CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
            CODEC_AV1 -> MIME_AV1
            else -> return // Never interpret an unknown codec as AVC.
        }

        val fps = (fpsX100 / 100).coerceIn(30, 165)
        remoteFrameSize = io.github.lengsukq.opaldesk.input.DisplayGeometryCore.FrameSize(w, h)
        remoteFps = fps
        if (displayMode == OpalCastClient.DISPLAY_MODE_DEX || displayMode == OpalCastClient.DISPLAY_MODE_MIRROR) {
            onDisplayModeChanged(displayMode)
        }
        onVideoSizeChanged(remoteWidth, remoteHeight, fps)

        synchronized(videoLock) {
            if (videoConfigured && videoMime == mime &&
                configuredVideoW == remoteWidth && configuredVideoH == remoteHeight &&
                (mime != MIME_AV1 || configuredVideoFps == fps) &&
                pendingCsd?.contentEquals(csd) == true
            ) {
                return
            }
            if (mime != MIME_AV1) av1FailureSent.set(false)
            videoMime = mime
            pendingCsd = csd
            lastDecoderConfigureFailMs = 0L
            configureVideoDecoderLocked(mime, remoteWidth, remoteHeight, csd)
        }
    }

    fun onFrameGapDetected() {
        synchronized(videoInputLock) {
            awaitingInitialKeyFrame = true
        }
        onRequestKeyFrameThrottled()
    }

    fun handleVideoFrame(payload: ByteArray, length: Int, flags: Int, tsUs: Long) {
        if (length <= 0 || length > payload.size) return
        if (videoMime == MIME_AV1 && av1FailureSent.get()) return
        synchronized(videoInputLock) {
            val codec = synchronized(videoLock) {
                if (!videoConfigured && pendingCsd != null) {
                    val now = SystemClock.uptimeMillis()
                    if (lastDecoderConfigureFailMs == 0L || now - lastDecoderConfigureFailMs >= DECODER_RETRY_COOLDOWN_MS) {
                        configureVideoDecoderLocked(videoMime, remoteWidth, remoteHeight, pendingCsd!!)
                    }
                }
                videoCodec
            } ?: return

            val isKey = (flags and FLAG_VIDEO_KEYFRAME) != 0
            if (awaitingInitialKeyFrame) {
                if (!isKey) {
                    onRequestKeyFrameThrottled()
                    return
                }
                awaitingInitialKeyFrame = false
                lastQueuedVideoTsUs = Long.MIN_VALUE
            } else if (!isKey && lastQueuedVideoTsUs != Long.MIN_VALUE && tsUs < lastQueuedVideoTsUs) {
                // Drop stale out-of-order P-frame so MediaCodec DPB never corrupts.
                return
            }

            try {
                val inIdx = codec.dequeueInputBuffer(12_000L)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)
                    if (buf != null && buf.capacity() >= length) {
                        buf.clear()
                        buf.put(payload, 0, length)
                        val mcFlags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        if (videoMime == MIME_AV1) av1DecodeStats?.submit(tsUs, SystemClock.uptimeMillis())
                        codec.queueInputBuffer(inIdx, 0, length, tsUs, mcFlags)
                        lastQueuedVideoTsUs = tsUs
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, tsUs, 0)
                        awaitingInitialKeyFrame = true
                        onRequestKeyFrameThrottled()
                    }
                } else {
                    awaitingInitialKeyFrame = true
                    onRequestKeyFrameThrottled()
                }
            } catch (t: Throwable) {
                val nowMs = SystemClock.uptimeMillis()
                val prevMs = lastVideoDecodeErrLogMs.get()
                if (prevMs == 0L || nowMs - prevMs >= 5_000L) {
                    if (lastVideoDecodeErrLogMs.compareAndSet(prevMs, nowMs)) {
                        Log.w(TAG, "Video decode frame error", t)
                    }
                }
                synchronized(videoLock) {
                    if (videoCodec === codec) {
                        signalAv1Failure()
                        releaseVideoDecoderLocked()
                    }
                }
                awaitingInitialKeyFrame = true
                lastQueuedVideoTsUs = Long.MIN_VALUE
                onRequestKeyFrame()
            }
        }
    }

    fun handleAudioConfig(payload: ByteArray) {
        if (payload.size < 6) return
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        bb.get()
        val sampleRate = bb.int.coerceIn(16_000, 96_000)
        val channels = (bb.get().toInt() and 0xFF).coerceIn(1, 2)
        val asc = if (payload.size > 6) payload.copyOfRange(6, payload.size) else ByteArray(0)

        synchronized(audioLock) {
            releaseAudioDecoderLocked()
            try {
                val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
                fmt.setInteger(MediaFormat.KEY_IS_ADTS, 0)
                if (asc.isNotEmpty()) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(asc))
                codec.configure(fmt, null, null, 0)
                codec.start()

                val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(4096)
                val trackBufBytes = ReceiverPolicy.computeAudioTrackBufferBytes(minBuf, sampleRate, channels)
                val track = AndroidApiCompat.createAudioTrack(sampleRate, channels, trackBufBytes)
                audioCodec = codec
                audioTrack = track
                audioTrackPlaying = false
                audioPrefillFrames = 0
            } catch (t: Throwable) {
                Log.w(TAG, "Audio decoder init failed", t)
                releaseAudioDecoderLocked()
            }
        }
    }

    fun releaseAll() {
        synchronized(videoLock) { releaseVideoDecoderLocked() }
        synchronized(audioLock) { releaseAudioDecoderLocked() }
    }

    private fun signalAv1Failure() {
        if (videoMime == MIME_AV1 && av1FailureSent.compareAndSet(false, true)) onAv1DecodeFailed()
    }

    private fun configureVideoDecoderLocked(mime: String, width: Int, height: Int, csd: ByteArray) {
        if (mime == MIME_AV1 && av1FailureSent.get()) return
        val surf = outputSurface
        if (surf == null || !surf.isValid) {
            videoConfigured = false
            return
        }
        releaseVideoDecoderLocked()
        AndroidApiCompat.configureSurfaceFrameRate(surf, remoteFps)

        val candidates = ArrayList<Pair<String?, Boolean>>(3).apply {
            if (mime == MIME_AV1) {
                for (candidate in io.github.lengsukq.opaldesk.net.Av1DecoderCapabilities.candidates(width, height, remoteFps)) {
                    add(candidate.name to candidate.lowLatency)
                }
            } else {
                val preferred = AndroidApiCompat.selectPreferredDecoder(mime)
                if (preferred.hwName != null) add(preferred.hwName to preferred.supportsLowLatency)
                add(null to false)
                if (preferred.swName != null && preferred.swName != preferred.hwName) add(preferred.swName to false)
            }
        }
        var lastErr: Throwable? = null
        for ((codecName, supportsLowLatency) in candidates) {
            val plans = buildVendorFallbackPlans(codecName, remoteFps, supportsLowLatency, Build.VERSION.SDK_INT)
            for (plan in plans) {
                var codec: MediaCodec? = null
                try {
                    codec = if (codecName != null) {
                        MediaCodec.createByCodecName(codecName)
                    } else {
                        MediaCodec.createDecoderByType(mime)
                    }
                    val fmt = MediaFormat.createVideoFormat(mime, width, height)
                    for ((k, v) in plan) {
                        fmt.setInteger(k, v)
                    }
                    if (csd.isNotEmpty()) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    codec.configure(fmt, surf, null, 0)
                    codec.start()
                    av1DecodeStats = if (mime == MIME_AV1) io.github.lengsukq.opaldesk.net.Av1DecodeStats() else null
                    videoCodec = codec
                    if (mime == MIME_AV1) Log.i(TAG, "AV1 hardware decoder started: ${codec.name} ${width}x${height}@${remoteFps}")
                    configuredVideoW = width
                    configuredVideoH = height
                    configuredVideoFps = remoteFps
                    videoConfigured = true
                    awaitingInitialKeyFrame = true
                    lastQueuedVideoTsUs = Long.MIN_VALUE
                    lastDecoderConfigureFailMs = 0L
                    startVideoDrainThreadLocked(codec)
                    return
                } catch (t: Throwable) {
                    lastErr = t
                    try { codec?.release() } catch (_: Throwable) {}
                }
            }
        }
        lastDecoderConfigureFailMs = SystemClock.uptimeMillis()
        if (mime == MIME_AV1) signalAv1Failure()
        Log.w(TAG, "Video decoder configure failed ($mime ${width}x${height})", lastErr)
        releaseVideoDecoderLocked()
    }

    private fun startVideoDrainThreadLocked(codec: MediaCodec) {
        val isAv1Decoder = videoMime == MIME_AV1
        val stats = if (isAv1Decoder) av1DecodeStats else null
        videoDrainThread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            val info = MediaCodec.BufferInfo()
            while (isActive() && videoCodec === codec) {
                try {
                    var latestIdx = codec.dequeueOutputBuffer(info, 12_000L)
                    if (latestIdx >= 0) {
                        if (stats?.output(info.presentationTimeUs, SystemClock.uptimeMillis()) == true) {
                            Log.i(TAG, "AV1 decode codec=${codec.name} submitToOutput=${stats.decodeMs()}ms pending=${stats.pendingCount()}")
                        }
                        while (true) {
                            val nextIdx = codec.dequeueOutputBuffer(info, 0L)
                            if (nextIdx >= 0) {
                                stats?.output(info.presentationTimeUs, SystemClock.uptimeMillis())
                                codec.releaseOutputBuffer(latestIdx, false)
                                latestIdx = nextIdx
                            } else {
                                break
                            }
                        }
                        codec.releaseOutputBuffer(latestIdx, true)
                        submittedOutputFrames.incrementAndGet()
                    }
                } catch (_: Throwable) {
                    if (isAv1Decoder && videoCodec === codec) signalAv1Failure()
                    break
                }
            }
        }, "OpalCastVideoOut").apply {
            isDaemon = true
            start()
        }
    }

    private fun audioDecodeLoop() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        while (isActive()) {
            try {
                val item = audioQueue.poll(AUDIO_IDLE_PAUSE_MS, TimeUnit.MILLISECONDS)
                if (item == null) {
                    pauseAudioTrackOnIdle()
                    continue
                }
                handleAudioFrame(item.first, item.second)
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
            }
        }
    }

    private fun pauseAudioTrackOnIdle() {
        synchronized(audioLock) {
            val track = audioTrack ?: return
            if (audioTrackPlaying) {
                try {
                    track.pause()
                    track.flush()
                } catch (_: Throwable) {
                }
                audioTrackPlaying = false
                audioPrefillFrames = 0
            }
        }
    }

    private fun handleAudioFrame(payload: ByteArray, tsUs: Long) {
        if (payload.isEmpty()) return
        synchronized(audioLock) {
            val codec = audioCodec ?: return
            val track = audioTrack ?: return
            try {
                val inIdx = codec.dequeueInputBuffer(8_000L)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)
                    if (buf != null && buf.capacity() >= payload.size) {
                        buf.clear()
                        buf.put(payload)
                        codec.queueInputBuffer(inIdx, 0, payload.size, tsUs, 0)
                    }
                }
                val info = audioOutBufInfo
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, 0L)
                    if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            if (!audioTrackPlaying) {
                                writePcmBlocking(track, outBuf, info.size)
                                audioPrefillFrames++
                                if (audioPrefillFrames >= AUDIO_PREFILL_FRAMES) {
                                    track.play()
                                    audioTrackPlaying = true
                                }
                            } else {
                                writePcmBlocking(track, outBuf, info.size)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun writePcmBlocking(track: AudioTrack, src: ByteBuffer, totalBytes: Int) {
        var remaining = totalBytes
        while (remaining > 0 && isActive()) {
            val written = track.write(src, remaining, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            remaining -= written
        }
    }

    private fun releaseVideoDecoderLocked() {
        videoConfigured = false
        val c = videoCodec
        videoCodec = null
        val t = videoDrainThread
        videoDrainThread = null
        t?.interrupt()
        if (c != null) {
            try { c.stop() } catch (_: Throwable) {}
            try { c.release() } catch (_: Throwable) {}
        }
    }

    private fun releaseAudioDecoderLocked() {
        audioQueue.clear()
        audioTrackPlaying = false
        audioPrefillFrames = 0
        val t = audioTrack
        audioTrack = null
        if (t != null) {
            try { t.stop() } catch (_: Throwable) {}
            try { t.release() } catch (_: Throwable) {}
        }
        val c = audioCodec
        audioCodec = null
        if (c != null) {
            try { c.stop() } catch (_: Throwable) {}
            try { c.release() } catch (_: Throwable) {}
        }
    }
}
