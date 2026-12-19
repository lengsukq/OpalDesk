//! USB/ADB plain-mode transport tests: bare OPD1 over raw TCP (no rustls,
//! no TOFU trust store) plus a TLS-path regression against the existing
//! rustls mock daemon.

mod common;

use std::io::{Read, Write};
use std::net::TcpListener;
use std::time::{Duration, Instant};

use opal_contract::{frame_type, FrameTransport, TransportEvent, WireFrame};
use opalcast_protocol::{encode_frame, FrameDecoder};
use opalcast_transport::{OpalcastTransport, TransportConfig};

use common::{
    auth_result_frame, hello_frame, next_event, self_signed_cert, spawn_mock_daemon,
    temp_trust_dir, wait_for_event,
};

/// Uplink probe the client sends after AUTH (echoed back as PONG).
fn probe_frame() -> WireFrame {
    WireFrame {
        ty: frame_type::REQUEST_IDR,
        flags: 0,
        timestamp_us: 4242,
        payload: Vec::new().into(),
    }
}

/// Raw TCP mock of the daemon's `localabstract:opaldesk_stream`
/// LocalServerSocket: bare OPD1 frames, no TLS, no HTTP sniffing.
#[test]
fn plain_mode_frame_roundtrip() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
    let addr = listener.local_addr().unwrap();
    let server = std::thread::Builder::new()
        .name("plain-mock-daemon".to_string())
        .spawn(move || {
            let (mut sock, _) = listener.accept().expect("accept");
            sock.set_read_timeout(Some(Duration::from_secs(10)))
                .unwrap();
            // 1. Daemon speaks first: AUTH_RESULT as bare OPD1 (no TLS
            //    handshake bytes precede it — the OPD1 magic IS the marker).
            sock.write_all(&encode_frame(&auth_result_frame(true, None)).unwrap())
                .expect("write AUTH_RESULT");
            // 2. Read the client's uplink frames: HELLO then the probe.
            let mut decoder = FrameDecoder::new();
            let mut buf = [0u8; 4096];
            let deadline = Instant::now() + Duration::from_secs(5);
            let mut probe_seen = false;
            while !probe_seen {
                assert!(Instant::now() < deadline, "no client frame within 5s");
                let n = sock.read(&mut buf).expect("read client bytes");
                if n == 0 {
                    panic!("client disconnected before the probe frame");
                }
                for frame in decoder.feed(&buf[..n]).expect("decode OPD1") {
                    assert!(
                        matches!(frame.ty, frame_type::HELLO | frame_type::REQUEST_IDR),
                        "unexpected frame type 0x{:02X}",
                        frame.ty
                    );
                    if frame.ty == frame_type::REQUEST_IDR {
                        assert_eq!(frame.timestamp_us, 4242, "probe echoed verbatim");
                        probe_seen = true;
                        // 3. Reply PONG with the probe's timestamp (roundtrip
                        //    completes on the client side).
                        sock.write_all(
                            &encode_frame(&WireFrame {
                                ty: frame_type::PONG,
                                flags: 0,
                                timestamp_us: frame.timestamp_us,
                                payload: frame.payload.clone(),
                            })
                            .unwrap(),
                        )
                        .expect("write PONG");
                    }
                }
            }
        })
        .unwrap();

    // Plain mode: no TLS, and the trust directory does not even need to
    // exist (TOFU store I/O is skipped entirely).
    let nonexistent_trust = std::env::temp_dir().join(format!(
        "opaldesk-plain-no-trust-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let mut config = TransportConfig::new(addr.ip().to_string(), addr.port(), &nonexistent_trust);
    config.enable_udp = false;
    config.tls = false;

    let transport = OpalcastTransport::connect_blocking(config).expect("plain connect");
    let mut rx = transport.events();

    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(async {
            transport
                .send_control(hello_frame(0))
                .await
                .expect("send HELLO");
            transport
                .send_control(probe_frame())
                .await
                .expect("send probe");

            match next_event(&mut rx, 5).await {
                TransportEvent::Frame(frame) => {
                    assert_eq!(frame.ty, frame_type::AUTH_RESULT, "first downlink frame");
                }
                other => panic!("expected AUTH_RESULT frame, got {other:?}"),
            }
            match next_event(&mut rx, 5).await {
                TransportEvent::Frame(frame) => {
                    assert_eq!(frame.ty, frame_type::PONG, "probe must be echoed as PONG");
                    assert_eq!(frame.timestamp_us, 4242);
                }
                other => panic!("expected PONG frame, got {other:?}"),
            }
        });
    transport.close();
    server.join().expect("server thread");
}

/// TLS-path regression: the same frame roundtrip through the existing
/// rustls mock daemon (guards the WireConn refactor from breaking Wi-Fi).
#[tokio::test]
async fn tls_mock_roundtrip_regression() {
    let cert = self_signed_cert();
    let trust = temp_trust_dir("plain-regression");

    let daemon = spawn_mock_daemon(cert, None, |tls, _| {
        let hello = tls.read_frame().expect("read HELLO").expect("frame");
        assert_eq!(hello.ty, frame_type::HELLO);
        tls.write_frame(&auth_result_frame(true, None)).unwrap();
        let ctrl = tls.read_frame().expect("read probe").expect("frame");
        assert_eq!(ctrl.ty, frame_type::REQUEST_IDR);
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
    // tls stays true (default) — explicit here for readability.
    assert!(config.tls);

    let transport = OpalcastTransport::connect(config)
        .await
        .expect("TLS connect");
    let mut rx = transport.events();

    transport.send_control(hello_frame(0)).await.unwrap();
    transport.send_control(probe_frame()).await.unwrap();
    match wait_for_event(
        &mut rx,
        5,
        |ev| matches!(ev, TransportEvent::Frame(f) if f.ty == frame_type::PONG),
    )
    .await
    {
        TransportEvent::Frame(frame) => assert_eq!(frame.timestamp_us, 4242),
        other => panic!("expected PONG frame, got {other:?}"),
    }
    transport.close();
}
