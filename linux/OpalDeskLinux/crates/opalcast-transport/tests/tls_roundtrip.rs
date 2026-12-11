//! Task brief §5.5 test ①: in-process rustls server running the full
//! HELLO-first handshake frame round trip, plus the TOFU trust-store
//! record / re-verify / mismatch-reject / forget lifecycle.

mod common;

use bytes::Bytes;
use opal_contract::{frame_type, FrameTransport, TransportError, TransportEvent, WireFrame};
use opalcast_protocol::json_payloads::{decode_auth_result, decode_hello};
use opalcast_transport::{OpalcastTransport, TransportConfig, TrustStore};

use common::{
    auth_result_frame, hello_frame, next_event, self_signed_cert, spawn_mock_daemon,
    temp_trust_dir, wait_for_event,
};

#[tokio::test]
async fn tls_handshake_and_hello_auth_frame_roundtrip() {
    let cert = self_signed_cert();
    let trust = temp_trust_dir("roundtrip");

    let daemon = spawn_mock_daemon(cert, None, |tls, _| {
        // 1. The client speaks first: bare OPD1 right after the TLS handshake.
        let hello = tls.read_frame().expect("read HELLO").expect("frame");
        assert_eq!(hello.ty, frame_type::HELLO);
        let info = decode_hello(&hello.payload).expect("decode HELLO");
        assert_eq!(info.client_platform, "linux");
        assert_eq!(info.session_role, "desktop");
        assert_eq!(info.udp_media_port, 0, "UDP disabled for this test");

        // 2. AUTH_RESULT answer (1-byte ok prefix + JSON inside OPD1).
        tls.write_frame(&auth_result_frame(true, None)).unwrap();

        // 3. Uplink control frame + echo as PONG.
        let ctrl = tls.read_frame().expect("read control").expect("frame");
        assert_eq!(ctrl.ty, frame_type::REQUEST_IDR);
        assert_eq!(ctrl.timestamp_us, 4242);
        tls.write_frame(&WireFrame {
            ty: frame_type::PONG,
            flags: 0,
            timestamp_us: ctrl.timestamp_us,
            payload: ctrl.payload.clone(),
        })
        .unwrap();
    });

    let mut config = TransportConfig::new("127.0.0.1", daemon.addr.port(), &trust);
    config.enable_udp = false;
    let transport = OpalcastTransport::connect(config)
        .await
        .expect("TLS connect");
    assert_eq!(transport.udp_local_port(), 0);
    let mut rx = transport.events();

    transport.send_control(hello_frame(0)).await.unwrap();
    match next_event(&mut rx, 5).await {
        TransportEvent::Frame(frame) => {
            assert_eq!(frame.ty, frame_type::AUTH_RESULT);
            let auth = decode_auth_result(&frame.payload).expect("decode AUTH_RESULT");
            assert!(auth.ok);
            assert_eq!(auth.device_name, "opaldesk-test-device");
            assert_eq!(auth.auth_token, "test-auth-token");
            assert!(auth.udp.is_none());
        }
        other => panic!("expected AUTH_RESULT frame, got {other:?}"),
    }

    transport
        .send_control(WireFrame {
            ty: frame_type::REQUEST_IDR,
            flags: 0,
            timestamp_us: 4242,
            payload: Bytes::new(),
        })
        .await
        .unwrap();
    match next_event(&mut rx, 5).await {
        TransportEvent::Frame(frame) => {
            assert_eq!(frame.ty, frame_type::PONG);
            assert_eq!(frame.timestamp_us, 4242);
        }
        other => panic!("expected PONG frame, got {other:?}"),
    }

    let stats = transport.stats();
    assert_eq!(stats.frames_rx, 2);
    assert!(!stats.udp_active);
    assert_eq!(stats.tcp_fallbacks, 0);

    transport.close();
    match wait_for_event(&mut rx, 3, |ev| matches!(ev, TransportEvent::Closed(_))).await {
        TransportEvent::Closed(reason) => assert!(reason.contains("closed"), "{reason}"),
        other => panic!("expected Closed, got {other:?}"),
    }
    assert!(matches!(
        transport.send_control(hello_frame(0)).await,
        Err(TransportError::Closed)
    ));
    daemon.join();
}

#[tokio::test]
async fn tofu_records_then_rejects_new_certificate() {
    let trust = temp_trust_dir("tofu");
    let store = TrustStore::open(&trust).unwrap();
    let host = "127.0.0.1";
    assert_eq!(store.stored_fingerprint(host), None);

    let cert_a = self_signed_cert();
    let fp_a = TrustStore::fingerprint_hex(&cert_a.cert_der);

    // --- First use: fingerprint is recorded, connect succeeds. ---
    let daemon_a = spawn_mock_daemon(cert_a.clone(), None, |tls, _| {
        let _ = tls.read_frame(); // blocks until the client closes
    });
    let first =
        OpalcastTransport::connect(TransportConfig::new(host, daemon_a.addr.port(), &trust))
            .await
            .expect("first connect (TOFU record)");
    drop(first);
    daemon_a.join();
    assert_eq!(
        store.stored_fingerprint(host).as_deref(),
        Some(fp_a.as_str())
    );

    // --- Second use, same certificate: trusted, connect succeeds. ---
    let daemon_a2 = spawn_mock_daemon(cert_a, None, |tls, _| {
        let _ = tls.read_frame();
    });
    let second =
        OpalcastTransport::connect(TransportConfig::new(host, daemon_a2.addr.port(), &trust))
            .await
            .expect("reconnect with recorded certificate");
    drop(second);
    daemon_a2.join();

    // --- Third use, a DIFFERENT self-signed certificate: rejected. ---
    let daemon_b = spawn_mock_daemon(self_signed_cert(), None, |tls, _| {
        let _ = tls.read_frame();
    });
    let err = OpalcastTransport::connect(TransportConfig::new(host, daemon_b.addr.port(), &trust))
        .await
        .expect_err("mismatched certificate must be rejected");
    match &err {
        TransportError::Tls(msg) => assert!(msg.contains("mismatch"), "{msg}"),
        other => panic!("expected TransportError::Tls, got {other:?}"),
    }
    daemon_b.join();
    assert_eq!(
        store.stored_fingerprint(host).as_deref(),
        Some(fp_a.as_str())
    );

    // --- forget() clears the record; the new certificate is then accepted. ---
    let cert_b = self_signed_cert();
    let fp_b = TrustStore::fingerprint_hex(&cert_b.cert_der);
    assert!(store.forget(host).unwrap());
    let daemon_b2 = spawn_mock_daemon(cert_b, None, |tls, _| {
        let _ = tls.read_frame();
    });
    let third =
        OpalcastTransport::connect(TransportConfig::new(host, daemon_b2.addr.port(), &trust))
            .await
            .expect("connect after forgetting the old device");
    drop(third);
    daemon_b2.join();
    assert_eq!(
        store.stored_fingerprint(host).as_deref(),
        Some(fp_b.as_str())
    );
    let _ = std::fs::remove_dir_all(&trust);
}

/// Regression test for the Wave 5 integration bug: rustls `read_tls`
/// consumes at most 4096 bytes per call, so a TCP chunk larger than that
/// (routine for video) must be drained in a loop. The mock daemon writes
/// ~160 KiB of contiguous OPD1 frames as one TLS burst; the client must
/// decode every frame intact — before the fix the tail of each >4 KiB chunk
/// was dropped and the OPD1 stream desynchronised.
#[tokio::test]
async fn tcp_chunk_larger_than_deframer_read_delivers_all_frames() {
    const FRAME_COUNT: usize = 20;
    const PAYLOAD_LEN: usize = 8000; // 20 x 8018B frames = ~160 KiB, > 4096B per chunk

    let cert = self_signed_cert();
    let trust = temp_trust_dir("large-chunk");

    // Pre-encode every frame, tag it via timestamp_us = frame index, then
    // push the whole stream as ONE plaintext burst (rustls fragments it into
    // ~10 TLS records; loopback TCP hands the client chunks of up to 16 KiB).
    let mut burst = Vec::with_capacity(FRAME_COUNT * (18 + PAYLOAD_LEN));
    for i in 0..FRAME_COUNT {
        let payload = vec![(i as u64).wrapping_mul(31) as u8; PAYLOAD_LEN];
        let frame = WireFrame {
            ty: frame_type::AUDIO_FRAME,
            flags: 0,
            timestamp_us: i as u64,
            payload: Bytes::from(payload),
        };
        burst.extend_from_slice(&opalcast_protocol::encode_frame(&frame).unwrap());
    }
    let total_burst = burst.len();
    let daemon = spawn_mock_daemon(cert, None, move |tls, _| {
        tls.write_raw_plaintext(&burst).expect("write burst");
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
    assert!(
        total_burst > 8 * 4096,
        "burst must span several deframer reads"
    );

    for i in 0..FRAME_COUNT {
        let frame = match next_event(&mut rx, 10).await {
            TransportEvent::Frame(f) => f,
            other => panic!("frame {i}: expected Frame, got {other:?}"),
        };
        assert_eq!(frame.ty, frame_type::AUDIO_FRAME, "frame {i} type");
        assert_eq!(frame.timestamp_us, i as u64, "frame order intact");
        assert_eq!(frame.payload.len(), PAYLOAD_LEN, "frame {i} payload size");
        let tag = (i as u64).wrapping_mul(31) as u8;
        assert!(
            frame.payload.iter().all(|&b| b == tag),
            "frame {i} payload bytes intact"
        );
    }

    let stats = transport.stats();
    assert_eq!(
        stats.frames_rx, FRAME_COUNT as u64,
        "no frame lost or duplicated"
    );
    transport.close();
    daemon.join();
}

/// Regression test for the outbound twin of the deframer bug: rustls caps
/// its outbound buffer at 64 KiB (`DEFAULT_BUFFER_LIMIT`), where
/// `writer().write_all` fails with `WriteZero`. The writer thread's
/// queue+flush loop must deliver uplink frames larger than that intact
/// (e.g. 512 KiB file-transfer chunks from the session layer).
#[tokio::test]
async fn large_uplink_frame_over_64kib_buffer_limit_is_delivered() {
    const PAYLOAD_LEN: usize = 128 * 1024;

    let cert = self_signed_cert();
    let trust = temp_trust_dir("large-uplink");

    let daemon = spawn_mock_daemon(cert, None, |tls, _| {
        let frame = tls.read_frame().expect("read uplink").expect("frame");
        assert_eq!(frame.ty, frame_type::AUDIO_FRAME);
        assert_eq!(frame.payload.len(), PAYLOAD_LEN, "uplink payload intact");
        let tag = frame.payload[0];
        assert!(
            frame.payload.iter().all(|&b| b == tag),
            "uplink payload bytes intact"
        );
        // Acknowledge so the client observes the full round trip.
        tls.write_frame(&WireFrame {
            ty: frame_type::PONG,
            flags: 0,
            timestamp_us: frame.timestamp_us,
            payload: Bytes::new(),
        })
        .expect("write ack");
        let _ = tls.read_frame(); // stay connected until the client closes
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
        .send_control(WireFrame {
            ty: frame_type::AUDIO_FRAME,
            flags: 0,
            timestamp_us: 0xABCD,
            payload: Bytes::from(vec![0x5Au8; PAYLOAD_LEN]),
        })
        .await
        .expect("send 128 KiB uplink frame");

    match next_event(&mut rx, 10).await {
        TransportEvent::Frame(f) => {
            assert_eq!(f.ty, frame_type::PONG);
            assert_eq!(f.timestamp_us, 0xABCD);
        }
        other => panic!("expected PONG ack, got {other:?}"),
    }
    let stats = transport.stats();
    assert_eq!(stats.frames_rx, 1);
    transport.close();
    daemon.join();
}
