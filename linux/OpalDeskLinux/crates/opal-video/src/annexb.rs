//! AnnexB byte-stream parsing for H.264 / HEVC (port of the macOS
//! `AnnexBParser.swift` semantics, specialized to what the FFmpeg decode path
//! needs).
//!
//! The daemon sends `VIDEO_FRAME` payloads as Android MediaCodec AnnexB
//! streams (`00 00 01` / `00 00 00 01` start codes, possibly with inline
//! parameter sets). FFmpeg consumes AnnexB directly, so the AVCC/HVCC
//! length-prefix conversion of the Swift original is not needed here; the
//! parser keeps the zero-copy range scanner, parameter-set extraction and
//! keyframe classification behaviour byte-for-byte.

use opal_contract::VideoCodec;

/// H.264 NAL unit type for an IDR (instantaneous decoding refresh) slice.
pub const H264_IDR: u8 = 5;
/// H.264 NAL unit type for a sequence parameter set.
pub const H264_SPS: u8 = 7;
/// H.264 NAL unit type for a picture parameter set.
pub const H264_PPS: u8 = 8;
/// H.264 NAL unit type for an access unit delimiter.
pub const H264_AUD: u8 = 9;

/// HEVC NAL unit type for an IDR W-RADL slice.
pub const HEVC_IDR_W: u8 = 19;
/// HEVC NAL unit type for an IDR N-LP slice.
pub const HEVC_IDR_N: u8 = 20;
/// HEVC NAL unit type for a CRA (clean random access) slice.
pub const HEVC_CRA: u8 = 21;
/// HEVC NAL unit type for a video parameter set.
pub const HEVC_VPS: u8 = 32;
/// HEVC NAL unit type for a sequence parameter set.
pub const HEVC_SPS: u8 = 33;
/// HEVC NAL unit type for a picture parameter set.
pub const HEVC_PPS: u8 = 34;
/// HEVC NAL unit type for an access unit delimiter.
pub const HEVC_AUD: u8 = 35;

/// Zero-copy descriptor of one NAL unit inside an AnnexB buffer (start code
/// stripped; range is relative to the start of the buffer).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NalRange {
    /// Offset of the first NAL header byte (right after the start code).
    pub start: usize,
    /// Exclusive end offset of the NAL payload (trailing zero padding of the
    /// next start code already trimmed).
    pub end: usize,
    /// NAL unit type decoded from the header byte
    /// (H.264: `byte0 & 0x1F`, HEVC: `(byte0 >> 1) & 0x3F`).
    pub nal_type: u8,
}

impl NalRange {
    /// Length of the NAL unit payload in bytes (without start code).
    pub fn len(&self) -> usize {
        self.end - self.start
    }

    /// Whether the NAL unit is empty (should never happen after trimming).
    pub fn is_empty(&self) -> bool {
        self.end <= self.start
    }
}

/// Parameter sets extracted from an AnnexB stream or CSD block
/// (each entry is the NAL payload without its start code).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ParameterSets {
    /// HEVC video parameter sets (always empty for H.264).
    pub vps: Vec<Vec<u8>>,
    /// Sequence parameter sets.
    pub sps: Vec<Vec<u8>>,
    /// Picture parameter sets.
    pub pps: Vec<Vec<u8>>,
}

impl ParameterSets {
    /// Whether the extracted sets are sufficient to describe a decodable
    /// stream for `codec` (H.264: SPS+PPS; HEVC: VPS+SPS+PPS).
    pub fn is_complete(&self, codec: VideoCodec) -> bool {
        let valid_sps = !self.sps.is_empty() && self.sps.iter().all(|s| !s.is_empty());
        let valid_pps = !self.pps.is_empty() && self.pps.iter().all(|p| !p.is_empty());
        match codec {
            VideoCodec::H264 => valid_sps && valid_pps,
            VideoCodec::Hevc => {
                let valid_vps = !self.vps.is_empty() && self.vps.iter().all(|v| !v.is_empty());
                valid_vps && valid_sps && valid_pps
            }
        }
    }
}

/// Decodes the NAL unit type from the first NAL header byte.
pub fn nal_unit_type(header_byte: u8, codec: VideoCodec) -> u8 {
    match codec {
        VideoCodec::H264 => header_byte & 0x1F,
        VideoCodec::Hevc => (header_byte >> 1) & 0x3F,
    }
}

/// Scans an AnnexB buffer for NAL unit ranges (both 3-byte and 4-byte start
/// codes), mirroring `AnnexBParser.splitNALRanges`. Data before the first
/// start code is ignored; trailing zero padding immediately preceding the
/// next start code (or end of buffer) is trimmed off each NAL.
pub fn split_nal_ranges(data: &[u8], codec: VideoCodec) -> Vec<NalRange> {
    let count = data.len();
    let mut ranges = Vec::new();
    if count < 4 {
        return ranges;
    }

    let mut cursor = 0usize;
    let mut nal_start: Option<usize> = None;

    while cursor < count {
        // A start code always starts with 0x00 and has 0x01 at +2 or +3.
        if data[cursor] == 0 {
            let rem = count - cursor;
            let mut start_code_len = 0usize;
            if rem >= 4 && data[cursor + 1] == 0 && data[cursor + 2] == 0 && data[cursor + 3] == 1 {
                start_code_len = 4;
            } else if rem >= 3 && data[cursor + 1] == 0 && data[cursor + 2] == 1 {
                start_code_len = 3;
            }
            if start_code_len > 0 {
                if let Some(current_start) = nal_start {
                    if current_start < cursor {
                        append_nal_range(data, current_start, cursor, codec, &mut ranges);
                    }
                }
                cursor += start_code_len;
                nal_start = Some(cursor);
                continue;
            }
        }
        cursor += 1;
    }

    if let Some(current_start) = nal_start {
        if current_start < count {
            append_nal_range(data, current_start, count, codec, &mut ranges);
        }
    }

    ranges
}

/// Whether any NAL in `ranges` is a parameter set (SPS/PPS, plus VPS for
/// HEVC).
pub fn has_parameter_set_nal(ranges: &[NalRange], codec: VideoCodec) -> bool {
    ranges.iter().any(|r| is_parameter_set(r.nal_type, codec))
}

/// Whether `nal_type` is a parameter set NAL.
pub fn is_parameter_set(nal_type: u8, codec: VideoCodec) -> bool {
    match codec {
        VideoCodec::H264 => nal_type == H264_SPS || nal_type == H264_PPS,
        VideoCodec::Hevc => nal_type == HEVC_VPS || nal_type == HEVC_SPS || nal_type == HEVC_PPS,
    }
}

/// Whether `nal_type` is a parameter set or an access unit delimiter
/// (NALs that are stripped when feeding length-prefixed hardware decoders).
pub fn is_parameter_set_or_delimiter(nal_type: u8, codec: VideoCodec) -> bool {
    is_parameter_set(nal_type, codec)
        || match codec {
            VideoCodec::H264 => nal_type == H264_AUD,
            VideoCodec::Hevc => nal_type == HEVC_AUD,
        }
}

/// Whether `nal_type` starts an independently decodable picture
/// (H.264 IDR; HEVC IDR W/N or CRA).
pub fn is_keyframe_nal(nal_type: u8, codec: VideoCodec) -> bool {
    match codec {
        VideoCodec::H264 => nal_type == H264_IDR,
        VideoCodec::Hevc => {
            nal_type == HEVC_IDR_W || nal_type == HEVC_IDR_N || nal_type == HEVC_CRA
        }
    }
}

/// Whether `ranges` contain at least one independently decodable picture.
pub fn contains_keyframe(ranges: &[NalRange], codec: VideoCodec) -> bool {
    ranges.iter().any(|r| is_keyframe_nal(r.nal_type, codec))
}

/// Extracts parameter set payloads from `data` using pre-scanned `ranges`,
/// mirroring `AnnexBParser.extractParameterSets`.
pub fn extract_parameter_sets(
    data: &[u8],
    ranges: &[NalRange],
    codec: VideoCodec,
) -> ParameterSets {
    let mut result = ParameterSets::default();
    for r in ranges {
        match codec {
            VideoCodec::H264 => match r.nal_type {
                H264_SPS => result.sps.push(data[r.start..r.end].to_vec()),
                H264_PPS => result.pps.push(data[r.start..r.end].to_vec()),
                _ => {}
            },
            VideoCodec::Hevc => match r.nal_type {
                HEVC_VPS => result.vps.push(data[r.start..r.end].to_vec()),
                HEVC_SPS => result.sps.push(data[r.start..r.end].to_vec()),
                HEVC_PPS => result.pps.push(data[r.start..r.end].to_vec()),
                _ => {}
            },
        }
    }
    result
}

// ===== helpers =====

/// Appends one trimmed NAL range (Swift `appendNALRange`).
fn append_nal_range(
    data: &[u8],
    start: usize,
    end_exclusive: usize,
    codec: VideoCodec,
    ranges: &mut Vec<NalRange>,
) {
    // Trim any trailing zero padding immediately preceding the next start code.
    let mut end = end_exclusive;
    while end > start && data[end - 1] == 0 {
        end -= 1;
    }
    if end <= start {
        return;
    }
    ranges.push(NalRange {
        start,
        end,
        nal_type: nal_unit_type(data[start], codec),
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    const SC4: &[u8] = &[0, 0, 0, 1];
    const SC3: &[u8] = &[0, 0, 1];

    /// SPS-like payload (content irrelevant to the parser).
    fn nal_body(t: u8) -> Vec<u8> {
        // H.264: type = byte & 0x1F; HEVC: type = (byte >> 1) & 0x3F.
        // Byte 0x67 = H264 SPS (7) and HEVC type 51; 0x27 = H264 PPS (8).
        // For HEVC tests we use explicit header bytes below.
        vec![t, 0x11, 0x22, 0x33]
    }

    fn hevc_header(t: u8) -> u8 {
        t << 1
    }

    #[test]
    fn splits_four_byte_start_codes() {
        let mut buf = Vec::new();
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_IDR));
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_SPS));
        let ranges = split_nal_ranges(&buf, VideoCodec::H264);
        assert_eq!(ranges.len(), 2);
        assert_eq!(ranges[0].nal_type, H264_IDR);
        assert_eq!(ranges[1].nal_type, H264_SPS);
        assert_eq!(ranges[0].start, 4);
        assert_eq!(ranges[0].end, 4 + 4);
        assert_eq!(ranges[1].start, 12);
        assert_eq!(ranges[1].end, buf.len());
    }

    #[test]
    fn splits_mixed_three_and_four_byte_start_codes() {
        let mut buf = Vec::new();
        buf.extend_from_slice(SC3);
        buf.extend_from_slice(&nal_body(H264_SPS));
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_PPS));
        buf.extend_from_slice(SC3);
        buf.extend_from_slice(&nal_body(H264_IDR));
        let ranges = split_nal_ranges(&buf, VideoCodec::H264);
        assert_eq!(
            ranges.iter().map(|r| r.nal_type).collect::<Vec<_>>(),
            vec![H264_SPS, H264_PPS, H264_IDR]
        );
    }

    #[test]
    fn trims_trailing_zero_padding_before_next_start_code() {
        // IDR payload followed by the leading zeros of the next 4-byte start
        // code; the trailing zeros must not become part of the IDR payload.
        let mut buf = Vec::new();
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_IDR));
        buf.extend_from_slice(&[0, 0, 0]); // padding consumed by the next SC4
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_SPS));
        let ranges = split_nal_ranges(&buf, VideoCodec::H264);
        assert_eq!(ranges.len(), 2);
        assert_eq!(ranges[0].len(), 4); // header + 3 payload bytes only
        assert_eq!(ranges[1].len(), 4);
    }

    #[test]
    fn short_and_empty_inputs_yield_no_ranges() {
        assert!(split_nal_ranges(&[], VideoCodec::H264).is_empty());
        assert!(split_nal_ranges(&[0, 0, 1], VideoCodec::H264).is_empty());
        // A single 3-byte start code alone is below the minimum length.
        assert!(split_nal_ranges(SC3, VideoCodec::H264).is_empty());
    }

    #[test]
    fn leading_garbage_without_start_code_is_ignored() {
        let mut buf = vec![0xAA, 0xBB, 0xCC];
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_IDR));
        let ranges = split_nal_ranges(&buf, VideoCodec::H264);
        assert_eq!(ranges.len(), 1);
        assert_eq!(ranges[0].nal_type, H264_IDR);
    }

    #[test]
    fn lone_start_code_at_end_produces_empty_range() {
        let mut buf = Vec::new();
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_IDR));
        buf.extend_from_slice(SC4);
        let ranges = split_nal_ranges(&buf, VideoCodec::H264);
        // The trailing start code has no payload after it: dropped entirely.
        assert_eq!(ranges.len(), 1);
    }

    #[test]
    fn h264_parameter_sets_and_keyframes() {
        let mut buf = Vec::new();
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_AUD));
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_SPS));
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_PPS));
        buf.extend_from_slice(SC4);
        buf.extend_from_slice(&nal_body(H264_IDR));
        let ranges = split_nal_ranges(&buf, VideoCodec::H264);
        assert!(has_parameter_set_nal(&ranges, VideoCodec::H264));
        assert!(contains_keyframe(&ranges, VideoCodec::H264));
        let sets = extract_parameter_sets(&buf, &ranges, VideoCodec::H264);
        assert!(sets.vps.is_empty());
        assert_eq!(sets.sps.len(), 1);
        assert_eq!(sets.pps.len(), 1);
        assert_eq!(sets.sps[0], nal_body(H264_SPS));
        assert!(sets.is_complete(VideoCodec::H264));
        assert!(is_parameter_set_or_delimiter(H264_AUD, VideoCodec::H264));
        assert!(!is_parameter_set_or_delimiter(H264_IDR, VideoCodec::H264));
    }

    #[test]
    fn hevc_requires_vps_and_classifies_cra_as_keyframe() {
        let mut buf = Vec::new();
        for t in [HEVC_VPS, HEVC_SPS, HEVC_PPS, HEVC_CRA] {
            let mut u = Vec::new();
            u.extend_from_slice(SC4);
            u.push(hevc_header(t));
            u.extend_from_slice(&[0x11, 0x22, 0x33]);
            buf.extend_from_slice(&u);
        }
        let ranges = split_nal_ranges(&buf, VideoCodec::Hevc);
        assert_eq!(
            ranges.iter().map(|r| r.nal_type).collect::<Vec<_>>(),
            vec![HEVC_VPS, HEVC_SPS, HEVC_PPS, HEVC_CRA]
        );
        assert!(has_parameter_set_nal(&ranges, VideoCodec::Hevc));
        assert!(contains_keyframe(&ranges, VideoCodec::Hevc));
        // CRA counts as a keyframe but IDR W/N are the canonical ones.
        assert!(is_keyframe_nal(HEVC_IDR_W, VideoCodec::Hevc));
        assert!(is_keyframe_nal(HEVC_IDR_N, VideoCodec::Hevc));
        assert!(!is_keyframe_nal(HEVC_VPS, VideoCodec::Hevc));
        let sets = extract_parameter_sets(&buf, &ranges, VideoCodec::Hevc);
        assert_eq!(sets.vps.len(), 1);
        assert_eq!(sets.sps.len(), 1);
        assert_eq!(sets.pps.len(), 1);
        assert!(sets.is_complete(VideoCodec::Hevc));
    }

    #[test]
    fn incomplete_parameter_sets_are_detected() {
        let sets = ParameterSets::default();
        assert!(!sets.is_complete(VideoCodec::H264));
        let mut half = ParameterSets::default();
        half.sps.push(vec![1, 2, 3]);
        assert!(!half.is_complete(VideoCodec::H264));
        half.pps.push(Vec::new()); // empty PPS is invalid
        assert!(!half.is_complete(VideoCodec::H264));
    }

    #[test]
    fn nal_type_decoding_matches_swift_masks() {
        // H.264: byte & 0x1F
        assert_eq!(nal_unit_type(0x67, VideoCodec::H264), 7);
        assert_eq!(nal_unit_type(0x65, VideoCodec::H264), 5);
        assert_eq!(nal_unit_type(0x41, VideoCodec::H264), 1);
        // HEVC: (byte >> 1) & 0x3F
        assert_eq!(nal_unit_type(0x40, VideoCodec::Hevc), 32);
        assert_eq!(nal_unit_type(0x42, VideoCodec::Hevc), 33);
        assert_eq!(nal_unit_type(0x26, VideoCodec::Hevc), 19);
    }
}
