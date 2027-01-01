//! Golden-vector interop tests against the daemon's real Java classes.
//!
//! The vectors in `golden_vectors.txt` were extracted by compiling the daemon
//! sources `ReedSolomonFec.java` and `OpalCastUdpMediaChannel.java` standalone
//! (JDK 21, AES/GCM from the JDK) and running a small driver program. Fixed
//! inputs are documented in the fixture header. These tests prove that this
//! crate's Rust port is byte-for-byte compatible with the daemon: same GCM
//! IVs, same parity resolution, same punch packet, same encrypted shard
//! packets (hash-compared), same FEC parity/recovery, and full
//! encrypt-shard-FEC-decrypt round trips.

use std::num::ParseIntError;

use opalcast_transport::{
    build_frame_packets, build_gcm_iv, build_punch_packet, fec, resolve_parity_count,
    MediaReassembler, MEDIA_TYPE_AUDIO, MEDIA_TYPE_VIDEO,
};
use ring::digest;

const GOLDEN: &str = include_str!("golden_vectors.txt");

const SESSION_ID: u32 = 0x1122_3344;
const FRAME_SEQ: u32 = 0x5566_7788;
const AES_KEY: [u8; 16] = [
    0x2b, 0x7e, 0x15, 0x16, 0x28, 0xae, 0xd2, 0xa6, 0xab, 0xf7, 0x15, 0x88, 0x09, 0xcf, 0x4f, 0x3c,
];

fn golden_lines(tag: &str) -> Vec<&str> {
    GOLDEN
        .lines()
        .filter(|l| l.starts_with(tag) && !l.starts_with("#"))
        .map(|l| l.trim_start_matches(tag).trim())
        .collect()
}

// Currently unused by this file's assertions; kept as the interop helper.
#[allow(dead_code)]
fn unhex(s: &str) -> Vec<u8> {
    s.as_bytes()
        .chunks(2)
        .map(|pair| {
            let hi = u8::from_str_radix(std::str::from_utf8(&pair[..1]).unwrap(), 16).unwrap();
            let lo = u8::from_str_radix(std::str::from_utf8(&pair[1..]).unwrap(), 16).unwrap();
            (hi << 4) | lo
        })
        .collect()
}

fn hex(data: &[u8]) -> String {
    data.iter().map(|b| format!("{b:02x}")).collect()
}

fn sha256_hex(data: &[u8]) -> String {
    hex(digest::digest(&digest::SHA256, data).as_ref())
}

fn video_payload() -> Vec<u8> {
    (0..3000u32).map(|i| i as u8).collect()
}

fn audio_payload() -> Vec<u8> {
    (0..60000u32).map(|i| (i * 7) as u8).collect()
}

fn parse_int(s: &str) -> Result<i64, ParseIntError> {
    if let Some(rest) = s.strip_prefix("0x") {
        i64::from_str_radix(rest, 16)
    } else {
        s.parse()
    }
}

#[test]
fn gcm_iv_matches_daemon() {
    let ivs = golden_lines("IV");
    assert_eq!(ivs.len(), 3, "expected 3 IV vectors");
    assert_eq!(
        hex(&build_gcm_iv(SESSION_ID, FRAME_SEQ, MEDIA_TYPE_VIDEO)),
        ivs[0]
    );
    assert_eq!(hex(&build_gcm_iv(0, 1, MEDIA_TYPE_AUDIO)), ivs[1]);
    assert_eq!(hex(&build_gcm_iv(0xFFFF_FFFF, 0xFFFF_FFFF, 0x7F)), ivs[2]);
}

#[test]
fn parity_resolution_matches_daemon() {
    let lines = golden_lines("PARITY");
    assert_eq!(lines.len(), 12, "expected 12 parity vectors");
    for line in lines {
        let parts: Vec<&str> = line.split_whitespace().collect();
        assert_eq!(parts.len(), 4, "parity vector: {line}");
        let media_type = parse_int(parts[0]).unwrap() as u8;
        let data_shards = parse_int(parts[1]).unwrap() as usize;
        let fec_pct = parse_int(parts[2]).unwrap() as u8;
        let expected = parse_int(parts[3]).unwrap() as usize;
        assert_eq!(
            resolve_parity_count(media_type, data_shards, fec_pct),
            expected,
            "mediaType={media_type:#x} dataShards={data_shards} fecPct={fec_pct}"
        );
    }
}

#[test]
fn punch_packet_matches_daemon() {
    let expected = golden_lines("PUNCH")[0];
    assert_eq!(hex(&build_punch_packet(SESSION_ID, 7)), expected);
}

#[test]
fn video_frame_packets_match_daemon_bytes() {
    let payload = video_payload();
    let packets = build_frame_packets(
        SESSION_ID,
        FRAME_SEQ,
        MEDIA_TYPE_VIDEO,
        0x03, // OPD1 flags: keyframe + config inline
        0x1234_5678,
        &payload,
        &AES_KEY,
        30,
    )
    .expect("3000-byte payload fits one FEC generation");
    assert_eq!(
        packets.len(),
        golden_lines("NPackets")[0].parse::<usize>().unwrap()
    );

    // Header-level byte comparison on the first packet.
    assert_eq!(hex(&packets[0]), golden_lines("PKT0")[0]);

    // Whole-packet comparison via SHA-256 (identical bytes, no ad-hoc copy).
    let shas = golden_lines("PKTSHA");
    assert_eq!(packets.len(), shas.len());
    for (pkt, expected) in packets.iter().zip(&shas) {
        assert_eq!(sha256_hex(pkt), *expected);
    }

    // The daemon's own decoder accepts the packet set with the expected
    // plaintext; hash of the decrypted payload is pinned in the fixture.
    let decoded = golden_lines("DECODED")[0];
    let parts: Vec<&str> = decoded.split_whitespace().collect();
    let expected: [&str; 4] = ["305419896", "3", "3000", &sha256_hex(&payload)];
    assert_eq!(parts, expected);
}

#[test]
fn fec_encode_decode_matches_daemon() {
    let data: Vec<Vec<u8>> = (0..4usize)
        .map(|i| {
            (0..64usize)
                .map(|j| ((i * 17 + j * 3 + 7) & 0xFF) as u8)
                .collect()
        })
        .collect();
    let parity = fec::encode_parity(&data, 2).unwrap();
    let parity_golden = golden_lines("FECPARITY");
    assert_eq!(parity.len(), parity_golden.len());
    for (p, expected) in parity.iter().zip(&parity_golden) {
        assert_eq!(hex(p), *expected);
    }

    // Recover shards 0 and 2 from shards 1, 3 + both parity shards.
    let mut slots: Vec<Option<Vec<u8>>> = vec![None, None, None, None, None, None];
    slots[1] = Some(data[1].clone());
    slots[3] = Some(data[3].clone());
    slots[4] = Some(parity[0].clone());
    slots[5] = Some(parity[1].clone());
    let recovered = fec::decode_shards(&slots, 4, 2).unwrap();
    assert_eq!(hex(&recovered[0]), golden_lines("FECREC0")[0]);
    assert_eq!(hex(&recovered[2]), golden_lines("FECREC2")[0]);
}

#[test]
fn large_audio_frame_packets_match_daemon_and_reassemble() {
    let payload = audio_payload();
    let packets = build_frame_packets(
        SESSION_ID,
        2,
        MEDIA_TYPE_AUDIO,
        0,
        999,
        &payload,
        &AES_KEY,
        30,
    )
    .expect("60000-byte payload fits 51 data shards");
    assert_eq!(
        packets.len(),
        golden_lines("BigN")[0].parse::<usize>().unwrap()
    );

    let shas = golden_lines("BIGSHA");
    assert_eq!(packets.len(), shas.len());
    for (pkt, expected) in packets.iter().zip(&shas) {
        assert_eq!(sha256_hex(pkt), *expected);
    }

    // Daemon-side decode of the full packet set.
    let decoded = golden_lines("BIGDECODED")[0];
    let parts: Vec<&str> = decoded.split_whitespace().collect();
    assert_eq!(parts[0], "999");
    assert_eq!(parts[1], "0");
    assert_eq!(parts[2], "60000");
    assert_eq!(parts[3], sha256_hex(&payload));

    // Client-side: incremental reassembly of a shuffled packet stream with
    // one data shard lost, recovered via the single audio parity shard.
    let mut stream: Vec<Vec<u8>> = packets.clone();
    stream.remove(5); // one data shard lost in "the network"
                      // Deterministic interleave: even indices first, then odd ones.
    let mut ordered: Vec<Vec<u8>> = Vec::with_capacity(stream.len());
    for i in (0..stream.len())
        .step_by(2)
        .chain((1..stream.len()).step_by(2))
    {
        ordered.push(stream[i].clone());
    }

    let mut reassembler = MediaReassembler::new(SESSION_ID, AES_KEY);
    let mut now_ms = 0u64;
    let mut done = None;
    for pkt in &ordered {
        now_ms += 3;
        if let Some(frame) = reassembler.accept(pkt, now_ms).expect("shards decode") {
            done = Some(frame);
        }
    }
    let frame = done.expect("generation must complete despite one lost shard");
    assert!(frame.fec_recovered, "parity shard had to be used");
    assert_eq!(frame.frame.timestamp_us, 999);
    assert_eq!(frame.frame.flags, 0);
    assert_eq!(frame.frame.payload.len(), 60000);
    assert_eq!(sha256_hex(&frame.frame.payload), parts[3]);
}

#[test]
fn video_frame_reassembles_with_one_data_shard_lost() {
    let payload = video_payload();
    let packets = build_frame_packets(
        SESSION_ID,
        FRAME_SEQ,
        MEDIA_TYPE_VIDEO,
        0x03,
        0x1234_5678,
        &payload,
        &AES_KEY,
        30,
    )
    .expect("fits one generation");
    // 3 data + 1 parity; drop data shard 1 (index 1) and feed shuffled.
    let mut stream: Vec<Vec<u8>> = packets;
    stream.remove(1);
    stream.reverse();
    let mut reassembler = MediaReassembler::new(SESSION_ID, AES_KEY);
    let mut done = None;
    for (n, pkt) in stream.iter().enumerate() {
        if let Some(frame) = reassembler
            .accept(pkt, 100 + n as u64 * 5)
            .expect("decodes")
        {
            done = Some(frame);
        }
    }
    let frame = done.expect("3 of 4 shards suffice");
    assert!(frame.fec_recovered);
    assert_eq!(frame.frame.timestamp_us, 0x1234_5678);
    assert_eq!(frame.frame.flags, 0x03);
    assert_eq!(frame.frame.payload.as_ref(), payload.as_slice());
}
