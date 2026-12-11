import Foundation
import CoreMedia
import VideoToolbox

/// AV1 low-overhead OBU config for the negotiated 8-bit SDR Main profile.
public enum Av1Obu {
    public static var hardwareDecodeSupported: Bool {
        VTIsHardwareDecodeSupported(kCMVideoCodecType_AV1)
    }

    public struct Sequence: Equatable, Sendable {
        public let obu: Data
        public let profile: UInt8
        public let level: UInt8
        public let tier: UInt8
        public let config: Data
    }

    private struct Bits {
        let data: Data
        var offset = 0
        mutating func read(_ count: Int) throws -> UInt64 {
            guard count >= 0, offset + count <= data.count * 8 else { throw ParseError.invalid }
            var value: UInt64 = 0
            for _ in 0..<count {
                value = (value << 1) | UInt64((data[data.startIndex + offset / 8] >> (7 - offset % 8)) & 1)
                offset += 1
            }
            return value
        }
        mutating func skip(_ count: Int) throws { _ = try read(count) }
    }
    private enum ParseError: Error { case invalid }

    public static func sequence(in data: Data) -> Sequence? {
        var pos = 0
        var result: Sequence?
        func byte(_ index: Int) -> UInt8 { data[data.startIndex + index] }
        while pos < data.count {
            let start = pos
            let h = byte(pos); pos += 1
            guard h & 0x81 == 0, h & 2 != 0 else { return nil }
            if h & 4 != 0 {
                guard pos < data.count, byte(pos) & 7 == 0 else { return nil }
                pos += 1
            }
            var size: UInt64 = 0
            var complete = false
            for i in 0..<8 {
                guard pos < data.count else { return nil }
                let b = byte(pos); pos += 1
                size |= UInt64(b & 127) << (7 * i)
                if b & 128 == 0 { complete = true; break }
            }
            guard complete, size <= UInt64(data.count - pos) else { return nil }
            let end = pos + Int(size)
            if (h >> 3) & 15 == 1, size > 0 {
                let payload = data.subdata(in: (data.startIndex + pos)..<(data.startIndex + end))
                let obu = data.subdata(in: (data.startIndex + start)..<(data.startIndex + end))
                result = try? parse(payload: payload, obu: obu)
                if result == nil { return nil }
            }
            pos = end
        }
        return result
    }

    private static func parse(payload: Data, obu: Data) throws -> Sequence {
        var b = Bits(data: payload)
        let profile = try b.read(3)
        guard profile == 0 else { throw ParseError.invalid }
        try b.skip(1)
        let reduced = try b.read(1) == 1
        var level: UInt64 = 0, tier: UInt64 = 0
        var decoderModel = false, initialDelay = false, bufferDelayLength = 0
        if reduced {
            level = try b.read(5)
        } else {
            if try b.read(1) == 1 {
                try b.skip(32); try b.skip(32)
                if try b.read(1) == 1 {
                    var leading = 0
                    while try b.read(1) == 0 {
                        leading += 1
                        guard leading < 32 else { throw ParseError.invalid }
                    }
                    try b.skip(leading)
                }
                decoderModel = try b.read(1) == 1
                if decoderModel {
                    bufferDelayLength = Int(try b.read(5)) + 1
                    try b.skip(32); try b.skip(5); try b.skip(5)
                }
            }
            initialDelay = try b.read(1) == 1
            let count = Int(try b.read(5)) + 1
            for i in 0..<count {
                try b.skip(12)
                let opLevel = try b.read(5)
                let opTier = opLevel > 7 ? try b.read(1) : 0
                if i == 0 { level = opLevel; tier = opTier }
                if decoderModel, try b.read(1) == 1 { try b.skip(bufferDelayLength * 2 + 1) }
                if initialDelay, try b.read(1) == 1 { try b.skip(4) }
            }
        }
        guard level <= 23 else { throw ParseError.invalid }
        let widthBits = Int(try b.read(4)) + 1
        let heightBits = Int(try b.read(4)) + 1
        try b.skip(widthBits); try b.skip(heightBits)
        if !reduced, try b.read(1) == 1 { try b.skip(7) }
        try b.skip(3) // superblock, filter intra, intra edge filter
        if !reduced {
            try b.skip(4) // interintra, masked compound, warped motion, dual filter
            let orderHint = try b.read(1) == 1
            if orderHint { try b.skip(2) }
            let chooseScreen = try b.read(1) == 1
            let screen = chooseScreen ? 2 : try b.read(1)
            if screen > 0, try b.read(1) == 0 { try b.skip(1) }
            if orderHint { try b.skip(3) }
        }
        try b.skip(3) // superres, cdef, restoration
        let highBitDepth = try b.read(1)
        let monochrome = try b.read(1)
        guard highBitDepth == 0, monochrome == 0 else { throw ParseError.invalid }
        var primaries: UInt64 = 2, transfer: UInt64 = 2, matrix: UInt64 = 2
        if try b.read(1) == 1 {
            primaries = try b.read(8); transfer = try b.read(8); matrix = try b.read(8)
        }
        // Main 8-bit 4:2:0 only; RGB identity signaling is not supported.
        guard !(primaries == 1 && transfer == 13 && matrix == 0), transfer != 16, transfer != 18 else { throw ParseError.invalid }
        try b.skip(1) // color range
        let chromaPosition = try b.read(2)
        try b.skip(2) // separate_uv_delta_q, film_grain_params_present
        var av1c = Data([0x81, UInt8(level), UInt8((tier << 7) | 0x0c | chromaPosition), 0])
        av1c.append(obu)
        return Sequence(obu: obu, profile: UInt8(profile), level: UInt8(level), tier: UInt8(tier), config: av1c)
    }

    public static func formatDescription(sequence: Sequence, width: Int, height: Int) -> CMVideoFormatDescription? {
        guard hardwareDecodeSupported, width > 0, height > 0, width <= Int(Int32.max), height <= Int(Int32.max) else { return nil }
        let extensions = [kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms as String: ["av1C": sequence.config]] as CFDictionary
        var result: CMVideoFormatDescription?
        let status = CMVideoFormatDescriptionCreate(allocator: kCFAllocatorDefault, codecType: kCMVideoCodecType_AV1, width: Int32(width), height: Int32(height), extensions: extensions, formatDescriptionOut: &result)
        return status == noErr ? result : nil
    }
}
