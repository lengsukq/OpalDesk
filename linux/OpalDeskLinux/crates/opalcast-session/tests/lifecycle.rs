//! Session state-machine lifecycle tests: auth flows, HELLO content, event
//! passthrough, disconnect, reconnect and ping-death (all on the in-memory
//! mock transport from `common`).

mod common;

use std::time::Duration;

use common::*;
use opal_contract::{frame_type, ControlCommand, SessionEvent, UdpOffer};
use opalcast_protocol::binary_payloads::decode_ping_pong;
use opalcast_protocol::json_payloads::decode_hello;
use opalcast_session::SessionState;

#[tokio::test]
async fn auth_ok_event_passthrough_and_disconnect() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        fast_tuning(&clock),
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link = connector.wait_link(0, LINK_WAIT).await.expect("link");

    // ---- HELLO construction (§5.8 item 3)
    let hello_frame = link
        .wait_for_sent(|frame| frame.ty == frame_type::HELLO, WAIT)
        .await
        .expect("HELLO sent");
    let hello = decode_hello(&hello_frame.payload).expect("HELLO decodes");
    assert_eq!(hello.session_role, "desktop");
    assert_eq!(hello.client_platform, "linux");
    assert_eq!(hello.preferred_codec, "h264");
    assert_eq!(hello.udp_media_port, 41234);
    assert!(hello.audio_enabled);
    assert_eq!(hello.client_id, "test-client");
    assert_eq!(
        hello.transport_hint, "",
        "default params carry an empty hint"
    );

    // ---- AUTH ok with UDP offer → Connected + SessionRole + enable_udp
    link.push_auth_ok_with_offer(
        "T-1",
        Some(UdpOffer {
            media_port: 54321,
            session_id: 7,
            key_base64: "sixteen-byte-key!".to_string(),
            fec_pct: 20,
        }),
    );
    let connected = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("Connected");
    let SessionEvent::Connected(auth) = connected else {
        unreachable!()
    };
    assert!(auth.ok);
    assert_eq!(auth.auth_token, "T-1");
    assert_eq!(auth.device_name, "Pixel Test");
    assert_eq!(handle.auth_token(), "T-1");
    let role = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::SessionRole(_)),
        WAIT,
    )
    .await
    .expect("SessionRole");
    let SessionEvent::SessionRole(role) = role else {
        unreachable!()
    };
    assert_eq!(role, "desktop");
    assert_eq!(handle.state(), SessionState::Active);
    assert_eq!(
        link.udp_offers().len(),
        1,
        "enable_udp called with the offer"
    );

    // ---- JSON/binary payload passthrough
    link.push_device_state(clock.now_us(), 2560, 1440);
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::DeviceStateChanged(_)),
        WAIT,
    )
    .await
    .expect("DeviceStateChanged");
    let SessionEvent::DeviceStateChanged(state) = event else {
        unreachable!()
    };
    assert_eq!((state.width, state.height), (2560, 1440));

    link.push_app_list(clock.now_us());
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::AppList(_)),
        WAIT,
    )
    .await
    .expect("AppList");
    let SessionEvent::AppList(entries) = event else {
        unreachable!()
    };
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].pkg, "com.example.app");

    link.push_frame(frame_type::IME_REQUEST, clock.now_us(), {
        opalcast_protocol::json_payloads::encode_ime_request(true, 129)
    });
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::ImeRequest { .. }),
        WAIT,
    )
    .await
    .expect("ImeRequest");
    let SessionEvent::ImeRequest { show, input_type } = event else {
        unreachable!()
    };
    assert!(show);
    assert_eq!(input_type, 129);

    link.push_clipboard_text(clock.now_us(), 5, "hello");
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::ClipboardPush(_)),
        WAIT,
    )
    .await
    .expect("ClipboardPush");
    let SessionEvent::ClipboardPush(payload) = event else {
        unreachable!()
    };
    assert_eq!((payload.seq, payload.text.as_str()), (5, "hello"));

    link.push_file_pull_chunk(clock.now_us());
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::FilePullChunk(_)),
        WAIT,
    )
    .await
    .expect("FilePullChunk");
    let SessionEvent::FilePullChunk(chunk) = event else {
        unreachable!()
    };
    assert_eq!(chunk.transfer_id, 3);

    link.push_file_ack(clock.now_us(), 9, 0);
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::FileAck { .. }),
        WAIT,
    )
    .await
    .expect("FileAck");
    let SessionEvent::FileAck {
        transfer_id,
        status,
    } = event
    else {
        unreachable!()
    };
    assert_eq!((transfer_id, status), (9, 0));

    link.push_udp_active(true);
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::UdpActive(_)),
        WAIT,
    )
    .await
    .expect("UdpActive");
    assert!(matches!(event, SessionEvent::UdpActive(true)));

    // ---- command pump
    handle
        .command(ControlCommand::ListApps)
        .expect("session alive");
    link.wait_for_sent(|frame| frame.ty == frame_type::LIST_APPS, WAIT)
        .await
        .expect("LIST_APPS sent");

    // ---- user disconnect: close transport, no reconnect
    handle
        .command(ControlCommand::Disconnect)
        .expect("session alive");
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
    let SessionEvent::Disconnected(reason) = event else {
        unreachable!()
    };
    assert!(reason.contains("closed by client request"), "{reason}");
    assert_eq!(handle.state(), SessionState::Closed);
    assert_eq!(link.close_count(), 1, "transport closed exactly once");
    assert_eq!(connector.calls(), 1, "user disconnect must not reconnect");
    assert!(handle.wait_closed(Duration::from_secs(2)));
}

#[tokio::test]
async fn pairing_required_is_terminal() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        fast_tuning(&clock),
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link = connector.wait_link(0, LINK_WAIT).await.expect("link");

    link.push_auth_fail("对方已拒绝此次投屏请求");
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::PairingRequired { .. }),
        WAIT,
    )
    .await
    .expect("PairingRequired");
    let SessionEvent::PairingRequired { message } = event else {
        unreachable!()
    };
    // Message passthrough (含手机端授权拒绝提示).
    assert_eq!(message, "对方已拒绝此次投屏请求");

    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
    let SessionEvent::Disconnected(reason) = event else {
        unreachable!()
    };
    assert!(reason.contains("pairing rejected"), "{reason}");
    assert_eq!(handle.state(), SessionState::Closed);
    assert_eq!(
        connector.calls(),
        1,
        "auth rejection is terminal, not reconnectable"
    );
}

#[tokio::test]
async fn auth_wait_timeout_reconnects_then_gives_up() {
    let clock = MockClock::new();
    let mut tuning = fast_tuning(&clock);
    tuning.auth_wait_timeout = Duration::from_millis(150);
    // The daemon never answers AUTH; every attempt times out.
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        tuning,
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");

    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected after the reconnect budget");
    let SessionEvent::Disconnected(reason) = event else {
        unreachable!()
    };
    assert!(reason.contains("AUTH_RESULT wait timed out"), "{reason}");
    assert!(reason.contains("gave up after 5 attempts"), "{reason}");
    assert_eq!(
        connector.calls(),
        5,
        "five connect attempts (initial + 4 reconnects) before giving up"
    );
    assert_eq!(handle.state(), SessionState::Closed);
    // Every attempt sent exactly one HELLO.
    for index in 0..5 {
        let link = connector.link(index).expect("attempt link");
        assert_eq!(link.sent_of_type(frame_type::HELLO).len(), 1);
        assert!(link.is_closed());
    }
}

#[tokio::test]
async fn ping_misses_declare_connection_dead() {
    let clock = MockClock::new();
    let mut tuning = fast_tuning(&clock);
    tuning.ping_miss_limit = 3;
    // First connect succeeds, every reconnect fails immediately.
    let connector = MockConnector::ok_then_err(1, 41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        tuning,
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link = connector.wait_link(0, LINK_WAIT).await.expect("link");
    link.push_auth_ok("T-1");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("Connected");

    // PINGs are sent but never answered: 3 consecutive misses ≈ 3 ticks.
    let ping = link
        .wait_for_sent(|frame| frame.ty == frame_type::PING, WAIT)
        .await
        .expect("PING sent");
    assert_eq!(
        decode_ping_pong(&ping.payload).expect("ping id"),
        ping.timestamp_us,
        "ping id = frame timestampUs"
    );

    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
    let SessionEvent::Disconnected(reason) = event else {
        unreachable!()
    };
    // The terminal reason is the LAST failure in the chain: the ping timeout
    // started it, the four immediate reconnect failures finish it.
    assert!(reason.contains("gave up after 5 attempts"), "{reason}");
    assert!(link.is_closed(), "dead transport closed");
    assert_eq!(
        connector.calls(),
        5,
        "initial connect + 4 failed reconnect attempts"
    );
}

#[tokio::test]
async fn reconnect_after_loss_persists_auth_token() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        fast_tuning(&clock),
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link0 = connector.wait_link(0, LINK_WAIT).await.expect("link0");
    link0.push_auth_ok("T-1");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("first Connected");

    // Simulate a connection drop (e.g. TLS socket reset).
    link0.push_closed("net drop");

    let link1 = connector.wait_link(1, WAIT).await.expect("link1");
    let hello_frame = link1
        .wait_for_sent(|frame| frame.ty == frame_type::HELLO, WAIT)
        .await
        .expect("HELLO on reconnect");
    let hello = decode_hello(&hello_frame.payload).expect("HELLO decodes");
    assert_eq!(hello.auth_token, "T-1", "reconnect reuses the stored token");

    link1.push_auth_ok("T-2");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("second Connected");
    assert_eq!(handle.auth_token(), "T-2");
    assert_eq!(handle.state(), SessionState::Active);
    assert_eq!(link0.close_count(), 1, "old transport closed on loss");

    handle.command(ControlCommand::Disconnect).expect("alive");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
}

#[tokio::test]
async fn reconnect_resets_udp_state_to_tcp() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        fast_tuning(&clock),
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link0 = connector.wait_link(0, LINK_WAIT).await.expect("link0");

    // Punch succeeded on the first transport.
    link0.push_udp_active(true);
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::UdpActive(true)),
        WAIT,
    )
    .await
    .expect("UdpActive(true) on the first transport");

    // Connection dies; the reconnect must reset the front-end's stale
    // "UDP active" view with a synthesized UdpActive(false) (a fresh
    // transport always starts on the TCP path).
    link0.push_closed("net drop");
    let link1 = connector.wait_link(1, WAIT).await.expect("link1");
    link1.push_auth_ok("T-2");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("second Connected");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::UdpActive(false)),
        WAIT,
    )
    .await
    .expect("synthesized UdpActive(false) after reconnect");

    handle.command(ControlCommand::Disconnect).expect("alive");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
}

#[tokio::test]
async fn udp_active_landing_behind_closed_is_replayed() {
    let clock = MockClock::new();
    // One successful connect, then every reconnect fails -> terminal session.
    let connector = MockConnector::ok_then_err(1, 41234);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        desktop_params(),
        connector.clone(),
        mock_deps(presenter),
        fast_tuning(&clock),
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link = connector.wait_link(0, LINK_WAIT).await.expect("link");
    link.push_auth_ok("T-1");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("Connected");

    // Emulate the cross-thread race that drops the event: the TCP reader
    // emits Closed slightly BEFORE the UDP punch task's UdpActive(true)
    // lands in the same channel.
    let late_link = link.clone();
    tokio::spawn(async move {
        late_link.push_closed("socket died");
        tokio::time::sleep(Duration::from_millis(20)).await;
        late_link.push_udp_active(true);
    });

    // The session worker replays the dying transport's channel tail (bounded
    // grace window), so the punch result still reaches the front-end.
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::UdpActive(true)),
        WAIT,
    )
    .await
    .expect("late UdpActive(true) replayed after transport death");

    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
    let SessionEvent::Disconnected(reason) = event else {
        unreachable!()
    };
    assert!(reason.contains("gave up after 5 attempts"), "{reason}");
    assert_eq!(connector.calls(), 5);
}

/// Wave 5 real-device fix: after a flush (configure/reconnect/path switch)
/// the H.264 reference chain is empty — the session must ask the encoder for
/// a clean IDR at ① UdpActive(true) and ② every (re)connect. (The IDR after
/// ③ configure / ④ real reconfigure is asserted in routing.rs via the
/// decode-failure counter test.)
#[tokio::test]
async fn idr_requested_after_connected_and_udp_activation() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let (handle, mut events, link) = start_active_session(
        desktop_params(),
        fast_tuning(&clock),
        connector,
        mock_deps(presenter),
    )
    .await;

    // ② Connected (first connect counts too): exactly one IDR so far.
    assert!(
        wait_until(
            || !link.sent_of_type(frame_type::REQUEST_IDR).is_empty(),
            WAIT
        )
        .await,
        "RequestIdr after Connected"
    );
    let idr_after_connect = link.sent_of_type(frame_type::REQUEST_IDR).len();

    // ① UDP path activates: another IDR for a clean reference start.
    link.push_udp_active(true);
    assert!(
        wait_until(
            || link.sent_of_type(frame_type::REQUEST_IDR).len() > idr_after_connect,
            WAIT
        )
        .await,
        "RequestIdr after UdpActive(true)"
    );

    // UdpActive(false) (TCP fallback) does NOT request an IDR.
    let idr_now = link.sent_of_type(frame_type::REQUEST_IDR).len();
    link.push_udp_active(false);
    tokio::time::sleep(Duration::from_millis(120)).await;
    assert_eq!(
        link.sent_of_type(frame_type::REQUEST_IDR).len(),
        idr_now,
        "TCP fallback must not reset the encoder stream"
    );

    handle.command(ControlCommand::Disconnect).expect("alive");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
}

/// USB/ADB connect path (bin sets `transport_hint = "usb"`): the HELLO must
/// carry the hint verbatim — the daemon records it in its session metadata.
#[tokio::test]
async fn transport_hint_flows_into_hello() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(0);
    let (presenter, _presented) = presenter_recorder();
    let handle = opalcast_session::spawn_session(
        SessionParams {
            transport_hint: "usb".to_string(),
            ..desktop_params()
        },
        connector.clone(),
        mock_deps(presenter),
        fast_tuning(&clock),
    )
    .expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link = connector.wait_link(0, LINK_WAIT).await.expect("link");
    let hello_frame = link
        .wait_for_sent(|frame| frame.ty == frame_type::HELLO, WAIT)
        .await
        .expect("HELLO sent");
    let hello = decode_hello(&hello_frame.payload).expect("HELLO decodes");
    assert_eq!(hello.transport_hint, "usb");
    handle.command(ControlCommand::Disconnect).expect("alive");
    wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Disconnected(_)),
        WAIT,
    )
    .await
    .expect("Disconnected");
}
