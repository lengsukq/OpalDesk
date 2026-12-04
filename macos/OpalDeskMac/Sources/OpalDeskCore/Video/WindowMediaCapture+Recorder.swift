@preconcurrency import AVFoundation
@preconcurrency import CoreMedia
import Foundation
import os

// MARK: - Zero-Overhead Passthrough MP4 / MOV Screen Recorder

/// Hardware-passthrough screen recorder powered by `AVAssetWriter` + `AVAssetWriterInput(outputSettings: nil)`.
/// Writes `VideoDisplayRenderer`'s already-encoded H.264/HEVC `CMSampleBuffer`s directly to `.mp4` or `.mov`
/// with near-0% CPU overhead, automatic IDR keyframe alignment, and timeline normalization.
public final class WindowScreenRecorder: @unchecked Sendable {
    private static let microsecondTimescale: CMTimeScale = 1_000_000
    private static let minPTSIncrement = CMTime(value: 1_000, timescale: 1_000_000) // 1ms monotonic floor

    private struct SharedState: @unchecked Sendable {
        var metrics = ScreenRecordingMetrics()
        var generation: UInt64 = 0
        var cancelRequestedDuringFinish: Bool = false
        var tapToken: UUID?
        weak var attachedRenderer: VideoDisplayRenderer?
        var onMetricsUpdate: (@Sendable (ScreenRecordingMetrics) -> Void)?
    }

    private struct WriterFinishContext: @unchecked Sendable {
        let writer: AVAssetWriter?
        let outputURL: URL?
        let writerError: Error?
    }

    // Queue-confined writer state (accessed exclusively on `writerQueue`).
    private var activeGeneration: UInt64 = 0
    private var outputURL: URL?
    private var fileFormat: RecordingFileFormat = .mp4
    private var assetWriter: AVAssetWriter?
    private var videoInput: AVAssetWriterInput?
    private var videoFormatDescription: CMVideoFormatDescription?
    private var sessionStartPTS: CMTime = .invalid
    private var lastVideoPTS: CMTime = .invalid
    private var activeWriterError: Error?

    private let writerQueue = DispatchQueue(label: "io.github.lengsukq.opaldesk.mac.screen-recorder", qos: .utility)
    private let shared = OSAllocatedUnfairLock(initialState: SharedState())

    public init() {}

    deinit {
        detachTapFromRenderer()
    }

    public var currentMetrics: ScreenRecordingMetrics {
        shared.withLock { $0.metrics }
    }

    public var isRecording: Bool {
        let state = shared.withLock { $0.metrics.state }
        return state == .waitingForKeyframe || state == .recording
    }

    public var recordingDurationSeconds: TimeInterval {
        shared.withLock { $0.metrics.durationSeconds }
    }

    /// Starts passthrough screen recording attached directly to `renderer`, auto-generating a timestamped file URL.
    /// Immediately requests an IDR keyframe from `renderer` so recording begins cleanly with zero macroblock artifacts.
    @discardableResult
    public func start(
        renderer: VideoDisplayRenderer,
        directory: URL? = nil,
        prefix: String = "OpalDesk-Recording",
        format: RecordingFileFormat = .mp4,
        date: Date = Date(),
        onMetricsUpdate: (@Sendable (ScreenRecordingMetrics) -> Void)? = nil
    ) throws -> URL {
        let targetDir = directory ?? WindowMediaCapture.defaultRecordingsDirectory()
        do {
            try FileManager.default.createDirectory(at: targetDir, withIntermediateDirectories: true)
        } catch {
            throw WindowMediaCaptureError.directoryCreationFailed(targetDir.path)
        }
        let fileURL = WindowMediaCapture.makeUniqueFileURL(
            in: targetDir,
            prefix: prefix,
            extension: format.fileExtension,
            date: date
        )
        try start(
            renderer: renderer,
            outputURL: fileURL,
            format: format,
            onMetricsUpdate: onMetricsUpdate
        )
        return fileURL
    }

    /// Starts passthrough screen recording attached directly to `renderer` writing to `outputURL`.
    public func start(
        renderer: VideoDisplayRenderer,
        outputURL: URL,
        format: RecordingFileFormat = .mp4,
        onMetricsUpdate: (@Sendable (ScreenRecordingMetrics) -> Void)? = nil
    ) throws {
        try start(
            outputURL: outputURL,
            format: format,
            onRequestIDR: nil,
            onMetricsUpdate: onMetricsUpdate
        )

        let token = renderer.addEncodedFrameTap { [weak self] sample in
            self?.appendVideoSample(sample)
        }
        shared.withLock { s in
            s.attachedRenderer = renderer
            s.tapToken = token
        }
        renderer.requestIDR(bypassThrottle: true)
    }

    /// Starts passthrough screen recording using manually pushed `VideoEncodedFrameSample` / `CMSampleBuffer` inputs.
    public func start(
        outputURL: URL,
        format: RecordingFileFormat = .mp4,
        onRequestIDR: (@Sendable () -> Void)? = nil,
        onMetricsUpdate: (@Sendable (ScreenRecordingMetrics) -> Void)? = nil
    ) throws {
        let parentDir = outputURL.deletingLastPathComponent()
        do {
            try FileManager.default.createDirectory(at: parentDir, withIntermediateDirectories: true)
        } catch {
            throw WindowMediaCaptureError.directoryCreationFailed(parentDir.path)
        }

        let started: (generation: UInt64, metrics: ScreenRecordingMetrics)? = shared.withLock { s in
            guard s.metrics.state == .idle else {
                return nil
            }
            s.generation &+= 1
            s.cancelRequestedDuringFinish = false
            var m = ScreenRecordingMetrics()
            m.state = .waitingForKeyframe
            m.outputURL = outputURL
            s.metrics = m
            s.onMetricsUpdate = onMetricsUpdate
            return (s.generation, m)
        }
        guard let started else {
            throw WindowMediaCaptureError.alreadyRecording
        }

        let generation = started.generation
        writerQueue.async { [weak self] in
            guard let self else { return }
            let stillActive: Bool = self.shared.withLock { s in
                s.generation == generation && (s.metrics.state == .waitingForKeyframe || s.metrics.state == .recording)
            }
            guard stillActive else { return }
            self.resetWriterObjectsOnQueue()
            self.activeGeneration = generation
            self.outputURL = outputURL
            self.fileFormat = format
        }

        emitMetrics(started.metrics)
        onRequestIDR?()
    }

    /// Feeds an encoded video sample from `VideoDisplayRenderer`'s frame tap into the passthrough writer.
    public func appendVideoSample(_ sample: VideoEncodedFrameSample) {
        let activeGen: UInt64? = shared.withLock { s in
            guard s.metrics.state == .waitingForKeyframe || s.metrics.state == .recording else { return nil }
            return s.generation
        }
        guard let activeGen else { return }

        writerQueue.async { [weak self] in
            self?.handleVideoSampleOnQueue(sample, generation: activeGen)
        }
    }

    /// Feeds a raw `CMSampleBuffer` directly into the video track (useful for custom pipelines or testing).
    public func appendVideoSampleBuffer(
        _ sampleBuffer: CMSampleBuffer,
        timestampUs: Int64? = nil,
        isKeyframe: Bool? = nil
    ) {
        guard let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer) else { return }
        let resolvedKey = isKeyframe ?? Self.sampleBufferIsSync(sampleBuffer)
        let resolvedTimestampUs: Int64
        if let timestampUs {
            resolvedTimestampUs = timestampUs
        } else {
            let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
            if pts.isValid && pts.isNumeric {
                resolvedTimestampUs = Int64((CMTimeGetSeconds(pts) * 1_000_000.0).rounded())
            } else {
                resolvedTimestampUs = Int64(DispatchTime.now().uptimeNanoseconds / 1_000)
            }
        }
        let sample = VideoEncodedFrameSample(
            sampleBuffer: sampleBuffer,
            formatDescription: formatDesc,
            timestampUs: resolvedTimestampUs,
            isKeyframe: resolvedKey
        )
        appendVideoSample(sample)
    }

    /// Safely stops recording, flushes and finalizes the container file on disk, and returns recording metadata.
    /// Never blocks the calling thread or cooperative pool with `writerQueue.sync`.
    public func stop() async throws -> ScreenRecordingResult {
        detachTapFromRenderer()

        let stoppingGeneration: UInt64? = shared.withLock { s in
            guard s.metrics.state == .waitingForKeyframe || s.metrics.state == .recording else {
                return nil
            }
            s.metrics.state = .finishing
            s.cancelRequestedDuringFinish = false
            return s.generation
        }
        guard let generation = stoppingGeneration else {
            throw WindowMediaCaptureError.notRecording
        }

        let finishContext: WriterFinishContext = await withCheckedContinuation { continuation in
            writerQueue.async {
                guard self.activeGeneration == generation else {
                    continuation.resume(returning: WriterFinishContext(writer: nil, outputURL: nil, writerError: nil))
                    return
                }
                self.videoInput?.markAsFinished()
                let ctx = WriterFinishContext(
                    writer: self.assetWriter,
                    outputURL: self.outputURL,
                    writerError: self.activeWriterError
                )
                continuation.resume(returning: ctx)
            }
        }

        let result: Result<ScreenRecordingResult, Error>
        if let writer = finishContext.writer, let finalURL = finishContext.outputURL {
            await writer.finishWriting()

            let cancelledDuringFinish = shared.withLock { $0.cancelRequestedDuringFinish }
            if cancelledDuringFinish {
                try? FileManager.default.removeItem(at: finalURL)
                result = .failure(WindowMediaCaptureError.recordingCancelled)
            } else if writer.status != .completed {
                let reason = writer.error?.localizedDescription ?? "AVAssetWriter ended with status \(writer.status.rawValue)"
                try? FileManager.default.removeItem(at: finalURL)
                result = .failure(WindowMediaCaptureError.assetWriterFailed(reason))
            } else {
                let fileSize: Int64
                if let attrs = try? FileManager.default.attributesOfItem(atPath: finalURL.path),
                   let sizeNumber = attrs[.size] as? NSNumber {
                    fileSize = sizeNumber.int64Value
                } else {
                    fileSize = 0
                }
                let snapshot = shared.withLock { $0.metrics }
                result = .success(ScreenRecordingResult(
                    url: finalURL,
                    durationSeconds: snapshot.durationSeconds,
                    videoFrameCount: snapshot.videoFrameCount,
                    fileSizeBytes: fileSize
                ))
            }
        } else if shared.withLock({ $0.cancelRequestedDuringFinish }) {
            result = .failure(WindowMediaCaptureError.recordingCancelled)
        } else if let error = finishContext.writerError {
            result = .failure(error)
        } else {
            result = .failure(WindowMediaCaptureError.noKeyframeReceived)
        }

        await finalizeResetAfterStop(generation: generation)
        return try result.get()
    }

    /// Immediately aborts any active recording and deletes the partial output file.
    /// If `stop()` is already finalizing `AVAssetWriter.finishWriting()`, defers cleanup cleanly
    /// to `stop()` so `cancelWriting()` never races `finishWriting()`.
    public func cancel() {
        detachTapFromRenderer()

        enum CancelAction {
            case none
            case deferToStop
            case abortImmediately(generation: UInt64)
        }

        let action: CancelAction = shared.withLock { s in
            switch s.metrics.state {
            case .idle:
                return .none
            case .finishing:
                s.cancelRequestedDuringFinish = true
                return .deferToStop
            case .waitingForKeyframe, .recording:
                let abortedGen = s.generation
                s.generation &+= 1
                s.metrics.state = .idle
                s.onMetricsUpdate = nil
                return .abortImmediately(generation: abortedGen)
            }
        }

        if case .abortImmediately(let abortedGen) = action {
            writerQueue.async { [weak self] in
                guard let self, self.activeGeneration == abortedGen else { return }
                let partialURL = self.outputURL
                self.assetWriter?.cancelWriting()
                self.resetWriterObjectsOnQueue()
                if let partialURL {
                    try? FileManager.default.removeItem(at: partialURL)
                }
            }
        }
    }

    // MARK: - Queue-Confined Writer Implementation

    private func finalizeResetAfterStop(generation: UInt64) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            writerQueue.async {
                if self.activeGeneration == generation {
                    self.resetWriterObjectsOnQueue()
                }
                continuation.resume()
            }
        }
        let (idleMetrics, callback): (ScreenRecordingMetrics, (@Sendable (ScreenRecordingMetrics) -> Void)?) = shared.withLock { s in
            guard s.generation == generation else {
                return (s.metrics, nil)
            }
            s.metrics.state = .idle
            s.cancelRequestedDuringFinish = false
            let cb = s.onMetricsUpdate
            s.onMetricsUpdate = nil
            return (s.metrics, cb)
        }
        callback?(idleMetrics)
    }

    private func handleVideoSampleOnQueue(_ sample: VideoEncodedFrameSample, generation: UInt64) {
        guard activeGeneration == generation else { return }
        let isStillActive: Bool = shared.withLock { s in
            s.generation == generation && (s.metrics.state == .waitingForKeyframe || s.metrics.state == .recording)
        }
        guard isStillActive else { return }
        guard activeWriterError == nil else { return }

        if assetWriter == nil {
            guard sample.isKeyframe else {
                let updated: ScreenRecordingMetrics = shared.withLock { s in
                    s.metrics.droppedPreKeyframeFrames += 1
                    return s.metrics
                }
                emitMetrics(updated)
                return
            }

            do {
                try startAssetWriterOnQueue(firstSample: sample)
            } catch {
                activeWriterError = error
                OpalDeskLog.video.error("WindowScreenRecorder failed to start AVAssetWriter: \(error.localizedDescription, privacy: .public)")
                return
            }
        }

        guard let writer = assetWriter,
              let vInput = videoInput,
              writer.status == .writing
        else {
            return
        }

        // Guard against mid-recording geometry or codec switches that passthrough tracks cannot mix.
        if let expectedDesc = videoFormatDescription,
           !Self.areCompatibleVideoFormats(expectedDesc, sample.formatDescription)
        {
            OpalDeskLog.video.warning("WindowScreenRecorder skipped video frame after mid-recording format change")
            return
        }

        guard vInput.isReadyForMoreMediaData else {
            let updated: ScreenRecordingMetrics = shared.withLock { s in
                s.metrics.droppedBackpressureFrames += 1
                return s.metrics
            }
            emitMetrics(updated)
            return
        }

        let rawPTS = resolveVideoPTS(sample: sample)
        let pts: CMTime
        if lastVideoPTS.isValid && CMTimeCompare(rawPTS, lastVideoPTS) <= 0 {
            pts = CMTimeAdd(lastVideoPTS, Self.minPTSIncrement)
        } else {
            pts = rawPTS
        }

        guard let timedBuffer = try? Self.makeTimedSampleBuffer(
            from: sample.sampleBuffer,
            presentationTimeStamp: pts,
            isKeyframe: sample.isKeyframe
        ) else {
            return
        }

        guard vInput.append(timedBuffer) else {
            if let err = writer.error {
                activeWriterError = WindowMediaCaptureError.assetWriterFailed(err.localizedDescription)
                OpalDeskLog.video.error("WindowScreenRecorder video append failed: \(err.localizedDescription, privacy: .public)")
            }
            return
        }

        lastVideoPTS = pts
        let duration = max(0, CMTimeGetSeconds(CMTimeSubtract(pts, sessionStartPTS)))
        let updated: ScreenRecordingMetrics = shared.withLock { s in
            s.metrics.state = .recording
            s.metrics.videoFrameCount += 1
            s.metrics.durationSeconds = duration
            return s.metrics
        }
        emitMetrics(updated)
    }

    private func startAssetWriterOnQueue(firstSample: VideoEncodedFrameSample) throws {
        guard let url = outputURL else {
            throw WindowMediaCaptureError.assetWriterFailed("Missing output URL")
        }
        if FileManager.default.fileExists(atPath: url.path) {
            try? FileManager.default.removeItem(at: url)
        }

        let writer: AVAssetWriter
        do {
            writer = try AVAssetWriter(outputURL: url, fileType: fileFormat.avFileType)
        } catch {
            throw WindowMediaCaptureError.assetWriterFailed(error.localizedDescription)
        }
        writer.shouldOptimizeForNetworkUse = true

        // Passthrough mode: `outputSettings: nil` writes H.264/HEVC CMSampleBuffers verbatim (0% re-encode CPU).
        let vInput = AVAssetWriterInput(
            mediaType: .video,
            outputSettings: nil,
            sourceFormatHint: firstSample.formatDescription
        )
        vInput.expectsMediaDataInRealTime = true
        guard writer.canAdd(vInput) else {
            throw WindowMediaCaptureError.assetWriterFailed("Cannot add passthrough video input to AVAssetWriter")
        }
        writer.add(vInput)

        guard writer.startWriting() else {
            let reason = writer.error?.localizedDescription ?? "startWriting() returned false"
            throw WindowMediaCaptureError.assetWriterFailed(reason)
        }

        let firstPTS = resolveVideoPTS(sample: firstSample)
        writer.startSession(atSourceTime: firstPTS)

        self.assetWriter = writer
        self.videoInput = vInput
        self.videoFormatDescription = firstSample.formatDescription
        self.sessionStartPTS = firstPTS
        self.lastVideoPTS = .invalid
    }

    private func resolveVideoPTS(sample: VideoEncodedFrameSample) -> CMTime {
        if sample.timestampUs > 0 {
            return CMTime(value: sample.timestampUs, timescale: Self.microsecondTimescale)
        }
        let existing = CMSampleBufferGetPresentationTimeStamp(sample.sampleBuffer)
        if existing.isValid && existing.isNumeric {
            return existing
        }
        let uptimeUs = Int64(DispatchTime.now().uptimeNanoseconds / 1_000)
        return CMTime(value: uptimeUs, timescale: Self.microsecondTimescale)
    }

    private func resetWriterObjectsOnQueue() {
        activeGeneration = 0
        assetWriter = nil
        videoInput = nil
        videoFormatDescription = nil
        outputURL = nil
        sessionStartPTS = .invalid
        lastVideoPTS = .invalid
        activeWriterError = nil
    }

    private func detachTapFromRenderer() {
        let detached: (renderer: VideoDisplayRenderer?, token: UUID?) = shared.withLock { s in
            let pair = (s.attachedRenderer, s.tapToken)
            s.attachedRenderer = nil
            s.tapToken = nil
            return pair
        }
        if let renderer = detached.renderer, let token = detached.token {
            renderer.removeEncodedFrameTap(token)
        }
    }

    private func emitMetrics(_ metrics: ScreenRecordingMetrics) {
        let cb = shared.withLock { $0.onMetricsUpdate }
        cb?(metrics)
    }

    // MARK: - Static CMSampleBuffer Helpers

    /// Creates a zero-copy `CMSampleBuffer` referencing the same underlying `CMBlockBuffer` with valid timing
    /// suitable for `AVAssetWriterInput.append(_:)`.
    public static func makeTimedSampleBuffer(
        from source: CMSampleBuffer,
        presentationTimeStamp: CMTime,
        duration: CMTime = .invalid,
        isKeyframe: Bool? = nil
    ) throws -> CMSampleBuffer {
        var timing = CMSampleTimingInfo(
            duration: duration,
            presentationTimeStamp: presentationTimeStamp,
            decodeTimeStamp: .invalid
        )
        var copy: CMSampleBuffer?
        let status = CMSampleBufferCreateCopyWithNewTiming(
            allocator: kCFAllocatorDefault,
            sampleBuffer: source,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleBufferOut: &copy
        )
        guard status == noErr, let copy else {
            throw WindowMediaCaptureError.sampleTimingCreationFailed(status)
        }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(copy, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0
        {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            // Remove DisplayImmediately (display-layer-only hint) so AVAssetWriter handles timing cleanly.
            CFDictionaryRemoveValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque()
            )
            if let isKeyframe {
                if isKeyframe {
                    CFDictionaryRemoveValue(
                        dict,
                        Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque()
                    )
                } else {
                    CFDictionarySetValue(
                        dict,
                        Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                        Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
                    )
                }
            }
        }
        return copy
    }

    static func sampleBufferIsSync(_ sampleBuffer: CMSampleBuffer) -> Bool {
        guard let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false),
              CFArrayGetCount(attachments) > 0
        else {
            return true
        }
        let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFDictionary.self)
        let key = Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque()
        guard let rawVal = CFDictionaryGetValue(dict, key) else {
            return true
        }
        let cfBool = unsafeBitCast(rawVal, to: CFBoolean.self)
        return !CFBooleanGetValue(cfBool)
    }

    static func areCompatibleVideoFormats(
        _ lhs: CMVideoFormatDescription,
        _ rhs: CMVideoFormatDescription
    ) -> Bool {
        if CMFormatDescriptionGetMediaSubType(lhs) != CMFormatDescriptionGetMediaSubType(rhs) {
            return false
        }
        let lDims = CMVideoFormatDescriptionGetDimensions(lhs)
        let rDims = CMVideoFormatDescriptionGetDimensions(rhs)
        return lDims.width == rDims.width && lDims.height == rDims.height
    }
}
