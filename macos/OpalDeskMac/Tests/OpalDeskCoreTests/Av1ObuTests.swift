@preconcurrency import AVFoundation
import Foundation
import Testing
import OpalDeskCore

@Suite("AV1 OBU and VideoToolbox")
struct Av1ObuTests {
    // 128x128 black frame generated locally with FFmpeg/SVT-AV1, Main 8-bit, level 2.0.
    private static let sample = Data([0x12, 0x00, 0x0a, 0x0b, 0x02, 0x00, 0x00, 0x05, 0x19, 0xbf, 0xff, 0x12, 0xbe, 0x40, 0x10, 0x32, 0x11, 0x10, 0x00, 0x8b, 0x00, 0x81, 0x45, 0x08, 0x20, 0x40, 0x00, 0x00, 0x03, 0x24, 0xff, 0xcc, 0x87, 0x4f])

    @Test("Real OBU sequence builds av1C and rejects malformed framing")
    func sequence() throws {
        let header = try #require(Av1Obu.sequence(in: Self.sample))
        #expect(header.profile == 0)
        #expect(header.level == 0)
        #expect(header.tier == 0)
        #expect(header.config.prefix(4) == Data([0x81, 0, 0x0c, 0]))
        #expect(Av1Obu.sequence(in: Self.sample.dropFirst(2)) == header)
        #expect(Av1Obu.sequence(in: Data([0x0a, 0x7f, 0])) == nil)
        #expect(AnnexBParser.splitNALRanges(from: Self.sample, codec: .av1).isEmpty)
        #expect(OpalCastVideoCodec.av1.rawValue == 3)
        #expect(OpalCastFrame.av1DecodeFailed().flags == 1)
    }

    // GitHub-hosted macOS VMs may advertise AV1 hardware capability while
    // failing real hardware-only VideoToolbox decode. Keep this acceptance
    // test mandatory on capable physical Macs, not on explicitly virtual CI.
    @Test("Hardware AV1 decodes actual OBU frame to screenshot",
          .enabled(if: Av1Obu.hardwareDecodeSupported &&
                   ProcessInfo.processInfo.environment["OPALDESK_CI_VIRTUAL_MAC"] != "1",
                   "Requires usable physical AV1 hardware"))
    func decode() async throws {
        let renderer = await MainActor.run { VideoDisplayRenderer() }
        renderer.configure(VideoConfigPayload(codec: .av1, width: 128, height: 128, dpi: 160, rotation: 0, fpsX100: 6000, displayMode: .dex, csd: Data()))
        renderer.enqueueFrame(payload: Self.sample, flags: [.keyframe, .configInline], timestampUs: 1_000)
        for _ in 0..<100 where !renderer.hasCachedFrame {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(renderer.hasCachedFrame)
        let image = try #require(renderer.captureCurrentFrameCGImage())
        #expect(image.width == 128)
        #expect(image.height == 128)
    }

    @Test("AV1 passthrough records a playable MP4", .enabled(if: Av1Obu.hardwareDecodeSupported))
    func record() async throws {
        let renderer = await MainActor.run { VideoDisplayRenderer() }
        renderer.configure(VideoConfigPayload(codec: .av1, width: 128, height: 128, dpi: 160, rotation: 0, fpsX100: 6000, displayMode: .dex, csd: Data()))
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("opal-av1-record-\(UUID())")
        defer { try? FileManager.default.removeItem(at: directory) }
        let recorder = WindowScreenRecorder()
        let url = try recorder.start(renderer: renderer, directory: directory, prefix: "AV1", format: .mp4)
        for i in 0..<4 {
            renderer.enqueueFrame(payload: Self.sample, flags: [.keyframe, .configInline], timestampUs: Int64(100_000 + i * 50_000))
            try await Task.sleep(for: .milliseconds(20))
        }
        for _ in 0..<100 where recorder.currentMetrics.videoFrameCount < 4 {
            try await Task.sleep(for: .milliseconds(10))
        }
        let result = try await recorder.stop()
        #expect(result.videoFrameCount == 4)
        #expect(result.fileSizeBytes > 0)
        let tracks = try await AVURLAsset(url: url).loadTracks(withMediaType: .video)
        #expect(tracks.count == 1)
    }
}
