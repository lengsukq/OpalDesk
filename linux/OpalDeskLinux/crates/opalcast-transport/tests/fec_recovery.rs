//! Task brief §5.5 test ②: FEC loss-injection matrix. For generated frames
//! (N data shards + M parity shards), a deterministic PRNG drops k shards
//! in random order: every `k < M` pattern must recover the frame (with
//! `fec_recovered` reflecting actual data-shard loss), while dropping all
//! parity plus one data shard must leave the generation incomplete and count
//! one `fec_failed` on expiry. Feeding shards in random order also covers
//! test ⑤ (out-of-order reassembly tolerance).

use opal_contract::{frame_type, WireFrame};
use opalcast_transport::{
    build_frame_packets, resolve_parity_count, MediaReassembler, ReassembledFrame,
    MEDIA_TYPE_AUDIO, MEDIA_TYPE_VIDEO,
};

const SESSION_ID: u32 = 0x0BAD_C0DE;
const KEY: [u8; 16] = [9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 255, 254, 253, 252, 251, 250];

/// Deterministic LCG so failures are reproducible.
struct Lcg(u32);

impl Lcg {
    fn below(&mut self, bound: usize) -> usize {
        self.0 = self.0.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        (self.0 >> 8) as usize % bound.max(1)
    }

    /// Fisher-Yates shuffle of `0..len`.
    fn shuffled(&mut self, len: usize) -> Vec<usize> {
        let mut idx: Vec<usize> = (0..len).collect();
        for i in (1..idx.len()).rev() {
            let j = self.below(i + 1);
            idx.swap(i, j);
        }
        idx
    }
}

struct Fixture {
    frame: WireFrame,
}

fn build(
    media_type: u8,
    payload_len: usize,
    fec_pct: u8,
    frame_seq: u32,
) -> (Fixture, Vec<Vec<u8>>) {
    let payload: Vec<u8> = (0..payload_len as u64)
        .map(|i| ((i.wrapping_mul(31)) ^ (i >> 3)) as u8)
        .collect();
    let (media_flags, pts_us, ty) = if media_type == MEDIA_TYPE_VIDEO {
        (0x03u8, 1_000_000u64, frame_type::VIDEO_FRAME)
    } else {
        (0u8, 42, frame_type::AUDIO_FRAME)
    };
    let packets = build_frame_packets(
        SESSION_ID,
        frame_seq,
        media_type,
        media_flags,
        pts_us,
        &payload,
        &KEY,
        fec_pct,
    )
    .unwrap_or_else(|| panic!("{payload_len}-byte payload must fit one generation"));
    (
        Fixture {
            frame: WireFrame {
                ty,
                flags: media_flags,
                timestamp_us: pts_us,
                payload: bytes::Bytes::from(payload),
            },
        },
        packets,
    )
}

fn accept_all(
    reassembler: &mut MediaReassembler,
    packets: &[Vec<u8>],
    drop: &[usize],
    t0: u64,
) -> Option<ReassembledFrame> {
    let mut done = None;
    for (i, pkt) in packets.iter().enumerate() {
        if drop.contains(&i) {
            continue;
        }
        if let Some(frame) = reassembler.accept(pkt, t0 + i as u64).expect("decodes") {
            done = Some(frame);
        }
    }
    done
}

#[test]
fn loss_matrix_every_k_below_parity_recovers() {
    let mut rng = Lcg(0x5EED_1234);
    // (media type, payload bytes, fec_pct): small, medium and large shapes
    // plus the audio always-parity-1 special case.
    let cases: [(u8, usize, u8); 6] = [
        (MEDIA_TYPE_VIDEO, 100, 20),    // 1 data shard, 0 parity (dataShards < 2)
        (MEDIA_TYPE_VIDEO, 2000, 20),   // 2 data shards, 1 parity
        (MEDIA_TYPE_VIDEO, 6000, 30),   // 6 data shards, 2 parity
        (MEDIA_TYPE_VIDEO, 20_000, 50), // 18 data shards, 9 parity
        (MEDIA_TYPE_VIDEO, 70_000, 100), // 60 data shards, 16 parity (cap)
        (MEDIA_TYPE_AUDIO, 900, 40),    // 1 data shard, 1 parity (audio rule)
    ];
    for (media_type, payload_len, fec_pct) in cases {
        let (fixture, packets) = build(media_type, payload_len, fec_pct, 7);
        let data_shards = usize::from(packets[0][15]);
        let parity_shards = usize::from(packets[0][16]);
        assert_eq!(
            parity_shards,
            resolve_parity_count(media_type, data_shards, fec_pct),
            "header parity count must match the daemon rule"
        );

        for k in 0..=parity_shards {
            let order = rng.shuffled(packets.len());
            let drop: Vec<usize> = order.into_iter().take(k).collect();
            let mut reassembler = MediaReassembler::new(SESSION_ID, KEY);
            let frame = accept_all(&mut reassembler, &packets, &drop, 0).unwrap_or_else(|| {
                panic!("k={k}/{parity_shards} loss must still recover ({payload_len}B)")
            });
            assert_eq!(
                frame.frame, fixture.frame,
                "k={k} payload_len={payload_len}"
            );
            assert_eq!(
                frame.fec_recovered,
                drop.iter().any(|d| *d < data_shards),
                "fec_recovered must reflect actual data-shard loss"
            );
        }
    }
}

#[test]
fn losing_all_parity_plus_one_data_shard_fails_and_expires() {
    // Literal spelling kept from the original (value-preserving regrouping
    // requested by clippy is intentionally not applied).
    #[allow(clippy::unusual_byte_groupings)]
    let mut rng = Lcg(0x0DDB_AD1);
    for (payload_len, fec_pct) in [(6000usize, 30u8), (20_000, 50)] {
        let (_fixture, packets) = build(MEDIA_TYPE_VIDEO, payload_len, fec_pct, 30);
        let data_shards = usize::from(packets[0][15]);
        let parity_shards = usize::from(packets[0][16]);

        // Drop every parity shard plus one data shard: present < data_shards,
        // exactly the "lost >= parity + 1" shape that must fail.
        let lost_data = rng.below(data_shards);
        let drop: Vec<usize> = (data_shards..data_shards + parity_shards)
            .chain(std::iter::once(lost_data))
            .collect();

        let mut reassembler = MediaReassembler::new(SESSION_ID, KEY);
        let frame = accept_all(&mut reassembler, &packets, &drop, 0);
        assert!(frame.is_none(), "unrecoverable loss must not yield a frame");
        assert_eq!(reassembler.pending_generations(), 1);

        // Nothing recovers later; the stale generation is reaped and counts
        // exactly one fec_failed on the caller's side.
        assert_eq!(reassembler.expire_before(500, 1000), 0);
        assert_eq!(reassembler.expire_before(1500, 1000), 1);
        // Late shards of the reaped generation cannot resurrect it.
        for (i, pkt) in packets.iter().enumerate() {
            if !drop.contains(&i) {
                assert!(reassembler.accept(pkt, 1600).unwrap().is_none());
            }
        }
        assert_eq!(reassembler.pending_generations(), 0);
    }
}

#[test]
fn interleaved_generations_reassemble_independently() {
    // Three frames sharing one sequence counter (video, audio, video), fed
    // shard-interleaved in reverse arrival order. Frame C loses one data
    // shard that only FEC parity can recover.
    let (_, video_a) = build(MEDIA_TYPE_VIDEO, 5000, 30, 100);
    let (_, audio) = build(MEDIA_TYPE_AUDIO, 700, 30, 101);
    let (fixture_c, video_c) = build(MEDIA_TYPE_VIDEO, 3000, 30, 102);

    let (a_len, audio_len, c_len) = (video_a.len(), audio.len(), video_c.len() - 1);
    let mut rotated: Vec<Vec<u8>> = Vec::with_capacity(a_len + audio_len + c_len);
    for i in 0..a_len.max(audio_len).max(c_len) {
        if i < a_len {
            rotated.push(video_a[i].clone());
        }
        if i < audio_len {
            rotated.push(audio[i].clone());
        }
        if i < c_len {
            // video_c[0] (a data shard) is skipped: lost in the network.
            rotated.push(video_c[i + 1].clone());
        }
    }
    rotated.reverse(); // reverse global arrival order

    let mut reassembler = MediaReassembler::new(SESSION_ID, KEY);
    let mut delivered = Vec::new();
    for (n, pkt) in rotated.iter().enumerate() {
        if let Some(frame) = reassembler.accept(pkt, n as u64).expect("decodes") {
            delivered.push(frame);
        }
    }
    assert_eq!(delivered.len(), 3, "all three generations complete");
    let video_c_frame = delivered
        .iter()
        .find(|f| f.frame.payload.len() == 3000)
        .expect("video C delivered");
    assert_eq!(video_c_frame.frame, fixture_c.frame);
    assert!(video_c_frame.fec_recovered, "frame C lost one data shard");
}

#[test]
fn excessive_frame_reports_tcp_fallback_shape() {
    // >192 data shards -> build_frame_packets yields None (the daemon and
    // this client both switch such frames to the TCP path; upstream
    // v1.0.26 raised the single-generation cap 64 -> 192 shards ~226 KiB,
    // so the old 90 KiB probe now fits the UDP path).
    let huge = vec![0x55u8; 250_000];
    assert!(build_frame_packets(SESSION_ID, 1, MEDIA_TYPE_VIDEO, 0, 0, &huge, &KEY, 0).is_none());
}
