//! Task brief §5.5 test ③: UDP punch full flow over localhost (AUTH with
//! `UdpOffer` -> punch -> ACK -> media frames delivered via UDP), plus the
//! 1.5 s punch-timeout TCP fallback (§5.5 test ② second half, at transport
//! level: `UdpActive(false)` + `tcp_fallbacks`).

mod common;

use std::time::{Duration, Instant};

use opal_contract::{flag, frame_type, FrameTransport, TransportEvent, WireFrame};
use opalcast_protocol::json_payloads::decode_auth_result;
use opalcast_transport::{
    build_frame_packets, OpalcastTransport, TransportConfig, MEDIA_TYPE_VIDEO,
};

use common::{
    auth_result_frame, daemon_punch_handshake, hello_frame, make_udp_ctx, next_event, offer_for,
    pattern_payload, self_signed_cert, spawn_mock_daemon, temp_trust_dir, wait_for_event,
};

#[tokio::test]
async fn udp_punch_full_flow_and_media_delivery() {
    let cert = self_signed_cert();
    let trust = temp_trust_dir("udp-flow");
    let udp_ctx = make_udp_ctx(30);
    let expected_payload = pattern_payload(6000, 11); // 6 data shards + parity at 30%

    let daemon_payload = expected_payload.clone();
    let daemon = spawn_mock_daemon(cert, Some(udp_ctx), move |tls, udp| {
        let udp = udp.expect("mock daemon needs the UDP ctx");
        let hello = tls.read_frame().expect("read HELLO").expect("frame");
        assert_eq!(hello.ty, frame_type::HELLO);
        let info = opalcast_protocol::json_payloads::decode_hello(&hello.payload).unwrap();
        assert!(
            info.udp_media_port > 0,
            "client must advertise its UDP port"
        );

        tls.write_frame(&auth_result_frame(true, Some(offer_for(udp))))
            .unwrap();

        // Daemon-side punch listener (same behaviour as `punchListenLoop`).
        let peer =
            daemon_punch_handshake(udp, Duration::from_secs(3)).expect("client punch must arrive");

        // Push one video frame over UDP right after the punch.
        let packets = build_frame_packets(
            udp.session_id,
            1,
            MEDIA_TYPE_VIDEO,
            flag::VIDEO_KEYFRAME,
            77_000,
            &daemon_payload,
            &udp.key,
            udp.fec_pct,
        )
        .expect("fits one FEC generation");
        for pkt in &packets {
            udp.socket.send_to(pkt, peer).unwrap();
        }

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
    assert!(transport.udp_local_port() > 0, "UDP socket pre-bound");
    let mut rx = transport.events();

    transport
        .send_control(hello_frame(transport.udp_local_port()))
        .await
        .unwrap();

    // AUTH_RESULT carries the UDP offer.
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

    // The punch ACK and the first UDP media shards may arrive in either
    // order (the daemon sends media right after its ACK); wait for both.
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut saw_active = false;
    let mut video_frame = None;
    while !saw_active || video_frame.is_none() {
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(!remaining.is_zero(), "punch/media deadline exceeded");
        match tokio::time::timeout(remaining, rx.recv()).await {
            Ok(Some(TransportEvent::UdpActive(true))) => saw_active = true,
            Ok(Some(TransportEvent::Frame(frame))) => {
                if frame.ty == frame_type::VIDEO_FRAME {
                    video_frame = Some(frame);
                }
            }
            Ok(Some(other)) => panic!("unexpected event: {other:?}"),
            Ok(None) => panic!("event channel closed"),
            Err(_) => panic!("timed out waiting for punch/media events"),
        }
    }

    let frame = video_frame.expect("video frame via UDP");
    assert_eq!(frame.ty, frame_type::VIDEO_FRAME);
    assert_eq!(frame.flags, flag::VIDEO_KEYFRAME);
    assert_eq!(frame.timestamp_us, 77_000);
    assert_eq!(frame.payload.as_ref(), expected_payload.as_slice());

    let stats = transport.stats();
    assert!(stats.udp_active, "UDP path is active");
    assert!(stats.frames_rx >= 2, "AUTH (TCP) + video (UDP) delivered");
    assert_eq!(stats.fec_recovered, 0, "no shards were lost");
    assert_eq!(stats.tcp_fallbacks, 0);

    transport.close();
    daemon.join();
}

#[tokio::test]
async fn punch_timeout_falls_back_to_tcp() {
    let cert = self_signed_cert();
    let trust = temp_trust_dir("udp-timeout");
    let udp_ctx = make_udp_ctx(20);

    // Daemon offers UDP but never listens for punches (silent socket).
    let daemon = spawn_mock_daemon(cert, Some(udp_ctx), move |tls, udp| {
        let udp = udp.expect("mock daemon needs the UDP ctx");
        let _ = tls.read_frame().expect("read HELLO").expect("frame");
        tls.write_frame(&auth_result_frame(true, Some(offer_for(udp))))
            .unwrap();
        // No punch handshake; block until the client closes.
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
        TransportEvent::Frame(frame) => decode_auth_result(&frame.payload)
            .unwrap()
            .udp
            .expect("offer present"),
        other => panic!("expected AUTH_RESULT, got {other:?}"),
    };

    let started = Instant::now();
    transport.enable_udp(&offer).unwrap();
    match wait_for_event(&mut rx, 4, |ev| {
        matches!(ev, TransportEvent::UdpActive(false))
    })
    .await
    {
        TransportEvent::UdpActive(false) => {}
        other => panic!("expected UdpActive(false), got {other:?}"),
    }
    let elapsed = started.elapsed();
    assert!(
        elapsed >= Duration::from_millis(1400) && elapsed <= Duration::from_millis(2500),
        "fallback must happen at ~1.5s, took {elapsed:?}"
    );

    let stats = transport.stats();
    assert!(!stats.udp_active);
    assert_eq!(stats.tcp_fallbacks, 1);

    // TCP control path keeps working after the fallback.
    transport
        .send_control(WireFrame {
            ty: frame_type::REQUEST_IDR,
            flags: 0,
            timestamp_us: 7,
            payload: bytes::Bytes::new(),
        })
        .await
        .unwrap();

    transport.close();
    daemon.join();
}

#[tokio::test]
async fn enable_udp_rejects_malformed_key_and_rejects_second_call() {
    let cert = self_signed_cert();
    let trust = temp_trust_dir("udp-key");
    let udp_ctx = make_udp_ctx(20);

    let daemon = spawn_mock_daemon(cert, Some(udp_ctx), move |tls, udp| {
        let udp = udp.expect("mock daemon needs the UDP ctx");
        let _ = tls.read_frame().expect("read HELLO").expect("frame");
        // Offer with a corrupted base64 key.
        let mut offer = offer_for(udp);
        offer.key_base64 = "not-base64!!".to_string();
        tls.write_frame(&auth_result_frame(true, Some(offer)))
            .unwrap();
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
        TransportEvent::Frame(frame) => decode_auth_result(&frame.payload)
            .unwrap()
            .udp
            .expect("offer present"),
        other => panic!("expected AUTH_RESULT, got {other:?}"),
    };

    let err = transport.enable_udp(&offer).expect_err("bad key must fail");
    assert!(
        matches!(err, opal_contract::TransportError::Protocol(_)),
        "{err:?}"
    );
    assert!(!transport.udp_task_running());
    assert_eq!(transport.stats().tcp_fallbacks, 0);
    // A corrected retry is allowed after a failed attempt.
    let err = transport
        .enable_udp(&opal_contract::UdpOffer {
            key_base64: String::new(),
            ..offer.clone()
        })
        .expect_err("empty key must fail too");
    assert!(matches!(err, opal_contract::TransportError::Protocol(_)));
    transport.close();
    daemon.join();
}
