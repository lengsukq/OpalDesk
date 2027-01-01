//! Integration tests for `opal-video` (Agent V, §5.2 acceptance).
//!
//! The H.264 test stream is generated on the fly with the `ffmpeg` CLI
//! (`testsrc` lavfi source → libx264 → raw AnnexB on stdout); no binary
//! fixtures are committed. Software decode → `ShmFrame` checksum/dimension
//! assertions run everywhere ffmpeg is available; the VAAPI path is exercised
//! only when `/dev/dri` exists **and** the machine actually selects the
//! `vaapi` backend, and skips otherwise.

use opal_contract::{
    DecodeError, DecodedFrame, ShmFrame, VideoCodec, VideoDecoder, VideoStreamConfig,
};
use opal_video::{annexb, OpalVideoDecoder};

/// FNV-1a 64-bit checksum over a byte slice (deterministic, dependency-free).
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for &byte in bytes {
        hash ^= byte as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

fn ffmpeg_cli_available() -> bool {
    std::process::Command::new("ffmpeg")
        .arg("-version")
        .output()
        .map(|out| out.status.success())
        .unwrap_or(false)
}

/// Generates a deterministic 3 s 160x120@10fps H.264 AnnexB stream (no
/// B-frames, IDR every 30 frames → exactly one IDR at the start).
fn generate_h264_annexb() -> Vec<u8> {
    let output = std::process::Command::new("ffmpeg")
        .args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc=duration=3:size=160x120:rate=10",
            "-pix_fmt",
            "yuv420p",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-tune",
            "zerolatency",
            "-x264-params",
            "keyint=30:min-keyint=30:scenecut=0:bframes=0",
            "-f",
            "h264",
            "-",
        ])
        .output()
        .expect("spawning ffmpeg failed");
    assert!(
        output.status.success(),
        "ffmpeg test stream generation failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    output.stdout
}

/// Removes H.264 emulation-prevention bytes (`00 00 03` → `00 00`).
fn strip_emulation_prevention(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload.len());
    let mut zeros = 0usize;
    for &byte in payload {
        if zeros >= 2 && byte == 0x03 {
            zeros = 0;
            continue;
        }
        zeros = if byte == 0 { zeros + 1 } else { 0 };
        out.push(byte);
    }
    out
}

/// Reads one Exp-Golomb `ue(v)` value from a bit reader position.
fn read_exp_golomb(bits: &[u8], pos: &mut usize) -> Option<u64> {
    let mut leading_zeros = 0u64;
    while *pos < bits.len() * 8 {
        let bit = (bits[*pos / 8] >> (7 - (*pos % 8))) & 1;
        *pos += 1;
        if bit == 1 {
            let mut value = 1u64;
            for _ in 0..leading_zeros {
                if *pos >= bits.len() * 8 {
                    return None;
                }
                let b = (bits[*pos / 8] >> (7 - (*pos % 8))) & 1;
                *pos += 1;
                value = (value << 1) | b as u64;
            }
            return Some(value - 1);
        }
        leading_zeros += 1;
    }
    None
}

/// Extracts `first_mb_in_slice` from an H.264 slice NAL payload (baseline /
/// main profiles, byte 0 is the NAL header).
fn first_mb_in_slice(nal_payload: &[u8]) -> Option<u64> {
    let rbsp = strip_emulation_prevention(nal_payload);
    let mut pos = 8usize; // skip the NAL header byte
    read_exp_golomb(&rbsp, &mut pos)
}

/// Splits a raw AnnexB dump into per-access-unit packets, grouping all slices
/// of one picture (x264 `-tune zerolatency` enables sliced-threads and emits
/// several slice NALs per frame). A picture starts at a slice NAL whose
/// `first_mb_in_slice == 0`; parameter sets ride with the following picture.
fn split_access_units(stream: &[u8], codec: VideoCodec) -> Vec<Vec<u8>> {
    // (start-code begin offset, start-code length, NAL header byte).
    let mut nals: Vec<(usize, usize, u8)> = Vec::new();
    let mut i = 0usize;
    while i + 2 < stream.len() {
        if stream[i] == 0 && stream[i + 1] == 0 {
            if stream[i + 2] == 1 {
                nals.push((i, 3, stream[i + 3]));
                i += 3;
                continue;
            } else if i + 3 < stream.len() && stream[i + 2] == 0 && stream[i + 3] == 1 {
                nals.push((i, 4, stream[i + 4]));
                i += 4;
                continue;
            }
        }
        i += 1;
    }

    let mut boundaries: Vec<usize> = Vec::new();
    let mut seen_slice = false;
    for (index, (begin, code_len, header)) in nals.iter().enumerate() {
        let nal_type = match codec {
            VideoCodec::H264 => header & 0x1F,
            VideoCodec::Hevc => (header >> 1) & 0x3F,
        };
        let is_slice = nal_type == 1 || nal_type == 5;
        if !is_slice {
            continue;
        }
        let payload_start = match nals.get(index + 1) {
            Some((next_begin, _, _)) => *next_begin,
            None => stream.len(),
        };
        let payload = &stream[begin + code_len..payload_start];
        let starts_picture = codec == VideoCodec::H264
            && first_mb_in_slice(payload).map(|mb| mb == 0).unwrap_or(true);
        if seen_slice && starts_picture {
            boundaries.push(*begin);
        }
        if starts_picture {
            seen_slice = true;
        }
    }

    let mut units = Vec::new();
    let mut begin = 0usize;
    for cut in boundaries {
        units.push(stream[begin..cut].to_vec());
        begin = cut;
    }
    units.push(stream[begin..].to_vec());
    units.retain(|unit| !unit.is_empty());
    units
}

fn h264_config(csd_annexb: &[u8]) -> VideoStreamConfig {
    VideoStreamConfig {
        codec: VideoCodec::H264,
        width: 160,
        height: 120,
        dpi: 160,
        rotation: 0,
        fps_x100: 1000,
        display_mode: 0,
        csd_annexb: csd_annexb.to_vec(),
    }
}

/// Decodes every access unit with the given decoder, returning the produced
/// frames plus the newest frame checksum.
fn decode_all(
    decoder: &mut dyn VideoDecoder,
    units: &[Vec<u8>],
) -> (usize, Option<u64>, Option<(u32, u32)>) {
    let mut produced = 0usize;
    let mut newest_checksum = None;
    let mut newest_dims = None;
    for (index, unit) in units.iter().enumerate() {
        match decoder
            .decode(unit, index as u64 * 100_000)
            .expect("decode failed")
        {
            Some(DecodedFrame::Shm(frame)) => {
                newest_dims = Some((frame.width, frame.height));
                newest_checksum = Some(fnv1a64(&frame.data));
                produced += 1;
            }
            Some(DecodedFrame::Dmabuf(frame)) => {
                newest_dims = Some((frame.width, frame.height));
                produced += 1;
            }
            None => {}
        }
    }
    (produced, newest_checksum, newest_dims)
}

#[test]
fn software_decode_ffmpeg_stream_to_shm_frames() {
    if !ffmpeg_cli_available() {
        eprintln!("SKIP: ffmpeg CLI not available");
        return;
    }
    let stream = generate_h264_annexb();
    assert!(!stream.is_empty(), "ffmpeg produced an empty stream");
    let units = split_access_units(&stream, VideoCodec::H264);
    assert!(
        units.len() >= 25,
        "expected ~30 access units, got {}",
        units.len()
    );

    // CSD = SPS+PPS carried before the first slice (the daemon sends these in
    // VIDEO_CONFIG.csd_annexb); also delivered inline in the first unit by
    // x264, exercising both paths at once.
    let ranges = annexb::split_nal_ranges(&stream, VideoCodec::H264);
    let csd = annexb::extract_parameter_sets(&stream, &ranges, VideoCodec::H264);
    assert!(csd.is_complete(VideoCodec::H264));
    let mut csd_annexb = Vec::new();
    for sps in &csd.sps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(sps);
    }
    for pps in &csd.pps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(pps);
    }

    let mut decoder = OpalVideoDecoder::new_software();
    assert_eq!(decoder.backend_name(), "sw");
    decoder
        .configure(&h264_config(&csd_annexb))
        .expect("configure");

    let (produced_first, checksum_first, dims_first) = decode_all(&mut decoder, &units);
    assert!(
        produced_first >= 25,
        "expected most of the 30 frames to decode, got {produced_first}"
    );
    let (width, height) = dims_first.expect("at least one decoded frame");
    assert_eq!((width, height), (160, 120));

    // Determinism: a fresh decoder over the same stream must produce the same
    // newest-frame checksum (never hard-coded against an FFmpeg version).
    let mut second = OpalVideoDecoder::new_software();
    second
        .configure(&h264_config(&csd_annexb))
        .expect("configure 2");
    let (produced_second, checksum_second, dims_second) = decode_all(&mut second, &units);
    assert_eq!(produced_first, produced_second);
    assert_eq!(dims_first, dims_second);
    assert_eq!(
        checksum_first, checksum_second,
        "decoding must be deterministic"
    );
    assert!(checksum_first.unwrap() != 0);
}

#[test]
fn software_decode_is_gated_on_keyframes_and_self_heals() {
    if !ffmpeg_cli_available() {
        eprintln!("SKIP: ffmpeg CLI not available");
        return;
    }
    let stream = generate_h264_annexb();
    let units = split_access_units(&stream, VideoCodec::H264);
    let ranges = annexb::split_nal_ranges(&stream, VideoCodec::H264);
    let csd = annexb::extract_parameter_sets(&stream, &ranges, VideoCodec::H264);
    let mut csd_annexb = Vec::new();
    for sps in &csd.sps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(sps);
    }
    for pps in &csd.pps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(pps);
    }

    let mut decoder = OpalVideoDecoder::new_software();
    decoder
        .configure(&h264_config(&csd_annexb))
        .expect("configure");

    // 1. Mid-GOP join: a P-frame arriving first must be dropped (no decode,
    //    no error) until the IDR resyncs the stream.
    let first_p = units
        .iter()
        .find(|unit| {
            let rs = annexb::split_nal_ranges(unit, VideoCodec::H264);
            !annexb::contains_keyframe(&rs, VideoCodec::H264) && rs.iter().any(|r| r.nal_type == 1)
        })
        .expect("stream contains P frames");
    assert!(matches!(decoder.decode(first_p, 0), Ok(None)));

    // 2. Feeding the IDR produces a frame.
    let idr = units
        .iter()
        .find(|unit| {
            let rs = annexb::split_nal_ranges(unit, VideoCodec::H264);
            annexb::contains_keyframe(&rs, VideoCodec::H264)
        })
        .expect("stream contains an IDR");
    assert!(decoder.decode(idr, 1).expect("idr decode").is_some());

    // 3. flush() re-arms the gate: P-frames are dropped again.
    decoder.flush();
    assert!(matches!(decoder.decode(first_p, 2), Ok(None)));
    // 4. ...and an IDR revives the pipeline.
    assert!(decoder.decode(idr, 3).expect("idr decode 2").is_some());
}

#[test]
fn vaapi_path_matches_probe_and_skips_without_dri() {
    let has_dri = std::path::Path::new("/dev/dri").exists();
    let decoder = OpalVideoDecoder::new();
    let backend = decoder.backend_name();
    eprintln!("OPALDESK_TEST_BACKEND {} (has_dri={})", backend, has_dri);
    assert!(backend == "vaapi" || backend == "sw");
    assert_eq!(decoder.is_hardware(), backend == "vaapi");

    if !has_dri {
        // CI / containers without a DRM device: the VAAPI probe must have
        // failed and the software backend must be active.
        assert_eq!(backend, "sw", "no /dev/dri must select the sw backend");
        eprintln!("VAAPI test skipped: no /dev/dri on this machine");
        return;
    }
    if backend != "vaapi" {
        eprintln!("VAAPI test skipped: probe fell back to sw (no working VA driver)");
        return;
    }
    // Full VAAPI decode smoke test on real hardware.
    if !ffmpeg_cli_available() {
        eprintln!("SKIP: ffmpeg CLI not available");
        return;
    }
    let stream = generate_h264_annexb();
    let units = split_access_units(&stream, VideoCodec::H264);
    let ranges = annexb::split_nal_ranges(&stream, VideoCodec::H264);
    let csd = annexb::extract_parameter_sets(&stream, &ranges, VideoCodec::H264);
    let mut csd_annexb = Vec::new();
    for sps in &csd.sps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(sps);
    }
    for pps in &csd.pps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(pps);
    }
    let mut decoder = decoder;
    decoder
        .configure(&h264_config(&csd_annexb))
        .expect("vaapi configure");
    let nv12_fourcc: u32 = u32::from(b'N')
        | (u32::from(b'V') << 8)
        | (u32::from(b'1') << 16)
        | (u32::from(b'2') << 24);
    let mut produced = 0usize;
    for (index, unit) in units.iter().enumerate() {
        match decoder
            .decode(unit, index as u64 * 100_000)
            .expect("vaapi decode")
        {
            Some(DecodedFrame::Dmabuf(frame)) => {
                assert_eq!((frame.width, frame.height), (160, 120));
                // The descriptor is normalized to the contract's NV12 view:
                // single fd, fourcc NV12, chroma offset straight from the
                // descriptor (drivers align the surface height, so it is NOT
                // stride * height for 160x120 -> aligned 128 rows).
                assert_eq!(frame.fourcc, nv12_fourcc, "normalized NV12 fourcc");
                assert!(
                    frame.plane1_offset > 0,
                    "UV offset must come from the descriptor"
                );
                assert!(frame.stride >= frame.width);
                produced += 1;
            }
            Some(DecodedFrame::Shm(_)) => {
                // VAAPI backend silently falling back to sw frames is allowed.
                produced += 1;
            }
            None => {}
        }
    }
    assert!(
        produced >= 25,
        "expected most of the 30 frames on the VAAPI path, got {produced}"
    );
}

#[test]
fn configure_validates_and_decode_requires_configure() {
    let mut decoder = OpalVideoDecoder::new_software();
    let mut cfg = h264_config(&[]);
    cfg.width = 0;
    assert!(matches!(
        decoder.configure(&cfg),
        Err(DecodeError::Config(_))
    ));
    cfg.width = 160;
    cfg.height = 0;
    assert!(matches!(
        decoder.configure(&cfg),
        Err(DecodeError::Config(_))
    ));
    assert!(matches!(
        decoder.decode(&[0, 0, 0, 1, 0x65], 0),
        Err(DecodeError::Config(_))
    ));
}

#[test]
fn shm_frame_contract_layout() {
    // Sanity for the SHM layout consumed by the Wayland shell: stride must be
    // width*4 and the buffer exactly stride*height bytes (Argb8888).
    let frame = ShmFrame {
        data: vec![1; 160 * 120 * 4],
        width: 160,
        height: 120,
        stride: 160 * 4,
        format: opal_contract::ShmFormat::Argb8888,
    };
    assert_eq!(
        frame.data.len(),
        frame.stride as usize * frame.height as usize
    );
}

/// Wave 5 real-device fix: error concealment is disabled and corrupted
/// access units must never surface as gray/black output frames — `decode()`
/// returns `Ok(None)` (the shell keeps presenting the last good frame) and
/// the keyframe gate re-arms so the stream resyncs on the next IDR.
#[test]
fn corrupt_frames_return_none_and_await_idr() {
    if !ffmpeg_cli_available() {
        eprintln!("SKIP: ffmpeg CLI not available");
        return;
    }
    let stream = generate_h264_annexb();
    let units = split_access_units(&stream, VideoCodec::H264);
    let ranges = annexb::split_nal_ranges(&stream, VideoCodec::H264);
    let csd = annexb::extract_parameter_sets(&stream, &ranges, VideoCodec::H264);
    let mut csd_annexb = Vec::new();
    for sps in &csd.sps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(sps);
    }
    for pps in &csd.pps {
        csd_annexb.extend_from_slice(&[0, 0, 0, 1]);
        csd_annexb.extend_from_slice(pps);
    }

    let mut decoder = OpalVideoDecoder::new_software();
    decoder
        .configure(&h264_config(&csd_annexb))
        .expect("configure");

    // Scenario from the field report: "configured, then fed a P frame with
    // no IDR reference" — must produce NO frame (never a synthesized one).
    let first_p = units
        .iter()
        .find(|unit| {
            let rs = annexb::split_nal_ranges(unit, VideoCodec::H264);
            !annexb::contains_keyframe(&rs, VideoCodec::H264) && rs.iter().any(|r| r.nal_type == 1)
        })
        .expect("stream contains P frames");
    assert!(
        matches!(decoder.decode(first_p, 0), Ok(None)),
        "P frame without reference must not produce output"
    );

    // Establish references with the stream's IDR.
    let idr = units
        .iter()
        .find(|unit| {
            let rs = annexb::split_nal_ranges(unit, VideoCodec::H264);
            annexb::contains_keyframe(&rs, VideoCodec::H264)
        })
        .expect("stream contains an IDR");
    assert!(decoder.decode(idr, 1).expect("idr decode").is_some());

    // Mid-stream corruption: an IDR-flagged unit with a garbage slice body
    // (what a lost UDP shard looks like after reassembly). With error
    // concealment off FFmpeg errors on this unit — decode() must swallow it
    // into Ok(None) instead of Err, and must not emit a fabricated frame.
    let corrupt_keyframe: Vec<u8> = [
        &[0u8, 0, 0, 1, 0x65][..],
        &[0xA9u8, 0x57, 0x2B, 0x11, 0x00, 0xFF, 0x42, 0x13][..],
        &vec![0x5Au8; 96][..],
    ]
    .concat();
    assert!(
        matches!(decoder.decode(&corrupt_keyframe, 2), Ok(None)),
        "corrupt access unit must return Ok(None), never Err and never a frame"
    );

    // The failure flushed the reference chain: P frames stay gated ...
    assert!(matches!(decoder.decode(first_p, 3), Ok(None)));
    // ... until the session layer's IDR request resyncs the pipeline.
    assert!(decoder
        .decode(idr, 4)
        .expect("idr decode after resync")
        .is_some());
    // And decoding continues cleanly afterwards.
    let (produced, _, _) = decode_all(&mut decoder, &units[1..]);
    assert!(
        produced >= 20,
        "stream decodes again after corruption recovery, got {produced}"
    );
}
