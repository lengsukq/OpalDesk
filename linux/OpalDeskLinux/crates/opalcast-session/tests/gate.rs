//! End-to-end tests for the reference-chain protection trio (web parity,
//! fix plan §4.4 items 1-3): bounded cap-4 slot, awaiting-key latch and the
//! 1000 ms-cooled IDR request, driven through the full session pipeline.

mod common;

use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use common::*;
use opal_contract::{flag, frame_type, ControlCommand};

/// A latch engaged by any slot drop must gate delta frames on the next key:
/// burst 8 deltas (4 dropped at the cap → latch), then a key — the deltas
/// must never reach the decoder, and the key flushes the stale DPB.
#[tokio::test]
async fn drop_latch_gates_deltas_until_key() {
    let clock = MockClock::new();
    let registry: Arc<Mutex<Vec<Arc<MockDecoderCounters>>>> = Arc::new(Mutex::new(Vec::new()));
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let mut deps = mock_deps(presenter);
    deps.decoder_factory = Some(mock_decoder_factory(registry.clone()));

    let (handle, _events, link) =
        start_active_session(desktop_params(), fast_tuning(&clock), connector, deps).await;

    link.push_video_config(clock.now_us(), 64, 48);
    let config_done = wait_until(
        || {
            registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.configure.load(Ordering::SeqCst))
                == Some(1)
        },
        WAIT,
    )
    .await;
    assert!(config_done, "decoder configured");

    // Burst 8 same-instant deltas: 4 queued + 4 dropped at the cap → latch
    // engages. **No** delta may reach the decoder (web parity: broken-
    // reference frames are intercepted before the decoder).
    for i in 0..8u8 {
        link.push_frame(frame_type::VIDEO_FRAME, clock.now_us(), vec![0x41, i]);
    }
    tokio::time::sleep(Duration::from_millis(150)).await;
    let decode_after_deltas = registry
        .lock()
        .unwrap()
        .first()
        .map(|c| c.decode.load(Ordering::SeqCst));
    assert_eq!(
        decode_after_deltas,
        Some(0),
        "latched deltas must never reach the decoder"
    );

    // Key frame arrives: gate must release (flush + decode).
    link.push_frame_flags(
        frame_type::VIDEO_FRAME,
        flag::VIDEO_KEYFRAME,
        clock.now_us(),
        vec![0x67, 0x00],
    );
    let decoded_key = wait_until(
        || {
            registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.decode.load(Ordering::SeqCst))
                == Some(1)
        },
        WAIT,
    )
    .await;
    assert!(decoded_key, "key frame decoded past the gate");
    let flushed = wait_until(
        || {
            registry
                .lock()
                .unwrap()
                .first()
                .map(|c| c.flush.load(Ordering::SeqCst))
                >= Some(1)
        },
        WAIT,
    )
    .await;
    assert!(flushed, "key arrival flushes stale DPB");

    handle.command(ControlCommand::Disconnect).expect("alive");
}

/// Sustained slot loss must trigger repeated `RequestIdr` (one per 1000 ms
/// cooldown — web `requestIdrThrottled` production value), not an IDR storm.
#[tokio::test]
async fn drop_requests_idr_with_cooldown() {
    let clock = MockClock::new();
    let connector = MockConnector::always_ok(41234);
    let (presenter, _presented) = presenter_recorder();
    let (handle, _events, link) = start_active_session(
        desktop_params(),
        fast_tuning(&clock),
        connector,
        mock_deps(presenter),
    )
    .await;

    link.push_video_config(clock.now_us(), 64, 48);
    // Wait for the post-configure IDR to land so the baseline is stable.
    assert!(
        wait_until(
            || !link.sent_of_type(frame_type::REQUEST_IDR).is_empty(),
            WAIT
        )
        .await,
        "post-configure IDR baseline"
    );
    tokio::time::sleep(Duration::from_millis(100)).await;

    // Saturate the slot with deltas for ~1.4 s: the decode thread discards
    // them at the gate and requests an IDR per cooldown window. The burst
    // keeps the queue full (4) and every push drops its incoming delta,
    // re-latching on every drop.
    let idr_baseline = link.sent_of_type(frame_type::REQUEST_IDR).len();
    for i in 0..40u8 {
        link.push_frame(frame_type::VIDEO_FRAME, clock.now_us(), vec![0x41, i]);
        tokio::time::sleep(Duration::from_millis(35)).await;
    }
    // Give the decode thread time to issue its cooled IDR requests.
    tokio::time::sleep(Duration::from_millis(400)).await;
    let idrs = link.sent_of_type(frame_type::REQUEST_IDR).len() - idr_baseline;
    assert!(
        idrs >= 1,
        "sustained loss must request a fresh IDR after the cooldown (got {idrs})"
    );
    assert!(
        idrs <= 4,
        "1000 ms cooldown must prevent IDR storms (got {idrs} in ~1.8s)"
    );

    handle.command(ControlCommand::Disconnect).expect("alive");
}
