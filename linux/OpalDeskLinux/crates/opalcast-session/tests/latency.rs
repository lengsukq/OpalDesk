//! Latency-accounting tests: PING/PONG RTT round trip on the session clock
//! and the net_age relative-trend semantics (clock-domain note in the crate
//! docs — the phone timestamp epoch is unknown, so the report is normalized
//! against the arrival-offset EMA).

mod common;

use common::*;
use opal_contract::{frame_type, SessionEvent};
use opalcast_protocol::binary_payloads::decode_ping_pong;

#[tokio::test]
async fn ping_rtt_round_trip_on_session_clock() {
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

    // Round-trip the first three probes: RTT = 7 ms each time. PING ids come
    // from the session clock (barely advancing here), so frames are paired
    // by position, not by id.
    let mut seen_pings = 0usize;
    for _ in 0..3 {
        assert!(
            wait_until(
                || link.sent_of_type(frame_type::PING).len() > seen_pings,
                WAIT
            )
            .await,
            "next PING sent"
        );
        let pings = link.sent_of_type(frame_type::PING);
        seen_pings = pings.len();
        let ping = pings.last().expect("at least one ping");
        let ping_id = decode_ping_pong(&ping.payload).expect("ping id");
        assert_eq!(ping_id, ping.timestamp_us);
        clock.advance(7000); // reply arrives 7 ms later on the session clock
        link.push_pong(ping_id);
    }

    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Latency(report) if report.rtt_ms > 0.0),
        WAIT,
    )
    .await
    .expect("Latency report with a measured RTT");
    let SessionEvent::Latency(report) = event else {
        unreachable!()
    };
    assert!(
        (report.rtt_ms - 7.0).abs() < 1.0,
        "rtt_ms = now - echoed ping id, got {}",
        report.rtt_ms
    );
    // Handle-side mirror exposes the same report.
    let mirrored = handle.last_latency().expect("last latency stored");
    assert!((mirrored.rtt_ms - report.rtt_ms).abs() < f64::EPSILON);

    handle
        .command(opal_contract::ControlCommand::Disconnect)
        .expect("alive");
}

#[tokio::test]
async fn net_age_reports_relative_trend() {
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

    // Frame 1 arrives 25 ms old (per the session clock): this seeds the
    // arrival-offset EMA, so the first net_age sample is exactly 0 — the
    // absolute transport age is unknowable across clock domains.
    let base = clock.now_us();
    link.push_frame(frame_type::VIDEO_FRAME, base - 25_000, vec![0x67, 0x42]);
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Latency(report) if report.net_age_ms.abs() < 0.001),
        WAIT,
    )
    .await
    .expect("net_age seeded at zero");
    let SessionEvent::Latency(first) = event else {
        unreachable!()
    };
    assert!(first.net_age_ms.abs() < 0.001, "{}", first.net_age_ms);

    // Frame 2 arrives 15 ms old while the clock advanced 10 ms: the offset
    // dropped 10 ms, so the trend must be negative
    // (15 - (25 + (15-25)/64) = -9.84375 ms).
    clock.advance(10_000);
    link.push_frame(
        frame_type::VIDEO_FRAME,
        clock.now_us() - 15_000,
        vec![0x67, 0x43],
    );
    let event = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Latency(report) if report.net_age_ms < -5.0),
        WAIT,
    )
    .await
    .expect("negative trend after the offset dropped");
    let SessionEvent::Latency(second) = event else {
        unreachable!()
    };
    assert!(
        (second.net_age_ms + 9.84375).abs() < 0.5,
        "EMA(alpha=1/64) trend, got {}",
        second.net_age_ms
    );
    assert!(second.net_age_ms < first.net_age_ms, "trend decreased");

    handle
        .command(opal_contract::ControlCommand::Disconnect)
        .expect("alive");
}
