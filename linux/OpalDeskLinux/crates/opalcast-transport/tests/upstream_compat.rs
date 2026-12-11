//! T0 upstream-compatibility regressions (design doc
//! `docs/LINUX_DISPLAY_FIT_ROTATION_DDD.md` §5 T0 + §4.7 C-group invariants).
//!
//! Upstream daemon v1.0.26 (commit `3c17d26`) changed two wire behaviours
//! the client implicitly depended on:
//!
//! 1. UDP media frame seqs now come from **independent video/audio
//!    counters** (formerly one session-global counter), so `(media_type,
//!    seq)` is the uniqueness boundary — C1 keeps the reassembler's
//!    retirement state keyed by the composite pair.
//! 2. Single-generation shard caps were raised to **192 data / 32 parity**
//!    (~226 KiB per UDP frame) — C3 keeps the receive path sized by header
//!    geometry alone.
//!
//! Plus C2: the UDP delivery point must enforce per-media-type seq
//! monotonicity so late-completing generations never reach the session
//! layer's FIFO slots after their successors.
//!
//! All tests are table-driven and deterministic (no sleeps, no PRNG).

mod common;

use std::time::{Duration, Instant};

use opal_contract::{frame_type, FrameTransport, TransportEvent, WireFrame};
use opalcast_protocol::json_payloads::decode_auth_result;
use opalcast_transport::{
    build_frame_packets, fec, MediaReassembler, OpalcastTransport, ReassembledFrame,
    TransportConfig, FLAG_PARITY, MAX_DATA_SHARDS, MEDIA_TYPE_AUDIO, MEDIA_TYPE_VIDEO,
    OPU1_HEADER_SIZE, OPU1_MAGIC,
};

use common::{
    auth_result_frame, daemon_punch_handshake, hello_frame, make_udp_ctx, next_event, offer_for,
    self_signed_cert, spawn_mock_daemon, temp_trust_dir,
};

const SESSION_ID: u32 = 0x0BAD_C0DE;
const KEY: [u8; 16] = [9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 255, 254, 253, 252, 251, 250];

/// Builds one encrypted+sharded generation and its expected `WireFrame`.
fn build(
    media_type: u8,
    payload_len: usize,
    fec_pct: u8,
    frame_seq: u32,
) -> (WireFrame, Vec<Vec<u8>>) {
    let payload: Vec<u8> = (0..payload_len as u64)
        .map(|i| ((i.wrapping_mul(31)) ^ (i >> 3)) as u8)
        .collect();
    let (media_flags, pts_us, ty) = if media_type == MEDIA_TYPE_VIDEO {
        (0x03u8, 1_000_000u64, frame_type::VIDEO_FRAME)
    } else {
        (0u8, 42u64, frame_type::AUDIO_FRAME)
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
        WireFrame {
            ty,
            flags: media_flags,
            timestamp_us: pts_us,
            payload: bytes::Bytes::from(payload),
        },
        packets,
    )
}

/// Tagged audio payload: the first byte identifies the frame on the wire
/// after decryption (used by the delivery-guard integration test).
fn audio_payload(seq: u32, len: usize) -> Vec<u8> {
    vec![seq as u8; len]
}

// ---------------------------------------------------------------------------
// C1: retirement uniqueness is scoped to (media_type, frame_seq)
// ---------------------------------------------------------------------------

#[test]
fn same_seq_video_and_audio_generations_reassemble_independently() {
    // Upstream v1.0.26 regression: with the pre-T0 single-seq `retired`
    // table, the second generation below was killed by the first one's
    // retirement (every shard hit `skipped_retired`), randomly dropping
    // audio or video frames whenever the two per-type counters produced
    // equal seqs. Table over both arrival orders and three seq shapes
    // (small, large, wrapping-adjacent).
    for seq in [42u32, 4_096, u32::MAX - 1] {
        for (first, second) in [
            (MEDIA_TYPE_VIDEO, MEDIA_TYPE_AUDIO),
            (MEDIA_TYPE_AUDIO, MEDIA_TYPE_VIDEO),
        ] {
            let (expect_first, pkts_first) = build(first, 2000, 30, seq);
            let (expect_second, pkts_second) = build(second, 700, 30, seq);
            let mut rs = MediaReassembler::new(SESSION_ID, KEY);
            let mut now = 0u64;

            let mut delivered = Vec::new();
            for pkt in &pkts_first {
                now += 1;
                if let Some(frame) = rs.accept(pkt, now).expect("decodes") {
                    delivered.push(frame);
                }
            }
            assert_eq!(
                delivered.len(),
                1,
                "first generation (type 0x{first:02x}) must complete"
            );
            assert_eq!(delivered[0].frame, expect_first);
            assert_eq!(delivered[0].media_type, first);
            assert_eq!(delivered[0].frame_seq, seq);

            // The other media type reusing the same seq must still fully
            // reassemble: retirement is scoped to (media_type, seq).
            let mut same_seq = Vec::new();
            for pkt in &pkts_second {
                now += 1;
                if let Some(frame) = rs.accept(pkt, now).expect("decodes") {
                    same_seq.push(frame);
                }
            }
            assert_eq!(
                same_seq.len(),
                1,
                "same-seq type-0x{second:02x} generation must not be killed by \
                 type-0x{first:02x} retirement"
            );
            assert_eq!(same_seq[0].frame, expect_second);
            assert_eq!(same_seq[0].media_type, second);

            // Within one media type the invariant is unchanged: a duplicate
            // shard of a delivered (type, seq) stays retired.
            let skipped_before = rs.internal_rejection_counts()[0];
            assert!(
                rs.accept(&pkts_second[0], now + 1).unwrap().is_none(),
                "duplicate of a delivered (type, seq) must stay retired"
            );
            assert_eq!(rs.internal_rejection_counts()[0], skipped_before + 1);
        }
    }
}

// ---------------------------------------------------------------------------
// C3: receive-path geometry is dynamic (192 data + 32 parity)
// ---------------------------------------------------------------------------

#[test]
fn generation_with_192_data_and_32_parity_shards_reassembles() {
    // Upstream v1.0.26 raised the generation geometry to 192 data + 32
    // parity shards (~226 KiB per UDP frame). The receive path must
    // assemble such a generation from header geometry alone (224 total
    // shards stay inside the GF(2^8) index space of 255) — the send-path
    // shard constants must not gate it. Parity is re-encoded by hand with
    // the existing fec.rs math so the generation really carries 32 parity
    // shards regardless of the golden-pinned send resolve cap.
    let payload: Vec<u8> = (0..226_000u32)
        .map(|i| (i.wrapping_mul(31) ^ (i >> 5)) as u8)
        .collect();
    let base = build_frame_packets(
        SESSION_ID,
        77,
        MEDIA_TYPE_VIDEO,
        0,
        9_876,
        &payload,
        &KEY,
        0,
    )
    .expect("226 KiB frame must fit the upstream 192-shard generation");
    assert_eq!(
        usize::from(base[0][15]),
        MAX_DATA_SHARDS,
        "226_029 framed bytes -> 192 data shards"
    );
    assert_eq!(usize::from(base[0][16]), 0, "fec_pct=0 -> no parity yet");

    let data: Vec<Vec<u8>> = base
        .iter()
        .map(|pkt| pkt[OPU1_HEADER_SIZE..].to_vec())
        .collect();
    let parity = fec::encode_parity(&data, 32).expect("192 + 32 <= 255 GF(2^8) shards");
    assert_eq!(parity.len(), 32);

    // Hand-assemble the 224 OPU1 datagrams with upstream geometry headers.
    let mut packets = Vec::with_capacity(224);
    for (i, shard) in data.iter().chain(parity.iter()).enumerate() {
        let mut pkt = Vec::with_capacity(OPU1_HEADER_SIZE + shard.len());
        pkt.extend_from_slice(&OPU1_MAGIC.to_be_bytes());
        pkt.extend_from_slice(&SESSION_ID.to_be_bytes());
        pkt.extend_from_slice(&77u32.to_be_bytes());
        pkt.push(MEDIA_TYPE_VIDEO);
        pkt.push(if i < 192 { 0 } else { FLAG_PARITY });
        pkt.push(i as u8);
        pkt.push(192); // data shards
        pkt.push(32); // parity shards
        pkt.extend_from_slice(&(shard.len() as u16).to_be_bytes());
        pkt.push(0); // reserved
        pkt.extend_from_slice(shard);
        packets.push(pkt);
    }

    // Three data shards lost, spread across the generation, must be
    // FEC-recovered; shards arrive in a deterministic rotated order.
    for lost in [[5usize, 100, 191], [0, 1, 2]] {
        let stream: Vec<Vec<u8>> = packets
            .iter()
            .enumerate()
            .filter(|(i, _)| !lost.contains(i))
            .map(|(_, pkt)| pkt.clone())
            .collect();
        let ordered: Vec<Vec<u8>> = (0..stream.len())
            .step_by(2)
            .chain((1..stream.len()).step_by(2))
            .map(|i| stream[i].clone())
            .collect();

        let mut rs = MediaReassembler::new(SESSION_ID, KEY);
        let mut done: Option<ReassembledFrame> = None;
        for (n, pkt) in ordered.iter().enumerate() {
            if let Some(frame) = rs.accept(pkt, n as u64).expect("decodes") {
                done = Some(frame);
            }
        }
        let frame = done.unwrap_or_else(|| {
            panic!("192+32 generation with data shards {lost:?} lost must reassemble")
        });
        assert!(frame.fec_recovered, "parity had to recover {lost:?}");
        assert_eq!(frame.frame_seq, 77);
        assert_eq!(frame.media_type, MEDIA_TYPE_VIDEO);
        assert_eq!(frame.frame.timestamp_us, 9_876);
        assert_eq!(frame.frame.payload.as_ref(), payload.as_slice());
    }
}

#[test]
fn frames_beyond_192_data_shards_still_fall_back_to_tcp() {
    // Send-path ceiling: 250_000B payload -> framed 250_029 ->
    // ceil(/1180) = 212 data shards > 192 => None (the sender must use the
    // TCP path), mirroring the daemon's
    // `estimatedFramedLen > MAX_DATA_SHARDS * MAX_SHARD_BYTES` guard.
    let huge = vec![0x55u8; 250_000];
    assert!(build_frame_packets(SESSION_ID, 1, MEDIA_TYPE_VIDEO, 0, 0, &huge, &KEY, 0).is_none());
}

// ---------------------------------------------------------------------------
// C2: per-media-type seq monotonic guard at the real delivery point
// ---------------------------------------------------------------------------

#[tokio::test]
async fn late_completing_generation_is_dropped_at_the_delivery_point() {
    // C2 over the live UDP path: audio gen 10 keeps only its parity shard
    // pending while gens 11..13 complete and are delivered; gen 10's data
    // shards then arrive and the reassembler DOES decode it (retirement is
    // per (type, seq)) — the delivery guard must drop it (10 <= 13) so the
    // session FIFO never sees stale audio. Gen 13 is the sentinel: seeing
    // it proves every earlier datagram was already processed.
    let cert = self_signed_cert();
    let trust = temp_trust_dir("upstream-compat-monotonic");
    let udp_ctx = make_udp_ctx(30);

    let daemon = spawn_mock_daemon(cert, Some(udp_ctx), move |tls, udp| {
        let udp = udp.expect("mock daemon needs the UDP ctx");
        let _ = tls.read_frame().expect("read HELLO").expect("frame");
        tls.write_frame(&auth_result_frame(true, Some(offer_for(udp))))
            .unwrap();

        let peer =
            daemon_punch_handshake(udp, Duration::from_secs(3)).expect("client punch must arrive");

        // Audio gen 10: 1500B payload -> 2 data shards + 1 parity (audio
        // rule). Send only the parity shard; the generation stays pending.
        let gen10 = build_frame_packets(
            udp.session_id,
            10,
            MEDIA_TYPE_AUDIO,
            0,
            10_000,
            &audio_payload(10, 1500),
            &udp.key,
            30,
        )
        .expect("audio frame fits one generation");
        assert_eq!(gen10.len(), 3, "2 data + 1 parity");
        udp.socket.send_to(&gen10[2], peer).unwrap();

        // Gens 11..13 complete first (single data shard, no parity).
        for seq in [11u32, 12, 13] {
            let pkt = build_frame_packets(
                udp.session_id,
                seq,
                MEDIA_TYPE_AUDIO,
                0,
                u64::from(seq) * 1_000,
                &audio_payload(seq, 96),
                &udp.key,
                0,
            )
            .expect("single-shard audio frame");
            assert_eq!(pkt.len(), 1);
            udp.socket.send_to(&pkt[0], peer).unwrap();
        }

        // Now gen 10's data shards arrive: data[0] + parity already
        // complete the generation via FEC recovery, ahead of data[1].
        udp.socket.send_to(&gen10[0], peer).unwrap();
        udp.socket.send_to(&gen10[1], peer).unwrap();

        // Stay connected until the client closes (EOF ends the handler).
        let _ = tls.read_frame();
    });

    let transport = OpalcastTransport::connect(TransportConfig::new(
        "127.0.0.1",
        daemon.addr.port(),
        &trust,
    ))
    .await
    .expect("TLS connect");
    let mut rx = transport.events();

    transport
        .send_control(hello_frame(transport.udp_local_port()))
        .await
        .unwrap();

    let offer = match next_event(&mut rx, 5).await {
        TransportEvent::Frame(frame) => {
            assert_eq!(frame.ty, frame_type::AUTH_RESULT);
            let auth = decode_auth_result(&frame.payload).unwrap();
            assert!(auth.ok);
            auth.udp.expect("daemon must offer UDP")
        }
        other => panic!("expected AUTH_RESULT, got {other:?}"),
    };

    transport.enable_udp(&offer).expect("start punch task");

    // Collect audio payloads until the gen-13 sentinel arrives.
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut audio: Vec<Vec<u8>> = Vec::new();
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(
            !remaining.is_zero(),
            "audio sentinel (gen 13) never arrived"
        );
        match tokio::time::timeout(remaining, rx.recv()).await {
            Ok(Some(TransportEvent::UdpActive(true))) => {}
            Ok(Some(TransportEvent::Frame(frame))) if frame.ty == frame_type::AUDIO_FRAME => {
                let tag = frame.payload[0];
                audio.push(frame.payload.to_vec());
                if tag == 13 {
                    break;
                }
            }
            Ok(Some(_)) => {}
            Ok(None) => panic!("event channel closed unexpectedly"),
            Err(_) => panic!("timed out waiting for audio frames"),
        }
    }

    let expected: Vec<Vec<u8>> = [11u32, 12, 13]
        .into_iter()
        .map(|s| audio_payload(s, 96))
        .collect();
    assert_eq!(
        audio, expected,
        "late-completing gen 10 must be dropped at the delivery point; \
         gens 11..13 delivered in order"
    );

    transport.close();
    daemon.join();
}
