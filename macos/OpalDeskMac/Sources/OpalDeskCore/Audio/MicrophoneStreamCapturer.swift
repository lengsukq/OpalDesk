@preconcurrency import AVFoundation
import Foundation
import os

/// Low-latency macOS microphone capturer streaming 16 kHz mono signed 16-bit LE PCM frames
/// (20 ms / 640-byte chunks) over OpalCast uplink `0x2D MIC_FRAME`.
public final class MicrophoneStreamCapturer: @unchecked Sendable {
    public static let defaultSampleRate: Double = 16_000
    public static let defaultChannels: AVAudioChannelCount = 1
    private static let chunkSamples: Int = 320 // 20 ms at 16 kHz
    private static let chunkBytes: Int = chunkSamples * 2

    private struct SharedState: @unchecked Sendable {
        var engine: AVAudioEngine?
        var configObserver: NSObjectProtocol?
        var onPcmFrame: (@Sendable (Data) -> Void)?
        var isRunning: Bool = false
        var generation: UInt64 = 0
        var sampleRate: Double = MicrophoneStreamCapturer.defaultSampleRate
    }

    private struct SendablePCMBuffer: @unchecked Sendable {
        let value: AVAudioPCMBuffer
    }

    private let state = OSAllocatedUnfairLock(initialState: SharedState())
    private let captureQueue = DispatchQueue(label: "io.github.lengsukq.opaldesk.mac.mic-capture", qos: .userInteractive)

    // Strictly confined to `captureQueue` (never accessed on the real-time audio tap thread or under lock).
    private var activeGeneration: UInt64 = 0
    private var converter: AVAudioConverter?
    private var targetFormat: AVAudioFormat?
    private var pendingData = Data()

    public init() {}

    deinit {
        stop()
    }

    public var running: Bool {
        state.withLock { $0.isRunning }
    }

    /// Requests macOS microphone permission if not yet determined.
    public static func requestPermission() async -> Bool {
        switch AVCaptureDevice.authorizationStatus(for: .audio) {
        case .authorized:
            return true
        case .notDetermined:
            return await AVCaptureDevice.requestAccess(for: .audio)
        case .denied, .restricted:
            return false
        @unknown default:
            return false
        }
    }

    /// Starts capturing the default macOS microphone and invokes `onPcmFrame` with 640-byte PCM16 chunks.
    public func start(
        sampleRate: Double = MicrophoneStreamCapturer.defaultSampleRate,
        onPcmFrame: @escaping @Sendable (Data) -> Void
    ) throws {
        stop()

        let engine = AVAudioEngine()
        let inputNode = engine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0, hwFormat.channelCount > 0 else {
            throw NSError(
                domain: "OpalDesk.Microphone",
                code: -1,
                userInfo: [NSLocalizedDescriptionKey: "未检测到可用的 Mac 麦克风输入设备"]
            )
        }

        guard let targetFmt = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: sampleRate,
            channels: Self.defaultChannels,
            interleaved: true
        ) else {
            throw NSError(
                domain: "OpalDesk.Microphone",
                code: -2,
                userInfo: [NSLocalizedDescriptionKey: "无法创建 16kHz PCM16 目标音频格式"]
            )
        }

        guard let conv = AVAudioConverter(from: hwFormat, to: targetFmt) else {
            throw NSError(
                domain: "OpalDesk.Microphone",
                code: -3,
                userInfo: [NSLocalizedDescriptionKey: "无法创建麦克风音频格式转换器"]
            )
        }

        let generation: UInt64 = state.withLock { s in
            s.generation &+= 1
            s.engine = engine
            s.onPcmFrame = onPcmFrame
            s.isRunning = true
            s.sampleRate = sampleRate
            return s.generation
        }

        let observer = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange,
            object: engine,
            queue: nil
        ) { [weak self] _ in
            guard let self else { return }
            self.captureQueue.async { [weak self] in
                self?.handleConfigurationChangeOnQueue(for: engine, generation: generation)
            }
        }
        let stillActive: Bool = state.withLock { s in
            guard s.generation == generation, s.isRunning else { return false }
            s.configObserver = observer
            return true
        }
        guard stillActive else {
            NotificationCenter.default.removeObserver(observer)
            return
        }

        captureQueue.async { [weak self] in
            guard let self else { return }
            guard self.state.withLock({ $0.generation == generation && $0.isRunning }) else { return }
            self.activeGeneration = generation
            self.converter = conv
            self.targetFormat = targetFmt
            self.pendingData.removeAll(keepingCapacity: true)
        }

        installTap(on: engine, format: hwFormat, generation: generation)

        engine.prepare()
        do {
            try engine.start()
        } catch {
            stop()
            throw error
        }
    }

    public func stop() {
        let tornDown: (engine: AVAudioEngine?, observer: NSObjectProtocol?, generation: UInt64) = state.withLock { s in
            s.generation &+= 1
            let activeEngine = s.engine
            let observer = s.configObserver
            s.engine = nil
            s.configObserver = nil
            s.onPcmFrame = nil
            s.isRunning = false
            return (activeEngine, observer, s.generation)
        }

        if let observer = tornDown.observer {
            NotificationCenter.default.removeObserver(observer)
        }
        if let activeEngine = tornDown.engine {
            activeEngine.inputNode.removeTap(onBus: 0)
            activeEngine.stop()
        }

        let stopGen = tornDown.generation
        captureQueue.async { [weak self] in
            guard let self else { return }
            if self.activeGeneration < stopGen {
                self.activeGeneration = stopGen
                self.converter = nil
                self.targetFormat = nil
                self.pendingData.removeAll(keepingCapacity: false)
            }
        }
    }

    // MARK: - Private Audio Tap & Capture Queue DSP

    private func installTap(on engine: AVAudioEngine, format hwFormat: AVAudioFormat, generation: UInt64) {
        let tapBufferFrames: AVAudioFrameCount = max(256, AVAudioFrameCount(hwFormat.sampleRate * 0.02))
        engine.inputNode.installTap(onBus: 0, bufferSize: tapBufferFrames, format: hwFormat) { [weak self] buffer, _ in
            guard let self, buffer.frameLength > 0 else { return }
            // Keep the real-time CoreAudio tap callback completely lock-free and allocation-light.
            let isCurrent: Bool = self.state.withLock { $0.isRunning && $0.generation == generation }
            guard isCurrent else { return }
            let boxed = SendablePCMBuffer(value: buffer)
            self.captureQueue.async { [weak self] in
                self?.processInputBufferOnQueue(boxed.value, generation: generation)
            }
        }
    }

    private func handleConfigurationChangeOnQueue(for engine: AVAudioEngine, generation: UInt64) {
        let activeSampleRate: Double? = state.withLock { s in
            guard s.isRunning, s.generation == generation, s.engine === engine else { return nil }
            return s.sampleRate
        }
        guard let sampleRate = activeSampleRate else { return }

        OpalDeskLog.audio.info("Microphone AVAudioEngine configuration changed; rebuilding capture pipeline")
        engine.inputNode.removeTap(onBus: 0)
        if engine.isRunning {
            engine.stop()
        }

        let hwFormat = engine.inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0, hwFormat.channelCount > 0,
              let targetFmt = AVAudioFormat(
                  commonFormat: .pcmFormatInt16,
                  sampleRate: sampleRate,
                  channels: Self.defaultChannels,
                  interleaved: true
              ),
              let conv = AVAudioConverter(from: hwFormat, to: targetFmt)
        else {
            OpalDeskLog.audio.warning("Microphone input format unavailable after audio route change; stopping capture")
            stop()
            return
        }

        guard state.withLock({ $0.isRunning && $0.generation == generation && $0.engine === engine }) else { return }
        activeGeneration = generation
        converter = conv
        targetFormat = targetFmt
        pendingData.removeAll(keepingCapacity: true)

        installTap(on: engine, format: hwFormat, generation: generation)
        engine.prepare()
        do {
            try engine.start()
        } catch {
            OpalDeskLog.audio.error("Failed to restart microphone engine after route change: \(error.localizedDescription, privacy: .public)")
            stop()
        }
    }

    private func processInputBufferOnQueue(_ inputBuffer: AVAudioPCMBuffer, generation: UInt64) {
        guard activeGeneration == generation,
              let conv = converter,
              let dstFmt = targetFormat
        else {
            return
        }

        let callback: (@Sendable (Data) -> Void)? = state.withLock { s in
            guard s.isRunning, s.generation == generation else { return nil }
            return s.onPcmFrame
        }
        guard let callback else { return }

        let ratio = dstFmt.sampleRate / max(inputBuffer.format.sampleRate, 1.0)
        let capacity = AVAudioFrameCount(ceil(Double(inputBuffer.frameLength) * ratio)) + 16
        guard let outBuffer = AVAudioPCMBuffer(pcmFormat: dstFmt, frameCapacity: capacity) else {
            return
        }

        var consumed = false
        var convError: NSError?
        let status = conv.convert(to: outBuffer, error: &convError) { _, outStatus in
            if consumed {
                outStatus.pointee = .noDataNow
                return nil
            }
            consumed = true
            outStatus.pointee = .haveData
            return inputBuffer
        }

        if status == .error || convError != nil || outBuffer.frameLength == 0 {
            return
        }

        let byteCount = Int(outBuffer.frameLength) * Int(dstFmt.streamDescription.pointee.mBytesPerFrame)
        guard let int16Ptr = outBuffer.int16ChannelData?[0], byteCount > 0 else {
            return
        }

        pendingData.append(UnsafeBufferPointer(start: int16Ptr, count: byteCount / 2))
        while pendingData.count >= Self.chunkBytes {
            let chunk = Data(pendingData.prefix(Self.chunkBytes))
            pendingData.removeFirst(Self.chunkBytes)
            callback(chunk)
        }
    }
}
