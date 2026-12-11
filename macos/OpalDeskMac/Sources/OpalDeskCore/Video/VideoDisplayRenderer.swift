@preconcurrency import AVFoundation
import CoreGraphics
import CoreImage
@preconcurrency import CoreMedia
import Foundation
import VideoToolbox
import os

public struct VideoRendererMetrics: Sendable, Equatable {
    public var width: Int = 0
    public var height: Int = 0
    public var rotation: Int = 0
    public var codec: OpalCastVideoCodec?
    public var currentFPS: Double = 0
    public var bitrateKbps: Double = 0
    public var totalFramesDecoded: UInt64 = 0
    public var droppedFrames: UInt64 = 0

    public init() {}
}

/// Encoded video frame snapshot delivered to attached passthrough recorders or on-demand frame taps.
/// Retains the existing `CMSampleBuffer` reference with zero bitstream copying.
public struct VideoEncodedFrameSample: @unchecked Sendable {
    public let sampleBuffer: CMSampleBuffer
    public let formatDescription: CMVideoFormatDescription
    public let timestampUs: Int64
    public let isKeyframe: Bool
    public let rotation: Int
    public let codec: OpalCastVideoCodec

    public init(
        sampleBuffer: CMSampleBuffer,
        formatDescription: CMVideoFormatDescription,
        timestampUs: Int64,
        isKeyframe: Bool,
        rotation: Int = 0,
        codec: OpalCastVideoCodec = .hevc
    ) {
        self.sampleBuffer = sampleBuffer
        self.formatDescription = formatDescription
        self.timestampUs = timestampUs
        self.isKeyframe = isKeyframe
        self.rotation = rotation
        self.codec = codec
    }
}

/// Zero-copy hardware VideoToolbox decoder & renderer backed by `AVSampleBufferDisplayLayer`.
/// Accepts Annex-B `VIDEO_CONFIG` and `VIDEO_FRAME` payloads, automatically handles dynamic
/// resolution/parameter-set changes, requests IDR keyframes on decoder recovery, and exposes
/// zero-overhead passthrough sample taps and on-demand frame capture for screenshots & recording.
public final class VideoDisplayRenderer: @unchecked Sendable {
    public typealias EncodedFrameTap = @Sendable (VideoEncodedFrameSample) -> Void

    private static let maxPendingDecodeFrames: Int = 4
    private static let hudUpdateIntervalNs: UInt64 = 500_000_000 // 0.5s
    private static let idrThrottleIntervalNs: UInt64 = 500_000_000 // 0.5s
    private static let maxGopCacheFrames: Int = 180
    private static let maxGopCacheBytes: Int = 16 * 1024 * 1024 // 16 MiB bounded GOP reference cache

    private struct DecoderState: @unchecked Sendable {
        var codec: OpalCastVideoCodec = .hevc
        var parameterSets = ExtractedParameterSets()
        var av1Sequence: Av1Obu.Sequence?
        var av1FailureSent = false
        var av1FallbackGeneration: UInt64 = 0
        var formatDescription: CMVideoFormatDescription?
        var awaitingKeyframe: Bool = true
        var pendingDecodeFrames: Int = 0
        var streamGeneration: UInt64 = 0
        var lastIDRRequestNs: UInt64 = 0
        var metrics = VideoRendererMetrics()
        var windowFrameCount: Int = 0
        var windowByteCount: Int = 0
        var windowStartNs: UInt64 = DispatchTime.now().uptimeNanoseconds
        // Bounded GOP reference cache (retains existing CMSampleBuffer refs only; zero copy / zero decode on hot path).
        var cachedGopSamples: [CMSampleBuffer] = []
        var cachedGopByteCount: Int = 0
        var cachedGopFormatDescription: CMVideoFormatDescription?
        var cachedGopComplete: Bool = false
        var firstFramePending: Bool = true
    }

    public let displayLayer: AVSampleBufferDisplayLayer
    private let sampleRenderer: AVSampleBufferVideoRenderer
    private let decodeQueue = DispatchQueue(label: "io.github.lengsukq.opaldesk.mac.video-decode", qos: .userInteractive)
    private let state = OSAllocatedUnfairLock(initialState: DecoderState())
    private let callbacks = OSAllocatedUnfairLock<(
        onRequestIDR: (@Sendable () -> Void)?,
        onMetricsUpdate: (@Sendable (VideoRendererMetrics) -> Void)?,
        onAv1DecodeFailed: (@Sendable () -> Void)?,
        onAv1FallbackTimeout: (@Sendable () -> Void)?
    )>(initialState: (nil, nil, nil, nil))
    private let frameTaps = OSAllocatedUnfairLock<[UUID: EncodedFrameTap]>(initialState: [:])

    @MainActor
    public init() {
        let layer = AVSampleBufferDisplayLayer()
        layer.videoGravity = .resizeAspect
        layer.backgroundColor = CGColor.black
        self.displayLayer = layer
        self.sampleRenderer = layer.sampleBufferRenderer
    }

    public func setCallbacks(
        onRequestIDR: (@Sendable () -> Void)?,
        onMetricsUpdate: (@Sendable (VideoRendererMetrics) -> Void)?,
        onAv1DecodeFailed: (@Sendable () -> Void)? = nil,
        onAv1FallbackTimeout: (@Sendable () -> Void)? = nil
    ) {
        callbacks.withLock {
            $0.onRequestIDR = onRequestIDR
            $0.onMetricsUpdate = onMetricsUpdate
            $0.onAv1DecodeFailed = onAv1DecodeFailed
            $0.onAv1FallbackTimeout = onAv1FallbackTimeout
        }
    }

    // MARK: - Encoded Frame Tap & On-Demand Frame Capture

    /// Registers a thread-safe passthrough frame tap invoked on `decodeQueue` whenever a valid
    /// `CMSampleBuffer` is submitted for display. Zero overhead when no taps are registered.
    @discardableResult
    public func addEncodedFrameTap(_ handler: @escaping EncodedFrameTap) -> UUID {
        let token = UUID()
        frameTaps.withLock { $0[token] = handler }
        return token
    }

    /// Removes a previously registered encoded frame tap.
    public func removeEncodedFrameTap(_ token: UUID) {
        frameTaps.withLock { _ = $0.removeValue(forKey: token) }
    }

    /// Returns `true` when at least one passthrough frame tap (e.g. screen recorder) is attached.
    public var hasEncodedFrameTaps: Bool {
        frameTaps.withLock { !$0.isEmpty }
    }

    /// Latest active `CMVideoFormatDescription`, if configured.
    public var currentFormatDescription: CMVideoFormatDescription? {
        state.withLock { $0.formatDescription }
    }

    /// Returns `true` when at least one decodable keyframe-anchored frame is cached for screenshot capture.
    public var hasCachedFrame: Bool {
        state.withLock { !$0.cachedGopSamples.isEmpty && $0.cachedGopFormatDescription != nil }
    }

    /// Explicitly requests a fresh IDR keyframe from the remote Android encoder.
    public func requestIDR(bypassThrottle: Bool = false) {
        if bypassThrottle {
            let nowNs = DispatchTime.now().uptimeNanoseconds
            state.withLock { $0.lastIDRRequestNs = nowNs }
            let cb = callbacks.withLock { $0.onRequestIDR }
            cb?()
        } else {
            requestIDRThrottled()
        }
    }

    private struct SendableSampleBuffer: @unchecked Sendable {
        let value: CMSampleBuffer
    }

    private struct GopSnapshot: @unchecked Sendable {
        let samples: [CMSampleBuffer]
        let formatDescription: CMVideoFormatDescription
    }

    private struct PixelBufferBox: @unchecked Sendable {
        var buffer: CVPixelBuffer?
    }

    /// Captures the latest displayed frame on demand into a `CGImage` using an ephemeral
    /// hardware `VTDecompressionSession` over the cached GOP reference buffer.
    /// Consumes zero extra CPU/GPU while streaming when not invoked.
    public func captureCurrentFrameCGImage() -> CGImage? {
        let snapshot: GopSnapshot? = state.withLock { s in
            guard !s.cachedGopSamples.isEmpty, let desc = s.cachedGopFormatDescription else {
                return nil
            }
            return GopSnapshot(samples: s.cachedGopSamples, formatDescription: desc)
        }
        guard let snapshot else { return nil }
        return Self.decodeCGImage(from: snapshot.samples, formatDescription: snapshot.formatDescription)
    }

    /// Captures the latest displayed frame asynchronously off the caller's thread.
    /// If the cached GOP is empty or truncated (e.g. before the first IDR), requests an IDR keyframe
    /// and waits up to `timeoutSeconds` for a clean decodable keyframe.
    public func captureCurrentFrameCGImageAsync(timeoutSeconds: Double = 2.0) async -> CGImage? {
        let fastSnapshot: GopSnapshot? = state.withLock { s in
            guard s.cachedGopComplete, !s.cachedGopSamples.isEmpty, let desc = s.cachedGopFormatDescription else {
                return nil
            }
            return GopSnapshot(samples: s.cachedGopSamples, formatDescription: desc)
        }

        if let fastSnapshot {
            return await Task.detached(priority: .userInitiated) {
                Self.decodeCGImage(from: fastSnapshot.samples, formatDescription: fastSnapshot.formatDescription)
            }.value
        }

        // Request an IDR keyframe and wait briefly for a clean single-frame decode.
        let clampedTimeoutNs = UInt64(max(timeoutSeconds, 0.05) * 1_000_000_000)
        let receivedSample: VideoEncodedFrameSample? = await withCheckedContinuation { continuation in
            let gate = OSAllocatedUnfairLock<(resumed: Bool, token: UUID?, timeoutTask: Task<Void, Never>?)>(
                initialState: (false, nil, nil)
            )

            let finish: @Sendable (VideoEncodedFrameSample?) -> Void = { [weak self] sample in
                let result: (shouldResume: Bool, token: UUID?, timeoutTask: Task<Void, Never>?) = gate.withLock { g in
                    guard !g.resumed else { return (false, nil, nil) }
                    g.resumed = true
                    let tok = g.token
                    let task = g.timeoutTask
                    g.token = nil
                    g.timeoutTask = nil
                    return (true, tok, task)
                }
                result.timeoutTask?.cancel()
                if let tokenToRemove = result.token {
                    self?.removeEncodedFrameTap(tokenToRemove)
                }
                if result.shouldResume {
                    continuation.resume(returning: sample)
                }
            }

            let token = self.addEncodedFrameTap { sample in
                guard sample.isKeyframe else { return }
                finish(sample)
            }
            let alreadyResumed: Bool = gate.withLock { g in
                if g.resumed {
                    return true
                }
                g.token = token
                return false
            }
            if alreadyResumed {
                self.removeEncodedFrameTap(token)
                return
            }

            let timeoutTask = Task.detached(priority: .utility) {
                do {
                    try await Task.sleep(nanoseconds: clampedTimeoutNs)
                } catch {
                    return
                }
                finish(nil)
            }
            let finishedBeforeTimeoutInstall: Bool = gate.withLock { g in
                if g.resumed {
                    return true
                }
                g.timeoutTask = timeoutTask
                return false
            }
            if finishedBeforeTimeoutInstall {
                timeoutTask.cancel()
                return
            }

            self.requestIDR(bypassThrottle: true)
        }

        if let receivedSample {
            return await Task.detached(priority: .userInitiated) {
                Self.decodeCGImage(from: [receivedSample.sampleBuffer], formatDescription: receivedSample.formatDescription)
            }.value
        }

        // Last-resort fallback to any cached keyframe if IDR request timed out.
        return await Task.detached(priority: .userInitiated) { [weak self] in
            self?.captureCurrentFrameCGImage()
        }.value
    }

    public func reset() {
        let resetGeneration: UInt64 = state.withLock { s in
            s.streamGeneration &+= 1
            s.av1FailureSent = false
            s.av1FallbackGeneration &+= 1
            s.pendingDecodeFrames = 0
            s.awaitingKeyframe = true
            s.cachedGopSamples.removeAll(keepingCapacity: false)
            s.cachedGopByteCount = 0
            s.cachedGopFormatDescription = nil
            s.cachedGopComplete = false
            return s.streamGeneration
        }
        decodeQueue.async { [weak self] in
            guard let self else { return }
            let stillCurrent: Bool = self.state.withLock { s in
                guard s.streamGeneration == resetGeneration else { return false }
                s.parameterSets = ExtractedParameterSets()
                s.av1Sequence = nil
                s.formatDescription = nil
                s.awaitingKeyframe = true
                s.firstFramePending = true
                s.windowFrameCount = 0
                s.windowByteCount = 0
                s.windowStartNs = DispatchTime.now().uptimeNanoseconds
                s.metrics = VideoRendererMetrics()
                return true
            }
            if stillCurrent {
                self.sampleRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
            }
        }
    }

    /// Processes an incoming `0x01 VIDEO_CONFIG` payload containing codec metadata and Annex-B CSD.
    public func configure(_ config: VideoConfigPayload) {
        let configGeneration = state.withLock { $0.streamGeneration }
        decodeQueue.async { [weak self] in
            guard let self else { return }
            guard self.state.withLock({ $0.streamGeneration == configGeneration }) else { return }

            let units = AnnexBParser.splitNALUnits(from: config.csd, codec: config.codec)
            let extracted = AnnexBParser.extractParameterSets(from: units, codec: config.codec)

            let createdFormat: CMVideoFormatDescription?
            let av1Sequence = config.codec == .av1 ? Av1Obu.sequence(in: config.csd) : nil
            if config.codec == .av1 {
                createdFormat = av1Sequence.flatMap { Av1Obu.formatDescription(sequence: $0, width: Int(config.width), height: Int(config.height)) }
            } else if extracted.isComplete(for: config.codec) {
                do {
                    createdFormat = try AnnexBParser.makeFormatDescription(from: extracted, codec: config.codec)
                } catch {
                    OpalDeskLog.video.error("Failed to build format description from VIDEO_CONFIG: \(error.localizedDescription, privacy: .public)")
                    createdFormat = nil
                }
            } else {
                createdFormat = nil
            }

            let metricsSnapshot: VideoRendererMetrics? = self.state.withLock { s in
                guard s.streamGeneration == configGeneration else { return nil }
                if config.codec != .av1 {
                    s.av1FailureSent = false
                    s.av1FallbackGeneration &+= 1
                }
                s.codec = config.codec
                s.parameterSets = extracted
                s.av1Sequence = av1Sequence
                s.formatDescription = createdFormat
                s.awaitingKeyframe = true
                s.firstFramePending = true
                s.metrics.codec = config.codec
                s.metrics.width = Int(config.width)
                s.metrics.height = Int(config.height)
                s.metrics.rotation = Int(config.rotation)
                s.cachedGopSamples.removeAll(keepingCapacity: false)
                s.cachedGopByteCount = 0
                s.cachedGopFormatDescription = nil
                s.cachedGopComplete = false
                return s.metrics
            }
            guard let metricsSnapshot else { return }

            // Flush previous stream geometry cleanly so VideoToolbox accepts the new format description.
            self.sampleRenderer.flush()
            OpalDeskLog.info("video", "Renderer configured: codec=\(config.codec), size=\(config.width)x\(config.height), formatReady=\(createdFormat != nil)")
            self.emitMetrics(metricsSnapshot)
        }
    }

    /// Processes an incoming `0x02 VIDEO_FRAME` Annex-B payload and submits it immediately to VideoToolbox.
    /// Applies low-latency backlog shedding so `decodeQueue` never builds up multi-frame lag.
    public func enqueueFrame(payload: Data, flags: OpalCastVideoFrameFlags, timestampUs: Int64) {
        let isMarkedKey = flags.contains(.keyframe)
        let (shouldDropBacklog, generation): (Bool, UInt64) = state.withLock { s in
            let gen = s.streamGeneration
            if s.pendingDecodeFrames >= Self.maxPendingDecodeFrames && !isMarkedKey {
                s.metrics.droppedFrames += 1
                return (true, gen)
            }
            s.pendingDecodeFrames += 1
            return (false, gen)
        }
        if shouldDropBacklog {
            // Defer `awaitingKeyframe = true` onto `decodeQueue` in FIFO order so already-queued
            // continuous frames ahead of this dropped P-frame still decode cleanly.
            decodeQueue.async { [weak self] in
                guard let self else { return }
                self.state.withLock { s in
                    guard s.streamGeneration == generation else { return }
                    s.awaitingKeyframe = true
                }
            }
            requestIDRThrottled()
            return
        }
        decodeQueue.async { [weak self] in
            guard let self else { return }
            let stillCurrent: Bool = self.state.withLock { s in
                guard s.streamGeneration == generation else { return false }
                s.pendingDecodeFrames = max(0, s.pendingDecodeFrames - 1)
                return true
            }
            guard stillCurrent else { return }
            self.processVideoFrame(payload: payload, flags: flags, timestampUs: timestampUs)
        }
    }

    // MARK: - Decode Pipeline (runs on `decodeQueue`)

    private func processVideoFrame(payload: Data, flags: OpalCastVideoFrameFlags, timestampUs: Int64) {
        guard !payload.isEmpty else { return }

        let renderer = sampleRenderer
        let codec = state.withLock { $0.codec }
        if codec == .av1 && state.withLock({ $0.av1FailureSent }) { return }
        if renderer.status == .failed {
            if codec == .av1 {
                reportAv1Failure()
                return
            }
            OpalDeskLog.warn("video", "Renderer failed; flushing and requesting IDR: \(renderer.error?.localizedDescription ?? "unknown")")
            renderer.flush()
            state.withLock { $0.awaitingKeyframe = true }
            requestIDRThrottled()
        }

        let ranges = codec == .av1 ? [] : AnnexBParser.splitNALRanges(from: payload, codec: codec)
        guard codec == .av1 || !ranges.isEmpty else { return }

        // Handle inline SPS/PPS/VPS updates only when parameter-set NALs are actually present.
        if codec == .av1 {
            if flags.contains(.keyframe), let sequence = Av1Obu.sequence(in: payload) {
                let (previous, width, height) = state.withLock { ($0.av1Sequence, $0.metrics.width, $0.metrics.height) }
                if sequence != previous || state.withLock({ $0.formatDescription == nil }) {
                    let desc = Av1Obu.formatDescription(sequence: sequence, width: width, height: height)
                    state.withLock { s in
                        s.av1Sequence = sequence
                        s.formatDescription = desc
                        s.awaitingKeyframe = true
                    }
                    renderer.flush()
                }
            }
        } else if flags.contains(.configInline) || AnnexBParser.hasParameterSetNAL(in: ranges, codec: codec) {
            let inlineParams = AnnexBParser.extractParameterSets(from: payload, ranges: ranges, codec: codec)
            if !inlineParams.sps.isEmpty || !inlineParams.pps.isEmpty || !inlineParams.vps.isEmpty {
                updateParameterSetsIfChanged(inlineParams, codec: codec)
            }
        }

        let (vclByteCount, containsKeyframeNAL) = codec == .av1 ? (payload.count, false) : AnnexBParser.inspectLengthPrefixed(ranges: ranges, codec: codec)
        guard vclByteCount > 0 else { return }

        let isKeyframe = flags.contains(.keyframe) || containsKeyframeNAL

        let (formatDesc, shouldDropForIDR): (CMVideoFormatDescription?, Bool) = state.withLock { s in
            guard let desc = s.formatDescription else {
                s.metrics.droppedFrames += 1
                return (nil, true)
            }
            if s.awaitingKeyframe && !isKeyframe {
                s.metrics.droppedFrames += 1
                return (nil, true)
            }
            if isKeyframe {
                s.awaitingKeyframe = false
            }
            return (desc, false)
        }

        guard let formatDescription = formatDesc, !shouldDropForIDR else {
            if codec == .av1 && isKeyframe && formatDesc == nil {
                reportAv1Failure()
                return
            }
            requestIDRThrottled()
            return
        }

        // Check renderer readiness BEFORE allocating CMBlockBuffer so dropped frames do zero memory copies.
        if !renderer.isReadyForMoreMediaData && !isKeyframe {
            state.withLock { s in
                s.metrics.droppedFrames += 1
                s.awaitingKeyframe = true
            }
            requestIDRThrottled()
            return
        }

        guard let sampleBuffer = makeSampleBuffer(
            sourcePayload: payload,
            ranges: ranges,
            vclByteCount: vclByteCount,
            codec: codec,
            formatDescription: formatDescription,
            timestampUs: timestampUs,
            isKeyframe: isKeyframe
        ) else {
            if codec == .av1 { reportAv1Failure() }
            state.withLock { $0.metrics.droppedFrames += 1 }
            return
        }

        renderer.enqueue(sampleBuffer)
        let boxedSample = SendableSampleBuffer(value: sampleBuffer)
        let (currentRotation, firstFrame): (Int, Bool) = state.withLock { s in
            let pending = s.firstFramePending
            s.firstFramePending = false
            if isKeyframe {
                s.cachedGopSamples = [boxedSample.value]
                s.cachedGopByteCount = vclByteCount
                s.cachedGopFormatDescription = formatDescription
                s.cachedGopComplete = true
            } else if s.cachedGopComplete,
                      s.cachedGopSamples.count < Self.maxGopCacheFrames,
                      (s.cachedGopByteCount + vclByteCount) <= Self.maxGopCacheBytes
            {
                s.cachedGopSamples.append(boxedSample.value)
                s.cachedGopByteCount += vclByteCount
            } else {
                s.cachedGopComplete = false
            }
            return (s.metrics.rotation, pending)
        }
        if firstFrame {
            OpalDeskLog.info("video", "First sample submitted: codec=\(codec), keyframe=\(isKeyframe)")
        }

        let activeTaps: [EncodedFrameTap]? = frameTaps.withLock { taps in
            taps.isEmpty ? nil : Array(taps.values)
        }
        if let activeTaps {
            let encodedSample = VideoEncodedFrameSample(
                sampleBuffer: sampleBuffer,
                formatDescription: formatDescription,
                timestampUs: timestampUs,
                isKeyframe: isKeyframe,
                rotation: currentRotation,
                codec: codec
            )
            for tap in activeTaps {
                tap(encodedSample)
            }
        }

        recordDecodedFrame(byteCount: payload.count, formatDescription: formatDescription)
    }

    private func reportAv1Failure() {
        let generation: UInt64? = state.withLock { s in
            guard s.codec == .av1, !s.av1FailureSent else { return nil }
            s.av1FailureSent = true
            s.av1FallbackGeneration &+= 1
            return s.av1FallbackGeneration
        }
        if let generation {
            OpalDeskLog.warn("video", "AV1 decoding failed; requesting session codec downgrade")
            retryAv1Fallback(generation: generation, attempt: 0)
        }
    }

    private func retryAv1Fallback(generation: UInt64, attempt: Int) {
        guard state.withLock({ $0.av1FailureSent && $0.codec == .av1 && $0.av1FallbackGeneration == generation }) else { return }
        if attempt >= 10 {
            OpalDeskLog.warn("video", "AV1 codec downgrade timed out")
            callbacks.withLock { $0.onAv1FallbackTimeout }?()
            return
        }
        callbacks.withLock { $0.onAv1DecodeFailed }?()
        decodeQueue.asyncAfter(deadline: .now() + 1) { [weak self] in
            self?.retryAv1Fallback(generation: generation, attempt: attempt + 1)
        }
    }

    private func updateParameterSetsIfChanged(_ incoming: ExtractedParameterSets, codec: OpalCastVideoCodec) {
        var merged = state.withLock { $0.parameterSets }
        var changed = false

        if !incoming.vps.isEmpty && incoming.vps != merged.vps {
            merged.vps = incoming.vps
            changed = true
        }
        if !incoming.sps.isEmpty && incoming.sps != merged.sps {
            merged.sps = incoming.sps
            changed = true
        }
        if !incoming.pps.isEmpty && incoming.pps != merged.pps {
            merged.pps = incoming.pps
            changed = true
        }

        let needsCreation = state.withLock { $0.formatDescription == nil }
        guard (changed || needsCreation), merged.isComplete(for: codec) else {
            return
        }

        let finalSets = merged
        do {
            let newFormat = try AnnexBParser.makeFormatDescription(from: finalSets, codec: codec)
            let dims = CMVideoFormatDescriptionGetDimensions(newFormat)
            state.withLock { s in
                s.parameterSets = finalSets
                s.formatDescription = newFormat
                if dims.width > 0 && dims.height > 0 {
                    s.metrics.width = Int(dims.width)
                    s.metrics.height = Int(dims.height)
                }
            }
        } catch {
            OpalDeskLog.video.error("Failed to update inline format description: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func makeSampleBuffer(
        sourcePayload: Data,
        ranges: [AnnexBNALRange],
        vclByteCount: Int,
        codec: OpalCastVideoCodec,
        formatDescription: CMVideoFormatDescription,
        timestampUs: Int64,
        isKeyframe: Bool
    ) -> CMSampleBuffer? {
        let dataLength = vclByteCount
        var blockBuffer: CMBlockBuffer?

        let allocStatus = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: dataLength,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: dataLength,
            flags: 0,
            blockBufferOut: &blockBuffer
        )
        guard allocStatus == kCMBlockBufferNoErr, let blockBuffer else {
            OpalDeskLog.video.warning("CMBlockBufferCreateWithMemoryBlock failed: status=\(allocStatus)")
            return nil
        }

        let assureStatus = CMBlockBufferAssureBlockMemory(blockBuffer)
        guard assureStatus == kCMBlockBufferNoErr else {
            OpalDeskLog.video.warning("CMBlockBufferAssureBlockMemory failed: status=\(assureStatus)")
            return nil
        }

        var totalLength: Int = 0
        var dataPointer: UnsafeMutablePointer<Int8>?
        let ptrStatus = CMBlockBufferGetDataPointer(
            blockBuffer,
            atOffset: 0,
            lengthAtOffsetOut: nil,
            totalLengthOut: &totalLength,
            dataPointerOut: &dataPointer
        )
        guard ptrStatus == kCMBlockBufferNoErr, let dataPointer, totalLength >= dataLength else {
            OpalDeskLog.video.warning("CMBlockBufferGetDataPointer failed: status=\(ptrStatus)")
            return nil
        }

        let destBytes = UnsafeMutableRawPointer(dataPointer).assumingMemoryBound(to: UInt8.self)
        let written: Int
        if codec == .av1 {
            written = sourcePayload.copyBytes(to: UnsafeMutableBufferPointer(start: destBytes, count: dataLength))
        } else {
            written = AnnexBParser.writeLengthPrefixed(from: sourcePayload, ranges: ranges, codec: codec, into: destBytes)
        }
        guard written == dataLength else {
            OpalDeskLog.video.warning("Length-prefixed write mismatch: expected=\(dataLength) written=\(written)")
            return nil
        }

        // Use `.invalid` PTS together with `DisplayImmediately` so AVSampleBufferDisplayLayer renders
        // each decoded frame immediately without stalling against mismatched Android monotonic clocks.
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: .invalid,
            decodeTimeStamp: .invalid
        )
        var sampleSize = dataLength
        var sampleBuffer: CMSampleBuffer?

        let sampleStatus = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: blockBuffer,
            formatDescription: formatDescription,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuffer
        )
        guard sampleStatus == noErr, let sampleBuffer else {
            OpalDeskLog.video.warning("CMSampleBufferCreateReady failed: status=\(sampleStatus)")
            return nil
        }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0
        {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
            )
            if !isKeyframe {
                CFDictionarySetValue(
                    dict,
                    Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                    Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
                )
            }
        }

        return sampleBuffer
    }

    private func recordDecodedFrame(byteCount: Int, formatDescription: CMVideoFormatDescription) {
        let nowNs = DispatchTime.now().uptimeNanoseconds
        let dims = CMVideoFormatDescriptionGetDimensions(formatDescription)

        let updatedMetrics: VideoRendererMetrics? = state.withLock { s in
            s.metrics.totalFramesDecoded += 1
            if dims.width > 0 && dims.height > 0 {
                s.metrics.width = Int(dims.width)
                s.metrics.height = Int(dims.height)
            }
            s.windowFrameCount += 1
            s.windowByteCount += byteCount

            let elapsedNs = nowNs > s.windowStartNs ? nowNs - s.windowStartNs : 0
            if elapsedNs >= Self.hudUpdateIntervalNs {
                let seconds = Double(elapsedNs) / 1_000_000_000.0
                s.metrics.currentFPS = Double(s.windowFrameCount) / seconds
                s.metrics.bitrateKbps = (Double(s.windowByteCount) * 8.0) / (seconds * 1000.0)
                s.windowFrameCount = 0
                s.windowByteCount = 0
                s.windowStartNs = nowNs
                return s.metrics
            }
            return nil
        }

        if let updatedMetrics {
            emitMetrics(updatedMetrics)
        }
    }

    private func requestIDRThrottled() {
        let nowNs = DispatchTime.now().uptimeNanoseconds
        let shouldFire: Bool = state.withLock { s in
            if nowNs > s.lastIDRRequestNs && (nowNs - s.lastIDRRequestNs) < Self.idrThrottleIntervalNs {
                return false
            }
            s.lastIDRRequestNs = nowNs
            return true
        }
        if shouldFire {
            let cb = callbacks.withLock { $0.onRequestIDR }
            cb?()
        }
    }

    private func emitMetrics(_ metrics: VideoRendererMetrics) {
        let cb = callbacks.withLock { $0.onMetricsUpdate }
        cb?(metrics)
    }

    // MARK: - On-Demand VideoToolbox Decode Helpers

    /// Synchronously decodes a keyframe-anchored sequence of encoded `CMSampleBuffer`s via an ephemeral
    /// `VTDecompressionSession` and converts only the final decoded `CVPixelBuffer` into a `CGImage`.
    public static func decodeCGImage(
        from sampleBuffers: [CMSampleBuffer],
        formatDescription: CMVideoFormatDescription
    ) -> CGImage? {
        guard !sampleBuffers.isEmpty else { return nil }

        var session: VTDecompressionSession?
        let isAv1 = CMFormatDescriptionGetMediaSubType(formatDescription) == kCMVideoCodecType_AV1
        let specification: CFDictionary? = isAv1
            ? [kVTVideoDecoderSpecification_RequireHardwareAcceleratedVideoDecoder as String: true] as CFDictionary
            : nil
        let createStatus = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: formatDescription,
            decoderSpecification: specification,
            imageBufferAttributes: nil,
            outputCallback: nil,
            decompressionSessionOut: &session
        )
        guard createStatus == noErr, let decompressionSession = session else {
            OpalDeskLog.video.warning("VTDecompressionSessionCreate failed for screenshot: status=\(createStatus)")
            return nil
        }
        defer {
            VTDecompressionSessionWaitForAsynchronousFrames(decompressionSession)
            VTDecompressionSessionInvalidate(decompressionSession)
        }

        let latestPixelBuffer = OSAllocatedUnfairLock<PixelBufferBox>(initialState: PixelBufferBox())

        for (index, sampleBuffer) in sampleBuffers.enumerated() {
            var infoFlags = VTDecodeInfoFlags()
            let decodeStatus = VTDecompressionSessionDecodeFrame(
                decompressionSession,
                sampleBuffer: sampleBuffer,
                flags: [],
                infoFlagsOut: &infoFlags
            ) { status, _, imageBuffer, _, _ in
                guard status == noErr, let pixelBuffer = imageBuffer else { return }
                let boxed = PixelBufferBox(buffer: pixelBuffer)
                latestPixelBuffer.withLock { $0 = boxed }
            }
            if decodeStatus != noErr {
                OpalDeskLog.video.warning("VTDecompressionSessionDecodeFrame failed at index=\(index): status=\(decodeStatus)")
            }
        }

        VTDecompressionSessionWaitForAsynchronousFrames(decompressionSession)
        guard let finalBuffer = latestPixelBuffer.withLock({ $0 }).buffer else {
            return nil
        }
        return makeCGImage(from: finalBuffer)
    }

    /// Converts a decoded `CVPixelBuffer` into a `CGImage` using VideoToolbox with a CoreImage fallback.
    public static func makeCGImage(from pixelBuffer: CVPixelBuffer) -> CGImage? {
        var cgImage: CGImage?
        let status = VTCreateCGImageFromCVPixelBuffer(pixelBuffer, options: nil, imageOut: &cgImage)
        if status == noErr, let cgImage {
            return cgImage
        }
        let ciImage = CIImage(cvPixelBuffer: pixelBuffer)
        let context = CIContext(options: nil)
        return context.createCGImage(ciImage, from: ciImage.extent)
    }
}
